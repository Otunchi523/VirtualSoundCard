package com.vsoundcard.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.IBinder
import android.util.Log

/**
 * 向系统注册一块**真正的虚拟声卡**（REMOTE_SUBMIX），让别的 App 能把它当麦克风选。
 *
 * 机制（AOSP `media/java/android/media/audiopolicy/`）：
 *
 * 1. `AudioMixingRule` 用 `RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET` 规则时，
 *    `AudioMixingRule.getTargetMixType()` 返回 `MIX_TYPE_RECORDERS`，
 *    系统把这条混音认领成 **IN_REMOTE_SUBMIX**（输入设备）。
 *    用 `RULE_MATCH_ATTRIBUTE_USAGE` 只会得到输出设备。
 * 2. `AudioMix` 的路由标志必须是 `ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER`（0x3），
 *    且带 RENDER 时必须 `setDevice(...)`（否则 build() 抛异常）。
 * 3. `AudioPolicy.Builder(Context).addMix(mix).setMediaProjection(projection).build()`
 *    —— AOSP 原文：*A MediaProjection that can project audio allows to register an
 *    audio policy LOOPBACK|RENDER without the MODIFY_AUDIO_ROUTING permission*。
 *    也就是说**普通安装 + 录屏授权**就能注册，不需要平台签名。
 * 4. `AudioPolicy.createAudioTrackSource(mix)` 返回绑定该混音的 AudioTrack，
 *    往里写 PCM，音频就进入虚拟声卡；别的 App 打开这个 IN_REMOTE_SUBMIX 输入设备
 *    采到的就是我们的音频。
 *
 * 这些类都在 `android.media.audiopolicy`（非 SDK），必须走反射 +
 * `VMRuntime.setHiddenApiExemptions` 豁免。
 */
