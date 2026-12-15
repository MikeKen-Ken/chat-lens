package com.chatlens.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.chatlens.core.update.AppReleaseInfo
import com.chatlens.core.update.AppUpdateChecker
import com.chatlens.core.update.DownloadProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

sealed interface ApkInstallLaunchResult {
    data object Launched : ApkInstallLaunchResult
    data object NeedsInstallPermission : ApkInstallLaunchResult
    data class Failed(val message: String) : ApkInstallLaunchResult
}

/**
 * Manages cached APK download, cleanup of stale installers, unknown-source permission check,
 * and system package installer launch via FileProvider.
 */
object ApkUpdateInstaller {

    private const val UPDATES_DIR = "updates"

    fun resolveAppVersionName(context: Context): String = runCatching {
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0L),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        pkgInfo.versionName?.trim().orEmpty().ifBlank { "0.3.1" }
    }.getOrDefault("0.3.1")

    fun resolveTargetApkFile(context: Context, release: AppReleaseInfo): File {
        val dir = File(context.cacheDir, UPDATES_DIR)
        if (!dir.exists()) dir.mkdirs()
        val safeName = release.apkName
            .ifBlank { "ChatLens-${release.tagName}.apk" }
            .replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
        return File(dir, safeName)
    }

    fun cleanupStaleApks(context: Context, keepFileName: String? = null) {
        val dir = File(context.cacheDir, UPDATES_DIR)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { file ->
            if (file.name != keepFileName) {
                runCatching { file.delete() }
            }
        }
    }

    suspend fun downloadReleaseApk(
        context: Context,
        checker: AppUpdateChecker,
        release: AppReleaseInfo,
        onProgress: (DownloadProgress) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val target = resolveTargetApkFile(context, release)
        cleanupStaleApks(context, keepFileName = target.name)
        checker.downloadApk(release, target, onProgress)
    }

    fun canRequestPackageInstalls(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun launchInstaller(context: Context, apkFile: File): ApkInstallLaunchResult {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return ApkInstallLaunchResult.Failed("安装包文件不存在，请重新下载。")
        }
        if (!canRequestPackageInstalls(context)) {
            return ApkInstallLaunchResult.NeedsInstallPermission
        }
        return runCatching {
            val authority = "${context.packageName}.fileprovider"
            val apkUri = FileProvider.getUriForFile(context, authority, apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            ApkInstallLaunchResult.Launched
        }.getOrElse { err ->
            ApkInstallLaunchResult.Failed("无法拉起系统安装器：${err.message ?: err.javaClass.simpleName}")
        }
    }
}
