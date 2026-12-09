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
import java.lang.reflect.Method

/**
 * Registers a real virtual sound card (REMOTE_SUBMIX) with the system, so other apps
 * can pick it up as their microphone.
 *
 * ## 链路
 *
 * ```
 * 外接麦克风 → V2 处理 → 注入轨(USAGE_VIRTUAL_SOURCE + addr=<regId>)
 *           → MIX_TYPE_RECORDERS 混音 → 顶替所有 VOICE_COMMUNICATION 采集者的音源 → 平台
 * ```
 *
 * ## AOSP 依据
 *
 * 1. 规则用 `RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET`（VOICE_COMMUNICATION=7）时，
 *    `AudioMixingRule.getTargetMixType()` 返回 `MIX_TYPE_RECORDERS`，AOSP 对它的定义是
 *    **injector**：*"Injects an audio signal into the framework to replace a recording source"*。
 * 2. `AudioMix.Builder.build()` 的校验（AOSP 12）：**不要** `setDevice(...)`，
 *    路由标志只用 `ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER`（0x3）。
 *    服务端 `AudioService.isPolicyRegisterAllowed()` 只给 RENDER|LOOPBACK 的混音
 *    免 `MODIFY_AUDIO_ROUTING`（用录屏授权令牌代替）。
 * 3. 令牌是 `registerAudioPolicy` 的**第 7 个参数**（IMediaProjection），
 *    服务端只看这个参数 —— 跟 `AudioPolicy.Builder.setMediaProjection` 无关。
 * 4. 注入轨可以**自己造**：`AudioPolicy.addressForTag(mix)` 就是 `"addr=" + regId`，
 *    所以 `AudioTrack(USAGE_VIRTUAL_SOURCE + 标签"addr=<regId>")` 就等价于
 *    `AudioPolicy.createAudioTrackSource(mix)`，而且**全是公开 API**。
 *
 * ## 为什么大量用「读私有字段」
 *
 * 这台 ROM（Android 12 / HarmonyOS）上 `AudioPolicy.getConfig()`、
 * `AudioPolicy.Builder.setMediaProjection()` 这些 `android.media.audiopolicy` 的方法
 * 在 ART 的隐藏 API 检查里被拦（连 `getDeclaredMethod` 都找不到），
 * 但**私有字段**通常不在限制名单里。所以 config / 回调 / 令牌都改从字段拿。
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

        /** AudioMix.ROUTE_FLAG_LOOP_BACK | AudioMix.ROUTE_FLAG_RENDER */
        private const val ROUTE_FLAG_LOOP_BACK_RENDER = 0x3

        /** AudioAttributes.CAPTURE_PRESET_VOICE_COMMUNICATION = 7 */
        private const val CAPTURE_PRESET_VOICE_COMMUNICATION = 7

        /** AudioAttributes.USAGE_MEDIA */
        private const val USAGE_MEDIA = 2

        /** AudioAttributes.USAGE_VIRTUAL_SOURCE（不是公开 SDK 常量，但 setUsage 接受） */
        private const val USAGE_VIRTUAL_SOURCE = 15
    }

    data class Result(
        val registered: Boolean,
        val deviceId: Int,
        val deviceAddress: String,
        val detail: String
    )

    /** Registered policies (players + recorders), so both can be released. */
    private val policies = mutableListOf<Any>()

    private var registered = false
    private var deviceId = 0
    private var deviceAddress = ""

    /**
    * The injector track: writing PCM into it replaces the recording source of every
    * app that captures with VOICE_COMMUNICATION.
    */
    var submixTrack: AudioTrack? = null
        private set

    /** Records what flows through the players mix, for the carrier self-test. */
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
        this.sampleRate = sampleRate

        val exemption = HiddenApiExemption.ensure(log)
        if (!exemption.ok) {
            log("没有隐藏 API 豁免也不一定失败：audiopolicy 属于灰名单，正常反射调用即可")
        }

        // 先把「这台 ROM 上哪些成员还能反射到」打印出来，避免再盲猜。
        HiddenApiProbe.dump(log)

        // ── 1) 注入器混音（最关键的一条）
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

        val reg = registerPolicy(recordersPolicy, recordersMix, projection)
        log("注入器（recorders 混音）注册：${reg.note}")
        if (!reg.ok) {
            return fail("注入器（recorders 混音）注册失败：${reg.note}")
        }

        // ── 2) 自己造注入轨（AOSP 的 addressForTag = "addr=" + regId）
        submixTrack = createInjectorTrack(mixFormat, reg.regId)
        if (submixTrack == null) {
            return fail("注入轨创建失败（注册本身是成功的）")
        }

        // ── 3) 可选：players 混音，只用来录 submix 做载波自检
        runCatching {
            val players = buildRule(RULE_MATCH_ATTRIBUTE_USAGE, USAGE_MEDIA)
            if (players == null) return@runCatching
            val playersMix = buildMix(players, sampleRate) ?: return@runCatching
            val playersPolicy = buildPolicy(playersMix, projection) ?: return@runCatching
            policies += playersPolicy
            val playersReg = registerPolicy(playersPolicy, playersMix, projection)
            log("players 混音（USAGE_MEDIA，仅用于监听）注册：${playersReg.note}")
            if (playersReg.ok) {
                captureSink = createRecordSink(playersPolicy, playersMix)
            }
        }.onFailure { log("players 混音（可选）失败：${describe(it)}") }

        // ── 4) 只认「注册之后新出现的」输入型 REMOTE_SUBMIX
        val after = inputSubmixIds()
        val created = after - before
        val device = created.firstOrNull()?.let { id ->
            runCatching {
                audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == id }
            }.getOrNull()
        }

        if (device == null) {
            log("注册成功但设备列表里没出现新的输入型 REMOTE_SUBMIX（现有的 id=${before.joinToString(",")} 是 MediaProjection 自己的回放采集设备）")
        } else {
            deviceId = device.id
            deviceAddress = device.address?.toString().orEmpty()
        }
        registered = true
        log(
            "虚拟声卡就绪：设备 id=$deviceId 地址=$deviceAddress " +
                "注入轨=${if (submixTrack != null) "已绑定" else "未绑定"} " +
                "监听轨=${if (captureSink != null) "已绑定" else "未绑定"}"
        )
        return Result(true, deviceId, deviceAddress, if (device != null) "注册成功" else "已注册但设备未出现")
    }

    /** Writes PCM into the virtual sound card (the injector). */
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
        registered = false
    }

    // ------------------------------------------------------------------ 反射实现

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
        // build() 在 Builder 上，AudioMixingRule 本身没有 build() 方法。
        builderClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("mixing rule failure: ${describe(it)}") }.getOrNull()

    /** `AudioAttributes.Builder.setCapturePreset` is a hidden API. */
    private fun buildCapturePresetAttributes(preset: Int): AudioAttributes? = runCatching {
        val builder = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java
            .getDeclaredMethod("setCapturePreset", Int::class.javaPrimitiveType)
            .invoke(builder, preset)
        builder.build()
    }.onFailure { log("setCapturePreset 不可用：${describe(it)}") }.getOrNull()

    /**
    * Builds the mix. No device, and route flags LOOP_BACK|RENDER only.
    */
    private fun buildMix(rule: Any, sampleRate: Int): Any? = runCatching {
        val builderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val builder = builderClass.getDeclaredConstructor(rule.javaClass).newInstance(rule)

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        builderClass.getDeclaredMethod("setFormat", AudioFormat::class.java).invoke(builder, format)

        builderClass.getDeclaredMethod("setRouteFlags", Int::class.javaPrimitiveType)
            .invoke(builder, ROUTE_FLAG_LOOP_BACK_RENDER)
        builderClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("mix failure: ${describe(it)}") }.getOrNull()

    /** AOSP: `AudioPolicy.Builder(Context)` + `addMix(AudioMix)` + `build()`. */
    private fun buildPolicy(mixObj: Any, projection: MediaProjection): Any? = runCatching {
        val builderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        val builder = try {
            builderClass.getDeclaredConstructor(Context::class.java).newInstance(context)
        } catch (e: Exception) {
            log("AudioPolicy.Builder(Context) 不可用：${describe(e)}，改试无参构造")
            builderClass.getDeclaredConstructor().newInstance()
        }

        var mixed = false
        runCatching {
            builderClass.getDeclaredMethod("addMix", mixObj.javaClass).invoke(builder, mixObj)
            mixed = true
        }.onFailure { log("addMix 不可用：${describe(it)}") }
        if (!mixed) {
            runCatching {
                builderClass.getDeclaredMethod("setMixes", List::class.java)
                    .invoke(builder, listOf(mixObj))
                mixed = true
            }.onFailure { log("setMixes 不可用：${describe(it)}") }
        }
        if (!mixed) {
            log("AudioPolicy.Builder 找不到加混音的方法")
            return null
        }

        // 投影令牌：挂不上也没关系，registerAudioPolicy 的第 7 个参数才是服务端认的。
        val attached = attachProjection(builder, projection)
        log(if (attached) "Builder 上挂到了投影令牌" else "Builder 上没挂到投影令牌（改走 registerAudioPolicy 的令牌参数）")

        builderClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("policy failure: ${describe(it)}") }.getOrNull()

    /**
    * Tries to attach the projection to the Builder. On this ROM the method is hidden
    * away, so it usually fails -- and that is fine, see [registerPolicy].
    */
    private fun attachProjection(builder: Any, projection: MediaProjection): Boolean {
        val builderClass = builder.javaClass
        val method = runCatching {
            builderClass.getDeclaredMethod("setMediaProjection", MediaProjection::class.java)
        }.getOrNull() ?: runCatching {
            builderClass.declaredMethods.firstOrNull { it.name == "setMediaProjection" }
        }.getOrNull() ?: return false
        val paramType = method.parameterTypes.firstOrNull()
        val argument: Any? = when {
            paramType == null -> null
            paramType.isInstance(projection) -> projection
            else -> runCatching {
                projection.javaClass.getDeclaredMethod("getProjection").invoke(projection)
            }.getOrNull()
        } ?: return false
        return runCatching {
            method.isAccessible = true
            method.invoke(builder, argument)
            true
        }.getOrElse { false }
    }

    // --------------------------------------------------------------- 注册

    private data class Registration(val note: String, val ok: Boolean, val regId: String)

    /**
    * Registers the policy and returns the server-assigned registration id.
    *
    * Two routes:
    * - route B (first): talk to `IAudioService` directly and hand the projection token
    *   over as the 7th argument -- the server checks **that** argument, so we do not
    *   need the Builder method that is hidden away on this ROM;
    * - route A (fallback): `AudioManager.registerAudioPolicy(policy)`, which needs the
    *   token to be on the policy object (we write it into the private field).
    */
    private fun registerPolicy(policyObj: Any, mixObj: Any, projection: MediaProjection): Registration {
        val notes = mutableListOf<String>()

        val config = readField(policyObj, "mConfig")
            ?: invokeMethod(policyObj, "getConfig")
            ?: newPolicyConfig(mixObj)
        val cb = readField(policyObj, "mPolicyCb") ?: invokeMethod(policyObj, "cb")
        val token = projectionToken(projection)
        notes += "config=${if (config != null) "有了" else "没有"} 回调=${if (cb != null) "有了" else "没有"} 令牌=${if (token != null) "有了" else "没有"}"

        // 路线 B：直连 IAudioService
        if (config != null && cb != null && token != null) {
            val service = audioService()
            if (service != null) {
                val register = findServiceMethod(service, "registerAudioPolicy", 7)
                if (register != null) {
                    val outcome = runCatching {
                        register.invoke(service, config, cb, false, false, false, false, token)
                    }
                    outcome.onSuccess { value ->
                        val regId = value?.toString().orEmpty()
                        if (regId.isNotBlank() && regId != "null") {
                            notes += "路线B 成功 regId=$regId"
                            writeField(policyObj, "mRegistrationId", regId)
                            return Registration(notes.joinToString("，"), true, regId)
                        }
                        notes += "路线B 服务端拒绝（regId=$regId）"
                    }.onFailure { notes += "路线B 异常：${describe(it)}" }
                } else {
                    notes += "IAudioService 上找不到 7 参 registerAudioPolicy"
                }
            } else {
                notes += "拿不到 audio 服务"
            }
        }

        // 路线 A：AudioManager（需要把令牌塞进 policy 的私有字段）
        if (writeField(policyObj, "mProjection", projection)) {
            notes += "令牌已写进 policy 的 mProjection 字段"
        }
        runCatching {
            val method = AudioManager::class.java
                .getDeclaredMethod("registerAudioPolicy", policyObj.javaClass)
            method.isAccessible = true
            (method.invoke(audioManager, policyObj) as? Int) ?: -1
        }.onSuccess { id ->
            if (id >= 0) {
                notes += "路线A 成功"
                return Registration(notes.joinToString("，"), true, "")
            }
            notes += "路线A 失败（-1：多半是缺 MODIFY_AUDIO_ROUTING）"
        }.onFailure { notes += "路线A 异常：${describe(it)}" }

        return Registration(notes.joinToString("，"), false, "")
    }

    /**
    * Builds the injector track with **public API only**.
    *
    * AOSP `AudioPolicy.createAudioTrackSource(mix)` does exactly this:
    * `USAGE_VIRTUAL_SOURCE` + the tag `"addr=" + regId`, on the mix format.
    */
    @Suppress("DEPRECATION")
    private fun createInjectorTrack(format: AudioFormat, regId: String): AudioTrack? = try {
        val builder = AudioAttributes.Builder()
        // AudioAttributes.USAGE_VIRTUAL_SOURCE 不是公开 SDK 常量，但 setUsage 接受这个值。
        builder.setUsage(USAGE_VIRTUAL_SOURCE)
        // 标签 "addr=<regId>"：AOSP 的 addressForTag(mix) 就是这个格式 ——
        // 服务端靠它认出「这条 AudioTrack 是哪个策略的注入轨」。
        // addTag 是 @UnsupportedAppUsage（灰名单），反射可以调（和 setCapturePreset 同类）。
        runCatching {
            val addTag = AudioAttributes.Builder::class.java
                .getDeclaredMethod("addTag", String::class.java)
            addTag.isAccessible = true
            addTag.invoke(builder, "addr=$regId")
        }.onFailure { log("给 AudioAttributes 加标签失败：${describe(it)}") }
        val attributes = builder.build()
        val min = AudioTrack.getMinBufferSize(format.sampleRate, format.channelMask, format.encoding)
            .let { if (it <= 0) format.sampleRate * 4 else it }
        val track = AudioTrack(
            attributes,
            format,
            min,
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        track.play()
        track
    } catch (e: Throwable) {
        log("创建注入轨失败：${describe(e)}")
        null
    }

    /** The mix format we used (stereo 48k PCM16). */
    private val mixFormat: AudioFormat
        get() = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

    private var sampleRate = 48000

    /** AudioRecord that captures what flows through the players mix. */
    private fun createRecordSink(policyObj: Any, mixObj: Any): AudioRecord? = runCatching {
        val method = policyObj.javaClass.declaredMethods.firstOrNull {
            it.name == "createAudioRecordSink" && it.parameterTypes.size == 1
        }
        if (method == null) {
            log("AudioPolicy.createAudioRecordSink 不可用（隐藏 API 被拦），载波自检改用系统内录")
            return null
        }
        method.isAccessible = true
        method.invoke(policyObj, mixObj) as? AudioRecord
    }.getOrNull()

    /** Grabs the IAudioService proxy. */
    private fun audioService(): Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getDeclaredMethod("getService", String::class.java)
            .invoke(null, "audio") as IBinder
        val stub = Class.forName("android.media.IAudioService\$Stub")
        stub.getDeclaredMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }.onFailure { log("拿 IAudioService 失败：${describe(it)}") }.getOrNull()

    /**
    * Finds an IAudioService method.
    *
    * The proxy class and the interface can both hide their methods from reflection on
    * some ROMs, so we look in both places and also accept a different arity.
    */
    private fun findServiceMethod(service: Any, name: String, arity: Int): Method? {
        val found = mutableListOf<Method>()
        runCatching {
            found += service.javaClass.methods.filter { it.name == name && it.parameterTypes.size == arity }
        }.getOrNull()
        runCatching {
            val iface = Class.forName("android.media.IAudioService")
            found += iface.methods.filter { it.name == name && it.parameterTypes.size == arity }
        }.getOrNull()
        return found.firstOrNull()
    }

    /**
    * The IMediaProjection token, taken from the private field (method lookups are
    * blocked on this ROM, field reads usually are not).
    */
    private fun projectionToken(projection: MediaProjection): Any? {
        readField(projection, "mProjection")?.let { return it }
        val method = runCatching {
            projection.javaClass.getDeclaredMethod("getProjection")
        }.getOrElse {
            log("MediaProjection.getProjection 查找失败：${describe(it)}")
            null
        } ?: projection.javaClass.declaredMethods.firstOrNull { it.name == "getProjection" }
        return runCatching {
            method?.isAccessible = true
            method?.invoke(projection)
        }.onFailure { log("调用 MediaProjection.getProjection 失败：${describe(it)}") }
            .getOrNull()
    }

    /** Reads a private field (the hidden-API rules bite much less often on fields). */
    private fun readField(target: Any, name: String): Any? {
        val field = findField(target, name)
        if (field == null) {
            log("字段 ${target.javaClass.simpleName}.$name 在 declaredFields 里查不到")
            return null
        }
        return runCatching {
            field.isAccessible = true
            field.get(target)
        }.onFailure { log("读字段 ${target.javaClass.simpleName}.$name 失败：${describe(it)}") }
            .getOrNull()
    }

    /** Calls a no-argument method by name, logging the original exception. */
    private fun invokeMethod(target: Any, name: String): Any? {
        val method = runCatching { target.javaClass.getDeclaredMethod(name) }.getOrElse {
            log("方法 ${target.javaClass.simpleName}.$name 查找失败：${describe(it)}")
            null
        } ?: runCatching {
            target.javaClass.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
        }.getOrNull() ?: return null
        return runCatching {
            method.isAccessible = true
            method.invoke(target)
        }.onFailure { log("调用 ${target.javaClass.simpleName}.$name 失败：${describe(it)}") }
            .getOrNull()
    }

    /** Writes a private field (used to hand the projection token to AudioManager). */
    private fun writeField(target: Any, name: String, value: Any?): Boolean {
        val field = findField(target, name) ?: return false
        return runCatching {
            field.isAccessible = true
            field.set(target, value)
            true
        }.getOrElse { false }
    }

    private fun findField(target: Any, name: String): java.lang.reflect.Field? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null) {
            val current = clazz
            val field = runCatching {
                current.declaredFields.firstOrNull { it.name == name }
            }.getOrNull()
            if (field != null) return field
            clazz = current.superclass
        }
        return null
    }

    /** Falls back to constructing an AudioPolicyConfig ourselves. */
    private fun newPolicyConfig(mixObj: Any): Any? = runCatching {
        val clazz = Class.forName("android.media.audiopolicy.AudioPolicyConfig")
        val ctor = clazz.declaredConstructors.firstOrNull { c ->
            c.parameterTypes.size == 1 && c.parameterTypes[0].isAssignableFrom(ArrayList::class.java)
        } ?: clazz.declaredConstructors.firstOrNull { it.parameterTypes.size == 1 } ?: return null
        ctor.isAccessible = true
        ctor.newInstance(arrayListOf(mixObj))
    }.onFailure { log("造 AudioPolicyConfig 失败：${describe(it)}") }.getOrNull()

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
        log("虚拟声卡注册失败：$reason")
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