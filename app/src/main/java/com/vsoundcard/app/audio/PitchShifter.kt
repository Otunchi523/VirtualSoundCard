package com.vsoundcard.app.audio

import kotlin.math.abs

/**
 * Streaming linear resampler.
 *
 * Reading with a [step] greater than 1 consumes the input faster than it is
 * produced, which multiplies the pitch by [step] and shortens the stream by the
 * same factor.
 */
class LinearResampler(private val step: Float) {

    private val capacity = CAPACITY
    private val buffer = FloatArray(capacity)
    private var head = 0
    private var size = 0

    /** Fractional read offset relative to [head]. */
    private var position = 0f

    fun write(src: FloatArray, offset: Int, count: Int) {
        if (count <= 0) return
        var n = count
        var o = offset
        if (n > capacity - size) {
            // Make room by dropping the oldest samples.
            var drop = n - (capacity - size)
            val fromBuffer = minOf(drop, size)
            head = (head + fromBuffer) % capacity
            size -= fromBuffer
            drop -= fromBuffer
            if (drop > 0) {
                n -= drop
                o += drop
            }
            position = 0f
        }
        for (i in 0 until n) {
            buffer[(head + size) % capacity] = src[o + i]
            size++
        }
    }

    fun read(dst: FloatArray): Int {
        var produced = 0
        while (produced < dst.size) {
            val i = position.toInt()
            if (i + 1 >= size) break
            val frac = position - i
            val a = buffer[(head + i) % capacity]
            val b = buffer[(head + i + 1) % capacity]
            dst[produced++] = a + (b - a) * frac
            position += step
            val whole = position.toInt()
            if (whole > 0) {
                head = (head + whole) % capacity
                size -= whole
                position -= whole
            }
        }
        return produced
    }

    companion object {
        private const val CAPACITY = 1 shl 14
    }
}

/**
 * Pitch shifter built from a time stretcher followed by a resampler.
 *
 * Stretching by [ratio] and then resampling by the same [ratio] multiplies the
 * pitch by [ratio] while the total duration stays the same.
 */
class PitchShifter {

    private var ratio = 1f
    private var stretcher = WsolaTimeStretch(1f)
    private var resampler = LinearResampler(1f)

    private val outputFifo = PcmRingBuffer(1 shl 14)
    private val stretchBuffer = FloatArray(1 shl 13)
    private val resampleBuffer = FloatArray(1 shl 13)

    var semitones: Float = 0f
        private set

    /** Sets the shift in semitones; the processing pipeline is rebuilt on change. */
    fun setSemitones(value: Float) {
        val clamped = value.coerceIn(-12f, 12f)
        val next = Math.pow(2.0, (clamped / 12.0).toDouble()).toFloat()
        if (abs(next - ratio) < 1e-4f && abs(clamped - semitones) < 1e-3f) return
        semitones = clamped
        ratio = next
        stretcher = WsolaTimeStretch(next)
        resampler = LinearResampler(next)
        outputFifo.clear()
    }

    /**
     * Processes [count] mono samples from [input] into [dst].
     * Always fills [dst] completely; missing samples are zeros during start-up.
     */
    fun process(input: FloatArray, count: Int, dst: FloatArray): Int {
        if (count <= 0) return 0
        stretcher.write(input, 0, count)
        val stretched = stretcher.read(stretchBuffer)
        if (stretched > 0) resampler.write(stretchBuffer, 0, stretched)
        val resampled = resampler.read(resampleBuffer)
        if (resampled > 0) outputFifo.write(resampleBuffer, 0, resampled)
        val produced = outputFifo.read(dst, count)
        if (produced < count) java.util.Arrays.fill(dst, produced, count, 0f)
        return count
    }
}
