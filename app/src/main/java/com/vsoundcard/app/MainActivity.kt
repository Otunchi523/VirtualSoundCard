package com.vsoundcard.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.vsoundcard.app.audio.EngineConfig
import com.vsoundcard.app.audio.EngineStatus
import com.vsoundcard.app.media.ProjectionActivity
import com.vsoundcard.app.service.CaptureService
import com.vsoundcard.app.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var audioManager: AudioManager

    private var config = EngineConfig()
    private var status = EngineStatus()
    private val logs = ArrayDeque<String>()
    private var updatingUi = false
    private var monitorDevices: List<AudioDeviceInfo> = emptyList()

    private val prefs by lazy { getSharedPreferences("vsc", Context.MODE_PRIVATE) }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchProjection() else toast(getString(R.string.error_mic_permission))
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* The foreground service works either way. */ }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Bridge.ACTION_STATUS -> {
                    status = Bridge.readStatus(intent)
                    renderStatus()
                }

                Bridge.ACTION_LOG -> {
                    val line = intent.getStringExtra(Bridge.EXTRA_LOG).orEmpty()
                    if (line.isNotEmpty()) appendLog(line)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        audioManager = getSystemService(AudioManager::class.java)

        restoreConfig()
        wireControls()
        renderStatus()
        renderDevices()
        renderShizuku()

        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter().apply {
                addAction(Bridge.ACTION_STATUS)
                addAction(Bridge.ACTION_LOG)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(statusReceiver) }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        renderDevices()
    }

    // ------------------------------------------------------------------ wiring

    private fun wireControls() {
        binding.btnToggle.setOnClickListener {
            if (status.running) {
                sendServiceCommand(Bridge.ACTION_STOP)
            } else {
                ensureMicPermissionThenStart()
            }
        }

        binding.swCaptureSystem.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(captureSystem = checked)
            pushConfig()
        }
        binding.swCaptureMic.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(captureMic = checked)
            pushConfig()
        }
        binding.swPublishBus.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(publishToBus = checked)
            pushConfig()
        }
        binding.swMonitor.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(monitorEnabled = checked)
            pushConfig()
        }
        binding.swPitch.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(pitchEnabled = checked)
            pushConfig()
        }

        binding.sbSystemGain.setOnSeekBarChangeListener(object : SimpleSeekBarListener() {
            override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                config = config.copy(systemGain = progress / 100f)
                binding.tvSystemGain.text = getString(R.string.label_system_gain, progress)
                pushConfig()
            }
        })
        binding.sbMicGain.setOnSeekBarChangeListener(object : SimpleSeekBarListener() {
            override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                config = config.copy(micGain = progress / 100f)
                binding.tvMicGain.text = getString(R.string.label_mic_gain, progress)
                pushConfig()
            }
        })
        binding.sbPitch.setOnSeekBarChangeListener(object : SimpleSeekBarListener() {
            override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val semitones = progress / 10f
                config = config.copy(pitchSemitones = semitones)
                binding.tvPitch.text = getString(R.string.label_pitch, semitones)
                pushConfig()
            }
        })

        binding.spinMonitorDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (updatingUi) return
                val deviceId = if (position == 0) {
                    EngineConfig.DEVICE_AUTO
                } else {
                    monitorDevices.getOrNull(position - 1)?.id ?: EngineConfig.DEVICE_AUTO
                }
                config = config.copy(monitorDeviceId = deviceId)
                pushConfig()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnRecord.setOnClickListener {
            val enabled = !config.recordEnabled
            config = config.copy(recordEnabled = enabled)
            pushConfig()
            binding.btnRecord.text = getString(if (enabled) R.string.action_stop_recording else R.string.action_start_recording)
        }
    }

    // ------------------------------------------------------------------ actions

    private fun ensureMicPermissionThenStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            launchProjection()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun launchProjection() {
        startActivity(Intent(this, ProjectionActivity::class.java))
    }

    private fun pushConfig() {
        saveConfig()
        if (!status.running) return
        val intent = Bridge.putConfig(Intent(this, CaptureService::class.java).setAction(Bridge.ACTION_UPDATE), config)
        runCatching { startService(intent) }
    }

    private fun sendServiceCommand(action: String) {
        val intent = Intent(this, CaptureService::class.java).setAction(action)
        runCatching { startService(intent) }
    }

    // ------------------------------------------------------------------ state

    private fun restoreConfig() {
        config = EngineConfig(
            captureSystem = prefs.getBoolean(KEY_CAPTURE_SYSTEM, true),
            captureMic = prefs.getBoolean(KEY_CAPTURE_MIC, true),
            publishToBus = prefs.getBoolean(KEY_PUBLISH_BUS, false),
            monitorEnabled = prefs.getBoolean(KEY_MONITOR, true),
            monitorDeviceId = prefs.getInt(KEY_MONITOR_DEVICE, EngineConfig.DEVICE_AUTO),
            systemGain = prefs.getFloat(KEY_SYSTEM_GAIN, 1f),
            micGain = prefs.getFloat(KEY_MIC_GAIN, 1f),
            pitchEnabled = prefs.getBoolean(KEY_PITCH_ON, false),
            pitchSemitones = prefs.getFloat(KEY_PITCH_SEMI, 0f),
            recordEnabled = false,
        )
        updatingUi = true
        binding.swCaptureSystem.isChecked = config.captureSystem
        binding.swCaptureMic.isChecked = config.captureMic
        binding.swPublishBus.isChecked = config.publishToBus
        binding.swMonitor.isChecked = config.monitorEnabled
        binding.swPitch.isChecked = config.pitchEnabled
        binding.sbSystemGain.progress = (config.systemGain * 100).toInt()
        binding.sbMicGain.progress = (config.micGain * 100).toInt()
        binding.sbPitch.progress = (config.pitchSemitones * 10).toInt()
        binding.tvSystemGain.text = getString(R.string.label_system_gain, (config.systemGain * 100).toInt())
        binding.tvMicGain.text = getString(R.string.label_mic_gain, (config.micGain * 100).toInt())
        binding.tvPitch.text = getString(R.string.label_pitch, config.pitchSemitones)
        updatingUi = false
    }

    private fun saveConfig() {
        prefs.edit()
            .putBoolean(KEY_CAPTURE_SYSTEM, config.captureSystem)
            .putBoolean(KEY_CAPTURE_MIC, config.captureMic)
            .putBoolean(KEY_PUBLISH_BUS, config.publishToBus)
            .putBoolean(KEY_MONITOR, config.monitorEnabled)
            .putInt(KEY_MONITOR_DEVICE, config.monitorDeviceId)
            .putFloat(KEY_SYSTEM_GAIN, config.systemGain)
            .putFloat(KEY_MIC_GAIN, config.micGain)
            .putBoolean(KEY_PITCH_ON, config.pitchEnabled)
            .putFloat(KEY_PITCH_SEMI, config.pitchSemitones)
            .apply()
    }

    private fun renderStatus() {
        val state = when {
            status.running && status.recording -> getString(R.string.status_recording)
            status.running -> getString(R.string.status_running)
            else -> getString(R.string.status_stopped)
        }
        binding.tvStatusTitle.text = state
        binding.btnToggle.text = getString(if (status.running) R.string.action_stop else R.string.action_start)

        val details = buildList {
            add(getString(R.string.detail_rate, status.sampleRate))
            add(getString(R.string.detail_mic, if (status.micActive) "开" else "关"))
            add(getString(R.string.detail_system, if (status.systemActive) "开" else "关"))
            add(getString(R.string.detail_bus, if (status.busAvailable) "可用" else "不可用"))
            add(getString(R.string.detail_publish, if (status.publishing) "开" else "关"))
            add(getString(R.string.detail_monitor, if (status.monitorActive) "开" else "关"))
            if (status.lastError.isNotEmpty()) add(getString(R.string.detail_error, status.lastError))
            if (status.recordedPath.isNotEmpty()) add(getString(R.string.detail_record, status.recordedPath))
        }
        binding.tvStatusDetail.text = details.joinToString("\n")
        binding.btnRecord.isEnabled = status.running
    }

    private fun renderDevices() {
        monitorDevices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type != AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
            .sortedBy { it.type }

        val labels = mutableListOf(getString(R.string.device_auto))
        labels += monitorDevices.map { describe(it) }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        updatingUi = true
        binding.spinMonitorDevice.adapter = adapter
        val index = if (config.monitorDeviceId == EngineConfig.DEVICE_AUTO) {
            0
        } else {
            val pos = monitorDevices.indexOfFirst { it.id == config.monitorDeviceId }
            if (pos >= 0) pos + 1 else 0
        }
        binding.spinMonitorDevice.setSelection(index)
        updatingUi = false
    }

    private fun renderShizuku() {
        val installed = try {
            packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: Exception) {
            false
        }
        binding.tvShizuku.text =
            getString(if (installed) R.string.about_shizuku_detected else R.string.about_shizuku_missing)
    }

    private fun describe(device: AudioDeviceInfo): String {        val name = device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "设备 ${device.id}"
        return "${getString(deviceTypeLabel(device.type))} · $name"
    }

    private fun deviceTypeLabel(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> R.string.device_builtin_speaker
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> R.string.device_builtin_earpiece
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> R.string.device_wired_headset
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> R.string.device_wired_headphones
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> R.string.device_bluetooth
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> R.string.device_bluetooth
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> R.string.device_usb
        else -> R.string.device_other
    }

    private fun appendLog(line: String) {
        logs.addLast(line)
        while (logs.size > 120) logs.removeFirst()
        binding.tvLog.text = logs.joinToString("\n")
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private open class SimpleSeekBarListener : android.widget.SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) = Unit
        override fun onStartTrackingTouch(seekBar: android.widget.SeekBar) = Unit
        override fun onStopTrackingTouch(seekBar: android.widget.SeekBar) = Unit
    }

    companion object {
        private const val KEY_CAPTURE_SYSTEM = "capture_system"
        private const val KEY_CAPTURE_MIC = "capture_mic"
        private const val KEY_PUBLISH_BUS = "publish_bus"
        private const val KEY_MONITOR = "monitor"
        private const val KEY_MONITOR_DEVICE = "monitor_device"
        private const val KEY_SYSTEM_GAIN = "system_gain"
        private const val KEY_MIC_GAIN = "mic_gain"
        private const val KEY_PITCH_ON = "pitch_on"
        private const val KEY_PITCH_SEMI = "pitch_semitones"
    }
}
