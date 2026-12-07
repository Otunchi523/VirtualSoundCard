package com.vsoundcard.app.audio

/**
 * Immutable snapshot of everything the user can tweak while the engine runs.
 *
 * [monitorDeviceId] refers to an [android.media.AudioDeviceInfo] id, or
 * [DEVICE_AUTO] to let the system pick the current output.
 */
data class EngineConfig(
    val captureSystem: Boolean = true,
    val captureMic: Boolean = true,
    val publishToBus: Boolean = false,
    val monitorEnabled: Boolean = true,
    val monitorDeviceId: Int = DEVICE_AUTO,
    val systemGain: Float = 1.0f,
    val micGain: Float = 1.0f,
    val pitchEnabled: Boolean = false,
    val pitchSemitones: Float = 0f,
    val recordEnabled: Boolean = false,
) {
    companion object {
        const val DEVICE_AUTO = -1
    }
}

/** Runtime state of the engine, broadcast to the UI. */
data class EngineStatus(
    val running: Boolean = false,
    val busAvailable: Boolean = false,
    val busDeviceId: Int = 0,
    val micActive: Boolean = false,
    val systemActive: Boolean = false,
    val monitorActive: Boolean = false,
    val publishing: Boolean = false,
    val recording: Boolean = false,
    val recordedSeconds: Int = 0,
    val recordedPath: String = "",
    val sampleRate: Int = 0,
    val lastError: String = "",
)
