package com.vsoundcard.app

import android.content.Intent
import com.vsoundcard.app.audio.EngineConfig
import com.vsoundcard.app.audio.EngineStatus

/** Intent contract between the UI and the capture service. */
object Bridge {

    const val ACTION_PREPARE = "com.vsoundcard.app.action.PREPARE"
    const val ACTION_START = "com.vsoundcard.app.action.START"
    const val ACTION_STOP = "com.vsoundcard.app.action.STOP"
    const val ACTION_UPDATE = "com.vsoundcard.app.action.UPDATE"
    const val ACTION_TEST_TONE = "com.vsoundcard.app.action.TEST_TONE"
    const val ACTION_STATUS = "com.vsoundcard.app.action.STATUS"
    const val ACTION_LOG = "com.vsoundcard.app.action.LOG"

    const val EXTRA_RESULT_CODE = "extra_result_code"
    const val EXTRA_RESULT_DATA = "extra_result_data"
    const val EXTRA_LOG = "extra_log"

    private const val EXTRA_CAPTURE_SYSTEM = "cfg_capture_system"
    private const val EXTRA_CAPTURE_MIC = "cfg_capture_mic"
    private const val EXTRA_PUBLISH_BUS = "cfg_publish_bus"
    private const val EXTRA_MONITOR = "cfg_monitor"
    private const val EXTRA_MONITOR_DEVICE = "cfg_monitor_device"
    private const val EXTRA_SYSTEM_GAIN = "cfg_system_gain"
    private const val EXTRA_MIC_GAIN = "cfg_mic_gain"
    private const val EXTRA_PITCH_ON = "cfg_pitch_on"
    private const val EXTRA_PITCH_SEMI = "cfg_pitch_semitones"
    private const val EXTRA_RECORD = "cfg_record"
    private const val EXTRA_SHELL_CAPTURE = "cfg_shell_capture"
    private const val EXTRA_INJECT_CALL = "cfg_inject_call"
    private const val EXTRA_SCENARIO = "cfg_scenario"
    private const val EXTRA_MIC_DEVICE = "cfg_mic_device"
    private const val EXTRA_MONITOR_VOLUME = "cfg_monitor_volume"
    private const val EXTRA_BUS_AS_COMM_DEVICE = "cfg_bus_as_comm_device"
    private const val EXTRA_SPEAKER_OUTPUT = "cfg_speaker_output"
    private const val EXTRA_MIC_PRE_GAIN = "cfg_mic_pre_gain"
    private const val EXTRA_PUBLISH_MEDIA = "cfg_publish_media"
    private const val EXTRA_GLOBAL_MIC_MUTE = "cfg_global_mic_mute"
    private const val EXTRA_SHELL_INJECTOR = "cfg_shell_injector"
    private const val EXTRA_ADB_INJECTOR = "cfg_adb_injector"
    private const val EXTRA_CONCURRENT_CAPTURE = "cfg_concurrent_capture"

    private const val ST_RUNNING = "st_running"
    private const val ST_BUS_AVAILABLE = "st_bus_available"
    private const val ST_BUS_DEVICE = "st_bus_device"
    private const val ST_MIC = "st_mic"
    private const val ST_SYSTEM = "st_system"
    private const val ST_MONITOR = "st_monitor"
    private const val ST_PUBLISHING = "st_publishing"
    private const val ST_RECORDING = "st_recording"
    private const val ST_RECORD_SECONDS = "st_record_seconds"
    private const val ST_RECORD_PATH = "st_record_path"
    private const val ST_RATE = "st_rate"
    private const val ST_ERROR = "st_error"
    private const val ST_V2_GAIN = "st_v2_gain"
    private const val ST_V2_DUCK = "st_v2_duck"
    private const val ST_MIC_RMS = "st_mic_rms"
    private const val ST_SPEAKER = "st_speaker"
    private const val ST_VDEV_OK = "st_vdev_ok"
    private const val ST_VDEV_ID = "st_vdev_id"
    private const val ST_VDEV_ADDR = "st_vdev_addr"
    private const val ST_INJECTOR = "st_injector"

