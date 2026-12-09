package com.vsoundcard.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.IBinder
import android.util.Log

/**
 * Registers a real virtual sound card (REMOTE_SUBMIX) with the system, so other apps
 * can pick it as their microphone.
 *
 * How it works (AOSP `media/java/android/media/audiopolicy/` + `services/audioflinger`):
 *
 * 1. When an `AudioMixingRule` uses `RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET`,
 *    `AudioMixingRule.getTargetMixType()` returns `MIX_TYPE_RECORDERS`, so the system
 *    claims the mix as an **IN_REMOTE_SUBMIX** (an input device).
 *    `RULE_MATCH_ATTRIBUTE_USAGE` only produces an output device.
 * 2. `AudioMix.Builder.build()` validation (AOSP 12 `AudioMix.java`):
 *    - **do not** call `setDevice(...)`: AOSP's own `AudioPlaybackCaptureConfiguration`
 *      builds its mix with nothing but `setFormat` + `setRouteFlags`, and AOSP then
 *      derives the device from the rule type (USAGE rule -> OUT_REMOTE_SUBMIX,
 *      CAPTURE_PRESET rule -> IN_REMOTE_SUBMIX);
 *    - route flags must be `ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER` (0x3): the
 *      server only accepts a MediaProjection token for a RENDER|LOOPBACK mix
 *      (`AudioService.isPolicyRegisterAllowed()`), any other shape asks for
 *      MODIFY_AUDIO_ROUTING and a normal install is rejected.
 * 3. `AudioPolicy.Builder(Context).addMix(mix).setMediaProjection(projection).build()`
 *    -- AOSP: *A MediaProjection that can project audio allows to register an
 *    audio policy LOOPBACK|RENDER without the MODIFY_AUDIO_ROUTING permission*.
 *    So a plain install + screen-capture consent is enough, no platform signing.
 * 4. After registration:
 *    - the players mix (USAGE rule) is where we inject our processed audio via
 *      `createAudioTrackSource`; it ends up in the system submix, i.e. in the
 *      input-type REMOTE_SUBMIX other apps can capture;
 *    - the recorders mix (CAPTURE_PRESET rule) adds a real **input-type REMOTE_SUBMIX**
 *      device to the system; `createAudioRecordSink` lets us record what the live
 *      companion actually captured, for a carrier self-test.
 *
 * All of these classes live in `android.media.audiopolicy` (non-SDK), so they need
 * reflection plus a `VMRuntime.setHiddenApiExemptions` waiver (see [HiddenApiExemption]).
 */
