package com.example.radiosilencedetector

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity(), MonitorService.Listener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var service: MonitorService? = null
    private var bound = false
    private var monitoring = false

    private var thresholdDb = MonitorService.DEFAULT_THRESHOLD_DB
    private var silenceSeconds = MonitorService.DEFAULT_SILENCE_SECONDS

    private lateinit var statusText: TextView
    private lateinit var levelText: TextView
    private lateinit var detailText: TextView
    private lateinit var levelBar: ProgressBar

    private lateinit var thresholdValueText: TextView
    private lateinit var thresholdSeek: SeekBar

    private lateinit var durationValueText: TextView
    private lateinit var durationSeek: SeekBar

    private lateinit var volumeValueText: TextView
    private lateinit var volumeSeek: SeekBar

    private lateinit var alarmCheck: CheckBox
    private lateinit var listenCheck: CheckBox

    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var resetBtn: Button
    private lateinit var logView: TextView

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as MonitorService.LocalBinder
            service = localBinder.getService()
            service?.setListener(this@MainActivity)
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service?.setListener(null)
            service = null
            bound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val audioOk = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (audioOk) {
            startMonitoringService()
        } else {
            Toast.makeText(this, "صلاحية الميكروفون مطلوبة للمراقبة", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        loadExistingLog()
    }

    override fun onStart() {
        super.onStart()
        Intent(this, MonitorService::class.java).also { intent ->
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        if (bound) {
            service?.setListener(null)
            unbindService(serviceConnection)
            bound = false
        }
        super.onStop()
    }

    private fun buildUi() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 36)
        }
        scroll.addView(root)
        setContentView(scroll)

        statusText = TextView(this).apply {
            text = "STOPPED"
            textSize = 22f
            setTextColor(Color.DKGRAY)
        }
        root.addView(statusText)

        levelText = TextView(this).apply {
            text = "Input level: -- dBFS"
            textSize = 16f
        }
        root.addView(levelText)

        levelBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 90
            progress = 0
        }
        root.addView(levelBar)

        detailText = TextView(this).apply {
            text = "اضبط العتبة ومدة الانتظار ثم اضغط بدء المراقبة."
            setPadding(0, 12, 0, 20)
        }
        root.addView(detailText)

        thresholdValueText = TextView(this).apply {
            text = String.format(Locale.US, "عتبة الصمت: %.1f dBFS", thresholdDb)
        }
        root.addView(thresholdValueText)

        thresholdSeek = SeekBar(this).apply {
            max = 850
            progress = ((thresholdDb - MonitorService.MIN_THRESHOLD_DB) * 10.0).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    thresholdDb = MonitorService.MIN_THRESHOLD_DB + (value / 10.0)
                    thresholdValueText.text = String.format(Locale.US, "عتبة الصمت: %.1f dBFS", thresholdDb)
                    if (bound) {
                        service?.updateDetectionConfig(thresholdDb, silenceSeconds)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        root.addView(thresholdSeek)

        durationValueText = TextView(this).apply {
            text = String.format(Locale.US, "مدة الانتظار: %.1f ثانية", silenceSeconds)
            setPadding(0, 16, 0, 0)
        }
        root.addView(durationValueText)

        durationSeek = SeekBar(this).apply {
            max = 300
            progress = (silenceSeconds * 10.0).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    silenceSeconds = (value / 10.0).coerceIn(
                        MonitorService.MIN_SILENCE_SECONDS,
                        MonitorService.MAX_SILENCE_SECONDS
                    )
                    durationValueText.text = String.format(Locale.US, "مدة الانتظار: %.1f ثانية", silenceSeconds)
                    if (bound) {
                        service?.updateDetectionConfig(thresholdDb, silenceSeconds)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        root.addView(durationSeek)

        alarmCheck = CheckBox(this).apply {
            text = "تفعيل المنبه"
            isChecked = true
            setPadding(0, 18, 0, 0)
        }
        root.addView(alarmCheck)

        listenCheck = CheckBox(this).apply {
            text = "الاستماع المباشر (Passthrough)"
            isChecked = false
            setOnCheckedChangeListener { _, checked ->
                if (bound) service?.setListenEnabled(checked)
            }
        }
        root.addView(listenCheck)

        volumeValueText = TextView(this).apply {
            text = "مستوى الاستماع: 70%"
        }
        root.addView(volumeValueText)

        volumeSeek = SeekBar(this).apply {
            max = 100
            progress = 70
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    volumeValueText.text = "مستوى الاستماع: $value%"
                    if (bound) service?.setListenVolume(value / 100f)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        root.addView(volumeSeek)

        startBtn = Button(this).apply {
            text = "بدء المراقبة"
            setOnClickListener { requestPermissionsAndStart() }
        }
        root.addView(startBtn)

        stopBtn = Button(this).apply {
            text = "إيقاف"
            isEnabled = false
            setOnClickListener { stopMonitoringService() }
        }
        root.addView(stopBtn)

        resetBtn = Button(this).apply {
            text = "إيقاف المنبه (Reset)"
            isEnabled = false
            setOnClickListener {
                resetBtn.isEnabled = false
                service?.resetAlarm()
                if (monitoring) {
                    statusText.text = "MONITORING - SOUND"
                    statusText.setTextColor(Color.parseColor("#16803C"))
                }
            }
        }
        root.addView(resetBtn)

        logView = TextView(this).apply {
            text = "سجل CSV:\n"
            setPadding(0, 24, 0, 0)
        }
        root.addView(logView)
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            startMonitoringService()
        }
    }

    private fun startMonitoringService() {
        val intent = Intent(this, MonitorService::class.java).apply {
            action = MonitorService.ACTION_START
            putExtra(MonitorService.EXTRA_THRESHOLD_DB, thresholdDb)
            putExtra(MonitorService.EXTRA_SILENCE_SECONDS, silenceSeconds)
            putExtra(MonitorService.EXTRA_ALARM_ENABLED, alarmCheck.isChecked)
            putExtra(MonitorService.EXTRA_LISTEN_ENABLED, listenCheck.isChecked)
            putExtra(MonitorService.EXTRA_LISTEN_VOLUME, volumeSeek.progress / 100f)
        }
        ContextCompat.startForegroundService(this, intent)
        monitoring = true
        startBtn.isEnabled = false
        stopBtn.isEnabled = true
        statusText.text = "MONITORING - SOUND"
        statusText.setTextColor(Color.parseColor("#16803C"))
        detailText.text = "المراقبة نشطة..."
    }

    private fun stopMonitoringService() {
        val intent = Intent(this, MonitorService::class.java).apply {
            action = MonitorService.ACTION_STOP
        }
        startService(intent)
        monitoring = false
        startBtn.isEnabled = true
        stopBtn.isEnabled = false
        resetBtn.isEnabled = false
        statusText.text = "STOPPED"
        statusText.setTextColor(Color.DKGRAY)
        detailText.text = "تم إيقاف المراقبة."
    }

    private fun loadExistingLog() {
        val file = File(getExternalFilesDir(null), "radio_silence_log.csv")
        if (file.exists()) {
            logView.text = "سجل CSV:\n" + file.readText().takeLast(1200)
        }
    }

    override fun onLevelUpdated(db: Double) {
        mainHandler.post {
            levelText.text = String.format(Locale.US, "Input level: %.1f dBFS", db)
            levelBar.progress = (db + 90.0).toInt().coerceIn(0, 90)
        }
    }

    override fun onSilenceStarted(timestamp: String) {
        mainHandler.post {
            resetBtn.isEnabled = true
            statusText.text = "RADIO SILENCE - ALARM"
            statusText.setTextColor(Color.parseColor("#C62828"))
            detailText.text = "تم رصد صمت عند $timestamp"
        }
    }

    override fun onSoundReturned(timestamp: String) {
        mainHandler.post {
            detailText.text = "عاد الصوت عند $timestamp"
            loadExistingLog()
        }
    }

    override fun onEventRecorded(start: String, end: String, durationSec: Double, status: String) {
        mainHandler.post {
            loadExistingLog()
        }
    }

    override fun onError(message: String) {
        mainHandler.post {
            detailText.text = "خطأ: $message"
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }
}