    fun putConfig(intent: Intent, config: EngineConfig): Intent = intent.apply {
        putExtra(EXTRA_CAPTURE_SYSTEM, config.captureSystem)
        putExtra(EXTRA_CAPTURE_MIC, config.captureMic)
        putExtra(EXTRA_PUBLISH_BUS, config.publishToBus)
        putExtra(EXTRA_MONITOR, config.monitorEnabled)
        putExtra(EXTRA_MONITOR_DEVICE, config.monitorDeviceId)
        putExtra(EXTRA_SYSTEM_GAIN, config.systemGain)
        putExtra(EXTRA_MIC_GAIN, config.micGain)
        putExtra(EXTRA_PITCH_ON, config.pitchEnabled)
        putExtra(EXTRA_PITCH_SEMI, config.pitchSemitones)
        putExtra(EXTRA_RECORD, config.recordEnabled)
        putExtra(EXTRA_SHELL_CAPTURE, config.useShellCapture)
        putExtra(EXTRA_INJECT_CALL, config.injectToCall)
        putExtra(EXTRA_SCENARIO, config.scenario)
        putExtra(EXTRA_MIC_DEVICE, config.micDeviceId)
        putExtra(EXTRA_MONITOR_VOLUME, config.monitorVolume)
        putExtra(EXTRA_BUS_AS_COMM_DEVICE, config.useBusAsCommunicationDevice)
        putExtra(EXTRA_SPEAKER_OUTPUT, config.speakerOutput)
        putExtra(EXTRA_MIC_PRE_GAIN, config.micPreGainDb)
        putExtra(EXTRA_PUBLISH_MEDIA, config.publishAsMediaUsage)
        putExtra(EXTRA_GLOBAL_MIC_MUTE, config.globalMicMute)
        putExtra(EXTRA_SHELL_INJECTOR, config.useShellInjector)
        putExtra(EXTRA_ADB_INJECTOR, config.useAdbInjector)
        putExtra(EXTRA_CONCURRENT_CAPTURE, config.allowConcurrentCapture)
    }

    fun readConfig(intent: Intent): EngineConfig = EngineConfig(
        captureSystem = intent.getBooleanExtra(EXTRA_CAPTURE_SYSTEM, true),
        captureMic = intent.getBooleanExtra(EXTRA_CAPTURE_MIC, true),
        publishToBus = intent.getBooleanExtra(EXTRA_PUBLISH_BUS, false),
        monitorEnabled = intent.getBooleanExtra(EXTRA_MONITOR, true),
        monitorDeviceId = intent.getIntExtra(EXTRA_MONITOR_DEVICE, EngineConfig.DEVICE_AUTO),
        systemGain = intent.getFloatExtra(EXTRA_SYSTEM_GAIN, 1.0f),
        micGain = intent.getFloatExtra(EXTRA_MIC_GAIN, 1.0f),
        pitchEnabled = intent.getBooleanExtra(EXTRA_PITCH_ON, false),
        pitchSemitones = intent.getFloatExtra(EXTRA_PITCH_SEMI, 0f),
        recordEnabled = intent.getBooleanExtra(EXTRA_RECORD, false),
        useShellCapture = intent.getBooleanExtra(EXTRA_SHELL_CAPTURE, false),
        injectToCall = intent.getBooleanExtra(EXTRA_INJECT_CALL, false),
        scenario = intent.getStringExtra(EXTRA_SCENARIO) ?: EngineConfig.SCENARIO_GENERIC,
        micDeviceId = intent.getIntExtra(EXTRA_MIC_DEVICE, EngineConfig.DEVICE_AUTO),
        monitorVolume = intent.getFloatExtra(EXTRA_MONITOR_VOLUME, 1f),
        useBusAsCommunicationDevice = intent.getBooleanExtra(EXTRA_BUS_AS_COMM_DEVICE, false),
        speakerOutput = intent.getBooleanExtra(EXTRA_SPEAKER_OUTPUT, false),
        micPreGainDb = intent.getFloatExtra(EXTRA_MIC_PRE_GAIN, 0f),
        publishAsMediaUsage = intent.getBooleanExtra(EXTRA_PUBLISH_MEDIA, false),
        globalMicMute = intent.getBooleanExtra(EXTRA_GLOBAL_MIC_MUTE, false),
        useShellInjector = intent.getBooleanExtra(EXTRA_SHELL_INJECTOR, true),
        useAdbInjector = intent.getBooleanExtra(EXTRA_ADB_INJECTOR, true),
        allowConcurrentCapture = intent.getBooleanExtra(EXTRA_CONCURRENT_CAPTURE, true),
    )

