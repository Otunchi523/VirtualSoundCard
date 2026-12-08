package com.vsoundcard.app.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * V2 直播处理链的参数，与 `douyin_v2_engine.V2Params` 的默认值一一对应。
 */
data class V2Params(
    val sampleRate: Int = 48000,
    val highpassCutoffHz: Float = 120f,
    val voiceGain: Float = 1.35f,
    val noiseThreshold: Float = 0.012f,
    val noiseAttenuation: Float = 0.22f,
    val outputLimit: Float = 1.0f,
    val lowWaveGain: Float = 0.15f,
    val lowWaveHz: Float = 75f,
    val ultraWaveGain: Float = 0.90f,
    val ultraWaveHz: Float = 25f,
    val toneDuckWhenVoice: Float = 0.42f,
    val gainAttackSmooth: Float = 0.10f,
    val gainReleaseSmooth: Float = 0.18f,
    val duckDownSmooth: Float = 0.08f,
    val duckRecoverSmooth: Float = 0.035f,
    /**
     * 公共分量混入量（0 = 纯反相，与 Python 版一致；>0 = 往反相信号里掺公共分量，
     * 这样平台/直播伴侣把立体声下混成单声道时仍能听到人声）。
     *
     * 纯反相时 L=+m、R=-m，下混成单声道是 (L+R)/2 = 0 —— 平台会听到静音，
     * 并判成「无法识别的语言或文字」。掺入公共分量后下混仍有信号。
     */
    val commonMix: Float = 0f,
) {
    companion object {
        fun defaults(sampleRate: Int = 48000) = V2Params(sampleRate = sampleRate)
    }
}

/**
 * 抖音 / 视频号直播用的 V2 音频处理核心。
 *
 * 信号链与 `douyin_v2_engine.DouyinV2Processor` 对齐：
 *
 * ```
 * 采集(PCM16 mono) -> float32 -> 120Hz 高通 -> RMS 噪声门/人声增益
 *   -> 背景 tone(0.15*75Hz + 0.90*25Hz, 说话时 duck)
 *   -> L/R 反相矩阵 -> clamp[-1,1] -> 输出设备
 * ```
 *
 * - **高通**：二阶 Butterworth 高通（Q = 0.7071），直接型 I 结构。
 * - **噪声门 / 人声增益**：按块 RMS 与 `noise_threshold` 比较判定是否有人声，
 *   命中用 `voice_gain`，未命中用 `noise_attenuation`；增益的上升用
 *   `gain_attack_smooth`、下降用 `gain_release_smooth` 做一阶平滑，避免门限抖动产生咔哒声。
 * - **背景 tone**：75 Hz（`low_wave_*`）与 25 Hz（`ultra_wave_*`）两个连续相位正弦叠加。
 *   有人声时整体压到 `tone_duck_when_voice`，压下去用 `duck_down_smooth`、
 *   恢复用 `duck_recover_smooth` 平滑。
 * - **L/R 反相矩阵**：输出左右声道互为反相（L = m，R = -m），用于相位抵消。
 * - **限幅**：最后 clamp 到 ±`output_limit`。
 */
class DouyinV2Processor(sampleRate: Int) {

    var params: V2Params = V2Params.defaults(sampleRate)
        private set

    /** 当前人声增益（平滑后的值）。 */
    var currentGain: Float = 0f
        private set

    /** 当前背景音 duck 系数（1 = 不压，0.42 = 有人声时）。 */
    var currentDuck: Float = 1f
        private set

    // 二阶高通滤波器的直接型 I 状态与系数
    private var x1 = 0f
    private var x2 = 0f
    private var y1 = 0f
    private var y2 = 0f
    private var b0 = 1f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f

    // 背景音的连续相位
    private var lowPhase = 0f
    private var ultraPhase = 0f

    private val filtered = FloatArray(MAX_BLOCK)

    init {
        updateCoefficients()
    }

    fun updateParams(value: V2Params) {
        params = value
        updateCoefficients()
    }

    private fun updateCoefficients() {
        val rate = params.sampleRate.coerceAtLeast(8000).toDouble()
        val cutoff = params.highpassCutoffHz.toDouble().coerceIn(1.0, rate * 0.45)
        val q = 0.70710678
        val omega = 2.0 * PI * cutoff / rate
        val alpha = sin(omega) / (2.0 * q)
        val cosOmega = cos(omega)
        val a0 = 1.0 + alpha
        b0 = ((1.0 + cosOmega) / 2.0 / a0).toFloat()
        b1 = (-(1.0 + cosOmega) / a0).toFloat()
        b2 = b0
        a1 = (-2.0 * cosOmega / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()
    }

    /**
     * 处理 [count] 个单声道样本，结果以交错立体声写入 [out]（长度需 ≥ count*2）。
     */
    fun process(input: FloatArray, count: Int, out: FloatArray) {
        if (count <= 0) return
        val n = min(count, filtered.size)

        // 1) 高通滤波，同时统计块 RMS
        var sumSquares = 0f
        for (i in 0 until n) {
            val x = input[i]
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            filtered[i] = y
            sumSquares += y * y
        }
        val rms = sqrt(sumSquares / n)

        // 2) 噪声门 / 人声增益，带 attack-release 平滑
        val isVoice = rms >= params.noiseThreshold
        val targetGain = if (isVoice) params.voiceGain else params.noiseAttenuation
        val gainSmooth =
            if (targetGain > currentGain) params.gainAttackSmooth else params.gainReleaseSmooth
        currentGain += (targetGain - currentGain) * gainSmooth

        // 3) 背景音 duck（有人声时压低），带平滑
        val targetDuck = if (isVoice) params.toneDuckWhenVoice else 1f
        val duckSmooth =
            if (targetDuck < currentDuck) params.duckDownSmooth else params.duckRecoverSmooth
        currentDuck += (targetDuck - currentDuck) * duckSmooth

        // 4) 叠加背景音 -> L/R 反相矩阵 -> 限幅
        val rate = params.sampleRate.toDouble()
        val lowStep = (2.0 * PI * params.lowWaveHz / rate).toFloat()
        val ultraStep = (2.0 * PI * params.ultraWaveHz / rate).toFloat()
        val limit = max(0.01f, params.outputLimit)

        for (i in 0 until n) {
            val gated = filtered[i] * currentGain
            lowPhase += lowStep
            if (lowPhase > TWO_PI) lowPhase -= TWO_PI
            ultraPhase += ultraStep
            if (ultraPhase > TWO_PI) ultraPhase -= TWO_PI
            val tone = (params.lowWaveGain * sin(lowPhase) +
                params.ultraWaveGain * sin(ultraPhase)) * currentDuck
            val mixed = gated + tone
            val limited = min(limit, max(-limit, mixed))
            // L/R 反相矩阵 + 可选公共分量（掺入后下混成单声道仍有信号）
            val common = limited * params.commonMix
            val left = common + limited
            val right = common - limited
            out[2 * i] = min(limit, max(-limit, left))
            out[2 * i + 1] = min(limit, max(-limit, right))
        }
    }

    companion object {
        private const val TWO_PI = 6.2831855f
        const val MAX_BLOCK = 4096

        /** 反相矩阵的判定：右声道必须等于左声道的相反数。 */
        fun isAntiPhase(left: Float, right: Float): Boolean = abs(left + right) < 1e-6f
    }
}
