package com.vsoundcard.app.shell

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.URL

/**
 * 内置 Shizuku 的安装与启动辅助。
 *
 * App 的 assets 里带了官方 Shizuku v13.6.0 的安装包（由 Rikka 官方签名），
 * 点一下即可调起系统安装器完成安装，不需要用户自己去下载。
 *
 * > Android 不允许应用静默安装其它应用（`INSTALL_PACKAGES` 是系统级权限），
 * > 所以「装完本 APK 就自动装好 Shizuku」在系统层面做不到；能做到的最接近形态是
 * > 内置安装包 + 一键调起系统安装器，用户点一次「安装」即可。
 */
object ShizukuInstaller {

    private const val TAG = "ShizukuInstaller"
    private const val ASSET_NAME = "shizuku.apk"
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val SHIZUKU_MAIN_ACTIVITY = "moe.shizuku.manager.MainActivity"
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/RikkaApps/Shizuku/releases/latest"

    /** Shizuku v13 的免 root 启动命令（官方 release notes 给的），需要从 ADB/终端执行。 */
    const val START_COMMAND =
        "apk_path=\$(pm path moe.shizuku.privileged.api) && " +
            "apk_path=\${apk_path#package:} && \$(dirname \$apk_path)/lib/*/libshizuku.so"

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    /** 释放内置 APK 并调起系统安装器。 */
    fun install(context: Context, log: (String) -> Unit): Boolean {
        return try {
            val target = File(context.cacheDir, ASSET_NAME)
            if (!target.exists() || target.length() == 0L) {
                context.assets.open(ASSET_NAME).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                log("已释放内置 Shizuku 安装包：${target.length()} 字节")
            }
            launchInstaller(context, target, log)
        } catch (e: Exception) {
            Log.w(TAG, "cannot install shizuku", e)
            log("调起系统安装器失败：${e.message}")
            false
        }
    }

    /** 在线获取 GitHub 上的最新 Shizuku 并调起系统安装器（内置包缺失时的兜底）。 */
    fun downloadLatestAndInstall(context: Context, log: (String) -> Unit) {
        Thread {
            try {
                log("正在查询 Shizuku 最新版本 ...")
                val json = URL(LATEST_RELEASE_API).openStream()
                    .use { it.readBytes().toString(Charsets.UTF_8) }
                val release = JSONObject(json)
                val assets = release.optJSONArray("assets")
                var downloadUrl: String? = null
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        if (asset.optString("name").endsWith(".apk")) {
                            downloadUrl = asset.optString("browser_download_url")
                            break
                        }
                    }
                }
                if (downloadUrl.isNullOrEmpty()) {
                    log("GitHub 上没有找到 APK 资源")
                    return@Thread
                }
                log("下载 $downloadUrl")
                val target = File(context.cacheDir, ASSET_NAME)
                URL(downloadUrl).openStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                log("下载完成 ${target.length()} 字节，调起安装器")
                launchInstaller(context, target, log)
            } catch (e: Exception) {
                Log.w(TAG, "cannot download shizuku", e)
                log("在线下载失败：${e.message}")
            }
        }.start()
    }

    private fun launchInstaller(context: Context, target: File, log: (String) -> Unit): Boolean {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            target
        )
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        log("已调起系统安装器，点「安装」完成 Shizuku 安装")
        return true
    }

    /** 打开已安装的 Shizuku 管理界面（用来启动服务）。 */
    fun openManager(context: Context): Boolean = try {
        val intent = Intent()
            .setClassName(SHIZUKU_PACKAGE, SHIZUKU_MAIN_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        Log.w(TAG, "cannot open shizuku", e)
        false
    }

    /** 把无线调试启动命令复制到剪贴板。 */
    fun copyStartCommand(context: Context, log: (String) -> Unit) {
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("shizuku-start", START_COMMAND))
            log("启动命令已复制：$START_COMMAND")
        } catch (e: Exception) {
            log("复制失败：${e.message}")
        }
    }
}
