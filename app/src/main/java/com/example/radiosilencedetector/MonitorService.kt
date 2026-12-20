package com.example.radiosilencedetector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class MonitorService : Service() {

    companion object {
        const val CHANNEL_ID = "radio_silence_monitor_channel"
        const val NOTIFICATION_ID = 1001

        const val DEFAULT_THRESHOLD_DB = -15.0
        const val MIN_THRESHOLD_DB = -90.0
        const val MAX_THRESHOLD_DB = -5.0

        const val DEFAULT_SILENCE_SECONDS = 5.0
        const val MIN_SILENCE_SECONDS = 0.0
        const val MAX_SILENCE_SECONDS = 30.0

        const val DEFAULT_SAMPLE_RATE = 44100
        const val BLOCK_SIZE = 2048

        const val ACTION_START = "com.example.radiosilencedetector.action.START"
        const val ACTION_UPDATE_CONFIG = "com.example.radiosilencedetector.action.UPDATE_CONFIG"
        const val ACTION_STOP = "com.example.radiosilencedetector.action.STOP"
        const val ACTION_RESET_ALARM = "com.example.radiosilencedetector.action.RESET_ALARM"

        const val EXTRA_THRESHOLD_DB = "threshold_db"
        const val EXTRA_SILENCE_SECONDS = "silence_seconds"
        const val EXTRA_ALARM_ENABLED = "alarm_enabled"
        const val EXTRA_LISTEN_ENABLED = "listen_enabled"
        const val EXTRA_LISTEN_VOLUME = "listen_volume"
    }

    interface Listener {
        fun onLevelUpdated(db: Double)
        fun onSilenceStarted(timestamp: String)
        fun onSoundReturned(timestamp: String)
        fun onEventRecorded(start: String, end: String, durationSec: Double, status: String)
        fun onError(message: String)
    }

    inner class LocalBinder : Binder() {
        fun getService(): MonitorService = this@MonitorService
    }

    private val binder = LocalBinder()
    private var listener: Listener? = null

    private val isMonitoring = AtomicBoolean(false)
    private val isAlarmActive = AtomicBoolean(false)
    private val isListenEnabled = AtomicBoolean(false)

    @Volatile
    private var thresholdDb: Double = DEFAULT_THRESHOLD_DB

    @Volatile
    private var silenceSeconds: Double = DEFAULT_SILENCE_SECONDS

    @Volatile
    private var alarmEnabled: Boolean = true

    @Volatile
    private var listenVolume: Float = 0.7f

    private var captureThread: Thread? = null
    private var alarmThread: Thread? = null
    private var listenThread: Thread? = null

    private var silenceStartMillis: Long? = null
    private var silenceStartText: String? = null
    private var logFile: File? = null

    private val listenQueue = ArrayBlockingQueue<ShortArray>(8)
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        logFile = File(getExternalFilesDir(null), "radio_silence_log.csv")
        ensureLogHeader()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMonitoring()
                stopSelf()
            }
            ACTION_RESET_ALARM -> {
                resetAlarm()
            }
            ACTION_UPDATE_CONFIG -> {
                applyConfigFromIntent(intent)
            }
            ACTION_START, null -> {
                intent?.let { applyConfigFromIntent(it) }
                val listenNow = intent?.getBooleanExtra(EXTRA_LISTEN_ENABLED, false) ?: false

                startForeground(NOTIFICATION_ID, buildNotification("Monitoring radio audio..."))
                startMonitoring()
                setListenEnabled(listenNow)
            }
        }
        return START_STICKY
    }

    private fun applyConfigFromIntent(intent: Intent) {
        val newThreshold = intent.getDoubleExtra(EXTRA_THRESHOLD_DB, thresholdDb)
        val newSilenceSec = intent.getDoubleExtra(EXTRA_SILENCE_SECONDS, silenceSeconds)
        alarmEnabled = intent.getBooleanExtra(EXTRA_ALARM_ENABLED, alarmEnabled)
        listenVolume = intent.getFloatExtra(EXTRA_LISTEN_VOLUME, listenVolume).coerceIn(0f, 1f)
        updateDetectionConfig(newThreshold, newSilenceSec)
    }

    fun updateDetectionConfig(thresholdDb: Double, silenceSeconds: Double) {
        this.thresholdDb = thresholdDb.coerceIn(MIN_THRESHOLD_DB, MAX_THRESHOLD_DB)
        this.silenceSeconds = silenceSeconds.coerceIn(MIN_SILENCE_SECONDS, MAX_SILENCE_SECONDS)
    }

    fun setListener(listener: Listener?) {
        this.listener = listener
    }

    fun setListenEnabled(enabled: Boolean) {
        isListenEnabled.set(enabled)
        if (!enabled) {
            listenQueue.clear()
            listenThread?.interrupt()
            listenThread = null
        } else if (isMonitoring.get() && listenThread == null) {
            startListenThread()
        }
    }

    fun setListenVolume(volume: Float) {
        listenVolume = volume.coerceIn(0f, 1f)
    }

    fun resetAlarm() {
        isAlarmActive.set(false)
        alarmThread?.interrupt()
        alarmThread = null
        silenceStartMillis = null
        silenceStartText = null
        updateNotification("Monitoring radio audio...")
    }

    fun startMonitoring() {
        if (isMonitoring.getAndSet(true)) return

        silenceStartMillis = null
        silenceStartText = null
        isAlarmActive.set(false)

        val minBuf = AudioRecord.getMinBufferSize(
            DEFAULT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuf, BLOCK_SIZE * 2)

        captureThread = Thread({
            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    DEFAULT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    listener?.onError("Failed to initialize AudioRecord.")
                    isMonitoring.set(false)
                    return@Thread
                }

                recorder.startRecording()
                val buffer = ShortArray(BLOCK_SIZE)
                var silentFor = 0.0
                var inSilence = false
                var lastEmitMs = 0L

                while (isMonitoring.get()) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read <= 0) continue

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val norm = buffer[i] / 32768.0
                        sumSq += norm * norm
                    }
                    val rms = sqrt(sumSq / read)
                    val db = 20.0 * log10(maxOf(rms, 1e-8))
                    val blockSec = read.toDouble() / DEFAULT_SAMPLE_RATE.toDouble()
                    val nowMs = System.currentTimeMillis()

                    if (nowMs - lastEmitMs >= 100L) {
                        listener?.onLevelUpdated(db)
                        lastEmitMs = nowMs
                    }

                    val currentThreshold = thresholdDb
                    val currentDelay = silenceSeconds

                    if (db < currentThreshold) {
                        silentFor += blockSec
                        if (!inSilence && silentFor >= currentDelay) {
                            inSilence = true
                            val now = Date(nowMs)
                            val ts = dateFormat.format(now)
                            silenceStartMillis = nowMs
                            silenceStartText = ts
                            listener?.onSilenceStarted(ts)
                            if (alarmEnabled) {
                                startAlarmThread()
                            }
                            updateNotification("RADIO SILENCE - ALARM ($ts)")
                        }
                    } else {
                        silentFor = 0.0
                        if (inSilence) {
                            inSilence = false
                            val now = Date(nowMs)
                            val endTs = dateFormat.format(now)
                            val startMillis = silenceStartMillis ?: nowMs
                            val startTs = silenceStartText ?: endTs
                            val durationSec = ((nowMs - startMillis).coerceAtLeast(0L)) / 1000.0
                            recordEvent(startTs, endTs, durationSec, "Recovered")
                            listener?.onSoundReturned(endTs)
                            silenceStartMillis = null
                            silenceStartText = null
                        }
                    }

                    if (isListenEnabled.get()) {
                        val copy = buffer.copyOf(read)
                        if (!listenQueue.offer(copy)) {
                            listenQueue.poll()
                            listenQueue.offer(copy)
                        }
                    }
                }
            } catch (ex: SecurityException) {
                listener?.onError("RECORD_AUDIO permission denied: ${ex.message}")
            } catch (ex: Exception) {
                listener?.onError("Audio monitoring error: ${ex.message}")
            } finally {
                try {
                    recorder?.stop()
                    recorder?.release()
                } catch (_: Exception) {
                }
                isMonitoring.set(false)
            }
        }, "RadioSilenceCapture")

        captureThread?.start()
        if (isListenEnabled.get()) {
            startListenThread()
        }
    }

    fun stopMonitoring() {
        if (!isMonitoring.getAndSet(false)) return

        setListenEnabled(false)
        resetAlarm()

        captureThread?.interrupt()
        captureThread = null

        val startMillis = silenceStartMillis
        val startTs = silenceStartText
        if (startMillis != null && startTs != null) {
            val nowMs = System.currentTimeMillis()
            val endTs = dateFormat.format(Date(nowMs))
            val durationSec = ((nowMs - startMillis).coerceAtLeast(0L)) / 1000.0
            recordEvent(startTs, endTs, durationSec, "Stopped during silence")
        }
        silenceStartMillis = null
        silenceStartText = null
    }

    private fun startAlarmThread() {
        if (isAlarmActive.getAndSet(true)) return
        alarmThread?.interrupt()

        val durationSec = 1.2
        val totalSamples = (DEFAULT_SAMPLE_RATE * durationSec).toInt()
        val toneBuffer = ShortArray(totalSamples)
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / DEFAULT_SAMPLE_RATE.toDouble()
            val phase = t % 0.6
            val freq = when {
                phase < 0.24 -> 1000.0
                phase in 0.32..0.56 -> 1400.0
                else -> 0.0
            }
            toneBuffer[i] = if (freq > 0.0) {
                (sin(2.0 * PI * freq * t) * 32767.0).toInt().toShort()
            } else {
                0
            }
        }

        alarmThread = Thread({
            val track = createAudioTrack(AudioManager.STREAM_ALARM)
            try {
                track.play()
                while (isAlarmActive.get() && !Thread.currentThread().isInterrupted) {
                    track.write(toneBuffer, 0, toneBuffer.size)
                }
            } catch (_: Exception) {
            } finally {
                try {
                    track.stop()
                    track.release()
                } catch (_: Exception) {
                }
            }
        }, "RadioSilenceAlarm")

        alarmThread?.start()
    }

    private fun startListenThread() {
        listenThread?.interrupt()
        listenThread = Thread({
            val track = createAudioTrack(AudioManager.STREAM_MUSIC)
            try {
                track.play()
                while (isMonitoring.get() && isListenEnabled.get() && !Thread.currentThread().isInterrupted) {
                    val chunk = listenQueue.take()
                    val scaled = ShortArray(chunk.size) { idx ->
                        (chunk[idx] * listenVolume).toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            .toShort()
                    }
                    track.write(scaled, 0, scaled.size)
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            } finally {
                try {
                    track.stop()
                    track.release()
                } catch (_: Exception) {
                }
            }
        }, "RadioSilenceListen")

        listenThread?.start()
    }

    private fun createAudioTrack(streamType: Int): AudioTrack {
        val minSize = AudioTrack.getMinBufferSize(
            DEFAULT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minSize, BLOCK_SIZE * 2)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val usage = if (streamType == AudioManager.STREAM_ALARM) {
                AudioAttributes.USAGE_ALARM
            } else {
                AudioAttributes.USAGE_MEDIA
            }
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(DEFAULT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                streamType,
                DEFAULT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
                AudioTrack.MODE_STREAM
            )
        }
    }

    private fun ensureLogHeader() {
        val file = logFile ?: return
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            file.writeText(
                "\uFEFFsilence_started,sound_returned,duration_seconds,status\n",
                Charsets.UTF_8
            )
        }
    }

    private fun recordEvent(start: String, end: String, durationSec: Double, status: String) {
        val file = logFile ?: return
        ensureLogHeader()
        val line = "$start,$end,${String.format(Locale.US, "%.1f", durationSec)},$status\n"
        file.appendText(line, Charsets.UTF_8)
        listener?.onEventRecorded(start, end, durationSec, status)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Radio Silence Monitor",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Radio Silence Detector")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        stopMonitoring()
        super.onDestroy()
    }
}
