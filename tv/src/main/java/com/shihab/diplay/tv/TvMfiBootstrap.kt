package com.shihab.diplay.tv

import android.content.Context
import android.os.Environment
import com.shilapi.xcertplay.compat.noBackupFilesDirCompat
import com.shilapi.xcertplay.mfi.LocalMfiAuthenticationClient
import java.io.File

internal data class MfiStatus(
    val ready: Boolean,
    val summary: String,
    val privateDir: File,
    val externalDropDir: File,
)

/**
 * Prepares offline MFi files (`identity.pk8` and `certificate.p7b`) for Android 4.4 TVs.
 *
 * Lookup order:
 * 1. Already installed in app-private `offline-mfi/`
 * 2. Bundled APK assets (`assets/offline-mfi/`, when built with `DIPLAY_AUTH_ASSETS_DIR`)
 * 3. External drop folders (`/sdcard/diplay-mfi/` or app external `files/offline-mfi/`),
 *    so credentials can be pushed via `adb push` without rebuilding the APK.
 */
internal object TvMfiBootstrap {
    private val REQUIRED_FILES = listOf("identity.pk8", "certificate.p7b")

    fun inspectAndSync(context: Context): MfiStatus {
        val privateDir = File(context.noBackupFilesDirCompat(), LocalMfiAuthenticationClient.DIRECTORY)
        val externalDropDir = File(Environment.getExternalStorageDirectory(), "diplay-mfi")

        if (validateDir(privateDir) == null) {
            return MfiStatus(true, "本地 MFi 证书已就绪 (${privateDir.absolutePath})", privateDir, externalDropDir)
        }

        // 1) Try APK assets (if built with DIPLAY_AUTH_ASSETS_DIR)
        if (copyFromAssets(context, privateDir)) {
            val error = validateDir(privateDir)
            if (error == null) {
                return MfiStatus(true, "已从安装包导入 MFi 证书", privateDir, externalDropDir)
            }
        }

        // 2) Try external drop directories (adb push without rebuilding)
        val candidates = listOfNotNull(
            externalDropDir,
            context.getExternalFilesDir(null)?.let { File(it, LocalMfiAuthenticationClient.DIRECTORY) },
        )
        for (source in candidates) {
            if (REQUIRED_FILES.all { File(source, it).let { f -> f.isFile && f.length() > 0 } }) {
                if (copyFromDir(source, privateDir)) {
                    val error = validateDir(privateDir)
                    if (error == null) {
                        return MfiStatus(true, "已从 ${source.absolutePath} 导入 MFi 证书", privateDir, externalDropDir)
                    }
                    return MfiStatus(false, "证书校验失败: $error", privateDir, externalDropDir)
                }
            }
        }

        return MfiStatus(
            ready = false,
            summary = "未检测到本地 MFi 证书（可将 identity.pk8 和 certificate.p7b 放入 ${externalDropDir.absolutePath}，或切换远程/CH341）",
            privateDir = privateDir,
            externalDropDir = externalDropDir,
        )
    }

    private fun validateDir(dir: File): String? {
        if (!dir.isDirectory) return "missing"
        return runCatching { LocalMfiAuthenticationClient.load(dir) }
            .exceptionOrNull()
            ?.let { it.message ?: it.javaClass.simpleName }
    }

    private fun copyFromAssets(context: Context, target: File): Boolean = runCatching {
        val staging = File(target.parentFile, "offline-mfi-staging")
        staging.deleteRecursively()
        check(staging.mkdirs())
        try {
            for (name in REQUIRED_FILES) {
                context.assets.open("offline-mfi/$name").use { input ->
                    File(staging, name).outputStream().use { output -> input.copyTo(output) }
                }
            }
            target.deleteRecursively()
            check(staging.renameTo(target))
            true
        } finally {
            staging.deleteRecursively()
        }
    }.getOrDefault(false)

    private fun copyFromDir(source: File, target: File): Boolean = runCatching {
        val staging = File(target.parentFile, "offline-mfi-staging")
        staging.deleteRecursively()
        check(staging.mkdirs())
        try {
            for (name in REQUIRED_FILES) {
                File(source, name).inputStream().use { input ->
                    File(staging, name).outputStream().use { output -> input.copyTo(output) }
                }
            }
            target.deleteRecursively()
            check(staging.renameTo(target))
            true
        } finally {
            staging.deleteRecursively()
        }
    }.getOrDefault(false)
}
