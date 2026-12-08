package com.vsoundcard.app.audio

import android.media.AudioDeviceInfo
import android.media.AudioManager

/** 列出当前所有音频输入/输出设备，用于排查直播伴侣能不能选到虚拟总线。 */
object DeviceLister {

    fun list(manager: AudioManager): String {
        val builder = StringBuilder()
        builder.append("输出设备:\n")
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).forEach { device ->
            builder.append("  #${device.id} type=${device.type} ${name(device)}\n")
        }
        builder.append("输入设备:\n")
        manager.getDevices(AudioManager.GET_DEVICES_INPUTS).forEach { device ->
            builder.append("  #${device.id} type=${device.type} ${name(device)}\n")
        }
        return builder.toString()
    }

    private fun name(device: AudioDeviceInfo): String =
        device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "设备 ${device.id}"
}
