package com.vsoundcard.app.media

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.vsoundcard.app.Bridge
import com.vsoundcard.app.service.CaptureService

/**
 * Invisible helper that obtains the MediaProjection token.
 *
 * It has to run as an activity because the consent dialog is an activity result.
 * The foreground service is started first, because Android 14 refuses to hand out
 * a projection token while no `mediaProjection` foreground service is running.
 */
class ProjectionActivity : AppCompatActivity() {

    private var consentRequested = false

    private val consentLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                val intent = Intent(this, CaptureService::class.java)
                    .setAction(Bridge.ACTION_START)
                    .putExtra(Bridge.EXTRA_RESULT_CODE, result.resultCode)
                    .putExtra(Bridge.EXTRA_RESULT_DATA, data)
                ContextCompat.startForegroundService(this, intent)
            } else {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, CaptureService::class.java).setAction(Bridge.ACTION_STOP)
                )
            }
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CaptureService.onForegroundReady = { requestConsent() }
        ContextCompat.startForegroundService(
            this,
            Intent(this, CaptureService::class.java).setAction(Bridge.ACTION_PREPARE)
        )
    }

    private fun requestConsent() {
        if (consentRequested || isFinishing) return
        consentRequested = true
        val manager = getSystemService(MediaProjectionManager::class.java)
        consentLauncher.launch(manager.createScreenCaptureIntent())
    }

    override fun onDestroy() {
        CaptureService.onForegroundReady = null
        super.onDestroy()
    }
}
