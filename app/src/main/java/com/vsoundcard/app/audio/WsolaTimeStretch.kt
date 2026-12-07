package com.vsoundcard.app.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * WSOLA (waveform similarity overlap-add) time stretcher.
 *
 * Plain overlap-add cannot time scale: once the synthesis hop differs from the
 * analysis hop, every overlapping frame lands on the output grid with a
 * different phase, so the spectrum spreads instead of being stretched (measured
 * on a 440 Hz sine the plain OLA came out at 418 Hz).
 *
 * WSOLA fixes that by searching around the nominal analysis position for the
 * offset whose waveform best continues the previous frame. The frames stay
 * phase coherent, so the output keeps the original pitch while its duration
 * changes by the requested ratio.
 */
class WsolaTimeStretch(ratio: Float) {

    private val stretchRatio = ratio.coerceIn(0.5f, 2.0f)
    private val hopSynthesis = max(1, (HOP_ANALYSIS * stretchRatio).roundToInt())
    private val searchRadius = 64
    private val compareLength = 256

    private val window = FloatArray(FRAME) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / FRAME))).toFloat()
    }

    // Stretched output ring plus the accumulated synthesis window weights.
    private val stretched = FloatArray(CAPACITY)
    private val windowSum = FloatArray(CAPACITY)

    // Input FIFO holding samples starting at absolute position [fifoStart].
    private val input = FloatArray(INPUT_CAPACITY)
    private var inputHead = 0
    private var inputSize = 0
    private var fifoStart = 0L

    /** Absolute input position the next frame would start at without correction. */
    private var nominalPosition = 0L

    /** Absolute input position the previous frame was actually taken from. */
    private var previousFrameStart = 0L
    private var havePrevious = false

    private var readPosition = 0L
    private var framesDone = 0

    /** Appends [count] samples from [src] starting at [offset] to the input FIFO. */
    fun write(src: FloatArray, offset: Int, count: Int) {
        if (count <= 0) return
        var n = count
        var o = offset
        if (n > INPUT_CAPACITY - inputSize) {
            // The mixer fell behind: make room by dropping the oldest data.
            var drop = n - (INPUT_CAPACITY - inputSize)
            val fromBuffer = minOf(drop, inputSize)
            inputHead = (inputHead + fromBuffer) % INPUT_CAPACITY
            inputSize -= fromBuffer
            fifoStart += fromBuffer
            drop -= fromBuffer
            if (drop > 0) {
                n -= drop
                o += drop
                fifoStart += drop
            }
        }
        for (i in 0 until n) {
            input[(inputHead + inputSize) % INPUT_CAPACITY] = src[o + i]
            inputSize++
        }
    }

    /**
     * Writes stretched samples into [dst] and returns how many were produced.
     * A stretched position is only released once every frame that overlaps it
     * has been folded in.
     */
    fun read(dst: FloatArray): Int {
        processFrames()
        var produced = 0
        while (produced < dst.size) {
            if (readPosition / hopSynthesis >= framesDone) break
            val idx = (readPosition % CAPACITY).toInt()
            val weight = windowSum[idx]
            dst[produced++] = if (weight > MIN_WEIGHT) stretched[idx] / weight else 0f
            readPosition++
        }
        return produced
    }

    private fun processFrames() {
        while (true) {
            val required = nominalPosition + searchRadius + FRAME
            if (required - fifoStart > inputSize) break
            val chosen = chooseSegment()
            val base = inputHead + (chosen - fifoStart).toInt()
            for (i in 0 until FRAME) {
                val s = input[(base + i) % INPUT_CAPACITY]
                val w = window[i]
                val idx = ((framesDone.toLong() * hopSynthesis + i) % CAPACITY).toInt()
                stretched[idx] += s * w
                windowSum[idx] += w
            }
            framesDone++
            previousFrameStart = chosen
            havePrevious = true
            nominalPosition += HOP_ANALYSIS
            dropOldInput()
        }
    }

    /**
     * Picks the analysis offset whose waveform best continues the previous
     * frame, which is what keeps the pitch intact.
     */
    private fun chooseSegment(): Long {
        if (!havePrevious) return nominalPosition
        val target = previousFrameStart + hopSynthesis
        var bestDelta = 0
        var bestScore = Float.NEGATIVE_INFINITY
        var delta = -searchRadius
        while (delta <= searchRadius) {
            val candidate = nominalPosition + delta
            var score = 0f
            var i = 0
            while (i < compareLength) {
                score += sampleAt(candidate + i) * sampleAt(target + i)
                i++
            }
            if (score > bestScore) {
                bestScore = score
                bestDelta = delta
            }
            delta++
        }
        return nominalPosition + bestDelta
    }

    private fun sampleAt(absolute: Long): Float {
        val offset = (absolute - fifoStart).toInt()
        val index = (inputHead + offset) % INPUT_CAPACITY
        return input[if (index < 0) index + INPUT_CAPACITY else index]
    }

    /** Releases input that no future frame can reference any more. */
    private fun dropOldInput() {
        val continuityFrom = if (havePrevious) previousFrameStart + hopSynthesis else nominalPosition
        val keepFrom = min(nominalPosition - searchRadius, continuityFrom)
        val drop = (keepFrom - fifoStart).toInt()
        if (drop > 0 && drop <= inputSize) {
            inputHead = (inputHead + drop) % INPUT_CAPACITY
            inputSize -= drop
            fifoStart += drop
        }
    }

    companion object {
        const val FRAME = 1024
        const val HOP_ANALYSIS = 256
        private const val CAPACITY = 1 shl 16
        private const val INPUT_CAPACITY = 1 shl 14
        private const val MIN_WEIGHT = 0.2f
    }
}
