package com.vsoundcard.app.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.vsoundcard.app.Bridge
import com.vsoundcard.app.MainActivity
import com.vsoundcard.app.Prefs
import com.vsoundcard.app.R
import com.vsoundcard.app.audio.AudioEngine
import com.vsoundcard.app.audio.CarrierProbe
import com.vsoundcard.app.audio.EngineConfig
import com.vsoundcard.app.audio.EngineSources
import com.vsoundcard.app.audio.EngineStatus
import com.vsoundcard.app.audio.VirtualDeviceRegistrar
import com.vsoundcard.app.audio.CaptureRouter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.vsoundcard.app.shell.AdbInjectorClient
import com.vsoundcard.app.shell.ShizukuBridge
import rikka.shizuku.ShizukuRemoteProcess
import java.io.InputStream
import java.io.OutputStream

/**
 * Foreground service that owns the capture session.
 *
 * The service has to be in the foreground *before* the MediaProjection token is
 * requested: on Android 14 and newer the framework refuses to hand out a token
 * unless a `mediaProjection` foreground service is already running.
 */
class CaptureService : Service() {

    companion object {
        private const val CHANNEL_ID = "virtual_sound_card"
        private const val NOTIFICATION_ID = 4711
        private const val CONSENT_TIMEOUT_MS = 60_000L
        const val EXTRA_TEST_SECONDS = "test_seconds"

        /** Invoked once the foreground service is up, so the consent dialog can be shown. */
        @Volatile
        var onForegroundReady: (() -> Unit)? = null
    }

