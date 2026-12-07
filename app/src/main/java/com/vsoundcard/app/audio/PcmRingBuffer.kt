package com.vsoundcard.app.audio

/**
 * Small lock protected FIFO of float samples.
 *
 * Used to decouple the capture threads (which block on the AudioRecord) from the
 * mixer thread (which must always have a full chunk available). When the buffer
 * is full the oldest samples are dropped, which keeps the latency bounded.
 */
class PcmRingBuffer(capacityFrames: Int) {

    private val capacity = maxOf(1024, capacityFrames)
    private val data = FloatArray(capacity)
    private var head = 0
    private var size = 0

    val available: Int
        @Synchronized get() = size

    @Synchronized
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
        }
        for (i in 0 until n) {
            data[(head + size) % capacity] = src[o + i]
            size++
        }
    }

    /** Reads up to [count] samples into [dst]; returns the number actually read. */
    @Synchronized
    fun read(dst: FloatArray, count: Int): Int {
        val n = minOf(count, size)
        for (i in 0 until n) dst[i] = data[(head + i) % capacity]
        head = (head + n) % capacity
        size -= n
        return n
    }

    @Synchronized
    fun clear() {
        head = 0
        size = 0
    }
}
