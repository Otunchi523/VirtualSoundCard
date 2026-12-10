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
import com.vsoundcard.app.audio.V2Params
import com.vsoundcard.app.audio.CaptureRouter
import com.vsoundcard.app.audio.DeviceLister
import com.vsoundcard.app.audio.HiddenApiExemption
import com.vsoundcard.app.media.ProjectionActivity
import com.vsoundcard.app.service.CaptureService
import com.vsoundcard.app.shell.AdbInjectorClient
import com.vsoundcard.app.shell.ShizukuBridge
import com.vsoundcard.app.shell.ShizukuInstaller
import com.vsoundcard.app.databinding.ActivityMainBinding
import rikka.shizuku.Shizuku
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var audioManager: AudioManager
    private lateinit var shizuku: ShizukuBridge

    private var config = EngineConfig()
    private var status = EngineStatus()
    private val logs = ArrayDeque<String>()
    /** Shizuku 提醒本次会话只弹一次（用户点「仍然继续」后不再打扰）。 */
    private var shizukuHintShown = false
    /** 电脑上用 adb 拉起的注入器守护进程是否在 127.0.0.1:19120 上。 */
    private var adbInjectorReachable = false
    private var updatingUi = false
    private var monitorDevices: List<AudioDeviceInfo> = emptyList()
    private var micDevices: List<AudioDeviceInfo> = emptyList()
    private val prefs by lazy { getSharedPreferences("vsc", Context.MODE_PRIVATE) }

    private val scenarioLabels = listOf(
        R.string.scenario_generic,
        R.string.scenario_douyin,
        R.string.scenario_channels
    )
    private val scenarioValues = listOf(
        EngineConfig.SCENARIO_GENERIC,
        EngineConfig.SCENARIO_DOUYIN,
        EngineConfig.SCENARIO_CHANNELS
    )

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) launchProjection() else toast(getString(R.string.error_mic_permission))
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* The foreground service works either way. */ }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == ShizukuBridge.REQUEST_CODE) {
            runOnUiThread {
                renderShizuku()
                appendLog(
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        "Shizuku 已授权，可以启用 shell 增强"
                    } else {
                        "Shizuku 授权被拒绝"
                    }
                )
            }
        }
    }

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
        shizuku = ShizukuBridge(this, ::appendLog)

        restoreConfig()
        wireControls()
        bindV2Params()
        renderStatus()
        renderDevices()
        renderShizuku()
        probeAdbInjector()
        renderScenario()
        maybeOfferShizukuInstall()

        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter().apply {
                addAction(Bridge.ACTION_STATUS)
                addAction(Bridge.ACTION_LOG)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(statusReceiver) }
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        renderDevices()
        renderShizuku()
    }

    // ------------------------------------------------------------------ wiring

    private fun wireControls() {
        val scenarioAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            scenarioLabels.map { getString(it) }
        )
        scenarioAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinScenario.adapter = scenarioAdapter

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
        binding.swPublishMedia.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(publishAsMediaUsage = checked)
            pushConfig()
            appendLog(
                if (checked) {
                    "发布改用 USAGE_MEDIA：处理后的声音会进入内录混音，" +
                        "输入型 REMOTE_SUBMIX 里就有它（同时自动关掉系统总线这一路，避免自激）"
                } else {
                    "发布改回 USAGE_UNKNOWN：不会进内录混音"
                }
            )
        }
        binding.swConcurrentCapture.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(allowConcurrentCapture = checked)
            pushConfig()
            appendLog(
                if (checked) {
                    "已允许并发采集：直播伴侣可以和我们同时用麦克风（下次启动服务时生效）"
                } else {
                    "已关闭并发采集：直播伴侣会因麦克风被抢占而没有声音"
                }
            )
        }
        binding.swShellInjector.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(useShellInjector = checked)
            pushConfig()
            appendLog(
                if (checked) {
                    "已启用虚拟麦克风注入器（需要 Shizuku 就绪；启动服务时才会真正拉起）"
                } else {
                    "已关闭虚拟麦克风注入器"
                }
            )
        }
        binding.swGlobalMicMute.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(globalMicMute = checked)
            pushConfig()
            appendLog(
                if (checked) {
                    "已请求全局静音麦克风：所有 App 的麦克风采集都会静音，" +
                        "房间原声不会再进直播间（停止服务会自动恢复）"
                } else {
                    "已请求恢复麦克风"
                }
            )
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
        binding.swShellCapture.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(useShellCapture = checked)
            pushConfig()
        }
        binding.swBusAsCommDevice.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(useBusAsCommunicationDevice = checked)
            pushConfig()
            appendLog(
                if (checked) {
                    "已请求把虚拟总线设为通信设备，看日志里系统是否接受"
                } else {
                    "已恢复系统默认通信设备"
                }
            )
        }
        binding.swSpeakerOutput.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(speakerOutput = checked)
            pushConfig()
        }
        binding.sbMicPreGain.setOnSeekBarChangeListener(object : SimpleSeekBarListener() {
            override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                config = config.copy(micPreGainDb = progress.toFloat())
                binding.tvMicPreGain.text = getString(R.string.label_mic_pre_gain, progress.toFloat())
                pushConfig()
            }
        })
        binding.swInjectCall.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            config = config.copy(injectToCall = checked)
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

        binding.spinMicDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (updatingUi) return
                val deviceId = if (position == 0) {
                    EngineConfig.DEVICE_AUTO
                } else {
                    micDevices.getOrNull(position - 1)?.id ?: EngineConfig.DEVICE_AUTO
                }
                config = config.copy(micDeviceId = deviceId)
                pushConfig()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.sbMonitorVolume.setOnSeekBarChangeListener(object : SimpleSeekBarListener() {
            override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                config = config.copy(monitorVolume = progress / 100f)
                binding.tvMonitorVolume.text = getString(R.string.label_monitor_volume, progress)
                pushConfig()
            }
        })

        binding.btnTestTone.setOnClickListener {
            if (!status.running) {
                appendLog("请先启动虚拟声卡")
                return@setOnClickListener
            }
            val intent = Intent(this, CaptureService::class.java)
                .setAction(Bridge.ACTION_TEST_TONE)
                .putExtra(CaptureService.EXTRA_TEST_SECONDS, 5)
            runCatching { startService(intent) }
            appendLog("已下发 5 秒测试音，请确认直播伴侣那边能不能听到")
        }

        binding.btnSelfCheck.setOnClickListener {
            appendLog("=== 链路体检 ===")
            appendLog("Android ${android.os.Build.VERSION.RELEASE} / API ${android.os.Build.VERSION.SDK_INT}")
            appendLog("场景=${config.scenario} 内录=${config.captureSystem} 监听=${config.monitorEnabled} 总线发布=${config.publishToBus}")
            appendLog(
                "发布 usage=${if (config.publishAsMediaUsage) "MEDIA（进内录混音）" else "UNKNOWN"} " +
                    "扬声器外放=${config.speakerOutput} 全局静音麦克风=${config.globalMicMute}"
            )
            appendLog("采集设备 id=${config.micDeviceId} 监听设备 id=${config.monitorDeviceId} 监听音量=${config.monitorVolume}")
            appendLog("虚拟总线可用=${status.busAvailable} 系统内录=${status.systemActive}")
            appendLog(
                "系统虚拟声卡=${status.virtualDeviceRegistered} id=${status.virtualDeviceId} " +
                    "地址=${status.virtualDeviceAddress}"
            )
            // 采集设备选错是「直播里没声音」最常见的原因，先点出来。
            if (config.micDeviceId != EngineConfig.DEVICE_AUTO) {
                val dev = audioManager.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.id == config.micDeviceId }
                if (dev != null && dev.type == android.media.AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
                    appendLog("⚠️ 采集麦克风设备选成了 ${dev.productName}（系统回放总线，不是麦克风）→ 采到的是播放混音，人声永远是静音。请改成真正的麦克风（DCO_AL00 内置麦 / USB 麦克风）。")
                }
            }
            if (status.micActive && status.micRms < 0.01f) {
                appendLog("⚠️ 麦克风电平几乎为 0：要么麦克风被别的 App 抢了，要么采集设备选错，要么前置增益太小。")
            }
            // USB 声卡是这条链的关键一环：显式选它，我们占 USB 麦，直播伴侣用内置麦，互不抢。
            if (config.micDeviceId == EngineConfig.DEVICE_AUTO) {
                val usb = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                    it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE ||
                        it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (usb != null) {
                    appendLog(
                        "⚠️ 检测到 USB 声卡「${usb.productName}」(id=${usb.id})，但「采集麦克风设备」还是「自动」→ " +
                            "会去抢手机内置麦，和直播伴侣抢同一个麦（电平 -60 dBFS 就是这么来的）。" +
                            "请把「采集麦克风设备」显式选成这个 USB 声卡。"
                    )
                }
            }
            val router = CaptureRouter(audioManager, ::appendLog)
            router.report(status.virtualDeviceId, status.micActive)
                .lineSequence().forEach { appendLog(it.trimEnd()) }
            appendLog("--- 隐藏 API 豁免（虚拟声卡能不能注册就看它）---")
            HiddenApiExemption.ensure { appendLog(it) }.detail.let { appendLog("豁免结果：$it") }
            appendLog("--- 这台手机上「把直播伴侣的麦克风换成虚拟声卡」的现实情况 ---")
            appendLog("① 采集预设重定向：需要 MODIFY_AUDIO_ROUTING（signature|privileged），普通安装会被拒")
            appendLog("② 通信设备：系统白名单里没有 REMOTE_SUBMIX，会被拒")
            appendLog("③ 所以普通安装唯一能通的是：内置扬声器外放 → 内置麦拾取（外接麦请用 USB 声卡内放）")
            appendLog("体检完成")
        }

        binding.btnUsbPreset.setOnClickListener {
            val usb = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
            }
            if (usb == null) {
                appendLog("一键预设：没找到 USB 声卡（输入设备里没有 USB 设备），先确认声卡插好")
                toast(getString(R.string.error_no_usb_audio))
                return@setOnClickListener
            }
            config = config.copy(
                captureMic = true,
                micDeviceId = usb.id,
                monitorDeviceId = EngineConfig.DEVICE_AUTO,
                speakerOutput = true,
                monitorEnabled = false,
                publishToBus = true,
                publishAsMediaUsage = true,
                useShellInjector = false,
                globalMicMute = false,
                micPreGainDb = maxOf(config.micPreGainDb, 15f)
            )
            pushConfig()
            renderRouting()
            renderDevices()
            appendLog(
                "已套用「USB 声卡直连」：采集=${usb.productName}(id=${usb.id})，输出=手机内置扬声器，" +
                    "注入器已关（不需要 Shizuku），前置增益=${config.micPreGainDb}dB"
            )
            appendLog(
                "接下来：先点「启动虚拟声卡」，看状态栏麦克风电平能不能到 -40 dBFS 左右；" +
                    "然后再去伴侣开播 —— 伴侣继续用手机内置麦，和我们各占一个麦克风，不会再互相抢"
            )
        }
        binding.btnCompliantPreset.setOnClickListener {
            // 平台合规档：去掉 25/75Hz 背景音（机器音容易被判成非语言），
            // 限幅留 1 dB 余量，门限略提高让底噪更干净，并掺入公共分量保单声道可听。
            applyV2Preset(
                Prefs.readV2(this).copy(
                    lowWaveGain = 0f,
                    ultraWaveGain = 0f,
                    outputLimit = 0.89f,
                    noiseThreshold = 0.02f,
                    toneDuckWhenVoice = 1f,
                    commonMix = 0.5f
                ),
                "已套用平台合规档：背景音关闭、限幅 0.89、门限 0.02、公共分量 0.5"
            )
        }

        binding.btnZeroActivityPreset.setOnClickListener {
            // 零语音活动档：人声增益 0，平台那一路没有任何语音活动，
            // 避免被判「无法识别的语言或文字」而封直播间（声音改走推流到电脑）。
            applyV2Preset(
                Prefs.readV2(this).copy(
                    voiceGain = 0f,
                    lowWaveGain = 0f,
                    ultraWaveGain = 0f
                ),
                "已套用零语音活动档：人声增益 0（平台听不到语音活动）"
            )
        }

        binding.spinScenario.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (updatingUi) return
                val scenario = scenarioValues.getOrElse(position) { EngineConfig.SCENARIO_GENERIC }
                if (scenario == config.scenario) return
                applyScenario(scenario)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnRecord.setOnClickListener {
            val enabled = !config.recordEnabled
            config = config.copy(recordEnabled = enabled)
            pushConfig()
            binding.btnRecord.text = getString(if (enabled) R.string.action_stop_recording else R.string.action_start_recording)
        }

        binding.btnShizukuPermission.setOnClickListener {
            ShizukuBridge.requestPermission()
            appendLog("已请求 Shizuku 授权，请在 Shizuku 中允许本 App")
        }

        binding.btnDiagnostics.setOnClickListener {
            val output = shizuku.runShellCommand(arrayOf("dumpsys", "media.audio_policy"))
            if (output == null) {
                appendLog("诊断需要 Shizuku 就绪")
            } else {
                appendLog("=== media.audio_policy ===")
                output.lineSequence().take(60).forEach { appendLog(it.trim()) }
            }
        }

        binding.btnDevices.setOnClickListener {
            appendLog("=== 音频设备 ===")
            DeviceLister.list(audioManager).lineSequence().forEach { appendLog(it.trim()) }
        }

        binding.btnShizukuInstall.setOnClickListener {
            ShizukuInstaller.install(this, ::appendLog)
        }

        binding.btnShizukuDownload.setOnClickListener {
            ShizukuInstaller.downloadLatestAndInstall(this, ::appendLog)
        }

        binding.btnShizukuOpen.setOnClickListener {
            if (!ShizukuInstaller.openManager(this)) {
                appendLog("打不开 Shizuku，请先安装")
            }
        }

        binding.btnShizukuCommand.setOnClickListener {
            ShizukuInstaller.copyStartCommand(this, ::appendLog)
        }
        binding.btnAdbProbe.setOnClickListener { probeAdbInjector() }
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
        // 直播场景的虚拟麦克风靠 Shizuku 注入器；服务没跑起来的话必须先提示，
        // 否则用户会一直看到「直播间没声音」却不知道差在哪一步。
        if (EngineConfig.isLiveScenario(config.scenario) && config.useShellInjector &&
            !shizuku.isReady && !adbInjectorReachable && !shizukuHintShown
        ) {
            shizukuHintShown = true
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.dialog_shizuku_needed_title)
                .setMessage(R.string.dialog_shizuku_needed_message)
                .setPositiveButton(R.string.action_open_shizuku) { _, _ ->
                    if (!ShizukuInstaller.openManager(this)) {
                        toast(getString(R.string.error_shizuku_open))
                    }
                }
                .setNegativeButton(R.string.action_continue_anyway, null)
                .show()
            return
        }
        startActivity(Intent(this, ProjectionActivity::class.java))
    }

    private fun pushConfig() {
        Prefs.write(this, config)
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
        config = Prefs.read(this)
        updatingUi = true
        binding.swCaptureSystem.isChecked = config.captureSystem
        binding.swCaptureMic.isChecked = config.captureMic
        binding.swPublishBus.isChecked = config.publishToBus
        binding.swPublishMedia.isChecked = config.publishAsMediaUsage
        binding.swGlobalMicMute.isChecked = config.globalMicMute
        binding.swShellInjector.isChecked = config.useShellInjector
        binding.swConcurrentCapture.isChecked = config.allowConcurrentCapture
        binding.swMonitor.isChecked = config.monitorEnabled
        binding.swPitch.isChecked = config.pitchEnabled
        binding.swShellCapture.isChecked = config.useShellCapture
        binding.swInjectCall.isChecked = config.injectToCall
        binding.swBusAsCommDevice.isChecked = config.useBusAsCommunicationDevice
        binding.sbSystemGain.progress = (config.systemGain * 100).toInt()
        binding.sbMicGain.progress = (config.micGain * 100).toInt()
        binding.sbPitch.progress = (config.pitchSemitones * 10).toInt()
        binding.sbMonitorVolume.progress = (config.monitorVolume * 100).toInt()
        binding.sbMicPreGain.progress = config.micPreGainDb.toInt()
        binding.swSpeakerOutput.isChecked = config.speakerOutput
        binding.tvMicPreGain.text = getString(R.string.label_mic_pre_gain, config.micPreGainDb)
        binding.tvSystemGain.text = getString(R.string.label_system_gain, (config.systemGain * 100).toInt())
        binding.tvMicGain.text = getString(R.string.label_mic_gain, (config.micGain * 100).toInt())
        binding.tvPitch.text = getString(R.string.label_pitch, config.pitchSemitones)
        binding.tvMonitorVolume.text = getString(R.string.label_monitor_volume, (config.monitorVolume * 100).toInt())
        updatingUi = false
    }

    /**
     * 切换直播场景。直播场景的链路是
     * 外接麦克风 → 代码处理 → 虚拟声卡 → 直播伴侣 → 平台，
     * 因此默认关掉系统内录（避免把直播伴侣的播放声混回来）与扬声器监听（避免啸叫），
     * 并打开虚拟总线发布。
     */
    private fun applyScenario(scenario: String) {
        config = if (EngineConfig.isLiveScenario(scenario)) {
            config.copy(
                scenario = scenario,
                // 不内录系统声：否则直播伴侣自己的播放声会被混回来
                captureSystem = false,
                // 监听关掉：直播链路靠「扬声器外放 → 内置麦拾取」，再叠一层监听只会更响更漏
                monitorEnabled = false,
                // 同时外放到内置扬声器：直播伴侣若采内置麦，这是唯一进直播的路
                speakerOutput = true,
                // 必须发布到虚拟总线，直播伴侣（或其系统音频采集）才能取到
                publishToBus = true,
                // 用 USAGE_MEDIA 发布：这样声音会进入内录混音，输入型 REMOTE_SUBMIX 里才有它
                publishAsMediaUsage = true,
                captureMic = true,
                pitchEnabled = false
            )
        } else {
            config.copy(
                scenario = scenario,
                captureSystem = true,
                monitorEnabled = true,
                publishToBus = false
            )
        }
        pushConfig()
        renderRouting()
        renderScenario()
        if (EngineConfig.isLiveScenario(scenario)) {
            // 直播场景默认套「平台合规档」：关掉 25/75Hz 机器音（抖音平台已因此判过违规），
            // 并掺入公共分量，保证平台把立体声下混成单声道时仍能听到人声。
            applyV2Preset(
                Prefs.readV2(this).copy(
                    lowWaveGain = 0f,
                    ultraWaveGain = 0f,
                    outputLimit = 0.89f,
                    noiseThreshold = 0.02f,
                    commonMix = 0.5f
                ),
                "已套用平台合规档（背景音 0 / 限幅 0.89 / 公共分量 0.5）；" +
                    "想听 Python 原版的机器音可用「恢复默认 V2 参数」"
            )
            appendLog("已切换到直播场景：外接麦克风 → V2 处理 → 虚拟声卡 → 直播伴侣 → 平台")
        } else {
            appendLog("已切换到通用模式")
        }
    }

    private fun renderScenario() {
        updatingUi = true
        val index = scenarioValues.indexOf(config.scenario).let { if (it < 0) 0 else it }
        binding.spinScenario.setSelection(index, false)
        updatingUi = false

        val live = EngineConfig.isLiveScenario(config.scenario)
        binding.tvPipeline.setText(
            when (config.scenario) {
                EngineConfig.SCENARIO_DOUYIN -> R.string.pipeline_douyin
                EngineConfig.SCENARIO_CHANNELS -> R.string.pipeline_channels
                else -> R.string.pipeline_generic
            }
        )
        setV2Enabled(live)
    }

    /** V2 参数区只在直播场景下可用。 */
    private fun setV2Enabled(enabled: Boolean) {
        val labels = v2LabelViews()
        val bars = v2SeekBars()
        labels.forEach { it.isEnabled = enabled }
        bars.forEach { it.isEnabled = enabled }
    }

    private fun renderRouting() {
        updatingUi = true
        binding.swCaptureSystem.isChecked = config.captureSystem
        binding.swCaptureMic.isChecked = config.captureMic
        binding.swPublishBus.isChecked = config.publishToBus
        binding.swPublishMedia.isChecked = config.publishAsMediaUsage
        binding.swGlobalMicMute.isChecked = config.globalMicMute
        binding.swShellInjector.isChecked = config.useShellInjector
        binding.swConcurrentCapture.isChecked = config.allowConcurrentCapture
        binding.swMonitor.isChecked = config.monitorEnabled
        binding.swPitch.isChecked = config.pitchEnabled
        binding.swBusAsCommDevice.isChecked = config.useBusAsCommunicationDevice
        binding.swSpeakerOutput.isChecked = config.speakerOutput
        updatingUi = false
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
            add(getString(R.string.detail_speaker, if (status.speakerActive) "开" else "关"))
            add(
                getString(
                    R.string.detail_injector,
                    if (status.injectorActive) {
                        "运行中（直播伴侣会听到处理后的声音）"
                    } else if (EngineConfig.isLiveScenario(config.scenario) && config.useShellInjector) {
                        "未运行 —— 先在电脑上跑 tools\\start_injector.ps1（ADB 注入器），或把 Shizuku 服务启动起来"
                    } else {
                        "未运行"
                    }
                )
            )
            add(
                getString(
                    R.string.detail_vdev,
                    if (status.virtualDeviceRegistered) {
                        getString(R.string.detail_vdev_ok, status.virtualDeviceId)
                    } else {
                        getString(R.string.detail_vdev_fail)
                    }
                )
            )
            if (EngineConfig.isLiveScenario(config.scenario)) {
                add(getString(R.string.detail_v2, status.v2Gain, status.v2Duck))
            }
            add(getString(R.string.detail_mic_level, micDb(status.micRms)))
            if (EngineConfig.isLiveScenario(config.scenario) &&
                (v2Params.lowWaveGain > 0f || v2Params.ultraWaveGain > 0f)
            ) {
                add(getString(R.string.warn_tone_on))
            }
            val threshold = Prefs.readV2(this@MainActivity).noiseThreshold
            if (status.running && status.micRms in 0.0001f..threshold) {
                add(getString(R.string.detail_mic_low, threshold))
            }
            if (status.lastError.isNotEmpty()) add(getString(R.string.detail_error, status.lastError))
            if (status.recordedPath.isNotEmpty()) add(getString(R.string.detail_record, status.recordedPath))
        }
        binding.tvStatusDetail.text = details.joinToString("\n")
        binding.btnRecord.isEnabled = status.running
        binding.btnTestTone.isEnabled = status.running
        binding.swBusAsCommDevice.isEnabled = status.busAvailable
    }

    /** 把 RMS 换算成 dBFS，低于 -60 dB 显示为下限。 */
    private fun micDb(rms: Float): Float {
        if (rms <= 1e-5f) return -60f
        val db = 20f * kotlin.math.log10(rms)
        return maxOf(-60f, minOf(0f, db))
    }

    /**
     * 探测电脑上用 adb 拉起的注入器守护进程（127.0.0.1:19120）。
     *
     * 它和 Shizuku 注册的是同一个 AOSP injector 混音，但不需要 Shizuku 服务，
     * 只需要一条 adb 命令，手机重启前一直有效。
     */
    private fun probeAdbInjector() {
        Thread({
            val status = AdbInjectorClient.probe { }
            runOnUiThread {
                adbInjectorReachable = status != null
                binding.tvAdbInjector.text = if (status != null) {
                    getString(R.string.adb_injector_ready, status.address)
                } else {
                    getString(R.string.adb_injector_missing)
                }
                appendLog(
                    if (status != null) {
                        "ADB 注入器在线：addr=" + status.address
                    } else {
                        "ADB 注入器未连接（先在电脑上跑 tools\\start_injector.ps1）"
                    }
                )
            }
        }, "vsc-adb-probe").apply { isDaemon = true }.start()
    }

    private fun renderShizuku() {
        val ready = shizuku.isReady
        val installed = ShizukuInstaller.isInstalled(this)
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        binding.tvShizuku.text = shizuku.stateLabel()
        binding.tvShizuku.setOnClickListener {
            if (!ShizukuInstaller.openManager(this)) toast(getString(R.string.error_shizuku_open))
        }
        // 只有「服务在跑但还没授权」时才需要点授权；服务没起要先用无线调试启动它。
        binding.btnShizukuPermission.visibility =
            if (installed && binderAlive && !ready) android.view.View.VISIBLE else android.view.View.GONE
        binding.btnShizukuInstall.visibility =
            if (installed) android.view.View.GONE else android.view.View.VISIBLE
        binding.btnShizukuOpen.visibility =
            if (installed) android.view.View.VISIBLE else android.view.View.GONE
        binding.btnDiagnostics.isEnabled = ready
        binding.swShellCapture.isEnabled = ready
        binding.swInjectCall.isEnabled = ready
    }

    /** 首次启动时询问是否安装内置的 Shizuku（系统不允许静默安装）。 */
    private fun maybeOfferShizukuInstall() {
        if (ShizukuInstaller.isInstalled(this)) return
        if (prefs.getBoolean("shizuku_prompted", false)) return
        prefs.edit().putBoolean("shizuku_prompted", true).apply()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.shizuku_install_title)
            .setMessage(R.string.shizuku_install_message)
            .setPositiveButton(R.string.action_install_now) { _, _ ->
                ShizukuInstaller.install(this, ::appendLog)
            }
            .setNegativeButton(R.string.action_later, null)
            .show()
    }

    private fun renderDevices() {
        monitorDevices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type != AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
            .sortedBy { it.type }
        micDevices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).sortedBy { it.type }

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

        val micLabels = mutableListOf(getString(R.string.device_auto))
        micLabels += micDevices.map { describe(it) }
        val micAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, micLabels)
        micAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinMicDevice.adapter = micAdapter
        val micIndex = if (config.micDeviceId == EngineConfig.DEVICE_AUTO) {
            0
        } else {
            val pos = micDevices.indexOfFirst { it.id == config.micDeviceId }
            if (pos >= 0) pos + 1 else 0
        }
        binding.spinMicDevice.setSelection(micIndex)
        updatingUi = false
    }

    private fun describe(device: AudioDeviceInfo): String {
        val name = device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "设备 ${device.id}"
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

    // ------------------------------------------------------------ V2 参数

    private data class V2Spec(
        val labelRes: Int,
        val min: Int,
        val max: Int,
        val scale: Float,
        val decimals: Int,
        val unit: String,
        val read: (V2Params) -> Float,
        val apply: (V2Params, Float) -> V2Params
    )

    /** 与 douyin_v2_engine.V2Params 的字段、默认值一一对应。 */
    private val v2Specs = listOf(
        V2Spec(R.string.v2_hp, 20, 400, 1f, 0, " Hz",
            { it.highpassCutoffHz }, { p, v -> p.copy(highpassCutoffHz = v) }),
        V2Spec(R.string.v2_voice_gain, 0, 400, 0.01f, 2, "",
            { it.voiceGain }, { p, v -> p.copy(voiceGain = v) }),
        V2Spec(R.string.v2_noise_threshold, 0, 200, 0.001f, 3, "",
            { it.noiseThreshold }, { p, v -> p.copy(noiseThreshold = v) }),
        V2Spec(R.string.v2_noise_attenuation, 0, 100, 0.01f, 2, "",
            { it.noiseAttenuation }, { p, v -> p.copy(noiseAttenuation = v) }),
        V2Spec(R.string.v2_output_limit, 50, 200, 0.01f, 2, "",
            { it.outputLimit }, { p, v -> p.copy(outputLimit = v) }),
        V2Spec(R.string.v2_low_gain, 0, 100, 0.01f, 2, "",
            { it.lowWaveGain }, { p, v -> p.copy(lowWaveGain = v) }),
        V2Spec(R.string.v2_low_hz, 1, 200, 1f, 0, " Hz",
            { it.lowWaveHz }, { p, v -> p.copy(lowWaveHz = v) }),
        V2Spec(R.string.v2_ultra_gain, 0, 200, 0.01f, 2, "",
            { it.ultraWaveGain }, { p, v -> p.copy(ultraWaveGain = v) }),
        V2Spec(R.string.v2_ultra_hz, 1, 100, 1f, 0, " Hz",
            { it.ultraWaveHz }, { p, v -> p.copy(ultraWaveHz = v) }),
        V2Spec(R.string.v2_duck, 0, 100, 0.01f, 2, "",
            { it.toneDuckWhenVoice }, { p, v -> p.copy(toneDuckWhenVoice = v) }),
        V2Spec(R.string.v2_attack, 0, 500, 0.001f, 3, "",
            { it.gainAttackSmooth }, { p, v -> p.copy(gainAttackSmooth = v) }),
        V2Spec(R.string.v2_release, 0, 500, 0.001f, 3, "",
            { it.gainReleaseSmooth }, { p, v -> p.copy(gainReleaseSmooth = v) }),
        V2Spec(R.string.v2_duck_down, 0, 500, 0.001f, 3, "",
            { it.duckDownSmooth }, { p, v -> p.copy(duckDownSmooth = v) }),
        V2Spec(R.string.v2_duck_recover, 0, 500, 0.001f, 3, "",
            { it.duckRecoverSmooth }, { p, v -> p.copy(duckRecoverSmooth = v) }),
        V2Spec(R.string.v2_common_mix, 0, 100, 0.01f, 2, "",
            { it.commonMix }, { p, v -> p.copy(commonMix = v) })
    )

    private var v2Params: V2Params = V2Params.defaults()
    private var v2Labels: List<android.widget.TextView> = emptyList()
    private var v2Bars: List<android.widget.SeekBar> = emptyList()

    private fun v2LabelViews() = listOf(
        binding.tvP0, binding.tvP1, binding.tvP2, binding.tvP3, binding.tvP4,
        binding.tvP5, binding.tvP6, binding.tvP7, binding.tvP8, binding.tvP9,
        binding.tvP10, binding.tvP11, binding.tvP12, binding.tvP13, binding.tvP14
    )

    private fun v2SeekBars() = listOf(
        binding.sbP0, binding.sbP1, binding.sbP2, binding.sbP3, binding.sbP4,
        binding.sbP5, binding.sbP6, binding.sbP7, binding.sbP8, binding.sbP9,
        binding.sbP10, binding.sbP11, binding.sbP12, binding.sbP13, binding.sbP14
    )

    private fun bindV2Params() {
        v2Labels = v2LabelViews()
        v2Bars = v2SeekBars()
        v2Params = Prefs.readV2(this)
        v2Specs.forEachIndexed { index, spec ->
            val bar = v2Bars[index]
            bar.min = 0
            bar.max = spec.max - spec.min
            bar.setOnSeekBarChangeListener(object : SimpleSeekBarListener() {
                override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val next = (progress + spec.min) * spec.scale
                    v2Params = spec.apply(v2Params, next)
                    v2Labels[index].text = formatV2(spec, next)
                    Prefs.writeV2(this@MainActivity, v2Params)
                    pushConfig()
                }
            })
        }
        renderV2Params()

        binding.btnV2Reset.setOnClickListener {
            v2Params = V2Params.defaults()
            renderV2Params()
            Prefs.writeV2(this, v2Params)
            pushConfig()
            appendLog("V2 参数已恢复默认")
        }
    }

    /** 套用一套 V2 预设（合规档 / 零语音活动档），并立即下发到引擎。 */
    private fun applyV2Preset(params: V2Params, message: String) {
        v2Params = params
        renderV2Params()
        Prefs.writeV2(this, v2Params)
        pushConfig()
        appendLog(message)
    }

    private fun renderV2Params() {
        v2Specs.forEachIndexed { index, spec ->
            val value = spec.read(v2Params)
            v2Bars[index].progress =
                ((value / spec.scale).toInt() - spec.min).coerceIn(0, v2Bars[index].max)
            v2Labels[index].text = formatV2(spec, value)
        }
    }

    private fun formatV2(spec: V2Spec, value: Float): String {
        val number = String.format(Locale.US, "%.${spec.decimals}f", value)
        return "${getString(spec.labelRes)} $number${spec.unit}"
    }
}
