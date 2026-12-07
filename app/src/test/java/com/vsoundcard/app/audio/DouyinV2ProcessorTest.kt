package com.vsoundcard.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** JVM tests for the V2 live processing chain (high pass, gate, tone, anti phase). */
class DouyinV2ProcessorTest {

    private val rate = 48000
    private val block = 1024

    @Test
    fun `high pass attenuates 60 Hz and passes 1 kHz`() {
        val processor = DouyinV2Processor(rate)
        processor.updateParams(
            V2Params.defaults(rate).copy(
                lowWaveGain = 0f,
                ultraWaveGain = 0f,
                voiceGain = 1f
            )
        )
        val out = FloatArray(block * 2)

        val low = FloatArray(block) { (0.5 * sin(2.0 * PI * 60.0 * it / rate)).toFloat() }
        repeat(40) { processor.process(low, low.size, out) }
        val lowRms = rms(out)

        val high = FloatArray(block) { (0.5 * sin(2.0 * PI * 1000.0 * it / rate)).toFloat() }
        repeat(40) { processor.process(high, high.size, out) }
        val highRms = rms(out)

        val inputRms = 0.5 / sqrt(2.0)
        assertTrue("60 Hz should be attenuated, got $lowRms", lowRms < inputRms * 0.5)
        assertTrue("1 kHz should pass, got $highRms", highRms > inputRms * 0.8f)
        assertTrue("1 kHz should pass, got $highRms", highRms < inputRms * 1.2f)
    }

    @Test
    fun `noise gate settles on attenuation for silence and on voice gain for speech`() {
        val processor = DouyinV2Processor(rate)
        processor.updateParams(
            V2Params.defaults(rate).copy(lowWaveGain = 0f, ultraWaveGain = 0f)
        )
        val out = FloatArray(block * 2)

        val silence = FloatArray(block)
        repeat(60) { processor.process(silence, silence.size, out) }
        assertEquals(0.22f, processor.currentGain, 0.02f)

        val voice = FloatArray(block) { (0.5 * sin(2.0 * PI * 1000.0 * it / rate)).toFloat() }
        repeat(60) { processor.process(voice, voice.size, out) }
        assertEquals(1.35f, processor.currentGain, 0.05f)
    }

    @Test
    fun `background tone is present and ducks while voice is detected`() {
        val processor = DouyinV2Processor(rate)
        processor.updateParams(V2Params.defaults(rate))
        val out = FloatArray(block * 2)

        val silence = FloatArray(block)
        repeat(30) { processor.process(silence, silence.size, out) }
        assertEquals(1f, processor.currentDuck, 0.02f)

        // 累积多个块再做频谱分析，窗口要够长才能分辨 25 Hz。
        val collected = FloatArray(block * 2 * 16)
        var offset = 0
        repeat(16) {
            processor.process(silence, silence.size, out)
            System.arraycopy(out, 0, collected, offset, out.size)
            offset += out.size
        }
        assertEquals(25.0, dominantFrequency(collected), 2.0)

        val voice = FloatArray(block) { (0.5 * sin(2.0 * PI * 1000.0 * it / rate)).toFloat() }
        repeat(80) { processor.process(voice, voice.size, out) }
        assertEquals(0.42f, processor.currentDuck, 0.02f)
    }

    @Test
    fun `left and right channels are anti phase`() {
        val processor = DouyinV2Processor(rate)
        processor.updateParams(V2Params.defaults(rate))
        val input = FloatArray(block) { (0.3 * sin(2.0 * PI * 300.0 * it / rate)).toFloat() }
        val out = FloatArray(block * 2)
        processor.process(input, input.size, out)

        for (i in 0 until block) {
            assertEquals(out[2 * i], -out[2 * i + 1], 1e-6f)
        }
    }

    @Test
    fun `output is limited`() {
        val processor = DouyinV2Processor(rate)
        processor.updateParams(V2Params.defaults(rate).copy(outputLimit = 0.5f))
        val input = FloatArray(block) { (0.9 * sin(2.0 * PI * 440.0 * it / rate)).toFloat() }
        val out = FloatArray(block * 2)
        repeat(30) { processor.process(input, input.size, out) }

        var peak = 0f
        for (value in out) peak = maxOf(peak, abs(value))
        assertTrue("peak $peak must stay below the limit", peak <= 0.5001f)
    }

    // ------------------------------------------------------------------ helpers

    private fun rms(stereo: FloatArray): Float {
        var sum = 0.0
        for (value in stereo) sum += value.toDouble() * value.toDouble()
        return sqrt(sum / stereo.size).toFloat()
    }

    /**
     * 立体声是交错的，直接当成单声分析会把频谱折叠到奈奎斯特附近，
     * 所以这里先取左声道再做频谱估计。
     */
    private fun dominantFrequency(stereo: FloatArray): Double {
        val mono = FloatArray(stereo.size / 2) { stereo[2 * it] }
        val start = mono.size / 4
        val window = 8192
        if (start + window > mono.size) return 0.0
        val signal = mono
        var bestFrequency = 0.0
        var bestMagnitude = -1.0
        var frequency = 10.0
        while (frequency <= 200.0) {
            val magnitude = goertzel(signal, start, window, frequency)
            if (magnitude > bestMagnitude) {
                bestMagnitude = magnitude
                bestFrequency = frequency
            }
            frequency += 0.25
        }
        return bestFrequency
    }

    private fun goertzel(signal: FloatArray, offset: Int, length: Int, frequency: Double): Double {
        val omega = 2.0 * PI * frequency / rate
        val coefficient = 2.0 * cos(omega)
        var s0 = 0.0
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until length) {
            s0 = signal[offset + i] + coefficient * s1 - s2
            s2 = s1
            s1 = s0
        }
        val power = s1 * s1 + s2 * s2 - coefficient * s1 * s2
        return sqrt(power.coerceAtLeast(0.0))
    }
}
