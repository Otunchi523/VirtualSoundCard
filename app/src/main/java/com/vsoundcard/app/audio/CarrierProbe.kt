package com.vsoundcard.app.audio

import android.media.AudioRecord
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 载波自检：判断「我们放出去的 1 kHz 测试音」到底有没有真的进到系统 submix 里。
 *
 * 原理：注册虚拟声卡时我们同时注册了一条 players 混音
 * （`RULE_MATCH_ATTRIBUTE_USAGE` = USAGE_MEDIA）。用
 * `AudioPolicy.createAudioRecordSink()` 就能拿到这条混音的录音 —— 也就是
 * 「系统 submix 里正在流过的声音」。
 *
 * 对这段录音做 Goertzel，看 1 kHz 分量在不在：
 * - 在 → 我们的发布确实进了 submix（输入型 REMOTE_SUBMIX 里就有它）✅
 * - 不在 → 发布没生效，直播里也就不会有我们的声音 ❌
 *
 * 注：「直播伴侣到底录没录到我们」要看链路体检里的「正在录音的来源」——
 * 如果它的采集设备变成了我们注册的输入型 REMOTE_SUBMIX，就说明顶替成功了。
 */
class CarrierProbe(
    private val record: AudioRecord,
    private val log: (String) -> Unit
) {

    data class Result(
        /** 1 kHz 分量的峰值（dBFS）。 */
        val toneDb: Float,
        /** 整段录音的总电平（dBFS）。 */
        val totalDb: Float,
        /** 判定有没有收到载波。 */
        val detected: Boolean
    )

    /**
     * 录 [seconds] 秒并分析 1 kHz 分量。
     */
    fun run(seconds: Int, toneHz: Double = 1000.0): Result? {
        val sampleRate = record.sampleRate
        if (sampleRate <= 0) {
            log("载波自检失败：采样率非法")
            return null
        }
        val window = 1024
        val shorts = ShortArray(window * 2)
        val floats = FloatArray(window * 2)
        var peakTone = 0.0
        var peakTotal = 0.0
        var windows = 0

        return try {
            record.startRecording()
            val deadline = System.currentTimeMillis() + seconds * 1000L
            while (System.currentTimeMillis() < deadline) {
                val read = record.read(shorts, 0, shorts.size, AudioRecord.READ_BLOCKING)
                if (read <= 0) {
                    Thread.sleep(20)
                    continue
                }
                val count = read / 2
                if (count < window) {
                    Thread.sleep(10)
                    continue
                }
                for (i in 0 until count * 2) floats[i] = shorts[i] / 32768f

                var energy = 0.0
                for (i in 0 until window) {
                    val v = floats[2 * i]
                    energy += v * v
                }
                val total = sqrt(energy / window)
                val tone = goertzel(floats, window, toneHz, sampleRate)
                if (tone > peakTone) peakTone = tone
                if (total > peakTotal) peakTotal = total
                windows++
            }
            record.stop()

            val toneDb = toDb(peakTone)
            val totalDb = toDb(peakTotal)
            // 测试音本身是 0.2 幅度（≈ -14 dBFS），即使用户把它衰减得很厉害，
            // 只要还在直播里就一定能测到。阈值取 -50 dBFS，足够灵敏也足够抗噪。
            val detected = toneDb > -50f
            log(
                "载波自检：分析窗口=$windows 1kHz=${"%.1f".format(toneDb)} dBFS " +
                    "总电平=${"%.1f".format(totalDb)} dBFS → " +
                    if (detected) "系统 submix 里测到了我们的测试音 ✅" else "submix 里没有测试音，发布没生效 ❌"
            )
            Result(toneDb, totalDb, detected)
        } catch (e: Exception) {
            log("载波自检异常：${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /** Goertzel：只算一个频点的能量，比 FFT 省事也够准。 */
    private fun goertzel(samples: FloatArray, count: Int, freq: Double, sampleRate: Int): Double {
        val k = 0.5 + count * freq / sampleRate
        val omega = 2.0 * PI * k / count
        val coeff = 2.0 * cos(omega)
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until count) {
            val s0 = samples[2 * i] + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = s1 * s1 + s2 * s2 - coeff * s1 * s2
        return sqrt(abs(power) / count / count)
    }

    private fun toDb(amplitude: Double): Float {
        if (amplitude <= 1e-9) return -120f
        return (20.0 * ln(amplitude)).toFloat()
    }
}