    private lateinit var engine: AudioEngine
    private lateinit var shizuku: ShizukuBridge
    private lateinit var registrar: VirtualDeviceRegistrar
    private lateinit var router: CaptureRouter
    private val mainHandler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var started = false
    private var config: EngineConfig = EngineConfig()
    private var shellCapture: ShizukuRemoteProcess? = null
    private var shellInjection: ShizukuRemoteProcess? = null
    private var shellInjector: ShizukuRemoteProcess? = null
    private var adbInjector: AdbInjectorClient? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            appendLog("系统已撤销录屏授权，虚拟声卡停止")
            stopEverything()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        shizuku = ShizukuBridge(this, ::appendLog)
        registrar = VirtualDeviceRegistrar(
            this,
            getSystemService(AudioManager::class.java),
            ::appendLog
        )
        router = CaptureRouter(getSystemService(AudioManager::class.java), ::appendLog)
        engine = AudioEngine(this, ::appendLog, { status -> publishStatus(status) }) {
            // 授权内录失败时的兜底：用 Shizuku 的特权（shell）内录
            if (!shizuku.isReady) return@AudioEngine null
            val process = shizuku.startShellCapture() ?: return@AudioEngine null
            shellCapture = process
            process.inputStream
        }
        config = Prefs.read(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            Bridge.ACTION_PREPARE -> {
                startForegroundSafely(getString(R.string.status_waiting_consent))
                onForegroundReady?.invoke()
                mainHandler.postDelayed({
                    if (!started) {
                        appendLog("授权超时，已停止")
                        stopEverything()
                    }
                }, CONSENT_TIMEOUT_MS)
            }

            Bridge.ACTION_START -> handleStart(intent)

            Bridge.ACTION_UPDATE -> {
                val previous = config
                config = Bridge.readConfig(intent)
                engine.updateConfig(config)
                engine.updateV2Params(Prefs.readV2(this))
                if (previous.globalMicMute != config.globalMicMute) {
                    router.setGlobalMicMute(config.globalMicMute)
                }
                publishStatus()
            }

            Bridge.ACTION_TEST_TONE -> {
                val seconds = intent.getIntExtra(EXTRA_TEST_SECONDS, 5)
                engine.startTestTone(seconds)
                runCarrierProbe(seconds)
            }

            Bridge.ACTION_STOP -> stopEverything()
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        val code = intent.getIntExtra(Bridge.EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = IntentCompat.getParcelableExtra(intent, Bridge.EXTRA_RESULT_DATA, Intent::class.java)
        if (code != Activity.RESULT_OK || data == null) {
            appendLog("未获得系统授权")
            stopEverything()
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        val token = try {
            manager.getMediaProjection(code, data)
        } catch (e: Exception) {
            appendLog("创建 MediaProjection 失败：${e.message}")
            null
        }
        if (token == null) {
            stopEverything()
            return
        }
        projection = token
        runCatching { token.registerCallback(projectionCallback, mainHandler) }
        started = true
        engine.updateV2Params(Prefs.readV2(this))
        registerVirtualDevice(token)
        startShellInjector()
        engine.start(buildSources(token))
        updateNotification(getString(R.string.status_running))
        publishStatus()
    }

    /**
     * 向系统注册一块真正的虚拟声卡（REMOTE_SUBMIX）。
     *
     * 靠录屏授权的投影令牌就能免掉 MODIFY_AUDIO_ROUTING 这个签名级权限，
     * 普通安装即可。注册成功后：
     * - 我们处理后的声音会进入系统 submix（输入型 REMOTE_SUBMIX 里就有它）；
     * - 系统里多出一块输入型 REMOTE_SUBMIX，直播伴侣的麦克风列表里可能会出现它。
     *
     * 至于「让直播伴侣改从虚拟声卡取音」，这一步需要系统把别的 App 的采集设备
     * 换掉 —— 原生 Android 12 上必须要有 MODIFY_AUDIO_ROUTING（平台签名/root），
     * 普通安装做不到。所以这里三条路都试一遍，并把每条的真实结果写进日志。
     */
    private fun registerVirtualDevice(projection: MediaProjection) {
        val result = registrar.register(projection, engine.activeSampleRate)
        engine.setSubmixSink(if (result.registered) registrar.submixTrack else null)
        engine.setVirtualDevice(result.registered, result.deviceId, result.deviceAddress)
        appendLog(
            if (result.registered) {
                "虚拟声卡注册：${result.detail} id=${result.deviceId} 地址=${result.deviceAddress}"
            } else {
                "虚拟声卡注册失败：${result.detail}（可退回扬声器外放 / USB 声卡内放）"
            }
        )

        // 尝试把直播伴侣的采集指向虚拟声卡
        val submix = router.findSubmix()
        if (submix != null) {
            val redirect = router.redirectTo(submix)
            appendLog("采集重定向结果：${redirect.detail}")
        } else {
            appendLog("没有可用的输入型 REMOTE_SUBMIX，暂时无法把直播伴侣的采集重定向过来")
        }
        appendLog(router.report(result.deviceId, engine.status.micActive))
    }

    /**
     * 载波自检：一边放 1 kHz 测试音，一边录下系统 submix 里正在流过的声音，
     * 看那里面到底有没有 1 kHz 分量 —— 客观回答「我们的发布到底生效没有」。
     */
    private fun runCarrierProbe(seconds: Int) {
        val sink = registrar.captureSink ?: run {
            appendLog("载波自检不可用：没有拿到 submix 监听轨（虚拟声卡没注册成功？）")
            return
        }
        Thread({
            val probe = CarrierProbe(sink, ::appendLog)
            val result = probe.run(seconds)
            if (result != null) {
                appendLog(
                    "载波结论：1kHz=${"%.1f".format(result.toneDb)} dBFS，" +
                        if (result.detected) "系统 submix 里有我们的声音 ✅" else "submix 里没有我们的声音 ❌"
                )
                appendLog("想确认直播伴侣有没有改从虚拟声卡取音，点「链路体检」看「正在录音的来源」")
            }
        }, "vsc-carrier-probe").start()
    }

    /**
     * Wires the optional Shizuku channels: a privileged shell recorder that can
     * tap the system mix beyond what the app itself may capture, and a sink that
     * feeds the call uplink.
     */
    private fun buildSources(token: MediaProjection): EngineSources {
        var shellStream: InputStream? = null
        if (config.useShellCapture) {
            val process = shizuku.startShellCapture()
            if (process != null) {
                shellCapture = process
                shellStream = process.inputStream
            } else {
                appendLog("shell 内录不可用，回退到授权内录")
            }
        }

        var sink: OutputStream? = null
        if (config.injectToCall) {
            val process = shizuku.startShellInjection()
            if (process != null) {
                shellInjection = process
                sink = process.outputStream
            } else {
                appendLog("通话注入不可用")
            }
        }

        val injectorSink: OutputStream? = adbInjector?.outputStream ?: shellInjector?.outputStream
        return EngineSources(
            projection = token,
            shellSystemStream = shellStream,
            uplinkSink = sink,
            injectorSink = injectorSink
        )
    }

    /**
     * 启动 shell 注入器（虚拟麦克风）。
     *
     * 注入器在 shell 进程里注册 AOSP 的 injector 混音：所有用
     * VOICE_COMMUNICATION / MIC / DEFAULT 采集的 App 采到的都是我们写进去的 PCM，
     * 物理麦克风根本不被占用 —— 于是「麦克风权限被抢占」和「房间原声进直播」
     * 这两个问题一起消失。
     */
    private fun startShellInjector() {
        if (!EngineConfig.isLiveScenario(config.scenario)) return
        if (!config.useShellInjector) {
            appendLog("虚拟麦克风注入器：按设置跳过")
            return
        }

        // ① ADB 守护进程：电脑上用 adb 以 shell 身份拉起，不需要 Shizuku。
        if (config.useAdbInjector) {
            val client = AdbInjectorClient(::appendLog)
            val status = client.connect()
            if (status != null) {
                adbInjector = client
                engine.setInjectorInfo(active = true, excludesSelf = status.excludesSelf)
                appendLog(
                    "虚拟麦克风注入器已连接（ADB 守护进程，addr=" + status.address +
                        "，排除本 App uid=" + status.excludesSelf + "）：" +
                        "直播伴侣等 VOICE_COMMUNICATION/MIC 采集者会听到我们处理后的声音"
                )
                return
            }
            appendLog("ADB 注入器没连上（127.0.0.1:19120 没有守护进程）→ 改试 Shizuku")
        }

        // ② Shizuku
        if (!shizuku.isReady) {
            appendLog("虚拟麦克风注入器未启动：Shizuku 没就绪（" + shizuku.stateLabel() + "）")
            return
        }
        val process = shizuku.startShellInjector()
        if (process == null) {
            appendLog("虚拟麦克风注入器启动失败")
            return
        }
        shellInjector = process
        engine.setInjectorInfo(active = true, excludesSelf = false)
        appendLog("虚拟麦克风注入器已启动：直播伴侣等 VOICE_COMMUNICATION 采集者会听到我们处理后的声音")
        // shell 进程把状态写在 stderr，把它转进我们的日志，方便定位。
        Thread({
            runCatching {
                process.errorStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) appendLog("[shell 注入器] $line")
                }
            }
        }, "vsc-injector-log").apply { isDaemon = true }.start()
    }

