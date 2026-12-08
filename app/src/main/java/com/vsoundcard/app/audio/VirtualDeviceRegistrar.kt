package com.vsoundcard.app.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.util.Log

/**
 * 向系统注册一块**真正的虚拟声卡**（REMOTE_SUBMIX），让别的 App 能把它当麦克风选。
 *
 * 原理（AOSP `media/java/android/media/audiopolicy/`）：
 *
 * 1. `AudioMixingRule` 用 `RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET` 规则时，
 *    `AudioMixingRule.getTargetMixType()` 返回 `MIX_TYPE_RECORDERS`，
 *    系统把这条混音认领成 **IN_REMOTE_SUBMIX**（输入设备）。
 *    用 `RULE_MATCH_ATTRIBUTE_USAGE` 则只会得到 OUT_REMOTE_SUBMIX（输出设备）。
 * 2. `AudioMix` 的路由标志必须是 `ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER`（0x3），
 *    且带 RENDER 时必须 `setDevice(...)`（否则 build() 抛异常）。
 * 3. `AudioPolicy.Builder.setMediaProjection(projection)`：
 *    AOSP 原文 —— *A MediaProjection that can project audio allows to register an
 *    audio policy LOOPBACK|RENDER without the MODIFY_AUDIO_ROUTING permission*。
 *    也就是说 **普通安装 + 录屏授权** 就能注册，不需要平台签名。
 * 4. `AudioPolicy.createAudioTrackSource(mix)` 返回一个绑定了该混音的 AudioTrack，
 *    往里写 PCM，音频就进入虚拟声卡；别的 App 打开这个 IN_REMOTE_SUBMIX 输入设备
 *    采到的就是我们的音频。
 *
 * 这些类都在 `android.media.audiopolicy`（非 SDK），必须走反射 +
 * `VMRuntime.setHiddenApiExemptions` 豁免。
 */
@SuppressLint("BlockedPrivateApi")
class VirtualDeviceRegistrar(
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

        val regId = registerPolicy(policyObj)
        if (regId < 0) return fail("注册被系统拒绝（返回 $regId）")

        // 绑定混音的音轨：往里写就是往虚拟声卡送音频
        submixTrack = createTrackSource(policyObj, mixObj)

        registered = true
        log("虚拟声卡注册成功 regId=$regId")

        val device = findSubmixDevice()
        if (device != null) {
            deviceId = device.id
            deviceAddress = device.address?.toString().orEmpty()
            log("虚拟声卡设备已出现：id=${device.id} 地址=$deviceAddress")
            return Result(true, device.id, deviceAddress, "注册成功")
        }
        log("注册成功，但系统设备列表里还没出现 REMOTE_SUBMIX")
        return Result(true, 0, "", "注册成功但设备列表未出现")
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
                val method = AudioManager::class.java.getDeclaredMethod("unregisterAudioPolicy", policyObj.javaClass)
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
        runCatching {
            val vmRuntime = Class.forName("dalvik.system.VMRuntime")
            val instance = vmRuntime.getDeclaredMethod("getInstance").invoke(null)
            vmRuntime.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java).invoke(
                instance,
                arrayOf(
                    "Landroid/media/audiopolicy/AudioMix;",
                    "Landroid/media/audiopolicy/AudioMixingRule;",
                    "Landroid/media/audiopolicy/AudioPolicy;",
                    "Landroid/media/AudioAttributes\$Builder;"
                )
            )
            log("隐藏 API 豁免已设置")
        }.onFailure {
            log("隐藏 API 豁免失败：${it.message}")
        }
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
        val method = AudioAttributes.Builder::class.java
            .getDeclaredMethod("setCapturePreset", Int::class.javaPrimitiveType)
        method.invoke(builder, CAPTURE_PRESET_VOICE_COMMUNICATION)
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
            }
        }
        if (!deviceSet) {
            runCatching {
                builderClass.getDeclaredMethod("setDevice", Int::class.javaPrimitiveType, String::class.java)
                    .invoke(builder, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "virtual_sound_card")
                deviceSet = true
            }
        }
        if (!deviceSet) log("混音没有绑定设备，build() 可能失败")

        builderClass.getDeclaredMethod("setRouteFlags", Int::class.javaPrimitiveType)
            .invoke(builder, ROUTE_FLAG_LOOP_BACK_RENDER)
        mixClass.getDeclaredMethod("build").invoke(builder)
    }.onFailure { log("造混音异常：${it.message}") }.getOrNull()

    private fun buildPolicy(mixObj: Any, projection: MediaProjection): Any? = runCatching {
        val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        val builderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val builder = builderClass.getDeclaredConstructor().newInstance()
        builderClass.getDeclaredMethod("setMixes", List::class.java)
            .invoke(builder, listOf(mixObj))
        // 投影令牌：这是免掉 MODIFY_AUDIO_ROUTING 的唯一入口。
        // 某些 ROM/SDK 组合会把它列入禁止反射名单，失败时退回无投影注册
        // （无投影就需要 MODIFY_AUDIO_ROUTING，普通安装会被系统拒绝，日志会写清楚）。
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

    private fun registerPolicy(policyObj: Any): Int = runCatching {
        val method = AudioManager::class.java
            .getDeclaredMethod("registerAudioPolicy", policyObj.javaClass)
        method.isAccessible = true
        (method.invoke(audioManager, policyObj) as? Int) ?: -1
    }.onFailure { log("注册异常：${it.message}") }.getOrDefault(-1)

    private fun createTrackSource(policyObj: Any, mixObj: Any): AudioTrack? = runCatching {
        val method = policyObj.javaClass.getDeclaredMethod("createAudioTrackSource", mixObj.javaClass)
        method.isAccessible = true
        method.invoke(policyObj, mixObj) as? AudioTrack
    }.onFailure { log("创建混音音轨失败：${it.message}") }.getOrNull()

    /** 在系统设备列表里找我们注册出来的 REMOTE_SUBMIX 输入设备。 */
    private fun findSubmixDevice(): AudioDeviceInfo? = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
    }.getOrNull()

    private fun fail(reason: String): Result {
        log("虚拟声卡注册失败：$reason")
        return Result(false, 0, "", reason)
    }
}
