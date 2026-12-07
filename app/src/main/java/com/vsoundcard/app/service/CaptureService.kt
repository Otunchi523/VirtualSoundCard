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
import com.vsoundcard.app.R
import com.vsoundcard.app.audio.AudioEngine
import com.vsoundcard.app.audio.EngineStatus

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

        /** Invoked once the foreground service is up, so the consent dialog can be shown. */
        @Volatile
        var onForegroundReady: (() -> Unit)? = null
    }

    private lateinit var engine: AudioEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var started = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            appendLog("系统已撤销录屏授权，虚拟声卡停止")
            stopEverything()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        engine = AudioEngine(this, ::appendLog) { status -> publishStatus(status) }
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
                engine.updateConfig(Bridge.readConfig(intent))
                publishStatus()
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
        engine.start(token)
        updateNotification(getString(R.string.status_running))
        publishStatus()
    }

    private fun stopEverything() {
        started = false
        engine.stop()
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
