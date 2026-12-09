package com.vsoundcard.app.audio

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.IBinder
import android.util.Log

/**
 * 把「谁在录音」和「录的是哪个设备」管起来。
 *
 * 这一层是「外接麦克风 → 代码处理 → 虚拟声卡 → 直播伴侣 → 平台」里
 * 最难的一环：**让别的 App 改从我们的虚拟声卡取音频**。
 *
 * ## 系统一共给了三条路，各自的门槛（AOSP 12 核对过）
 *
 * 1. `AudioManager.setPreferredDevicesForCapturePreset(...)`
 *    —— 隐藏 API + **MODIFY_AUDIO_ROUTING**（signature|privileged）。
 *    服务端 `AudioService.setPreferredDevicesForCapturePreset()` 里第一行就是
 *    `enforceModifyAudioRoutingPermission()`，普通安装的手机拿不到这个权限，
 *    调用会抛 SecurityException。**这条路只有平台签名或 root+priv-app 才通。**
 * 2. `AudioManager.setCommunicationDevice(device)`
 *    —— 公开 API（API 31+），但服务端有一张白名单
 *    `VALID_COMMUNICATION_DEVICE_TYPES`（内置听筒/扬声器、蓝牙、有线耳机、USB、
 *    助听器、HDMI…），**REMOTE_SUBMIX 不在里面**，传虚拟声卡会抛
 *    `IllegalArgumentException: invalid device type 25`。
 *    所以「把虚拟声卡设成通信设备」这条路在原生 Android 12 上是不通的。
 * 3. 让直播伴侣自己去选虚拟声卡
 *    —— 取决于直播伴侣的麦克风列表实现（有的 App 只列麦克风类型的设备）。
 *
 * 所以这里三条都试，并且**把每一条的真实结果都记进日志**，
 * 方便一眼看出到底卡在哪一环、缺什么权限。
 */
