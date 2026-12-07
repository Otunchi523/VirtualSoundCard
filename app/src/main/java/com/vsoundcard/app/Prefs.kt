package com.vsoundcard.app

import android.content.Context
import com.vsoundcard.app.audio.EngineConfig

/** Persists the user configuration so the service can pick it up on start. */
object Prefs {

    private const val FILE = "vsc"

    private const val KEY_CAPTURE_SYSTEM = "capture_system"
    private const val KEY_CAPTURE_MIC = "capture_mic"
    private const val KEY_PUBLISH_BUS = "publish_bus"
    private const val KEY_MONITOR = "monitor"
    private const val KEY_MONITOR_DEVICE = "monitor_device"
    private const val KEY_SYSTEM_GAIN = "system_gain"
    private const val KEY_MIC_GAIN = "mic_gain"
    private const val KEY_PITCH_ON = "pitch_on"
    private const val KEY_PITCH_SEMI = "pitch_semitones"
    private const val KEY_SHELL_CAPTURE = "shell_capture"
    private const val KEY_INJECT_CALL = "inject_call"

    fun read(context: Context): EngineConfig {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return EngineConfig(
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
            useShellCapture = prefs.getBoolean(KEY_SHELL_CAPTURE, false),
            injectToCall = prefs.getBoolean(KEY_INJECT_CALL, false),
        )
    }

    fun write(context: Context, config: EngineConfig) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CAPTURE_SYSTEM, config.captureSystem)
            .putBoolean(KEY_CAPTURE_MIC, config.captureMic)
            .putBoolean(KEY_PUBLISH_BUS, config.publishToBus)
            .putBoolean(KEY_MONITOR, config.monitorEnabled)
            .putInt(KEY_MONITOR_DEVICE, config.monitorDeviceId)
            .putFloat(KEY_SYSTEM_GAIN, config.systemGain)
            .putFloat(KEY_MIC_GAIN, config.micGain)
            .putBoolean(KEY_PITCH_ON, config.pitchEnabled)
            .putFloat(KEY_PITCH_SEMI, config.pitchSemitones)
            .putBoolean(KEY_SHELL_CAPTURE, config.useShellCapture)
            .putBoolean(KEY_INJECT_CALL, config.injectToCall)
            .apply()
    }
}
