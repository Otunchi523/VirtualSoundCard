package com.vsoundcard.app.audio

import android.media.projection.MediaProjection

/**
 * 把「这台 ROM 上到底哪些隐藏成员还能反射到」一次性查清楚。
 *
 * 之前几轮一直在猜（是隐藏 API 被拦？还是方法不存在？还是字段名写错了？），
 * 每一轮都要用户装包、试、再截图，效率太低。这个探针把事实一次性打印出来：
 * 每个目标类**当前可见**的方法名/字段名，以及每个具体查找的**原始异常**。
 *
 * 有了它，下一刀就是有依据的，而不是盲改。
 */
object HiddenApiProbe {

    /** 打印一次完整报告。 */
    fun dump(log: (String) -> Unit) {
        log("===== 隐藏成员可见性探针 =====")
        probeClass(log, "android.media.audiopolicy.AudioPolicy\$Builder")
        probeClass(log, "android.media.audiopolicy.AudioPolicy")
        probeClass(log, "android.media.audiopolicy.AudioPolicyConfig")
        probeClass(log, "android.media.audiopolicy.AudioMix")
        probeClass(log, "android.media.audiopolicy.AudioMixingRule")
        probeClass(log, "android.media.AudioAttributes\$Builder")
        probeClass(log, "android.media.projection.MediaProjection")
        probeClass(log, "android.media.IAudioService")
        probeClass(log, "android.media.IAudioPolicyCallback")
        probeLookups(log)
        log("===== 探针结束 =====")
    }

    /** 一个类里当前可见的方法名与字段名。 */
    private fun probeClass(log: (String) -> Unit, className: String) {
        val clazz = runCatching { Class.forName(className) }.getOrNull()
        if (clazz == null) {
            log("[$className] 类都拿不到")
            return
        }
        val methods = runCatching { clazz.declaredMethods.map { it.name } }
            .getOrElse { emptyList() }
        val fields = runCatching { clazz.declaredFields.map { it.name } }
            .getOrElse { emptyList() }
        log("[$className] 可见方法 ${methods.size} 个：${methods.sorted().joinToString(",").take(400)}")
        log("[$className] 可见字段 ${fields.size} 个：${fields.sorted().joinToString(",").take(300)}")
    }

    /** 我们真正要用到的几个查找，逐个打印原始异常。 */
    private fun probeLookups(log: (String) -> Unit) {
        fun attempt(label: String, block: () -> Any?) {
            try {
                val value = block()
                log("查找 $label → 成功：${value?.javaClass?.name ?: "null"}")
            } catch (e: Throwable) {
                log("查找 $label → 失败：${e.javaClass.name}: ${e.message}")
            }
        }

        attempt("AudioPolicy\$Builder.setMediaProjection(MediaProjection)") {
            Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
                .getDeclaredMethod("setMediaProjection", MediaProjection::class.java)
        }
        attempt("AudioPolicy.getConfig()") {
            Class.forName("android.media.audiopolicy.AudioPolicy").getDeclaredMethod("getConfig")
        }
        attempt("AudioPolicy.cb()") {
            Class.forName("android.media.audiopolicy.AudioPolicy").getDeclaredMethod("cb")
        }
        attempt("AudioPolicy.createAudioTrackSource(AudioMix)") {
            Class.forName("android.media.audiopolicy.AudioPolicy")
                .getDeclaredMethod("createAudioTrackSource", Class.forName("android.media.audiopolicy.AudioMix"))
        }
        attempt("MediaProjection.getProjection()") {
            MediaProjection::class.java.getDeclaredMethod("getProjection")
        }
        attempt("MediaProjection.mProjection 字段") {
            MediaProjection::class.java.getDeclaredField("mProjection")
        }
        attempt("AudioAttributes\$Builder.addTag(String)") {
            Class.forName("android.media.AudioAttributes\$Builder").getDeclaredMethod("addTag", String::class.java)
        }
        attempt("AudioPolicyConfig 构造器(ArrayList)") {
            Class.forName("android.media.audiopolicy.AudioPolicyConfig").declaredConstructors.firstOrNull {
                it.parameterTypes.size == 1
            }
        }
        attempt("IAudioService.registerAudioPolicy(7 参)") {
            Class.forName("android.media.IAudioService").declaredMethods.firstOrNull {
                it.name == "registerAudioPolicy"
            }
        }
        attempt("IAudioService.setPreferredDevicesForCapturePreset") {
            Class.forName("android.media.IAudioService").declaredMethods.firstOrNull {
                it.name == "setPreferredDevicesForCapturePreset"
            }
        }
    }
}