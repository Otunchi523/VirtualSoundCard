package com.vsoundcard.app.shell

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * Client of the virtual-microphone daemon that runs as the shell uid.
 *
 * The daemon is started from a computer with
 * `adb shell "CLASSPATH=<apk> app_process / com.vsoundcard.app.shell.ShellAudioMain daemon <uid>"`
 * (see `tools/start_injector.ps1`). It registers the AOSP injector policy once and then
 * listens on 127.0.0.1:19120; this class connects, reads the one status line and hands
 * the socket's output stream to the engine, which writes the processed PCM into it.
 *
 * Closing the socket makes the daemon pause its injection track, so every recording
 * goes back to the phone's own microphone.
 */
class AdbInjectorClient(private val log: (String) -> Unit) {

    data class Status(
        val address: String,
        val rate: Int,
        val channels: Int,
        /** 守护进程是否把本 App 的 uid 排除在注入之外（否则我们只能用 CAMCORDER 采集）。 */
        val excludesSelf: Boolean,
        val raw: String,
    )

    private var socket: Socket? = null
    private var stream: OutputStream? = null

    var status: Status? = null
        private set

    val outputStream: OutputStream? get() = stream

    /** Connects and reads the status line; null when no daemon is listening. */
    fun connect(timeoutMs: Int = 1500): Status? {
        close()
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(HOST, PORT), timeoutMs)
            s.soTimeout = 3000
            val line = readLine(s.getInputStream())
                ?: throw IllegalStateException("守护进程没有返回状态行")
            s.soTimeout = 0
            val parsed = parse(line)
            socket = s
            stream = s.getOutputStream()
            status = parsed
            parsed
        } catch (e: Exception) {
            log("ADB 注入器连接失败：${e.javaClass.simpleName}: ${e.message}")
            close()
            null
        }
    }

    fun close() {
        runCatching { stream?.close() }
        runCatching { socket?.close() }
        stream = null
        socket = null
        status = null
    }

    /** 逐字节读到换行为止：状态行很短，而且不能多读（后面是二进制 PCM 通道）。 */
    private fun readLine(input: InputStream): String? {
        val bytes = java.io.ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
            if (b == '\n'.code) return bytes.toString("UTF-8")
            bytes.write(b)
        }
    }

    companion object {
        const val HOST = "127.0.0.1"
        const val PORT = 19120

        /** `VSC1 status=ok addr=<registration> rate=48000 channels=2 excludesSelf=<0|1>` */
        fun parse(line: String): Status {
            val fields = line.trim().split(' ').associate { part ->
                val index = part.indexOf('=')
                if (index <= 0) part to "" else part.substring(0, index) to part.substring(index + 1)
            }
            return Status(
                address = fields["addr"].orEmpty(),
                rate = fields["rate"]?.toIntOrNull() ?: 48000,
                channels = fields["channels"]?.toIntOrNull() ?: 2,
                excludesSelf = fields["excludesSelf"] == "1",
                raw = line.trim(),
            )
        }

        /** 连一下再断开，只为看守护进程在不在。 */
        fun probe(log: (String) -> Unit): Status? {
            val client = AdbInjectorClient(log)
            val status = client.connect()
            client.close()
            return status
        }
    }
}
