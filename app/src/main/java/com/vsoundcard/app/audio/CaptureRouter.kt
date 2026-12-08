package com.vsoundcard.app.audio

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration

/**
 * 把「谁在录音」和「录的是哪个设备」管起来。
 *
 * 这是把处理后的音频真正送进直播伴侣的关键：
 *
 * 1. 我们注册一块 **输入型** REMOTE_SUBMIX 虚拟声卡（见 [VirtualDeviceRegistrar]）；
 * 2. 再把系统的采集重定向到它 —— 所有使用 `VOICE_COMMUNICATION` 采集预设的
 *    App（抖音/视频号直播伴侣的语音通道就是这一类）会改从虚拟声卡取音频，
 *    于是直播伴侣采到的是我们处理后的声音，而**不是房间原声**。
 *
 * 重定向有两条路：
 * - `AudioManager.setCommunicationDevice()`：公开 API（API 31+），影响走通信模式的 App；
 * - `AudioManager.setPreferredDevicesForCapturePreset()`：隐藏 API（@SystemApi），
 *   更彻底，所有用该采集预设的 App 都改道；需要隐藏 API 豁免（见 VirtualDeviceRegistrar）。
 */
@SuppressLint("BlockedPrivateApi")
class CaptureRouter(
    private val audioManager: AudioManager,
    private val log: (String) -> Unit
) {

    companion object {
        /** AudioAttributes.CAPTURE_PRESET_VOICE_COMMUNICATION */
        private const val CAPTURE_PRESET_VOICE_COMMUNICATION = 7

        /**
         * 需要覆盖的采集预设（AudioAttributes.CAPTURE_PRESET_*）：
         * GENERIC=1（普通 MIC）、VOICE_COMMUNICATION=7（语音/通话类）。
         * 直播伴侣用哪个不确定，所以都设。
         */
        private val CAPTURE_PRESETS = intArrayOf(
            CAPTURE_PRESET_VOICE_COMMUNICATION,
            1,
            5,
            9
        )
    }

    /** 重定向结果：分别记录两条路各自是否成功。 */
    data class RedirectResult(
        val communicationDeviceOk: Boolean,
        val preferredCaptureDeviceOk: Boolean,
        val detail: String
    )

    /**
     * 把采集重定向到 [device]（我们的虚拟声卡）。
     */
    fun redirectTo(device: AudioDeviceInfo): RedirectResult {
        var commOk = false
        var preferredOk = false
        val notes = mutableListOf<String>()

        // ① 公开 API：通信设备（影响 MODE_IN_COMMUNICATION 的 App）
        runCatching {
            commOk = audioManager.setCommunicationDevice(device)
        }.onFailure { notes += "setCommunicationDevice 异常：${it.message}" }
        if (commOk) notes += "通信设备已指向虚拟声卡" else notes += "通信设备设置被拒绝"

        // ② 隐藏 API：按采集预设重定向（更彻底）。
        // 直播伴侣可能用 VOICE_COMMUNICATION，也可能用普通 MIC，所以几个预设都设一遍。
        runCatching {
            val method = AudioManager::class.java.getDeclaredMethod(
                "setPreferredDevicesForCapturePreset",
                Int::class.javaPrimitiveType,
                List::class.java
            )
            method.isAccessible = true
            var ok = false
            for (preset in CAPTURE_PRESETS) {
                runCatching { method.invoke(audioManager, preset, listOf(device)) }
                    .onSuccess { ok = true }
            }
            if (!ok) throw IllegalStateException("所有采集预设都设置失败")
            preferredOk = true
        }.onFailure { notes += "setPreferredDevicesForCapturePreset 不可用：${it.message}" }
        if (preferredOk) notes += "采集预设已重定向到虚拟声卡"

        val detail = notes.joinToString("；")
        log("采集重定向：$detail")
        return RedirectResult(commOk, preferredOk, detail)
    }

    /** 恢复系统默认的采集路由。 */
    fun reset() {
        runCatching { audioManager.clearCommunicationDevice() }
        runCatching {
            val method = AudioManager::class.java.getDeclaredMethod(
                "setPreferredDevicesForCapturePreset",
                Int::class.javaPrimitiveType,
                List::class.java
            )
            method.isAccessible = true
            for (preset in CAPTURE_PRESETS) {
                runCatching { method.invoke(audioManager, preset, emptyList<AudioDeviceInfo>()) }
            }
        }
        log("已恢复系统默认采集路由")
    }

    /**
     * 链路体检：现在谁在录音、录的是哪个设备、虚拟声卡在不在列表里。
     *
     * 判断标准很简单：如果「正在录音」的设备不是我们的 REMOTE_SUBMIX，
     * 说明直播伴侣还在用系统麦克风 —— 那它听到的就是房间原声（也正是被封禁的原因）。
     */
    fun report(submixDeviceId: Int): String {
        val builder = StringBuilder()

        builder.append("【虚拟声卡】")
        val submix = findSubmix()
        if (submix == null) {
            builder.append("系统中没有 REMOTE_SUBMIX 输入设备 → 直播伴侣只能退回系统麦克风\n")
        } else {
            builder.append(
                "id=${submix.id} 地址=${submix.address} 产品名=${submix.productName}\n"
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
                builder.append(
                    "source=${config.clientAudioSource} 设备=${name}(id=${device?.id}, type=${device?.type})" +
                        if (isSubmix) "  ← 就是我们的虚拟声卡 ✅" else "  ← 不是虚拟声卡 ❌\n"
                )
            }
        }

        builder.append("\n【系统输入设备】\n")
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).forEach { device ->
            builder.append(
                "  id=${device.id} type=${device.type} ${device.productName}" +
                    if (device.id == submixDeviceId) "  ← 虚拟声卡" else ""
            ).append("\n")
        }

        builder.append("\n【系统输出设备】\n")
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach { device ->
            builder.append("  id=${device.id} type=${device.type} ${device.productName}\n")
        }

        return builder.toString()
    }

    /** 找系统里的 REMOTE_SUBMIX 输入设备。 */
    fun findSubmix(): AudioDeviceInfo? = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
    }.getOrNull()

    /** 正在录音的配置列表（供上层做判断）。 */
    fun activeRecordings(): List<AudioRecordingConfiguration> = runCatching {
        audioManager.activeRecordingConfigurations
    }.getOrElse { emptyList() }
}
