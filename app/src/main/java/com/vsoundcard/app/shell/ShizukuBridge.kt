package com.vsoundcard.app.shell

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess

/**
 * Bridges to Shizuku, which grants a shell uid without root.
 *
 * With the shell uid the app can
 *  - record the system mix through the privileged `REMOTE_SUBMIX` source, which
 *    reaches audio that the MediaProjection based capture is not allowed to see,
 *  - inject audio into the call uplink,
 *  - dump the audio policy of the device for diagnostics.
 */
class ShizukuBridge(
    private val context: Context,
    private val log: (String) -> Unit
) {

    companion object {
        const val REQUEST_CODE = 0x5643
        private const val TAG = "ShizukuBridge"
        private const val HELPER_CLASS = "com.vsoundcard.app.shell.ShellAudioMain"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

        fun requestPermission() {
            runCatching { Shizuku.requestPermission(REQUEST_CODE) }
        }
    }

    /** True when the Shizuku manager is installed on this device. */
    val isInstalled: Boolean
        get() = try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: Exception) {
            false
        }

    /** True when the Shizuku service is running and this app may use it. */
    val isReady: Boolean
        get() = runCatching {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    /** Human readable state for the UI. */
    fun stateLabel(): String = when {
        !isInstalled -> "未安装 Shizuku"
        !Shizuku.pingBinder() ->
            "Shizuku 已安装但服务未运行 → 点「打开 Shizuku 启动服务」按提示用无线调试启动"
        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED ->
            "Shizuku 已运行，但还没授权本 App → 点「请求 Shizuku 授权」"
        else -> "Shizuku 就绪（shell 权限）"
    }

    /** Starts the privileged system mixer recorder; stdout carries raw PCM. */
    fun startShellCapture(): ShizukuRemoteProcess? {
        if (!isReady) {
            log("Shizuku 未就绪，无法启动 shell 内录")
            return null
        }
        return launch("capture")
    }

    /**
     * Starts the **virtual microphone** helper: it registers an injector audio policy as
     * the shell (which holds MODIFY_AUDIO_ROUTING) and plays the PCM arriving on stdin
     * into every app that captures with VOICE_COMMUNICATION / MIC / DEFAULT.
     *
     * This is what lets the live companion record our processed voice instead of the
     * phone's microphone — and it never touches the physical mic, so the two apps no
     * longer fight over it.
     */
    fun startShellInjector(): ShizukuRemoteProcess? {
        if (!isReady) {
            log("Shizuku 未就绪，无法启动虚拟麦克风注入器")
            return null
        }
        return launch("injector")
    }

    /** Starts the call uplink injector; stdin accepts raw PCM. */
    fun startShellInjection(): ShizukuRemoteProcess? {
        if (!isReady) {
            log("Shizuku 未就绪，无法启动通话注入")
            return null
        }
        return launch("inject")
    }

    /** Runs a shell command and returns its output. */
    fun runShellCommand(command: Array<String>): String? {
        if (!isReady) return null
        return try {
            val process = Shizuku.newProcess(command, null, null)
            val output = process.inputStream.bufferedReader().readText()
            process.destroy()
            output
        } catch (e: Exception) {
            Log.w(TAG, "shell command failed", e)
            log("执行 ${command.joinToString(" ")} 失败: ${e.message}")
            null
        }
    }

    private fun launch(mode: String): ShizukuRemoteProcess? = try {
        val apkPath = context.applicationInfo.sourceDir
        val env = arrayOf("CLASSPATH=$apkPath")
        val command = arrayOf("/system/bin/app_process", "/system/bin", HELPER_CLASS, mode)
        val process = Shizuku.newProcess(command, env, null)
        log("已启动 shell 进程：$mode")
        process
    } catch (e: Exception) {
        Log.w(TAG, "cannot start shell helper", e)
        log("启动 shell 进程失败：${e.message}")
        null
    }
}