    fun putStatus(intent: Intent, status: EngineStatus): Intent = intent.apply {
        putExtra(ST_RUNNING, status.running)
        putExtra(ST_BUS_AVAILABLE, status.busAvailable)
        putExtra(ST_BUS_DEVICE, status.busDeviceId)
        putExtra(ST_MIC, status.micActive)
        putExtra(ST_SYSTEM, status.systemActive)
        putExtra(ST_MONITOR, status.monitorActive)
        putExtra(ST_PUBLISHING, status.publishing)
        putExtra(ST_RECORDING, status.recording)
        putExtra(ST_RECORD_SECONDS, status.recordedSeconds)
        putExtra(ST_RECORD_PATH, status.recordedPath)
        putExtra(ST_RATE, status.sampleRate)
        putExtra(ST_ERROR, status.lastError)
        putExtra(ST_V2_GAIN, status.v2Gain)
        putExtra(ST_V2_DUCK, status.v2Duck)
        putExtra(ST_MIC_RMS, status.micRms)
        putExtra(ST_SPEAKER, status.speakerActive)
        putExtra(ST_VDEV_OK, status.virtualDeviceRegistered)
        putExtra(ST_VDEV_ID, status.virtualDeviceId)
        putExtra(ST_VDEV_ADDR, status.virtualDeviceAddress)
        putExtra(ST_INJECTOR, status.injectorActive)
    }

    fun readStatus(intent: Intent): EngineStatus = EngineStatus(
        running = intent.getBooleanExtra(ST_RUNNING, false),
        busAvailable = intent.getBooleanExtra(ST_BUS_AVAILABLE, false),
        busDeviceId = intent.getIntExtra(ST_BUS_DEVICE, 0),
        micActive = intent.getBooleanExtra(ST_MIC, false),
        systemActive = intent.getBooleanExtra(ST_SYSTEM, false),
        monitorActive = intent.getBooleanExtra(ST_MONITOR, false),
        publishing = intent.getBooleanExtra(ST_PUBLISHING, false),
        recording = intent.getBooleanExtra(ST_RECORDING, false),
        recordedSeconds = intent.getIntExtra(ST_RECORD_SECONDS, 0),
        recordedPath = intent.getStringExtra(ST_RECORD_PATH).orEmpty(),
        sampleRate = intent.getIntExtra(ST_RATE, 0),
        lastError = intent.getStringExtra(ST_ERROR).orEmpty(),
        v2Gain = intent.getFloatExtra(ST_V2_GAIN, 0f),
        v2Duck = intent.getFloatExtra(ST_V2_DUCK, 1f),
        micRms = intent.getFloatExtra(ST_MIC_RMS, 0f),
        speakerActive = intent.getBooleanExtra(ST_SPEAKER, false),
        virtualDeviceRegistered = intent.getBooleanExtra(ST_VDEV_OK, false),
        virtualDeviceId = intent.getIntExtra(ST_VDEV_ID, 0),
        virtualDeviceAddress = intent.getStringExtra(ST_VDEV_ADDR).orEmpty(),
        injectorActive = intent.getBooleanExtra(ST_INJECTOR, false),
    )
}
