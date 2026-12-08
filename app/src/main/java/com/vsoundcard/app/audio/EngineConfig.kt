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
    /** Use the privileged shell recorder instead of the MediaProjection capture. */
    val useShellCapture: Boolean = false,
    /** Send the mixed stream into the call uplink (needs Shizuku and a call). */
    val injectToCall: Boolean = false,
    /** 直播场景：generic / douyin / channels。 */
    val scenario: String = SCENARIO_GENERIC,
    /** 采集用的麦克风设备 id，[DEVICE_AUTO] 表示跟随系统默认。 */
    val micDeviceId: Int = DEVICE_AUTO,
    /** 监听输出音量（1.0 = 原样）。 */
    val monitorVolume: Float = 1f,
) {
    companion object {
        const val DEVICE_AUTO = -1
        const val SCENARIO_GENERIC = "generic"
        const val SCENARIO_DOUYIN = "douyin"
        const val SCENARIO_CHANNELS = "channels"

        /** 直播场景走 V2 处理链（外接麦克风 → 代码处理 → 虚拟声卡）。 */
        fun isLiveScenario(scenario: String): Boolean =
            scenario == SCENARIO_DOUYIN || scenario == SCENARIO_CHANNELS
    }
}

/** Where the engine takes its audio from and where it publishes the mix. */
data class EngineSources(
    /** MediaProjection token, used for the in-app system capture and the bus. */
    val projection: android.media.projection.MediaProjection? = null,
    /** Raw PCM stream produced by the privileged shell recorder, if enabled. */
    val shellSystemStream: java.io.InputStream? = null,
    /** Sink that receives the mixed stream for call uplink injection. */
    val uplinkSink: java.io.OutputStream? = null,
)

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
    /** V2 链路当前的人声增益。 */
    val v2Gain: Float = 0f,
    /** V2 链路当前的背景音 duck 系数。 */
    val v2Duck: Float = 1f,
)