@SuppressLint("BlockedPrivateApi")
class VirtualDeviceRegistrar(
    private val context: Context,
    private val audioManager: AudioManager,
    private val log: (String) -> Unit
) {

    companion object {
        private const val TAG = "VirtualDevice"

        /** AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE = 0x1 */
        private const val RULE_MATCH_ATTRIBUTE_USAGE = 0x1

        /** AudioMixingRule.RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 0x2 */
        private const val RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 0x2

        /** AudioMix.ROUTE_FLAG_LOOP_BACK = 0x1 shl 1 */
        private const val ROUTE_FLAG_LOOP_BACK = 0x2

        /** AudioMix.ROUTE_FLAG_RENDER = 0x1 */
        private const val ROUTE_FLAG_RENDER = 0x1

        /**
         * AOSP 自己的 `AudioPlaybackCaptureConfiguration` 用的就是这个组合：
         * `setRouteFlags(ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER)`。
         *
         * 这一步很关键 —— 服务端 `AudioService.isPolicyRegisterAllowed()` 里写的是：
         * 「If mix is RENDER|LOOPBACK, then an audio MediaProjection is enough;
         *  otherwise MODIFY_AUDIO_ROUTING permission is required」。
         * 也就是说**只有 0x3（LOOP_BACK|RENDER）这一种形状能用录屏授权令牌注册**，
         * 少一个 RENDER 就会退回要签名级权限，普通安装直接被拒。
         */
        private const val ROUTE_FLAG_LOOP_BACK_RENDER = ROUTE_FLAG_LOOP_BACK or ROUTE_FLAG_RENDER

        /** AudioAttributes.CAPTURE_PRESET_VOICE_COMMUNICATION = 7 */
        private const val CAPTURE_PRESET_VOICE_COMMUNICATION = 7

        /** AudioAttributes.USAGE_MEDIA */
        private const val USAGE_MEDIA = 2
    }

    data class Result(
        val registered: Boolean,
        val deviceId: Int,
        val deviceAddress: String,
        val detail: String
    )

    /** Registered policies (players + recorders), so both can be released. */
    private val policies = mutableListOf<Any>()

    private var mix: Any? = null

    private var registered = false
    private var deviceId = 0
    private var deviceAddress = ""

    /**
     * 注入轨：写进去的 PCM 会**顶替**所有用 VOICE_COMMUNICATION 采集的 App 的音源。
     *
     * AOSP `AudioPolicy.createAudioTrackSource()` 要求这个 mix 必须是
     * `MIX_TYPE_RECORDERS`（也就是 CAPTURE_PRESET 规则那条），它就是「虚拟麦克风」：
     * 直播伴侣用 VOICE_COMMUNICATION 采集时，采到的不是内置麦，而是我们写进去的声音。
     */
    var submixTrack: AudioTrack? = null
        private set

    /** 回放混音的监听轨：录下系统 submix 里正在流过的声音（用来验证发布是否生效）。 */
    var captureSink: AudioRecord? = null
        private set

    val isRegistered: Boolean get() = registered

    /**
     * Registers the virtual sound card.
     *
     * @param projection an already authorised MediaProjection (it replaces MODIFY_AUDIO_ROUTING)
     * @param sampleRate must match the engine sample rate
     */
    fun register(projection: MediaProjection, sampleRate: Int): Result {
        if (registered) return Result(true, deviceId, deviceAddress, "already registered")

        val exemption = HiddenApiExemption.ensure(log)
        if (!exemption.ok) {
            log("没有隐藏 API 豁免也不一定失败：audiopolicy 属于灰名单，正常反射调用即可")
        }

        // 1) recorders mix (CAPTURE_PRESET = VOICE_COMMUNICATION)：**最关键的一条**。
        //    AOSP 叫它 injector —— 它会顶替所有用 VOICE_COMMUNICATION 采集的 App 的音源，
        //    直播伴侣正是这一类（source=7）。先注册它，后面的可选。
        val before = inputSubmixIds()
        val recorders = buildRule(RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET, CAPTURE_PRESET_VOICE_COMMUNICATION)
        if (recorders == null) {
            return fail("failed to build the CAPTURE_PRESET mixing rule")
        }
        val recordersMix = buildMix(recorders, sampleRate)
        if (recordersMix == null) {
            return fail("failed to build the recorders mix")
        }
        val recordersPolicy = buildPolicy(recordersMix, projection)
        if (recordersPolicy == null) {
            return fail("failed to build the recorders audio policy")
        }
        policies += recordersPolicy
        val recordersReg = registerPolicy(recordersPolicy, projection)
        log("recorders mix (CAPTURE_PRESET=VOICE_COMMUNICATION, injector) registration: ${recordersReg.note}")
        if (!recordersReg.ok) {
            return fail("注入器（recorders 混音）注册失败：${recordersReg.note}")
        }

        // 2) players mix (USAGE_MEDIA)：可选，只用来把 submix 录下来做载波自检。
        //    它失败不影响注入器，所以不能在这里就返回失败。
        var playersPolicy: Any? = null
        var playersMix: Any? = null
        runCatching {
            val players = buildRule(RULE_MATCH_ATTRIBUTE_USAGE, USAGE_MEDIA)
            if (players == null) return@runCatching
            playersMix = buildMix(players, sampleRate) ?: return@runCatching
            playersPolicy = buildPolicy(playersMix!!, projection) ?: return@runCatching
            policies += playersPolicy!!
            val reg = registerPolicy(playersPolicy!!, projection)
            log("players mix (USAGE_MEDIA) registration: ${reg.note}")
        }.onFailure { log("players mix (optional) failed: ${describe(it)}") }

        // 只认「注册之后新出现的」输入型 REMOTE_SUBMIX。
        // 系统本来就有一个（MediaProjection 回放采集用的那个，地址形如 ap:xxx:mixp:0），
        // 拿它冒充我们注册的会得出「已注册」的错误结论。
        val after = inputSubmixIds()
        val created = after - before
        val device = created.firstOrNull()?.let { id ->
            runCatching {
                audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == id }
            }.getOrNull()
        }

        if (device == null) {
            return fail(
                "注册没有报错，但系统设备列表里没有出现新的输入型 REMOTE_SUBMIX" +
                    "（现有的 id=${before.joinToString(",")} 是 MediaProjection 自己的回放采集设备）"
            )
        }

        // 注入轨来自 recorders 混音（AOSP：AudioTrack 只能注入 MIX_TYPE_RECORDERS 的混音），
        // 监听轨来自 players 混音（AOSP：AudioRecord 只能读 MIX_TYPE_PLAYERS 的混音）。
        submixTrack = createTrackSource(recordersPolicy, recordersMix)
        if (playersPolicy != null && playersMix != null) {
            captureSink = createRecordSink(playersPolicy!!, playersMix!!)
        }
        mix = recordersMix
        registered = true
        deviceId = device.id
        deviceAddress = device.address?.toString().orEmpty()
        log(
            "virtual sound card registered: id=${device.id} address=$deviceAddress " +
                "injectTrack=${if (submixTrack != null) "bound" else "missing"} " +
                "submixListener=${if (captureSink != null) "bound" else "missing"}"
        )
        return Result(true, deviceId, deviceAddress, "registered")
    }

    /** Writes PCM into the virtual sound card. */
    fun feed(samples: ShortArray, count: Int) {
        val track = submixTrack ?: return
        runCatching { track.write(samples, 0, count, AudioTrack.WRITE_BLOCKING) }
    }

    fun release() {
        runCatching { submixTrack?.stop() }
        runCatching { submixTrack?.release() }
        submixTrack = null
        runCatching { captureSink?.stop() }
        runCatching { captureSink?.release() }
        captureSink = null
        policies.forEach { policyObj ->
            runCatching {
                val method = AudioManager::class.java
                    .getDeclaredMethod("unregisterAudioPolicy", policyObj.javaClass)
                method.isAccessible = true
                method.invoke(audioManager, policyObj)
            }
        }
        policies.clear()
        mix = null
        registered = false
    }

    // ------------------------------------------------------------------ reflection

    /**
     * Builds a mixing rule.
     *
     * @param matchTarget RULE_MATCH_ATTRIBUTE_USAGE or RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET
     * @param value the matching usage or capture preset
     */
    private fun buildRule(matchTarget: Int, value: Int): Any? = runCatching {
        val attributes = if (matchTarget == RULE_MATCH_ATTRIBUTE_USAGE) {
            AudioAttributes.Builder().setUsage(value).build()
        } else {
            buildCapturePresetAttributes(value)
        } ?: return null

        val builderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val builder = builderClass.getDeclaredConstructor().newInstance()
        builderClass.getDeclaredMethod(
            "addRule",
            AudioAttributes::class.java,
            Int::class.javaPrimitiveType
        ).invoke(builder, attributes, matchTarget)
        // build() 在 Builder 上，AudioMixingRule 这个类本身没有 build() 方法。
        // （之前错调 ruleClass.getDeclaredMethod("build")，ART 会报
        //  "NoSuchMethodError: android.media.audiopolicy.AudioMixingRule.build []"）
        builderClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("mixing rule failure: ${describe(it)}") }.getOrNull()

    /** `AudioAttributes.Builder.setCapturePreset` is a hidden API. */
    private fun buildCapturePresetAttributes(preset: Int): AudioAttributes? = runCatching {
        val builder = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java
            .getDeclaredMethod("setCapturePreset", Int::class.javaPrimitiveType)
            .invoke(builder, preset)
        builder.build()
    }.onFailure { log("setCapturePreset unavailable: ${describe(it)}") }.getOrNull()

    /**
     * Builds the mix.
     *
     * Key points:
     * - **no device**: AOSP's own `AudioPlaybackCaptureConfiguration` does the same
     *   (`setRouteFlags(LOOP_BACK | RENDER)` and nothing else). AOSP then derives
     *   the device from the rule type: USAGE rule -> OUT_REMOTE_SUBMIX,
     *   CAPTURE_PRESET rule -> IN_REMOTE_SUBMIX (an input device others can select).
     * - route flags **must** be `LOOP_BACK | RENDER` (0x3), otherwise the server asks
     *   for MODIFY_AUDIO_ROUTING and rejects a normal install.
     */
    private fun buildMix(rule: Any, sampleRate: Int): Any? = runCatching {
        val builderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val builder = builderClass.getDeclaredConstructor(rule.javaClass).newInstance(rule)

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            // AOSP notes the framework assumes output channel masks in AudioMixes.
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        builderClass.getDeclaredMethod("setFormat", AudioFormat::class.java).invoke(builder, format)

        builderClass.getDeclaredMethod("setRouteFlags", Int::class.javaPrimitiveType)
            .invoke(builder, ROUTE_FLAG_LOOP_BACK_RENDER)
        // build() 同样在 Builder 上，AudioMix 本身没有 build()。
        builderClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("mix failure: ${describe(it)}") }.getOrNull()

    /** AOSP: `AudioPolicy.Builder(Context)` + `addMix(AudioMix)` + `setMediaProjection(...)`. */
    private fun buildPolicy(mixObj: Any, projection: MediaProjection): Any? = runCatching {
        val builderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        val builder = try {
            builderClass.getDeclaredConstructor(Context::class.java).newInstance(context)
        } catch (e: Exception) {
            log("AudioPolicy.Builder(Context) unavailable: ${describe(e)}, trying the no-arg constructor")
            builderClass.getDeclaredConstructor().newInstance()
        }

        var mixed = false
        runCatching {
            builderClass.getDeclaredMethod("addMix", mixObj.javaClass).invoke(builder, mixObj)
            mixed = true
        }.onFailure { log("addMix unavailable: ${describe(it)}") }
        if (!mixed) {
            runCatching {
                builderClass.getDeclaredMethod("setMixes", List::class.java)
                    .invoke(builder, listOf(mixObj))
                mixed = true
            }.onFailure { log("setMixes unavailable: ${describe(it)}") }
        }
        if (!mixed) {
            log("AudioPolicy.Builder has no way to add a mix")
            return null
        }

        // The projection token is the only way to skip MODIFY_AUDIO_ROUTING.
        val projectionAttached = attachProjection(builder, projection)
        log(if (projectionAttached) "policy carries the projection token" else "policy has no projection token")

        // build() 同样在 Builder 上，AudioPolicy 本身没有 build()。
        builderClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("policy failure: ${describe(it)}") }.getOrNull()

    /**
     * Attaches the MediaProjection token to the policy.
     *
     * AOSP's signature is `setMediaProjection(MediaProjection)`, but:
     * - the parameter type differs between ROMs (some take `IMediaProjection`),
     * - on some ROMs the exact lookup by signature throws NoSuchMethodException
     *   (ART blocks the lookup for hidden APIs on strict target SDKs).
     *
     * So: look the method up **by name**, then adapt the argument to whatever
     * parameter type it actually declares. If that still fails, try attaching the
     * token to the AudioPolicyConfig afterwards.
     */
    private fun attachProjection(builder: Any, projection: MediaProjection): Boolean {
        val builderClass = builder.javaClass

        val method = runCatching {
            builderClass.getDeclaredMethod("setMediaProjection", MediaProjection::class.java)
        }.getOrNull() ?: runCatching {
            builderClass.declaredMethods.firstOrNull { it.name == "setMediaProjection" }
        }.getOrNull()

        if (method == null) {
            log("AudioPolicy\$Builder has no setMediaProjection on this ROM (reflection lookup blocked?)")
            return false
        }

        val paramType = method.parameterTypes.firstOrNull()
        val argument: Any? = when {
            paramType == null -> null
            paramType.isInstance(projection) -> projection
            else -> runCatching {
                projection.javaClass.getDeclaredMethod("getProjection").invoke(projection)
            }.getOrNull()
        }
        if (argument == null) {
            log("cannot build the argument for setMediaProjection (parameter type: ${paramType?.name})")
            return false
        }

        return runCatching {
            method.isAccessible = true
            method.invoke(builder, argument)
            true
        }.getOrElse {
            log("setMediaProjection invocation failed: ${describe(it)}")
            false
        }
    }

    /**
     * Fallback: attach the token to the AudioPolicyConfig after build().
     *
     * `AudioPolicyConfig` carries the projection to the server, so if the Builder
     * method is unreachable this is the second door in.
     */
    private fun attachProjectionToConfig(policyObj: Any, projection: MediaProjection): Boolean {
        val config = runCatching {
            policyObj.javaClass.getDeclaredMethod("getConfig").invoke(policyObj)
        }.getOrNull() ?: return false
        val token = runCatching {
            projection.javaClass.getDeclaredMethod("getProjection").invoke(projection)
        }.getOrNull() ?: return false
        return runCatching {
            val method = config.javaClass.declaredMethods.firstOrNull {
                it.name == "setMediaProjection" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].isInstance(token)
            }
            if (method == null) {
                log("AudioPolicyConfig has no usable setMediaProjection on this ROM")
                return false
            }
            method.isAccessible = true
            method.invoke(config, token)
            true
        }.getOrElse {
            log("AudioPolicyConfig.setMediaProjection failed: ${describe(it)}")
            false
        }
    }

    /**
     * Registers the policy.
     *
     * Route A: `AudioManager.registerAudioPolicy` (hidden API, the client supplies the callback).
     * Route B: talk to `IAudioService` directly and hand the projection token to the
     * server ourselves (what the reference implementation does; on some ROMs it gets
     * further than route A).
     */
    private fun registerPolicy(policyObj: Any, projection: MediaProjection): Registration {
        val notes = mutableListOf<String>()
        var done = false

        // 路线 B 优先：直连 IAudioService，自己把投影令牌递给服务端。
        // 它不依赖 AudioPolicy.Builder.setMediaProjection（那方法在这台 ROM 上反射不到），
        // 所以这是唯一还能注册成功的路。
        val viaService = registerViaAudioService(policyObj, projection)
        notes += "路线B(IAudioService)：${viaService.note}"
        done = viaService.ok

        // 路线 B 不行再试路线 A（AudioManager 自己带回调，但要求 Builder 上挂了投影令牌）。
        if (!done) {
            if (attachProjectionToConfig(policyObj, projection)) {
                notes += "投影令牌已挂到 AudioPolicyConfig"
            }
            val viaManager = runCatching {
                val method = AudioManager::class.java
                    .getDeclaredMethod("registerAudioPolicy", policyObj.javaClass)
                method.isAccessible = true
                // AudioManager.registerAudioPolicy 返回 int：0 = 成功，-1 = 失败
                (method.invoke(audioManager, policyObj) as? Int) ?: -1
            }
            viaManager.onSuccess { id ->
                if (id >= 0) {
                    done = true
                    notes += "路线A(AudioManager)=$id"
                } else {
                    notes += "路线A(AudioManager) 失败（-1：多半是缺 MODIFY_AUDIO_ROUTING）"
                }
            }.onFailure { notes += "路线A 异常：${describe(it)}" }
        }

        return Registration(notes.joinToString(" | "), done)
    }

    /** 注册结果：日志 + 是否真的成功。 */
    private data class Registration(val note: String, val ok: Boolean)

    /**
     * Route B: talk to IAudioService directly and pass the projection token to the server.
     *
     * `IAudioService.registerAudioPolicy(AudioPolicyConfig, IAudioPolicyCallback,
     *  boolean hasFocus, boolean isFocus, boolean isTest, boolean isVolume, IProjection)`
     */
    private fun registerViaAudioService(policyObj: Any, projection: MediaProjection): ServiceResult {
        val notes = mutableListOf<String>()
        try {
            val service = audioService() ?: return ServiceResult("拿不到 audio 服务", false)
            notes += "IAudioService 已连接"

            val config = invoke(policyObj, "getConfig")
                ?: return ServiceResult("取不到 AudioPolicyConfig（${notes.joinToString("，")}）", false)
            val cb = invoke(policyObj, "cb")
                ?: return ServiceResult("取不到 IAudioPolicyCallback（${notes.joinToString("，")}）", false)
            val hasFocus = invoke(policyObj, "hasFocusListener") as? Boolean ?: false
            val isFocus = invoke(policyObj, "isFocusPolicy") as? Boolean ?: false
            val isTest = invoke(policyObj, "isTestFocusPolicy") as? Boolean ?: false
            val isVolume = invoke(policyObj, "isVolumeController") as? Boolean ?: false

            // 关键：令牌**直接递给服务端**。服务端 AudioService.registerAudioPolicy(...
            // IProjection projection) 只看这个参数，跟 AudioPolicy.Builder 上有没有
            // setMediaProjection 无关 —— 那个方法在这台 ROM 上反射不到也没关系。
            val token = projectionToken(projection)
                ?: return ServiceResult("取不到 IMediaProjection 令牌（${notes.joinToString("，")}）", false)
            notes += "投影令牌已取到"

            val register = service.javaClass.methods.firstOrNull {
                it.name == "registerAudioPolicy" && it.parameterTypes.size == 7
            } ?: return ServiceResult("IAudioService 没有 7 参 registerAudioPolicy（${notes.joinToString("，")}）", false)

            val result = register.invoke(service, config, cb, hasFocus, isFocus, isTest, isVolume, token)
            val regId = result?.toString()
            notes += "服务端返回 regId=$regId"

            if (regId.isNullOrBlank() || regId == "null") {
                return ServiceResult("服务端拒绝了注册（${notes.joinToString("，")}）", false)
            }

            // 关键：必须把 regId 写回 AudioPolicy。不写的话 mStatus 停在 UNREGISTERED，
            // AudioPolicy.policyReadyToUse() 为 false，createAudioTrackSource() 一定返回 null，
            // 注入轨永远拿不到 —— 这正是上一版 injectTrack=missing 的原因。
            val applied = runCatching {
                val method = policyObj.javaClass.declaredMethods.firstOrNull {
                    it.name == "setRegistration" && it.parameterTypes.size == 1 &&
                        it.parameterTypes[0] == String::class.java
                } ?: policyObj.javaClass.getDeclaredMethod("setRegistration", String::class.java)
                method.isAccessible = true
                method.invoke(policyObj, regId)
                true
            }.getOrElse {
                notes += "setRegistration 失败：${describe(it)}"
                false
            }
            notes += if (applied) "regId 已写回 AudioPolicy" else "regId 没写回 AudioPolicy（注入轨可能拿不到）"

            return ServiceResult(notes.joinToString("，"), applied)
        } catch (e: Throwable) {
            return ServiceResult("失败：${describe(e)}（${notes.joinToString("，")}）", false)
        }
    }

    /** 路线 B 的结果。 */
    private data class ServiceResult(val note: String, val ok: Boolean)

    /** 按名字调用一个无参方法，取不到就返回 null。 */
    private fun invoke(target: Any, name: String): Any? {
        val method = runCatching { target.javaClass.getDeclaredMethod(name) }.getOrNull()
            ?: target.javaClass.declaredMethods.firstOrNull {
                it.name == name && it.parameterTypes.isEmpty()
            }
            ?: return null
        return runCatching {
            method.isAccessible = true
            method.invoke(target)
        }.getOrNull()
    }

    /**
    * 取 MediaProjection 底层的 IMediaProjection 令牌。
    *
    * 三条路：① getProjection() 方法；② 按名字扫 declaredMethods；
    * ③ 直接读 mProjection 字段（字段不受方法级的隐藏 API 限制）。
    */
    private fun projectionToken(projection: MediaProjection): Any? {
        val method = runCatching { projection.javaClass.getDeclaredMethod("getProjection") }.getOrNull()
            ?: projection.javaClass.declaredMethods.firstOrNull { it.name == "getProjection" }
            ?: projection.javaClass.methods.firstOrNull { it.name == "getProjection" }
        if (method != null) {
            val value = runCatching {
                method.isAccessible = true
                method.invoke(projection)
            }.getOrNull()
            if (value != null) return value
            log("MediaProjection.getProjection() 调用失败，改读 mProjection 字段")
        }
        return runCatching {
            val field = MediaProjection::class.java.getDeclaredField("mProjection")
            field.isAccessible = true
            field.get(projection)
        }.getOrElse {
            log("取 IMediaProjection 令牌全失败：${describe(it)}")
            null
        }
    }

    /** Grabs the IAudioService proxy. */
    private fun audioService(): Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getDeclaredMethod("getService", String::class.java)
            .invoke(null, "audio") as IBinder
        val stub = Class.forName("android.media.IAudioService\$Stub")
        stub.getDeclaredMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }.onFailure { log("cannot reach IAudioService: ${describe(it)}") }.getOrNull()

    /** AudioTrack that injects audio into the mix. */
    private fun createTrackSource(policyObj: Any, mixObj: Any): AudioTrack? = runCatching {
        val method = policyObj.javaClass.getDeclaredMethod("createAudioTrackSource", mixObj.javaClass)
        method.isAccessible = true
        val track = method.invoke(policyObj, mixObj) as? AudioTrack
        // 注入轨必须先 play()，否则写进去的数据不会真的进混音。
        runCatching { track?.play() }
        track
    }.onFailure { log("cannot create the mix injection track: ${describe(it)}") }.getOrNull()

    /** AudioRecord that captures what flows through the mix. */
    private fun createRecordSink(policyObj: Any, mixObj: Any): AudioRecord? = runCatching {
        val method = policyObj.javaClass.getDeclaredMethod("createAudioRecordSink", mixObj.javaClass)
        method.isAccessible = true
        method.invoke(policyObj, mixObj) as? AudioRecord
    }.onFailure { log("cannot create the mix listener track: ${describe(it)}") }.getOrNull()

    /** Ids of every input-type REMOTE_SUBMIX in the system. */
    private fun inputSubmixIds(): Set<Int> = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
            .map { it.id }
            .toSet()
    }.getOrDefault(emptySet())

    /** Finds the input-type REMOTE_SUBMIX in the system device list. */
    fun findSubmix(): AudioDeviceInfo? = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
    }.getOrNull()

    private fun fail(reason: String): Result {
        log("virtual sound card registration failed: $reason")
        return Result(false, 0, "", reason)
    }

    /** Flattens the exception chain into one line so the log stays readable. */
    private fun describe(e: Throwable?): String {
        var current = e
        var text = e?.message.orEmpty()
        var depth = 0
        while (current != null && depth < 5) {
            if (!current.message.isNullOrBlank()) text = current.message!!
            current = current.cause
            depth++
        }
        return "${e?.javaClass?.simpleName ?: "?"}: $text".trim()
    }
}
