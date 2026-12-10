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
    /**
     * 把虚拟总线设为系统通信设备。若直播伴侣用 VOICE_COMMUNICATION 录音，
     * 它就会把总线当成麦克风 —— 这样处理后的声音就能直接进直播。
     * 是否可用取决于 ROM（AudioManager 会拒绝非法设备类型）。
     */
    val useBusAsCommunicationDevice: Boolean = false,
    /**
     * 同时外放到手机内置扬声器。直播伴侣手机版只认真实麦克风设备，
     * 当它用内置麦采集时，内置扬声器是唯一能让声音进直播的路。
     */
    val speakerOutput: Boolean = false,
    /** 麦克风前置增益（dB），作用在 V2 噪声门之前，避免低电平被人声当噪声压掉。 */
    val micPreGainDb: Float = 0f,
    /**
     * 发布到虚拟总线时用 USAGE_MEDIA。这样我们的语音会进入 MediaProjection 的
     * 捕获混音，输入型 REMOTE_SUBMIX 里就有处理后的声音，
     * 直播伴侣把采集指向它就能采到（而不是房间原声）。
     */
    val publishAsMediaUsage: Boolean = false,
    /**
     * 全局静音麦克风（系统级开关，所有 App 的麦克风采集都会静音）。
     *
     * 用途：直播伴侣改从虚拟声卡取音之后，把房间原声彻底掐掉，
     * 免得再被判「直播中包括无法识别的语言或文字」。
     */
    val globalMicMute: Boolean = false,
    /**
     * 用 Shizuku 的 shell 进程注册「虚拟麦克风」注入器。
     *
     * 注入器（injector）注册的是 AOSP 的 MIX_TYPE_RECORDERS 混音：凡是用
     * VOICE_COMMUNICATION / MIC / DEFAULT 采集的 App，听到的都不是手机麦克风，
     * 而是我们写进去的 PCM。因为它**不碰物理麦克风**，直播伴侣也不会再提示
     * 「麦克风权限被抢占」。
     */
    val useShellInjector: Boolean = true,
    /**
     * 优先连接「ADB 注入器守护进程」（电脑上用 adb 以 shell 身份拉起，不需要 Shizuku）。
     *
     * 守护进程在 127.0.0.1:19120 上等着；连得上就用它，连不上再退回 Shizuku。
     * 两条路注册的是同一个 AOSP injector 混音，效果完全一样。
     */
    val useAdbInjector: Boolean = true,
    /**
     * 允许其它 App（抖音直播伴侣等）与我们**同时**使用麦克风。
     *
     * Android 的麦克风是独占资源：默认第二个采集者只能拿到静音，直播伴侣就会弹
     * 「麦克风被抢占，请关闭其他麦克风应用」并且没有声音。
     * `AudioManager.setConcurrentCaptureEnabled(true)` 就是开这个口子用的
     * （隐藏 API，灰名单，反射可调）。
     */
    val allowConcurrentCapture: Boolean = true,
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
    /** Sink that receives the mixed stream for the virtual microphone (shell injector). */
    val injectorSink: java.io.OutputStream? = null,
)

/** Runtime state of the engine, broadcast to the UI. */
data class EngineStatus(
    val running: Boolean = false,
    val busAvailable: Boolean = false,
    val busDeviceId: Int = 0,
    val micActive: Boolean = false,
    val systemActive: Boolean = false,
    val monitorActive: Boolean = false,
    /** 内置扬声器外放是否开启。 */
    val speakerActive: Boolean = false,
    val publishing: Boolean = false,
    val recording: Boolean = false,
    val recordedSeconds: Int = 0,
    val recordedPath: String = "",
    val sampleRate: Int = 0,
    val lastError: String = "",
    /** V2 链路当前的人声增益。 */
    val v2Gain: Float = 0f,
    /** 麦克风输入的 RMS（0..1），用于判断电平是否够高。 */
    val micRms: Float = 0f,
    /** 系统虚拟声卡（IN_REMOTE_SUBMIX）是否注册成功。 */
    val virtualDeviceRegistered: Boolean = false,
    /** 虚拟声卡设备 id（注册成功后可在直播伴侣里选它）。 */
    val virtualDeviceId: Int = 0,
    /** 虚拟声卡设备地址。 */
    val virtualDeviceAddress: String = "",
    /** V2 链路当前的背景音 duck 系数。 */
    val v2Duck: Float = 1f,
    /** 虚拟麦克风注入器是否已经跑起来。 */
    val injectorActive: Boolean = false,
)