@SuppressLint("BlockedPrivateApi")
class VirtualDeviceRegistrar(
    private val context: Context,
    private val audioManager: AudioManager,
    private val log: (String) -> Unit
) {

    companion object {
        private const val TAG = "VirtualDevice"

        /** AudioMixingRule.RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 0x1 shl 1 */
        private const val RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 0x2

        /** AudioMix.ROUTE_FLAG_RENDER = 0x1 */
        private const val ROUTE_FLAG_RENDER = 0x1

        /** AudioMix.ROUTE_FLAG_LOOP_BACK = 0x1 shl 1 */
        private const val ROUTE_FLAG_LOOP_BACK = 0x2

        private const val ROUTE_FLAG_LOOP_BACK_RENDER = ROUTE_FLAG_LOOP_BACK or ROUTE_FLAG_RENDER

        /** AudioAttributes.CAPTURE_PRESET_VOICE_COMMUNICATION */
        private const val CAPTURE_PRESET_VOICE_COMMUNICATION = 7
    }

    data class Result(
        val registered: Boolean,
        val deviceId: Int,
        val deviceAddress: String,
        val detail: String
    )

    private var policy: Any? = null
    private var mix: Any? = null

    /** 绑定混音的音频轨，往里写 PCM 就等于把声音送进虚拟声卡。 */
    var submixTrack: AudioTrack? = null
        private set

    private var registered = false
    private var deviceId = 0
    private var deviceAddress = ""

    val isRegistered: Boolean get() = registered

    /**
     * 注册虚拟声卡。
     *
     * @param projection 已经拿到授权的 MediaProjection（用它代替 MODIFY_AUDIO_ROUTING）
     * @param sampleRate 与引擎一致的采样率
     * @param renderDevice RENDER 标志要求必须给一个设备，通常用内置扬声器
     */
    fun register(projection: MediaProjection, sampleRate: Int, renderDevice: AudioDeviceInfo?): Result {
        if (registered) return Result(true, deviceId, deviceAddress, "已注册")

        exemptHiddenApis()

        val rule = buildRule()
        if (rule == null) return fail("造混音规则失败（隐藏 API 不可用？）")

        val mixObj = buildMix(rule, sampleRate, renderDevice)
        if (mixObj == null) return fail("造混音失败")
        mix = mixObj

        val policyObj = buildPolicy(mixObj, projection)
        if (policyObj == null) return fail("造音频策略失败")
        policy = policyObj

        // build() 内部可能已经把混音挂进策略；先看设备有没有出现
        var device = findSubmix()
        if (device == null) {
            val regId = registerViaAudioManager(policyObj)
            log("路线A AudioManager.registerAudioPolicy 返回 $regId")
            device = findSubmix()
            if (device == null) {
                val regId2 = registerViaAudioService(policyObj, projection)
                log("路线B 直连 IAudioService.registerAudioPolicy 返回 $regId2")
                device = findSubmix()
            }
        }

        if (device == null) {
            return fail("注册调用没报错，但系统设备列表里没有出现 REMOTE_SUBMIX 输入设备")
        }

        submixTrack = createTrackSource(policyObj, mixObj)
        registered = true
        deviceId = device.id
        deviceAddress = device.address?.toString().orEmpty()
        log("虚拟声卡注册成功：id=${device.id} 地址=$deviceAddress 音轨=${if (submixTrack != null) "已绑定" else "未绑定"}")
        return Result(true, deviceId, deviceAddress, "注册成功")
    }

    /** 往虚拟声卡里写 PCM。 */
    fun feed(samples: ShortArray, count: Int) {
        val track = submixTrack ?: return
        runCatching { track.write(samples, 0, count, AudioTrack.WRITE_BLOCKING) }
    }

    fun release() {
        runCatching { submixTrack?.stop() }
        runCatching { submixTrack?.release() }
        submixTrack = null
        val policyObj = policy
        if (policyObj != null) {
            runCatching {
                val method = AudioManager::class.java
                    .getDeclaredMethod("unregisterAudioPolicy", policyObj.javaClass)
                method.isAccessible = true
                method.invoke(audioManager, policyObj)
            }
        }
        policy = null
        mix = null
        registered = false
    }

    // ------------------------------------------------------------------ 反射实现

    private fun exemptHiddenApis() {
        // VMRuntime 的取法在不同 ROM 上不一样：AOSP 里是 getRuntime()，
        // 有的 ROM 改成了 getInstance()。两条都试。
        val vmRuntime = Class.forName("dalvik.system.VMRuntime")
        var instance: Any? = null
        for (name in arrayOf("getRuntime", "getInstance")) {
            runCatching {
                val method = vmRuntime.getDeclaredMethod(name)
                method.isAccessible = true
                method.invoke(null)
            }.onSuccess {
                instance = it
                log("VMRuntime 实例获取方式：$name")
            }.onFailure {
                log("$name 取 VMRuntime 失败：${it.message}")
            }
            if (instance != null) break
        }
        if (instance == null) {
            log("隐藏 API 豁免失败：取不到 VMRuntime 实例")
            return
        }
        // setHiddenApiExemptions 有两个重载：Class... 与 String...。
        // 不同 ROM 只保留其中一个，而且 Kotlin 里没法写 Array<Class<*>>::class.java，
        // 所以运行时按参数类型去找重载。
        val classNames = arrayOf(
            "android.media.audiopolicy.AudioMix",
            "android.media.audiopolicy.AudioMixingRule",
            "android.media.audiopolicy.AudioPolicy",
            "android.media.audiopolicy.AudioPolicyConfig",
            "android.media.AudioAttributes\$Builder",
            "android.media.MediaProjection"
        )
        val classes = classNames.mapNotNull { name ->
            runCatching { Class.forName(name) }.getOrNull()
        }

        fun findOverload(component: Class<*>): java.lang.reflect.Method? = vmRuntime.methods.firstOrNull {
            it.name == "setHiddenApiExemptions" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0].isArray &&
                it.parameterTypes[0].componentType == component
        }

        val classOverload = findOverload(Class::class.java)
        if (classOverload != null) {
            runCatching {
                val array = java.lang.reflect.Array.newInstance(Class::class.java, classes.size)
                classes.forEachIndexed { index, item -> java.lang.reflect.Array.set(array, index, item) }
                classOverload.invoke(instance, array)
            }.onSuccess {
                log("隐藏 API 豁免已设置（Class... 重载，${classes.size} 个类）")
                return
            }.onFailure {
                log("Class... 重载的豁免失败：${it.message}")
            }
        }

        val stringOverload = findOverload(String::class.java)
        if (stringOverload != null) {
            runCatching {
                val array = java.lang.reflect.Array.newInstance(String::class.java, classNames.size)
                classNames.forEachIndexed { index, name ->
                    java.lang.reflect.Array.set(array, index, "L${name.replace('.', '/')};")
                }
                stringOverload.invoke(instance, array)
            }.onSuccess {
                log("隐藏 API 豁免已设置（String... 重载）")
                return
            }.onFailure {
                log("String... 重载的豁免也失败：${it.message}")
            }
        }

        log("隐藏 API 豁免失败：两个重载都不可用")
    }

    /** 用 CAPTURE_PRESET 规则造混音规则 —— 这是得到输入型 REMOTE_SUBMIX 的关键。 */
    private fun buildRule(): Any? = runCatching {
        val attributes = buildCapturePresetAttributes()
        if (attributes == null) {
            log("造采集预设 AudioAttributes 失败")
            return null
        }
        val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val builderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val builder = builderClass.getDeclaredConstructor().newInstance()
        builderClass.getDeclaredMethod(
            "addRule",
            AudioAttributes::class.java,
            Int::class.javaPrimitiveType
        ).invoke(builder, attributes, RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET)
        ruleClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("造混音规则异常：${it.message}") }.getOrNull()

    /** `AudioAttributes.Builder.setCapturePreset` 是隐藏 API。 */
    private fun buildCapturePresetAttributes(): AudioAttributes? = runCatching {
        val builder = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java
            .getDeclaredMethod("setCapturePreset", Int::class.javaPrimitiveType)
            .invoke(builder, CAPTURE_PRESET_VOICE_COMMUNICATION)
        builder.build()
    }.onFailure { log("setCapturePreset 不可用：${it.message}") }.getOrNull()

    private fun buildMix(rule: Any, sampleRate: Int, device: AudioDeviceInfo?): Any? = runCatching {
        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val builderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val builder = builderClass.getDeclaredConstructor(rule.javaClass).newInstance(rule)

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        builderClass.getDeclaredMethod("setFormat", AudioFormat::class.java).invoke(builder, format)

        // RENDER 标志必须配一个设备，否则 build() 直接抛异常
        var deviceSet = false
        if (device != null) {
            runCatching {
                builderClass.getDeclaredMethod("setDevice", AudioDeviceInfo::class.java)
                    .invoke(builder, device)
                deviceSet = true
            }.onFailure { log("setDevice(AudioDeviceInfo) 不可用：${it.message}") }
        }
        if (!deviceSet) {
            runCatching {
                builderClass.getDeclaredMethod(
                    "setDevice",
                    Int::class.javaPrimitiveType,
                    String::class.java
                ).invoke(builder, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "virtual_sound_card")
                deviceSet = true
            }.onFailure { log("setDevice(int,String) 不可用：${it.message}") }
        }
        if (!deviceSet) log("混音没有绑定设备，build() 可能会失败")

        builderClass.getDeclaredMethod("setRouteFlags", Int::class.javaPrimitiveType)
            .invoke(builder, ROUTE_FLAG_LOOP_BACK_RENDER)
        mixClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("造混音异常：${it.message}") }.getOrNull()

    /** AOSP：`AudioPolicy.Builder(Context)` + `addMix(AudioMix)` + `setMediaProjection(...)`。 */
    private fun buildPolicy(mixObj: Any, projection: MediaProjection): Any? = runCatching {
        val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        val builderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        val builder = try {
            builderClass.getDeclaredConstructor(Context::class.java).newInstance(context)
        } catch (e: Exception) {
            log("AudioPolicy.Builder(Context) 不可用：${e.message}，改试无参构造")
            builderClass.getDeclaredConstructor().newInstance()
        }

        var mixed = false
        runCatching {
            builderClass.getDeclaredMethod("addMix", mixObj.javaClass).invoke(builder, mixObj)
            mixed = true
        }.onFailure { log("addMix 不可用：${it.message}") }
        if (!mixed) {
            runCatching {
                builderClass.getDeclaredMethod("setMixes", List::class.java)
                    .invoke(builder, listOf(mixObj))
                mixed = true
            }.onFailure { log("setMixes 不可用：${it.message}") }
        }
        if (!mixed) {
            log("AudioPolicy.Builder 找不到加混音的方法")
            return null
        }

        // 投影令牌：免掉 MODIFY_AUDIO_ROUTING 的唯一入口
        var projectionAttached = false
        runCatching {
            builderClass.getDeclaredMethod("setMediaProjection", MediaProjection::class.java)
                .invoke(builder, projection)
            projectionAttached = true
        }.onFailure {
            log("挂投影令牌失败（该 API 在本机被禁止反射）：${it.message}；" +
                "改为无投影注册，系统多半会因缺少 MODIFY_AUDIO_ROUTING 拒绝")
        }
        log(if (projectionAttached) "策略已挂上投影令牌" else "策略未挂投影令牌")

        policyClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("造策略异常：${it.message}") }.getOrNull()

    /** 路线A：AudioManager.registerAudioPolicy（隐藏 API）。 */
    private fun registerViaAudioManager(policyObj: Any): Int = runCatching {
        val method = AudioManager::class.java
            .getDeclaredMethod("registerAudioPolicy", policyObj.javaClass)
        method.isAccessible = true
        (method.invoke(audioManager, policyObj) as? Int) ?: -1
    }.onFailure { log("路线A 异常：${it.message}") }.getOrDefault(-1)

    /**
     * 路线B：直连 IAudioService，把投影令牌亲手递给服务端。
     *
     * `IAudioService.registerAudioPolicy(AudioPolicyConfig, int cb, boolean hasFocus,
     * boolean isFocus, boolean isTest, boolean isVolume, IProjection projection)`
     */
    private fun registerViaAudioService(policyObj: Any, projection: MediaProjection): Int = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getDeclaredMethod("getService", String::class.java)
            .invoke(null, "audio") as IBinder
        val stub = Class.forName("android.media.IAudioService\$Stub")
        val service = stub.getDeclaredMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: throw IllegalStateException("IAudioService\$Stub.asInterface 返回 null")

        val config = policyObj.javaClass.getDeclaredMethod("getConfig").invoke(policyObj)
        val cb = policyObj.javaClass.getDeclaredMethod("cb").invoke(policyObj)
        val hasFocus = policyObj.javaClass.getDeclaredMethod("hasFocusListener").invoke(policyObj)
        val isFocus = policyObj.javaClass.getDeclaredMethod("isFocusPolicy").invoke(policyObj)
        val isTest = policyObj.javaClass.getDeclaredMethod("isTestFocusPolicy").invoke(policyObj)
        val isVolume = policyObj.javaClass.getDeclaredMethod("isVolumeController").invoke(policyObj)
        val iProjection = projection.javaClass.getDeclaredMethod("getProjection").invoke(projection)

        val register = service.javaClass.methods.firstOrNull {
            it.name == "registerAudioPolicy" && it.parameterTypes.size == 7
        } ?: throw IllegalStateException("IAudioService 没有 7 参 registerAudioPolicy")

        (register.invoke(service, config, cb, hasFocus, isFocus, isTest, isVolume, iProjection) as? Int)
            ?: -1
    }.onFailure { log("路线B 异常：${it.message}") }.getOrDefault(-1)

    private fun createTrackSource(policyObj: Any, mixObj: Any): AudioTrack? = runCatching {
        val method = policyObj.javaClass.getDeclaredMethod("createAudioTrackSource", mixObj.javaClass)
        method.isAccessible = true
        method.invoke(policyObj, mixObj) as? AudioTrack
    }.onFailure { log("创建混音音轨失败：${it.message}") }.getOrNull()

    /** 在系统设备列表里找我们注册出来的 REMOTE_SUBMIX 输入设备。 */
    fun findSubmix(): AudioDeviceInfo? = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
    }.getOrNull()

    private fun fail(reason: String): Result {
        log("虚拟声卡注册失败：$reason")
        return Result(false, 0, "", reason)
    }
}