@SuppressLint("BlockedPrivateApi")
class CaptureRouter(
    private val audioManager: AudioManager,
    private val log: (String) -> Unit
) {

    companion object {
        private const val TAG = "CaptureRouter"

        /** AudioAttributes.CAPTURE_PRESET_VOICE_COMMUNICATION */
        private const val CAPTURE_PRESET_VOICE_COMMUNICATION = 7

        /**
         * 需要覆盖的采集预设（AudioAttributes.CAPTURE_PRESET_*）：
         * GENERIC=1（普通 MIC）、CAMCORDER=5、VOICE_COMMUNICATION=7、VOICE_RECOGNITION=8。
         * 直播伴侣用哪个不确定，所以都设一遍。
         */
        private val CAPTURE_PRESETS = intArrayOf(
            CAPTURE_PRESET_VOICE_COMMUNICATION,
            1,
            5,
            8
        )
    }

    /** 重定向结果：分别记录三条路各自是否成功。 */
    data class RedirectResult(
        val communicationDeviceOk: Boolean,
        val preferredCaptureDeviceOk: Boolean,
        val detail: String
    )

    /**
     * 把采集重定向到 [device]（我们的虚拟声卡）。
     */
    fun redirectTo(device: AudioDeviceInfo): RedirectResult {
        val notes = mutableListOf<String>()

        // ① 公开 API：通信设备（只影响走通信模式的 App）
        val commOk = setCommunicationDevice(device)
        notes += if (commOk) {
            "通信设备已指向虚拟声卡"
        } else {
            "通信设备：系统不接受 REMOTE_SUBMIX（白名单里没有虚拟声卡）"
        }

        // ② 隐藏 API + MODIFY_AUDIO_ROUTING：按采集预设重定向（最彻底，但普通安装没权限）
        val preferredOk = setPreferredCaptureDevices(device)
        notes += if (preferredOk) {
            "采集预设已重定向到虚拟声卡"
        } else {
            "采集预设重定向失败：需要 MODIFY_AUDIO_ROUTING（signature|privileged），普通安装拿不到；" +
                "不过这一步不是必须的 —— 虚拟声卡注入器（injector）不靠它也能顶替直播伴侣的采集源"
        }

        val detail = notes.joinToString("；")
        log("采集重定向：$detail")
        return RedirectResult(commOk, preferredOk, detail)
    }

    /**
     * 把系统通信设备指向 [device]。
     *
     * AOSP 的 AudioService 里有一张白名单 `VALID_COMMUNICATION_DEVICE_TYPES`
     * （内置听筒/扬声器、蓝牙、有线耳机、USB、助听器、HDMI…），**REMOTE_SUBMIX 不在里面**，
     * 而且这个 API 只接受**输出**设备。所以拿虚拟声卡去设通信设备注定被拒，
     * 这里直接跳过，别再白跑一趟。
     */
    fun setCommunicationDevice(device: AudioDeviceInfo): Boolean {
        if (device.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX) {
            log("通信设备这条路走不通：系统白名单里没有 REMOTE_SUBMIX（且该 API 只接受输出设备）")
            return false
        }
        return runCatching {
            val ok = audioManager.setCommunicationDevice(device)
            if (ok) {
                log("通信设备已设为 ${device.productName} (id=${device.id})")
            } else {
                log("系统拒绝了通信设备设置（${device.productName} id=${device.id}）")
            }
            ok
        }.onFailure {
            log("设置通信设备失败：${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * 把某个采集预设的默认设备换成我们的虚拟声卡。
     *
     * 走 `IAudioService` 而不是 `AudioManager`，少一层隐藏 API 包装；
     * 但服务端要 MODIFY_AUDIO_ROUTING，普通安装会被拒 —— 日志会写清楚。
     */
    fun setPreferredCaptureDevices(device: AudioDeviceInfo): Boolean {
        val service = audioService() ?: run {
            log("拿不到 audio 服务，无法设置采集预设")
            return false
        }
        val attributes = toDeviceAttributes(device)
        var ok = false
        for (preset in CAPTURE_PRESETS) {
            val result = runCatching {
                val method = service.javaClass.methods.firstOrNull {
                    it.name == "setPreferredDevicesForCapturePreset" && it.parameterTypes.size == 2
                } ?: throw IllegalStateException("IAudioService 没有 setPreferredDevicesForCapturePreset")
                method.invoke(service, preset, listOf(attributes))
            }
            result.onSuccess { value ->
                ok = true
                log("采集预设 $preset → 虚拟声卡，返回 $value")
            }.onFailure {
                val cause = it.cause ?: it
                log("采集预设 $preset 设置失败：${cause.javaClass.simpleName}: ${cause.message}")
            }
        }
        return ok
    }

    /** 恢复系统默认的采集路由。 */
    fun reset() {
        runCatching { audioManager.clearCommunicationDevice() }
        val service = audioService()
        if (service != null) {
            runCatching {
                val method = service.javaClass.methods.firstOrNull {
                    it.name == "clearPreferredDevicesForCapturePreset" && it.parameterTypes.size == 1
                }
                if (method != null) {
                    for (preset in CAPTURE_PRESETS) {
                        runCatching { method.invoke(service, preset) }
                    }
                }
            }
        }
        log("已恢复系统默认采集路由")
    }

    /**
     * 全局静音麦克风。
     *
     * 系统级开关：一旦打开，**所有** App 的麦克风采集都会静音。
     * 用途是「直播伴侣改从虚拟声卡取音之后，把房间原声彻底掐掉」，
     * 避免再被判「无法识别的语言或文字」。
     */
    fun setGlobalMicMute(muted: Boolean): Boolean = runCatching {
        // 注意：setMicrophoneMute 返回 void，成功与否只能靠有没有抛异常判断。
        audioManager.setMicrophoneMute(muted)
        log(if (muted) "全局麦克风静音：已开" else "全局麦克风静音：已关")
        true
    }.onFailure {
        log("设置麦克风静音失败：${it.javaClass.simpleName}: ${it.message}")
    }.getOrDefault(false)

    /**
     * 链路体检：现在谁在录音、录的是哪个设备、虚拟声卡在不在列表里。
     *
     * 判断标准很简单：如果「正在录音」的设备不是我们的 REMOTE_SUBMIX，
     * 说明直播伴侣还在用系统麦克风 —— 那它听到的就是房间原声（也正是被封禁的原因）。
     */
    @SuppressLint("MissingPermission")
    fun report(submixDeviceId: Int, weHoldMic: Boolean = false): String {
        val builder = StringBuilder()

        builder.append("【虚拟声卡（输入型 REMOTE_SUBMIX）】")
        val submix = findSubmix()
        if (submix == null) {
            builder.append("系统中没有 REMOTE_SUBMIX 输入设备 → 直播伴侣只能退回系统麦克风\n")
        } else {
            builder.append(
                "id=${submix.id} 地址=${submix.address} 产品名=${submix.productName}" +
                    if (submix.id == submixDeviceId) "  ← 我们注册的那块 ✅" else "  ← 系统自带的\n"
            )
        }

        builder.append("\n【正在录音的来源】\n")
        val configs = runCatching { audioManager.activeRecordingConfigurations }
            .getOrElse { emptyList() }
        if (configs.isEmpty()) {
            builder.append("（此刻没有 App 在录音）\n")
        } else {
            configs.forEach { config ->
                val device = runCatching { config.audioDevice }.getOrNull()
                val name = device?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "未知设备"
                val isSubmix = device != null && device.id == submixDeviceId
                val pkg = clientPackageName(config)
                builder.append(
                    "包名=$pkg source=${config.clientAudioSource} " +
                        "设备=${name}(id=${device?.id}, type=${device?.type}, 地址=${device?.address})" +
                        if (isSubmix) "  ← 我们的虚拟声卡 ✅" else "  ← 不是虚拟声卡 ❌\n"
                )
            }
        }

        builder.append("\n【系统输入设备】\n")
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).forEach { device ->
            builder.append(
                "  id=${device.id} type=${device.type} 地址=${device.address} ${device.productName}" +
                    if (device.id == submixDeviceId) "  ← 虚拟声卡" else ""
            ).append("\n")
        }

        builder.append("\n【系统输出设备】\n")
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach { device ->
            builder.append(
                "  id=${device.id} type=${device.type} 地址=${device.address} ${device.productName}\n"
            )
        }

        builder.append("\n【结论】\n")
        val ourDeviceInUse = configs.any { config ->
            runCatching { config.audioDevice?.id }.getOrNull() == submixDeviceId
        }
        builder.append(
            if (ourDeviceInUse) {
                "直播伴侣正在用我们的虚拟声卡 ✅ 声音链路是通的\n"
            } else {
                "直播伴侣仍在用系统麦克风 ❌ 房间原声会直接进直播间\n" +
                    "（要改它的采集设备需要 MODIFY_AUDIO_ROUTING：平台签名或 root+priv-app；" +
                    "普通安装只能用「内置扬声器外放 → 内置麦拾取」这条物理回路）\n"
            }
        )

        if (weHoldMic) {
            builder.append(
                "\n【⚠️ 麦克风被本 App 占着】\n" +
                    "手机上麦克风同一时刻只能给一个 App。你开着「采集麦克风」，" +
                    "抖音直播伴侣就会提示「麦克风权限被抢占 / 暂时无法录音」—— 这就是直播间没声音的直接原因。\n" +
                    "两条出路：\n" +
                    "  ① 注入器接管后（状态栏「系统虚拟声卡：已注册」），伴侣改从虚拟声卡取音，就不再需要麦克风；\n" +
                    "  ② 用外接/USB 麦克风：把「采集麦克风设备」显式选成那个 USB 麦克风（别用「自动」），" +
                    "这样本 App 和伴侣各占一个物理麦克风互不抢；伴侣用内置麦拾取，我们把处理后的声音从内置扬声器放出去。\n"
            )
        }

        return builder.toString()
    }

    /** 找系统里的 REMOTE_SUBMIX 输入设备。 */
    fun findSubmix(): AudioDeviceInfo? = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
    }.getOrNull()

    /**
     * 正在录音的是哪个 App。
     *
     * `AudioRecordingConfiguration.getClientPackageName()` 是 @SystemApi，
     * 公开 SDK 里没有，所以走反射（隐藏 API 豁免成功时可用）。
     */
    private fun clientPackageName(config: AudioRecordingConfiguration): String {
        val name = runCatching {
            val method = AudioRecordingConfiguration::class.java
                .getDeclaredMethod("getClientPackageName")
            method.isAccessible = true
            method.invoke(config) as? String
        }.getOrNull()
        return name?.takeIf { it.isNotBlank() } ?: "未知包名"
    }

    /** 正在录音的配置列表（供上层做判断）。 */
    fun activeRecordings(): List<AudioRecordingConfiguration> = runCatching {
        audioManager.activeRecordingConfigurations
    }.getOrElse { emptyList() }

    // ------------------------------------------------------------------ 反射实现

    private fun audioService(): Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getDeclaredMethod("getService", String::class.java)
            .invoke(null, "audio") as IBinder
        val stub = Class.forName("android.media.IAudioService\$Stub")
        stub.getDeclaredMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }.onFailure { log("拿 IAudioService 失败：${it.javaClass.simpleName}: ${it.message}") }.getOrNull()

    /** `AudioDeviceAttributes` 是隐藏类，服务端要的是它而不是 `AudioDeviceInfo`。 */
    private fun toDeviceAttributes(device: AudioDeviceInfo): Any = runCatching {
        val clazz = Class.forName("android.media.AudioDeviceAttributes")
        val ctor = clazz.declaredConstructors.firstOrNull { c ->
            c.parameterTypes.size == 1 && c.parameterTypes[0] == AudioDeviceInfo::class.java
        } ?: throw IllegalStateException("AudioDeviceAttributes 没有 AudioDeviceInfo 构造器")
        ctor.isAccessible = true
        ctor.newInstance(device)
    }.getOrElse { throw it }
}
