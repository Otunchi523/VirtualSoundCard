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
import com.vsoundcard.app.audio.EngineConfig
import com.vsoundcard.app.audio.EngineSources
import com.vsoundcard.app.audio.EngineStatus
import com.vsoundcard.app.audio.VirtualDeviceRegistrar
import com.vsoundcard.app.audio.CaptureRouter
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
                config = Bridge.readConfig(intent)
                engine.updateConfig(config)
                engine.updateV2Params(Prefs.readV2(this))
                publishStatus()
            }

            Bridge.ACTION_TEST_TONE -> {
                engine.startTestTone(intent.getIntExtra(EXTRA_TEST_SECONDS, 5))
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
        engine.start(buildSources(token))
        registerVirtualDevice(token)
        updateNotification(getString(R.string.status_running))
        publishStatus()
    }

    /**
     * 向系统注册一块真正的虚拟声卡（IN_REMOTE_SUBMIX 输入设备）。
     *
     * 靠录屏授权的投影令牌就能免掉 MODIFY_AUDIO_ROUTING 这个签名级权限，
     * 普通安装即可。注册成功后，直播伴侣在麦克风列表里就能看到
     * 「Remote Submix」，把它选上就能采到我们处理后的音频。
     */
    private fun registerVirtualDevice(projection: MediaProjection) {
        val speaker = runCatching {
            getSystemService(AudioManager::class.java)
                .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        }.getOrNull()
        val result = registrar.register(projection, engine.activeSampleRate, speaker)
        engine.setSubmixSink(if (result.registered) registrar.submixTrack else null)
        engine.setVirtualDevice(result.registered, result.deviceId, result.deviceAddress)
        appendLog(
            if (result.registered) {
                "虚拟声卡注册：${result.detail} id=${result.deviceId} 地址=${result.deviceAddress}"
            } else {
                "虚拟声卡注册失败：${result.detail}（可退回扬声器外放 / USB 声卡内放）"
            }
        )
        // 注册成功后，把系统的采集重定向到虚拟声卡 ——
        // 直播伴侣的语音通道就会改从我们这里取音频，不再采房间原声。
        val submix = router.findSubmix()
        if (result.registered && submix != null) {
            val redirect = router.redirectTo(submix)
            appendLog("采集重定向结果：${redirect.detail}")
            appendLog(
                "请确认：${router.report(result.deviceId).lines().take(6).joinToString(" | ")}"
            )
        } else {
            appendLog("没有可用的虚拟声卡设备，暂时无法把直播伴侣的采集重定向过来")
        }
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

        return EngineSources(
            projection = token,
            shellSystemStream = shellStream,
            uplinkSink = sink
        )
    }

    private fun stopEverything() {
        started = false
        engine.stop()
        engine.setSubmixSink(null)
        if (::registrar.isInitialized) registrar.release()
        if (::router.isInitialized) router.reset()
        runCatching { shellCapture?.destroy() }
        shellCapture = null
        runCatching { shellInjection?.destroy() }
        shellInjection = null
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
