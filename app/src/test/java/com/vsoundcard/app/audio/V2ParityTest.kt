package com.vsoundcard.app.audio

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * 跨语言一致性测试：用 [tools/v2_signal.py] 生成的同一段信号跑 Kotlin 版 V2，
 * 把输出写到 `tools/v2_kotlin_out.wav`，再由 `tools/v2_compare.py` 与 Python 版
 * 引擎的输出逐样本对拍。
 *
 * 参考输入不存在时直接跳过（纯 Kotlin 环境也能跑测试）。
 */
class V2ParityTest {

    private val toolsDir = File("../tools")
    private val inputFile = File(toolsDir, "v2_input_mono.wav")
    private val outputFile = File(toolsDir, "v2_kotlin_out.wav")

    @Test
    fun `render the reference signal through the Kotlin V2 chain`() {
        if (!inputFile.exists()) {
            println("reference input missing, run: python tools/v2_signal.py")
            return
        }
        val input = readMonoWav(inputFile)
        assertTrue("reference input should not be empty", input.isNotEmpty())

        val processor = DouyinV2Processor(48000)
        processor.updateParams(V2Params.defaults(48000))

        val block = 1024
        val out = FloatArray(block * 2)
        val output = ArrayList<Float>(input.size * 2)
        var position = 0
        while (position < input.size) {
            val count = minOf(block, input.size - position)
            val chunk = input.copyOfRange(position, position + count)
            processor.process(chunk, count, out)
            for (i in 0 until count * 2) output.add(out[i])
            position += count
        }

        writeStereoWav(outputFile, output)
        println("wrote $outputFile  samples=${output.size}  gain=${processor.currentGain} duck=${processor.currentDuck}")
    }

    private fun readMonoWav(file: File): FloatArray {
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(44)
            raf.readFully(header)
            val dataSize = raf.length() - 44
            val raw = ByteArray(dataSize.toInt())
            raf.readFully(raw)
            val samples = FloatArray(raw.size / 2)
            for (i in samples.indices) {
                val low = raw[2 * i].toInt() and 0xFF
                val high = raw[2 * i + 1].toInt()
                samples[i] = ((high shl 8) or low).toShort() / 32768f
            }
            return samples
        }
    }

    private fun writeStereoWav(file: File, samples: List<Float>) {
        val out = file.outputStream()
        val header = ByteArray(44)
        fun put(tag: String, offset: Int) {
            for (i in tag.indices) header[offset + i] = tag[i].code.toByte()
        }
        put("RIFF", 0)
        put("WAVE", 8)
        put("fmt ", 12)
        put("data", 36)
        fun int32(value: Int, offset: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
            header[offset + 2] = ((value shr 16) and 0xFF).toByte()
            header[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun int16(value: Int, offset: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        val dataBytes = samples.size * 2
        int32(36 + dataBytes, 4)
        int32(16, 16)
        int16(1, 20)
        int16(2, 22)
        int32(48000, 24)
        int32(48000 * 4, 28)
        int16(4, 32)
        int16(16, 34)
        int32(dataBytes, 40)
        out.write(header)

        val body = ByteArray(dataBytes)
        for (i in samples.indices) {
            val v = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt()
            body[2 * i] = (v and 0xFF).toByte()
            body[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        out.write(body)
        out.flush()
        out.close()
        assertTrue(abs(samples.size.toLong()) > 0)
    }
}
