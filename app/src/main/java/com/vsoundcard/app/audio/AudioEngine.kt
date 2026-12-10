package com.vsoundcard.app.audio

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Environment
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The heart of the app: a virtual sound card.
 *
 * Inputs
 *  - the physical microphone (mono, `VOICE_COMMUNICATION` so the platform AEC
 *    keeps the monitor path free of echo),
 *  - the system playback bus (`REMOTE_SUBMIX` + `AudioPlaybackCapture`, which is
 *    what makes on-device recording of other apps possible without root).
 *
 * Outputs
 *  - the virtual bus itself: an `AudioTrack` bound to the `TYPE_REMOTE_SUBMIX`
 *    device, so cooperating apps can consume the mixed stream,
 *  - a monitor track (speaker / headphones / bluetooth),
 *  - a WAV file.
 *
 * The two tracks this app writes use `USAGE_UNKNOWN`, while the playback capture
 * only matches `USAGE_MEDIA` and `USAGE_GAME`. That keeps the app from capturing
 * its own output, which would otherwise create a feedback loop.
 */
class AudioEngine(
    private val appContext: Context,
    private val log: (String) -> Unit,
    private val onStatus: (EngineStatus) -> Unit,
    /** 授权内录不可用时的兜底：返回一个特权（shell）内录的 PCM 流。 */
    private val shellStreamProvider: () -> java.io.InputStream? = { null },
) {

    companion object {
        const val CHUNK = 1024
        const val RATE = 48000
        const val FALLBACK_RATE = 44100
        private const val TAG = "VirtualSoundCard"
        private const val NO_DEVICE = -1
        /** 原始麦克风电平低于这个值（≈ -70 dBFS）就当数字静音。 */
        private const val SILENCE_RMS = 0.0003f
    }

    @Volatile
    private var config: EngineConfig = EngineConfig()

    @Volatile
    var status: EngineStatus = EngineStatus()
        private set

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var micRecord: AudioRecord? = null
    private var sysRecord: AudioRecord? = null
    private var busTrack: AudioTrack? = null
    private var monitorTrack: AudioTrack? = null
    private var speakerTrack: AudioTrack? = null
    private var submixSink: AudioTrack? = null
    private var writer: WavWriter? = null
    private var tempFile: File? = null
    private var projection: MediaProjection? = null
    private var shellSystemStream: java.io.InputStream? = null
    private var uplinkSink: java.io.OutputStream? = null
    private var injectorSink: java.io.OutputStream? = null

    /** 注入器能不能按 uid 排除我们自己的采集（不能的话采集源必须避开它顶替的预设）。 */
    @Volatile
    private var injectorExcludesSelf = false
    private var silentSince = 0L
    private var silenceWarned = false

    private val micRing = PcmRingBuffer(1 shl 12)
    private val sysRing = PcmRingBuffer(1 shl 13)
    private val shifter = PitchShifter()

    /** 直播场景的 V2 处理链（高通 → 噪声门 → 背景音 → 反相 → 限幅）。 */
    private var v2Processor: DouyinV2Processor? = null
    private var v2Params: V2Params = V2Params.defaults()

    @Volatile
    private var running = false
    private var micThread: Thread? = null
    private var sysThread: Thread? = null
    private var shellThread: Thread? = null
    private var mixThread: Thread? = null
    private var deviceCallback: AudioDeviceCallback? = null

    private var remoteSubmix: AudioDeviceInfo? = null
    private var busDeviceId = NO_DEVICE
    private var monitorDeviceId = NO_DEVICE
    private var sampleRate = RATE
    private var testToneUntil = 0L
    private var testPhase = 0.0

    private var recordStartedAt = 0L

    /** Starts the engine. The projection must already be active. */
    fun start(sources: EngineSources) {
        if (running) return

        this.projection = sources.projection
        this.uplinkSink = sources.uplinkSink
        this.injectorSink = sources.injectorSink
        this.shellSystemStream = sources.shellSystemStream
        silentSince = 0L
        silenceWarned = false

        sampleRate = RATE
        if (config.allowConcurrentCapture) enableConcurrentCapture()
        micRecord = createMicRecord(sampleRate)
        val micOkAt48k = micRecord != null

        if (shellSystemStream == null) {
            sysRecord = createSystemRecord(sampleRate)
            if ((micRecord == null || sysRecord == null) && sampleRate == RATE) {
                log(
                    "48 kHz 不可用，切换到 44.1 kHz 重试" +
                        "（麦克风=${micOkAt48k} 系统总线=${sysRecord != null}）"
                )
                releaseRecord(micRecord)
                releaseRecord(sysRecord)
                micRecord = null
                sysRecord = null
                sampleRate = FALLBACK_RATE
                micRecord = createMicRecord(sampleRate)
                sysRecord = createSystemRecord(sampleRate)
            }
            if (sysRecord == null) {
                // 授权内录不可用 → 退到特权（shell）内录
                val fallback = runCatching { shellStreamProvider() }.getOrNull()
                if (fallback != null) {
                    shellSystemStream = fallback
                    log("授权内录不可用，已自动改用 Shizuku shell 内录")
                }
            }
        }

        if (micRecord == null && sysRecord == null && shellSystemStream == null) {
            fail("无法打开任何音频输入（麦克风与系统总线都失败）")
            return
        }

        running = true
        registerDeviceCallback()
        refreshDevices()
        ensureMonitorTrack()
        ensureSpeakerTrack()

        shellSystemStream?.let { stream ->
            shellThread = Thread({ shellReaderLoop(stream) }, "vsc-shell-capture").apply { start() }
        }
        sysRecord?.let {
            sysThread = Thread({ captureLoop("系统总线", it, sysRing, 2, false) }, "vsc-sys-capture").apply { start() }
        }
        micRecord?.let {
            micThread = Thread({ captureLoop("麦克风", it, micRing, 1, true) }, "vsc-mic-capture").apply { start() }
        }
        mixThread = Thread({ mixLoop() }, "vsc-mixer").apply { start() }

        updateStatus(
            status.copy(
                running = true,
                micActive = micRecord != null,
                systemActive = sysRecord != null || shellSystemStream != null,
                sampleRate = sampleRate,
                lastError = "",
            )
        )
        log(
            "引擎已启动（${sampleRate} Hz，麦克风=${micRecord != null}，" +
                "系统总线=${sysRecord != null || shellSystemStream != null}，" +
                "shell 内录=${shellSystemStream != null}）"
        )
    }

    fun stop() {
        if (!running && micRecord == null && sysRecord == null) {
            stopRecording()
            return
        }
        running = false
        micThread?.join(400); micThread = null
        sysThread?.join(400); sysThread = null
        shellThread?.join(400); shellThread = null
        mixThread?.join(400); mixThread = null

        runCatching { shellSystemStream?.close() }
        shellSystemStream = null
        runCatching { uplinkSink?.close() }
        uplinkSink = null

        stopRecording()

        releaseRecord(micRecord); micRecord = null
        releaseRecord(sysRecord); sysRecord = null
        releaseTrack(busTrack); busTrack = null
        releaseTrack(monitorTrack); monitorTrack = null
        releaseTrack(speakerTrack); speakerTrack = null
        busDeviceId = NO_DEVICE
        monitorDeviceId = NO_DEVICE

        deviceCallback?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
        deviceCallback = null
        remoteSubmix = null

        micRing.clear()
        sysRing.clear()

        updateStatus(EngineStatus(running = false))
        log("引擎已停止")
    }

    fun updateConfig(newConfig: EngineConfig) {
        val previous = config
        config = newConfig
        if (previous.publishToBus != newConfig.publishToBus || previous.monitorEnabled != newConfig.monitorEnabled ||
            previous.monitorDeviceId != newConfig.monitorDeviceId || previous.publishAsMediaUsage != newConfig.publishAsMediaUsage
        ) {
            ensureBusTrack()
            ensureMonitorTrack()
        }
        if (newConfig.pitchEnabled && previous.pitchSemitones != newConfig.pitchSemitones) {
            shifter.setSemitones(newConfig.pitchSemitones)
        }
        if (newConfig.recordEnabled != previous.recordEnabled) {
            if (newConfig.recordEnabled) startRecording() else stopRecording()
        }
        if (newConfig.micDeviceId != previous.micDeviceId) {
            micRecord?.let { applyMicDevice(it) }
        }
        if (newConfig.monitorVolume != previous.monitorVolume) {
            applyMonitorVolume()
        }
        if (newConfig.speakerOutput != previous.speakerOutput) {
            ensureSpeakerTrack()
        }
        if (newConfig.useBusAsCommunicationDevice != previous.useBusAsCommunicationDevice) {
            log("通信设备切换由采集路由层处理，这里只刷新设备列表")
        }
        if (!EngineConfig.isLiveScenario(newConfig.scenario)) {
            v2Processor = null
        }
    }

    /** 更新直播链路的参数（高通、噪声门、背景音、平滑等）。 */
    fun updateV2Params(params: V2Params) {
        v2Params = params
        v2Processor?.updateParams(params)
    }

    /** 当前实际使用的采样率（注册虚拟声卡时要用同一个值）。 */
    val activeSampleRate: Int get() = sampleRate

    /** 设置「往虚拟声卡送音频」的音轨（注册成功后由 VirtualDeviceRegistrar 提供）。 */
    fun setSubmixSink(track: AudioTrack?) {
        submixSink = track
    }

    /** 虚拟麦克风注入器是否在跑。 */
    fun setInjectorActive(active: Boolean) {
        setInjectorInfo(active, injectorExcludesSelf)
    }

    /**
     * 注入器的状态。[excludesSelf] 表示守护进程把本 App 的 uid 排除在注入之外；
     * 否则我们自己的采集源必须避开它顶替的预设（见 [createMicRecord]）。
     */
    fun setInjectorInfo(active: Boolean, excludesSelf: Boolean) {
        injectorExcludesSelf = excludesSelf
        updateStatus(status.copy(injectorActive = active))
    }

    /** 记录虚拟声卡的注册结果，用于界面提示。 */
    fun setVirtualDevice(registered: Boolean, deviceId: Int, address: String) {
        updateStatus(
            status.copy(
                virtualDeviceRegistered = registered,
                virtualDeviceId = deviceId,
                virtualDeviceAddress = address
            )
        )
    }

    // ---------------------------------------------------------------- recording

    fun startRecording() {
        if (writer != null) return
        try {
            val dir = File(appContext.cacheDir, "recordings").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "vsc_$stamp.wav")
            tempFile = file
            writer = WavWriter(file, sampleRate, 2)
            recordStartedAt = System.currentTimeMillis()
            updateStatus(status.copy(recording = true, recordedPath = file.absolutePath, recordedSeconds = 0))
            log("开始录音 → ${file.name}")
        } catch (e: Exception) {
            fail("录音启动失败: ${e.message}")
        }
    }

    fun stopRecording() {
        val active = writer ?: return
        writer = null
        val path = tempFile?.absolutePath ?: ""
        try {
            active.close()
        } catch (_: Exception) {
            // Ignore, the file is finalised on a best effort basis.
        }
        val seconds = if (recordStartedAt > 0) ((System.currentTimeMillis() - recordStartedAt) / 1000).toInt() else 0
        val exported = publishToMediaStore(tempFile)
        tempFile = null
        updateStatus(status.copy(recording = false, recordedSeconds = seconds, recordedPath = exported ?: path))
        log("录音结束：${seconds} 秒 → ${exported ?: path}")
    }

    private fun publishToMediaStore(source: File?): String? {
        if (source == null || !source.exists()) return null
        return try {
            val resolver = appContext.contentResolver
            val name = source.name
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(
                    MediaStore.Audio.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC + File.separator + "VirtualSoundCard"
                )
                put(MediaStore.Audio.Media.IS_MUSIC, 0)
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            if (uri == null) return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(source).use { input -> input.copyTo(out) }
            }
            source.delete()
            uri.toString()
        } catch (e: Exception) {
            Log.w(TAG, "导出到媒体库失败", e)
            null
        }
    }

    // ---------------------------------------------------------------- devices

    private fun registerDeviceCallback() {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshDevices()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshDevices()
        }
        deviceCallback = callback
        runCatching { audioManager.registerAudioDeviceCallback(callback, mainHandler) }
    }

    private fun refreshDevices() {
        val found = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
        }.getOrNull()
        val changed = (found?.id ?: 0) != (remoteSubmix?.id ?: 0)
        remoteSubmix = found
        if (changed) {
            log(
                if (found != null) {
                    "虚拟总线就绪：REMOTE_SUBMIX id=${found.id}"
                } else {
                    "虚拟总线 REMOTE_SUBMIX 不可用（内录未启动时系统不会暴露该设备）"
                }
            )
            ensureBusTrack()
            updateStatus(status.copy(busAvailable = found != null, busDeviceId = found?.id ?: 0))
        }
    }

    /**
     * 找系统里的**输入型** REMOTE_SUBMIX。
     *
     * 采集重定向（把别的 App 的麦克风换成虚拟声卡）统一由 [CaptureRouter] 处理，
     * 这里只负责把设备找出来给上层用。
     */
    fun findInputSubmix(): AudioDeviceInfo? = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
    }.getOrNull()

    private fun ensureBusTrack() {
        val device = remoteSubmix
        if (!config.publishToBus || device == null) {
            releaseTrack(busTrack)
            busTrack = null
            busDeviceId = NO_DEVICE
            updateStatus(status.copy(publishing = false))
            return
        }
        if (busTrack != null && busDeviceId == device.id) return
        releaseTrack(busTrack)
        busTrack = null
        busDeviceId = NO_DEVICE
        // 发布音频的 usage 很关键：
        // 用 USAGE_MEDIA 时，我们的语音会进入 MediaProjection 的捕获混音，
        // 于是输入型 REMOTE_SUBMIX 里就有我们的处理后声音，
        // 直播伴侣把采集指向它就能采到（而不是房间原声）。
        val usage = if (config.publishAsMediaUsage) {
            AudioAttributes.USAGE_MEDIA
        } else {
            AudioAttributes.USAGE_UNKNOWN
        }
        val track = createTrack(sampleRate, usage, device, AudioAttributes.CONTENT_TYPE_SONIFICATION)
        if (track == null) {
            log("无法创建虚拟总线输出")
            updateStatus(status.copy(publishing = false))
            return
        }
        track.play()
        busTrack = track
        busDeviceId = device.id
        log(
            "已把混合音频发布到虚拟总线 (REMOTE_SUBMIX id=${device.id}，usage=" +
                if (usage == AudioAttributes.USAGE_MEDIA) "MEDIA（会进入内录混音）" else "UNKNOWN"
        )
        updateStatus(status.copy(publishing = true))
    }

    private fun ensureMonitorTrack() {
        if (!config.monitorEnabled) {
            releaseTrack(monitorTrack)
            monitorTrack = null
            monitorDeviceId = NO_DEVICE
            updateStatus(status.copy(monitorActive = false))
            return
        }
        if (monitorTrack != null && monitorDeviceId == config.monitorDeviceId) {
            applyMonitorVolume()
            return
        }
        releaseTrack(monitorTrack)
        monitorTrack = null
        monitorDeviceId = NO_DEVICE

        var device: AudioDeviceInfo? = null
        if (config.monitorDeviceId != EngineConfig.DEVICE_AUTO) {
            device = runCatching {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.id == config.monitorDeviceId }
            }.getOrNull()
            if (device == null) log("找不到监听设备 id=${config.monitorDeviceId}，改用系统默认")
        }
        val track = createTrack(sampleRate, AudioAttributes.USAGE_UNKNOWN, device, AudioAttributes.CONTENT_TYPE_MUSIC)
        if (track == null) {
            log("无法创建监听输出")
            updateStatus(status.copy(monitorActive = false))
            return
        }
        track.play()
        monitorTrack = track
        monitorDeviceId = config.monitorDeviceId
        applyMonitorVolume()
        updateStatus(status.copy(monitorActive = true))
    }

    private fun applyMonitorVolume() {
        val volume = config.monitorVolume.coerceIn(0f, 2f)
        runCatching { monitorTrack?.setVolume(volume) }
    }

    /**
     * 内置扬声器外放。
     *
     * 直播伴侣手机版只认真实麦克风设备：如果它采的是手机内置麦，那么我们必须
     * 把声音从内置扬声器放出去，它才可能拾取到；USB 声卡内放则是另一条更干净的路。
     */
    private fun ensureSpeakerTrack() {
        if (!config.speakerOutput) {
            releaseTrack(speakerTrack)
            speakerTrack = null
            updateStatus(status.copy(speakerActive = false))
            return
        }
        if (speakerTrack != null) return
        val speaker = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        }.getOrNull()
        val track = createTrack(
            sampleRate,
            AudioAttributes.USAGE_UNKNOWN,
            speaker,
            AudioAttributes.CONTENT_TYPE_SONIFICATION
        )
        if (track == null) {
            log("无法创建内置扬声器输出")
            updateStatus(status.copy(speakerActive = false))
            return
        }
        track.play()
        speakerTrack = track
        log("已开启内置扬声器外放（直播伴侣若用内置麦采集，靠这条路进直播）")
        updateStatus(status.copy(speakerActive = true))
    }

    /** 往监听设备（和虚拟总线）放一段 1 kHz 测试音，用来确认直播伴侣能收到声音。 */
    fun startTestTone(seconds: Int) {
        testToneUntil = System.currentTimeMillis() + seconds * 1000L
        log("开始 ${seconds} 秒 1 kHz 测试音")
    }

    val testToneActive: Boolean
        get() = System.currentTimeMillis() < testToneUntil

    // ---------------------------------------------------------------- records / tracks

    @SuppressLint("MissingPermission")
    private fun createMicRecord(rate: Int): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        // 直播场景下，我们的采集源**不能**落在注入器顶替的集合里
        // （VOICE_COMMUNICATION / MIC / DEFAULT / VOICE_RECOGNITION），
        // 否则我们自己也会被顶替 → 采到注入的音频 → 自激。
        // CAMCORDER 不在集合里，且关掉 AGC/AEC，正好是我们要的原声。
        val live = EngineConfig.isLiveScenario(config.scenario)
        // 注入器在跑的时候，我们自己的采集源**不能**落在它顶替的预设里
        // （VOICE_COMMUNICATION / MIC / DEFAULT / VOICE_RECOGNITION），
        // 否则我们自己采到的就是注入出去的声音 → 自激。
        // 只有守护进程把本 App 的 uid 排除掉时，MIC 才安全。
        val mustAvoidInjector = status.injectorActive && !injectorExcludesSelf
        val source = when {
            mustAvoidInjector -> MediaRecorder.AudioSource.CAMCORDER
            // 其它情况用普通 MIC：没有 AEC/NS，外接声卡电平更足
            live || config.useBusAsCommunicationDevice -> MediaRecorder.AudioSource.MIC
            else -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }
        fun open(candidate: Int): AudioRecord? = try {
            val record = AudioRecord.Builder()
                .setAudioSource(candidate)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(min * 4)
                .build()
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            if (record != null) {
                applyMicDevice(record)
            } else {
                log("麦克风初始化失败（source=$candidate）")
            }
            record
        } catch (e: Exception) {
            log("麦克风打开异常(source=$candidate): ${e.message}")
            null
        }

        val record = open(source)
        if (record != null) {
            return record
        }
        if (source != MediaRecorder.AudioSource.MIC) {
            if (mustAvoidInjector) {
                // 退到 MIC 会被注入器顶替成我们自己的输出，形成自激，宁可不要这一路。
                log("注入器在跑且不能用 MIC 采集（会自激）：CAMCORDER 打不开，麦克风这一路先放弃")
                return null
            }
            log("换用普通 MIC 再试一次")
            return open(MediaRecorder.AudioSource.MIC)
        }
        return null
    }

    /** 把录音绑定到用户指定的麦克风设备（外接 USB 声卡 / 内置麦）。 */
    private fun applyMicDevice(record: AudioRecord) {
        if (config.micDeviceId == EngineConfig.DEVICE_AUTO) return
        val device = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.id == config.micDeviceId }
        }.getOrNull()
        if (device == null) {
            log("找不到指定的麦克风设备 id=${config.micDeviceId}")
            return
        }
        val ok = runCatching { record.setPreferredDevice(device) }.getOrDefault(false)
        log(
            if (ok) {
                "麦克风已绑定到 ${device.productName} (id=${device.id})"
            } else {
                "麦克风绑定 ${device.productName} 失败，设备可能不支持被抢占"
            }
        )
    }

    @SuppressLint("MissingPermission")
    private fun createSystemRecord(rate: Int): AudioRecord? {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        val captureConfig = buildCaptureConfig() ?: return null
        return try {
            // 注意：用了 setAudioPlaybackCaptureConfig 就**不能再调 setAudioSource**，
            // 否则 AOSP 的 Preconditions 会抛
            // IllegalStateException("Cannot both set audio source and set playback capture config")。
            AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(min * 4)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                ?: run {
                    log("系统总线 AudioRecord 初始化失败（可能未获得内录授权）")
                    null
                }
        } catch (e: Exception) {
            log(
                "系统总线打开异常 (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}): " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
            e.stackTrace.take(6).forEach { log("    at $it") }
            null
        }
    }

    /**
     * 构建内录配置。
     *
     * `AudioPlaybackCaptureConfiguration.Builder` 从 Android 10 (Q) 起就是
     * `Builder(MediaProjection)` —— 无参构造函数从来就不存在（AOSP 里
     * Q 与 R 的源码完全一致），所以直接调用即可，不需要按版本分支。
     *
     * 捕获的 usage 只取 MEDIA 与 GAME：本 App 自己写出去的流用的是
     * `USAGE_UNKNOWN`，不会被这里捕获到，因此不会形成自激回路。
     */
    private fun buildCaptureConfig(): AudioPlaybackCaptureConfiguration? {
        val projection = this.projection ?: return null
        return try {
            AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
        } catch (e: Exception) {
            log(
                "构建内录配置失败 (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}): " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
            log(describeCaptureFailure(e))
            e.stackTrace.take(6).forEach { log("    at $it") }
            null
        }
    }

    /** 把常见的失败原因翻译成可操作的提示。 */
    private fun describeCaptureFailure(e: Exception): String {
        val message = (e.message ?: "").lowercase()
        return when {
            message.contains("can not project audio") || message.contains("cannot project audio") ->
                "提示：这次授权可能只允许屏幕、没有音频。重新授权时请确保勾选了「共享音频」，否则内录不可用。"
            message.contains("securityexception") ->
                "提示：缺少录音权限或授权被系统撤销，请重新授权并允许麦克风。"
            message.contains("not supported") ->
                "提示：该设备/ROM 不支持 MediaProjection 内录，可以改用「用 shell 权限内录系统声音（Shizuku）」。"
            else ->
                "提示：可改用「用 shell 权限内录系统声音（Shizuku）」绕过这条链路。"
        }
    }

    private fun createTrack(rate: Int, usage: Int, device: AudioDeviceInfo?, contentType: Int): AudioTrack? {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val bufferSize = if (min <= 0) rate * 2 else min * 4
        return try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(contentType)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (device != null && !track.setPreferredDevice(device)) {
                log("无法绑定输出设备 ${device.productName}")
            }
            track
        } catch (e: Exception) {
            log("创建输出失败: ${e.message}")
            null
        }
    }

    private fun releaseRecord(record: AudioRecord?) {
        if (record == null) return
        runCatching { record.stop() }
        runCatching { record.release() }
    }

    private fun releaseTrack(track: AudioTrack?) {
        if (track == null) return
        runCatching { track.stop() }
        runCatching { track.release() }
    }

    // ---------------------------------------------------------------- loops

    private fun captureLoop(name: String, record: AudioRecord, ring: PcmRingBuffer, channels: Int, toMono: Boolean) {
        val shorts = ShortArray(CHUNK * channels)
        val floats = FloatArray(CHUNK * channels)
        val mono = FloatArray(CHUNK)
        try {
            record.startRecording()
            while (running) {
                val n = record.read(shorts, 0, shorts.size)
                if (n <= 0) {
                    Thread.sleep(5)
                    continue
                }
                val samples = n / channels
                if (samples <= 0) continue
                for (i in 0 until samples * channels) floats[i] = shorts[i] / 32768f
                if (toMono) {
                    for (i in 0 until samples) mono[i] = floats[i * channels]
                    ring.write(mono, 0, samples)
                } else {
                    ring.write(floats, 0, samples * channels)
                }
            }
        } catch (e: Exception) {
            if (running) log("$name 采集异常: ${e.message}")
        }
    }

    /**
     * Reads raw 16 bit PCM from the privileged shell recorder and feeds the
     * system mixer ring. The shell process runs as the `shell` uid, so it holds
     * `CAPTURE_AUDIO_OUTPUT` and can tap streams that a normal app cannot see.
     */
    private fun shellReaderLoop(stream: java.io.InputStream) {
        val bytes = ByteArray(4096 * 4)
        val floats = FloatArray(4096 * 2)
        try {
            while (running) {
                val read = stream.read(bytes)
                if (read < 0) {
                    log("shell 内录进程已退出")
                    break
                }
                if (read == 0) {
                    Thread.sleep(5)
                    continue
                }
                val samples = read / 2
                for (i in 0 until samples) {
                    val low = bytes[2 * i].toInt() and 0xFF
                    val high = bytes[2 * i + 1].toInt()
                    floats[i] = ((high shl 8) or low).toShort() / 32768f
                }
                sysRing.write(floats, 0, samples)
            }
        } catch (e: Exception) {
            if (running) log("shell 内录读取异常: ${e.message}")
        }
    }

    private fun mixLoop() {
        val micBuf = FloatArray(CHUNK)
        val sysBuf = FloatArray(CHUNK * 2)
        val mixBuf = FloatArray(CHUNK * 2)
        val pitchedBuf = FloatArray(CHUNK)
        val v2Out = FloatArray(CHUNK * 2)
        val outShorts = ShortArray(CHUNK * 2)
        val outBytes = ByteArray(CHUNK * 4)
        var statusCounter = 0
        while (running) {
            val micReady = config.captureMic
            val sysReady = config.captureSystem
            val m = if (micReady) readAligned(micRing, micBuf, CHUNK) else 0
            val s = if (sysReady) readAligned(sysRing, sysBuf, CHUNK * 2) else 0
            if (m == 0 && s == 0) {
                Thread.sleep(8)
                continue
            }

            var mic = micBuf
            if (micReady) {
                // 原始电平（前置增益之前）：长期低于 -70 dBFS 就是数字静音，
                // 这不是增益能救的，得去查麦克风本身。
                var rawSum = 0f
                for (i in 0 until CHUNK) rawSum += micBuf[i] * micBuf[i]
                silenceWatch(sqrt(rawSum / CHUNK))
            }
            if (config.micPreGainDb != 0f && micReady) {
                // 前置增益：必须在 V2 噪声门之前，否则低电平的人声会被整段压成噪声
                val preGain = 10f.pow(config.micPreGainDb / 20f)
                for (i in 0 until CHUNK) micBuf[i] = (micBuf[i] * preGain).coerceIn(-1f, 1f)
            }
            if (config.pitchEnabled && micReady) {
                shifter.setSemitones(config.pitchSemitones)
                shifter.process(micBuf, CHUNK, pitchedBuf)
                mic = pitchedBuf
            }

            // 直播场景：外接麦克风 -> 代码处理(V2) -> 虚拟声卡
            val live = EngineConfig.isLiveScenario(config.scenario) && micReady
            var processor: DouyinV2Processor? = null
            if (live) {
                processor = v2Processor
                if (processor == null || processor.params.sampleRate != sampleRate) {
                    processor = DouyinV2Processor(sampleRate)
                    processor.updateParams(v2Params.copy(sampleRate = sampleRate))
                    v2Processor = processor
                }
                processor.process(mic, CHUNK, v2Out)
            }

            // 发布用 USAGE_MEDIA 时，内录会把自己发布出去的声音也录回来，
            // 再混回去就是自激（越混越大）。所以这一路直接掐掉。
            val sysGain = if (config.publishAsMediaUsage) 0f else config.systemGain
            val micGain = config.micGain
            val toneActive = testToneActive
            val toneStep = 2.0 * PI * 1000.0 / sampleRate
            for (i in 0 until CHUNK) {
                val micLeft: Float
                val micRight: Float
                if (toneActive) {
                    // 测试音直接输出，不经过 V2 处理，方便判断链路通没通
                    testPhase += toneStep
                    if (testPhase > 2.0 * PI) testPhase -= 2.0 * PI
                    val s = (0.2 * sin(testPhase)).toFloat()
                    micLeft = s
                    micRight = s
                } else if (live) {
                    // V2 链路的左右声道互为反相，必须按声道叠加，不能混成单声道。
                    micLeft = v2Out[2 * i] * micGain
                    micRight = v2Out[2 * i + 1] * micGain
                } else {
                    val mv = if (micReady) mic[i] * micGain else 0f
                    micLeft = mv
                    micRight = mv
                }
                val left = if (sysReady) sysBuf[2 * i] * sysGain else 0f
                val right = if (sysReady) sysBuf[2 * i + 1] * sysGain else 0f
                mixBuf[2 * i] = (left + micLeft).coerceIn(-1f, 1f)
                mixBuf[2 * i + 1] = (right + micRight).coerceIn(-1f, 1f)
            }
            for (i in outShorts.indices) {
                outShorts[i] = (mixBuf[i] * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }

            busTrack?.let { runCatching { it.write(outShorts, 0, outShorts.size, AudioTrack.WRITE_BLOCKING) } }
            monitorTrack?.let { runCatching { it.write(outShorts, 0, outShorts.size, AudioTrack.WRITE_BLOCKING) } }
            speakerTrack?.let { runCatching { it.write(outShorts, 0, outShorts.size, AudioTrack.WRITE_BLOCKING) } }
            // 写进系统虚拟声卡（REMOTE_SUBMIX），直播伴侣把它当麦克风选时就能采到
            submixSink?.let { runCatching { it.write(outShorts, 0, outShorts.size, AudioTrack.WRITE_BLOCKING) } }
            writer?.let { runCatching { it.write(outShorts, outShorts.size) } }

            for (i in outShorts.indices) {
                val value = outShorts[i].toInt()
                outBytes[i * 2] = (value and 0xFF).toByte()
                outBytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
            }

            // 虚拟麦克风（shell 注入器）：这里写出去的 PCM 会被所有
            // VOICE_COMMUNICATION 采集者听到 —— 直播伴侣采到的就是我们的处理后声音。
            injectorSink?.let { sink ->
                runCatching {
                    sink.write(outBytes, 0, outBytes.size)
                    sink.flush()
                }
            }

            uplinkSink?.let { sink ->
                runCatching {
                    sink.write(outBytes, 0, outBytes.size)
                    sink.flush()
                }
            }

            if (++statusCounter >= 16) {
                statusCounter = 0
                var sumSquares = 0f
                var frames = 0
                for (i in 0 until CHUNK) {
                    if (!micReady) break
                    val v = mic[i]
                    sumSquares += v * v
                    frames++
                }
                val micRms = if (frames > 0) sqrt(sumSquares / frames) else 0f
                updateStatus(
                    status.copy(
                        v2Gain = processor?.currentGain ?: status.v2Gain,
                        v2Duck = processor?.currentDuck ?: status.v2Duck,
                        micRms = micRms
                    )
                )
            }
        }
    }

    /**
     * 麦克风原始电平连续 3 秒低于 -70 dBFS ＝ 输入是数字静音。
     *
     * 这时候问题不在处理链上：把采集设备、USB 声卡的麦克风旋钮和插孔查一遍。
     */
    private fun silenceWatch(rawRms: Float) {
        if (rawRms >= SILENCE_RMS) {
            silentSince = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (silentSince == 0L) {
            silentSince = now
            return
        }
        if (silenceWarned || now - silentSince < 3000L) return
        silenceWarned = true
        val db = 20f * kotlin.math.log10(rawRms.coerceAtLeast(1e-6f))
        log(
            "⚠ 麦克风输入是数字静音（原始电平 " + String.format(Locale.US, "%.1f", db) + " dBFS）：" +
                "请检查 USB 声卡的麦克风旋钮/插孔，或把「采集麦克风设备」改回「自动」用内置麦"
        )
    }

    /** Waits until the ring holds [count] samples, or the timeout expires. */
    private fun readAligned(ring: PcmRingBuffer, dst: FloatArray, count: Int): Int {
        val deadline = System.currentTimeMillis() + 40
        while (ring.available < count && System.currentTimeMillis() < deadline && running) {
            try {
                Thread.sleep(2)
            } catch (_: InterruptedException) {
                break
            }
        }
        val read = ring.read(dst, count)
        if (read < count) java.util.Arrays.fill(dst, read, count, 0f)
        return read
    }

    /**
     * 允许别的 App 和我们同时用麦克风。
     *
     * 这是「麦克风被抢占」的解药：`AudioManager.setConcurrentCaptureEnabled(true)`
     * 是 @hide，但属于灰名单，反射能调。不开的话，麦克风是独占资源，
     * 直播伴侣只能录到静音（它会弹「麦克风被抢占，请关闭其他麦克风应用」）。
     */
    private fun enableConcurrentCapture() {
        runCatching {
            val method = AudioManager::class.java
                .getDeclaredMethod("setConcurrentCaptureEnabled", Boolean::class.javaPrimitiveType)
            method.isAccessible = true
            method.invoke(audioManager, true)
        }.onSuccess {
            log("已允许其它 App 同时使用麦克风（并发采集），直播伴侣不会再被挡")
        }.onFailure {
            log("开启并发采集失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun fail(message: String) {
        log(message)
        updateStatus(status.copy(lastError = message))
    }

    private fun updateStatus(newStatus: EngineStatus) {
        status = newStatus
        onStatus(newStatus)
    }
}
