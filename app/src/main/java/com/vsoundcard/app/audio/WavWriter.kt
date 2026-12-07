package com.vsoundcard.app.audio

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/** Minimal streaming PCM (16 bit) WAV writer. */
class WavWriter(private val file: File, val sampleRate: Int, val channels: Int) {

    private val stream = BufferedOutputStream(FileOutputStream(file))
    private val byteBuffer = ByteArray(8192)
    private var dataBytes = 0L

    init {
        writePlaceholderHeader()
    }

    fun write(samples: ShortArray, count: Int) {
        if (count <= 0) return
        var written = 0
        while (written < count) {
            val chunk = minOf(count - written, byteBuffer.size / 2)
            for (i in 0 until chunk) {
                val v = samples[written + i].toInt()
                byteBuffer[i * 2] = (v and 0xFF).toByte()
                byteBuffer[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            stream.write(byteBuffer, 0, chunk * 2)
            dataBytes += chunk * 2L
            written += chunk
        }
    }

    fun close() {
        try {
            stream.flush()
            stream.close()
        } catch (_: Exception) {
            // The file is closed below anyway.
        }
        patchSizes()
    }

    val bytesWritten: Long get() = dataBytes

    private fun writePlaceholderHeader() {
        val header = ByteArray(44)
        // "RIFF"
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        // "WAVE"
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        // "fmt "
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        // "data"
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        // fmt chunk size (16), PCM format, channels, sample rate, byte rate,
        // block align and bits per sample. The 16 bit fields must be written as
        // two bytes, otherwise they would overwrite the neighbouring chunk id.
        writeInt(header, 16, 16)
        writeShort(header, 1, 20)
        writeShort(header, channels, 22)
        writeInt(header, sampleRate, 24)
        writeInt(header, sampleRate * channels * 2, 28)
        writeShort(header, channels * 2, 32)
        writeShort(header, 16, 34)
        stream.write(header)
    }

    private fun patchSizes() {
        try {
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(4)
                writeIntLE(raf, (36 + dataBytes).toInt())
                raf.seek(40)
                writeIntLE(raf, dataBytes.toInt())
            }
        } catch (_: Exception) {
            // Leave the placeholder sizes in place; the PCM data is still intact.
        }
    }

    private fun writeInt(target: ByteArray, value: Int, offset: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
        target[offset + 2] = ((value shr 16) and 0xFF).toByte()
        target[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun writeShort(target: ByteArray, value: Int, offset: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun writeIntLE(raf: RandomAccessFile, value: Int) {
        raf.write(value and 0xFF)
        raf.write((value shr 8) and 0xFF)
        raf.write((value shr 16) and 0xFF)
        raf.write((value shr 24) and 0xFF)
    }
}
