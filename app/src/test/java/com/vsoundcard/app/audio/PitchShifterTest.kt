package com.vsoundcard.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * JVM tests for the pure Kotlin signal processing. They run on the build machine
 * (`./gradlew testDebugUnitTest`), so the pitch shifter is verified without
 * needing a device.
 */
class PitchShifterTest {

    private val sampleRate = 48000
    private val inputFrequency = 440.0

    @Test
    fun `no shift keeps the original frequency`() {
        val detected = detectPitch(inputFrequency, 0f)
        assertEquals(inputFrequency, detected, inputFrequency * 0.03)
    }

    @Test
    fun `seven semitones up shifts the frequency`() {
        val semitones = 7f
        val expected = inputFrequency * Math.pow(2.0, semitones / 12.0)
        val detected = detectPitch(inputFrequency, semitones)
        assertEquals(expected, detected, expected * 0.04)
    }

    @Test
    fun `five semitones down shifts the frequency`() {
        val semitones = -5f
        val expected = inputFrequency * Math.pow(2.0, semitones / 12.0)
        val detected = detectPitch(inputFrequency, semitones)
        assertEquals(expected, detected, expected * 0.04)
    }

    @Test
    fun `time stretcher keeps the duration proportional to the ratio`() {
        val ratio = 1.5f
        val stretcher = WsolaTimeStretch(ratio)
        val input = FloatArray(sampleRate) { (0.4 * sin(2 * PI * 300.0 * it / sampleRate)).toFloat() }

        var total = 0
        val buffer = FloatArray(4096)
        var position = 0
        while (position < input.size) {
            val chunk = min(1024, input.size - position)
            stretcher.write(input, position, chunk)
            position += chunk
            while (true) {
                val produced = stretcher.read(buffer)
                if (produced <= 0) break
                total += produced
            }
        }
        // Drain whatever is still buffered inside the stretcher.
        while (true) {
            val produced = stretcher.read(buffer)
            if (produced <= 0) break
            total += produced
        }

        val expected = input.size * ratio
        assertTrue(
            "expected roughly $expected stretched samples, got $total",
            abs(total - expected) < input.size * 0.05
        )
    }

    @Test
    fun `wav writer produces a valid riff header`() {
        val file = File.createTempFile("vsc-test", ".wav")
        val samples = ShortArray(1000) { (it % 100 - 50).toShort() }
        val writer = WavWriter(file, sampleRate, 2)
        writer.write(samples, samples.size)
        writer.close()

        val bytes = file.readBytes()
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals("WAVE", String(bytes, 8, 4))
        assertEquals("fmt ", String(bytes, 12, 4))
        assertEquals("data", String(bytes, 36, 4))
        assertEquals(16, readIntLe(bytes, 16))
        assertEquals(1, readShortLe(bytes, 20))
        assertEquals(2, readShortLe(bytes, 22))
        assertEquals(sampleRate, readIntLe(bytes, 24))
        assertEquals(sampleRate * 4, readIntLe(bytes, 28))
        assertEquals(4, readShortLe(bytes, 32))
        assertEquals(16, readShortLe(bytes, 34))
        assertEquals(samples.size * 2, readIntLe(bytes, 40))
        assertEquals(36 + samples.size * 2, readIntLe(bytes, 4))
        file.delete()
    }

    // ------------------------------------------------------------------ helpers

    /** Runs the shifter over a sine wave and returns the dominant frequency. */
    private fun detectPitch(frequency: Double, semitones: Float): Double {
        val shifter = PitchShifter()
        shifter.setSemitones(semitones)

        val total = sampleRate
        val input = FloatArray(total) {
            (0.5 * sin(2.0 * PI * frequency * it / sampleRate)).toFloat()
        }
        val output = FloatArray(total)

        var position = 0
        while (position < total) {
            val chunk = min(1024, total - position)
            val inChunk = input.copyOfRange(position, position + chunk)
            val outChunk = FloatArray(chunk)
            shifter.process(inChunk, chunk, outChunk)
            System.arraycopy(outChunk, 0, output, position, chunk)
            position += chunk
        }

        return dominantFrequency(output, total)
    }

    /** Scans the spectrum with a Goertzel filter and returns the strongest bin. */
    private fun dominantFrequency(signal: FloatArray, length: Int): Double {
        val start = length / 4
        val window = 8192
        if (start + window > length) return 0.0

        var bestFrequency = 0.0
        var bestMagnitude = -1.0
        var frequency = 100.0
        while (frequency <= 2000.0) {
            val magnitude = goertzel(signal, start, window, frequency, sampleRate)
            if (magnitude > bestMagnitude) {
                bestMagnitude = magnitude
                bestFrequency = frequency
            }
            frequency += 1.0
        }
        return bestFrequency
    }

    private fun goertzel(signal: FloatArray, offset: Int, length: Int, frequency: Double, rate: Int): Double {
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

    private fun readIntLe(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readShortLe(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }
}