    private fun stopEverything() {
        started = false
        engine.stop()
        engine.setSubmixSink(null)
        if (::registrar.isInitialized) registrar.release()
        if (::router.isInitialized) {
            router.reset()
            // 别把用户的麦克风留在静音状态
            if (config.globalMicMute) router.setGlobalMicMute(false)
        }
        runCatching { shellCapture?.destroy() }
        shellCapture = null
        runCatching { shellInjection?.destroy() }
        shellInjection = null
        runCatching { shellInjector?.destroy() }
        shellInjector = null
        runCatching { adbInjector?.close() }
        adbInjector = null
        engine.setInjectorInfo(active = false, excludesSelf = false)
        projection?.let { runCatching { it.unregisterCallback(projectionCallback) } }
        projection = null
        publishStatus()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        engine.stop()
        projection?.let { runCatching { it.unregisterCallback(projectionCallback) } }
        projection = null
        super.onDestroy()
    }

    // ------------------------------------------------------------- notification

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CaptureService::class.java).setAction(Bridge.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .addAction(R.drawable.ic_stat_mic, getString(R.string.action_stop), stopIntent)
            .build()
    }

    private fun startForegroundSafely(text: String) {
        try {
            startForeground(NOTIFICATION_ID, buildNotification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (e: Exception) {
            appendLog("前台服务启动失败：${e.message}")
        }
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {
            // Notification updates are best effort.
        }
    }

    // ------------------------------------------------------------- broadcasting

    private fun publishStatus(status: EngineStatus = engine.status) {
        sendBroadcast(Bridge.putStatus(Intent(Bridge.ACTION_STATUS).setPackage(packageName), status))
    }

    private fun appendLog(message: String) {
        sendBroadcast(
            Intent(Bridge.ACTION_LOG).setPackage(packageName)
                .putExtra(Bridge.EXTRA_LOG, message)
        )
    }
}
