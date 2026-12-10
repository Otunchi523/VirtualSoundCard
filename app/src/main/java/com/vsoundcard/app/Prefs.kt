package com.vsoundcard.app

import android.content.Context
import com.vsoundcard.app.audio.EngineConfig
import com.vsoundcard.app.audio.V2Params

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
    private const val KEY_SCENARIO = "scenario"
    private const val KEY_MIC_DEVICE = "mic_device"
    private const val KEY_MONITOR_VOLUME = "monitor_volume"
    private const val KEY_BUS_AS_COMM_DEVICE = "bus_as_comm_device"
    private const val KEY_SPEAKER_OUTPUT = "speaker_output"
    private const val KEY_MIC_PRE_GAIN = "mic_pre_gain"
    private const val KEY_PUBLISH_MEDIA = "publish_media"
    private const val KEY_GLOBAL_MIC_MUTE = "global_mic_mute"
    private const val KEY_SHELL_INJECTOR = "shell_injector"
    private const val KEY_ADB_INJECTOR = "adb_injector"
    private const val KEY_CONCURRENT_CAPTURE = "concurrent_capture"

    private const val KEY_V2_HP = "v2_highpass"
    private const val KEY_V2_VOICE_GAIN = "v2_voice_gain"
    private const val KEY_V2_NOISE_THRESHOLD = "v2_noise_threshold"
    private const val KEY_V2_NOISE_ATTENUATION = "v2_noise_attenuation"
    private const val KEY_V2_OUTPUT_LIMIT = "v2_output_limit"
    private const val KEY_V2_LOW_GAIN = "v2_low_gain"
    private const val KEY_V2_LOW_HZ = "v2_low_hz"
    private const val KEY_V2_ULTRA_GAIN = "v2_ultra_gain"
    private const val KEY_V2_ULTRA_HZ = "v2_ultra_hz"
    private const val KEY_V2_DUCK = "v2_duck"
    private const val KEY_V2_ATTACK = "v2_attack"
    private const val KEY_V2_RELEASE = "v2_release"
    private const val KEY_V2_DUCK_DOWN = "v2_duck_down"
    private const val KEY_V2_DUCK_RECOVER = "v2_duck_recover"
    private const val KEY_V2_COMMON_MIX = "v2_common_mix"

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
            scenario = prefs.getString(KEY_SCENARIO, EngineConfig.SCENARIO_GENERIC)
                ?: EngineConfig.SCENARIO_GENERIC,
            micDeviceId = prefs.getInt(KEY_MIC_DEVICE, EngineConfig.DEVICE_AUTO),
            monitorVolume = prefs.getFloat(KEY_MONITOR_VOLUME, 1f),
            useBusAsCommunicationDevice = prefs.getBoolean(KEY_BUS_AS_COMM_DEVICE, false),
            speakerOutput = prefs.getBoolean(KEY_SPEAKER_OUTPUT, false),
            micPreGainDb = prefs.getFloat(KEY_MIC_PRE_GAIN, 0f),
            publishAsMediaUsage = prefs.getBoolean(KEY_PUBLISH_MEDIA, false),
            globalMicMute = prefs.getBoolean(KEY_GLOBAL_MIC_MUTE, false),
            useShellInjector = prefs.getBoolean(KEY_SHELL_INJECTOR, true),
            useAdbInjector = prefs.getBoolean(KEY_ADB_INJECTOR, true),
            allowConcurrentCapture = prefs.getBoolean(KEY_CONCURRENT_CAPTURE, true),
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
            .putString(KEY_SCENARIO, config.scenario)
            .putInt(KEY_MIC_DEVICE, config.micDeviceId)
            .putFloat(KEY_MONITOR_VOLUME, config.monitorVolume)
            .putBoolean(KEY_BUS_AS_COMM_DEVICE, config.useBusAsCommunicationDevice)
            .putBoolean(KEY_SPEAKER_OUTPUT, config.speakerOutput)
            .putFloat(KEY_MIC_PRE_GAIN, config.micPreGainDb)
            .putBoolean(KEY_PUBLISH_MEDIA, config.publishAsMediaUsage)
            .putBoolean(KEY_GLOBAL_MIC_MUTE, config.globalMicMute)
            .putBoolean(KEY_SHELL_INJECTOR, config.useShellInjector)
            .putBoolean(KEY_ADB_INJECTOR, config.useAdbInjector)
            .putBoolean(KEY_CONCURRENT_CAPTURE, config.allowConcurrentCapture)
            .apply()
    }

    /** V2 直播链路参数（与 douyin_v2_engine.V2Params 默认值一致）。 */
    fun readV2(context: Context): V2Params {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val defaults = V2Params.defaults()
        return V2Params(
            sampleRate = defaults.sampleRate,
            highpassCutoffHz = prefs.getFloat(KEY_V2_HP, defaults.highpassCutoffHz),
            voiceGain = prefs.getFloat(KEY_V2_VOICE_GAIN, defaults.voiceGain),
            noiseThreshold = prefs.getFloat(KEY_V2_NOISE_THRESHOLD, defaults.noiseThreshold),
            noiseAttenuation = prefs.getFloat(KEY_V2_NOISE_ATTENUATION, defaults.noiseAttenuation),
            outputLimit = prefs.getFloat(KEY_V2_OUTPUT_LIMIT, defaults.outputLimit),
            lowWaveGain = prefs.getFloat(KEY_V2_LOW_GAIN, defaults.lowWaveGain),
            lowWaveHz = prefs.getFloat(KEY_V2_LOW_HZ, defaults.lowWaveHz),
            ultraWaveGain = prefs.getFloat(KEY_V2_ULTRA_GAIN, defaults.ultraWaveGain),
            ultraWaveHz = prefs.getFloat(KEY_V2_ULTRA_HZ, defaults.ultraWaveHz),
            toneDuckWhenVoice = prefs.getFloat(KEY_V2_DUCK, defaults.toneDuckWhenVoice),
            gainAttackSmooth = prefs.getFloat(KEY_V2_ATTACK, defaults.gainAttackSmooth),
            gainReleaseSmooth = prefs.getFloat(KEY_V2_RELEASE, defaults.gainReleaseSmooth),
            duckDownSmooth = prefs.getFloat(KEY_V2_DUCK_DOWN, defaults.duckDownSmooth),
            duckRecoverSmooth = prefs.getFloat(KEY_V2_DUCK_RECOVER, defaults.duckRecoverSmooth),
            commonMix = prefs.getFloat(KEY_V2_COMMON_MIX, defaults.commonMix),
        )
    }

    fun writeV2(context: Context, params: V2Params) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_V2_HP, params.highpassCutoffHz)
            .putFloat(KEY_V2_VOICE_GAIN, params.voiceGain)
            .putFloat(KEY_V2_NOISE_THRESHOLD, params.noiseThreshold)
            .putFloat(KEY_V2_NOISE_ATTENUATION, params.noiseAttenuation)
            .putFloat(KEY_V2_OUTPUT_LIMIT, params.outputLimit)
            .putFloat(KEY_V2_LOW_GAIN, params.lowWaveGain)
            .putFloat(KEY_V2_LOW_HZ, params.lowWaveHz)
            .putFloat(KEY_V2_ULTRA_GAIN, params.ultraWaveGain)
            .putFloat(KEY_V2_ULTRA_HZ, params.ultraWaveHz)
            .putFloat(KEY_V2_DUCK, params.toneDuckWhenVoice)
            .putFloat(KEY_V2_ATTACK, params.gainAttackSmooth)
            .putFloat(KEY_V2_RELEASE, params.gainReleaseSmooth)
            .putFloat(KEY_V2_DUCK_DOWN, params.duckDownSmooth)
            .putFloat(KEY_V2_DUCK_RECOVER, params.duckRecoverSmooth)
            .putFloat(KEY_V2_COMMON_MIX, params.commonMix)
            .apply()
    }
}
