package com.chatlens.app.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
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
import java.security.MessageDigest

sealed interface ApkInstallLaunchResult {
    data object Launched : ApkInstallLaunchResult
    data object NeedsInstallPermission : ApkInstallLaunchResult
    data class Failed(val message: String) : ApkInstallLaunchResult
}

/**
 * Manages cached APK download, cleanup of stale installers, unknown-source permission check,
 * pre-install verification (path, SHA-256, packageName, anti-downgrade versionCode, signing cert),
 * and system package installer launch via FileProvider.
 */
object ApkUpdateInstaller {

    private const val UPDATES_DIR = "updates"
    private const val FALLBACK_APK_NAME = "ChatLens-update.apk"

    fun resolveAppVersionName(context: Context): String = runCatching {
        val pkgInfo = getInstalledPackageInfo(context, flags = 0)
        pkgInfo.versionName?.trim().orEmpty().ifBlank { "0.0.0" }
    }.getOrDefault("0.0.0")

    fun resolveTargetApkFile(context: Context, release: AppReleaseInfo): File {
        val dir = File(context.cacheDir, UPDATES_DIR)
        if (!dir.exists()) dir.mkdirs()
        val rawCandidate = release.apkName.ifBlank { "ChatLens-${release.tagName}.apk" }
        val safeName = sanitizeApkFileName(rawCandidate)
        val candidate = File(dir, safeName)
        val dirCanonical = dir.canonicalPath
        val candidateCanonical = candidate.canonicalPath
        if (!candidateCanonical.startsWith(dirCanonical + File.separator)) {
            throw SecurityException("非法安装包路径")
        }
        return candidate
    }

    fun cleanupStaleApks(context: Context, keepFileName: String? = null) {
        val dir = File(context.cacheDir, UPDATES_DIR)
        if (!dir.exists()) return
        val safeKeep = keepFileName?.takeIf { isSafeApkFileName(it) }
        dir.listFiles()?.forEach { file ->
            if (file.name != safeKeep) {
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

    /**
     * Verifies APK location, optional/required SHA-256, packageName, strictly newer versionCode,
     * and exact signing certificate SHA-256 set against the currently installed app.
     * Deletes the APK immediately (when located under cacheDir/updates) if any check fails.
     * Returns null when verification passes, or a user-safe error message when rejected.
     */
    fun verifyApkBeforeInstall(
        context: Context,
        apkFile: File,
        expectedSha256: String? = null,
        requireSha256: Boolean = false,
    ): String? {
        val updatesDir = File(context.cacheDir, UPDATES_DIR)
        val updatesCanonical = runCatching { updatesDir.canonicalPath }.getOrNull()
            ?: return "安装包目录校验失败，请重新下载。"
        val fileCanonical = runCatching { apkFile.canonicalPath }.getOrNull()
            ?: return "安装包路径无效，请重新下载。"
        val isInsideUpdatesDir = fileCanonical.startsWith(updatesCanonical + File.separator)
        if (!isInsideUpdatesDir || !isSafeApkFileName(apkFile.name)) {
            if (isInsideUpdatesDir) runCatching { apkFile.delete() }
            return "安装包路径或文件名不合法，已拒绝安装。"
        }
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            return "安装包文件不存在，请重新下载。"
        }

        if (requireSha256 || expectedSha256 != null) {
            val normalizedExpected = expectedSha256?.trim()?.lowercase().orEmpty()
            if (!AppUpdateChecker.isValidSha256(normalizedExpected)) {
                runCatching { apkFile.delete() }
                return "安装包缺少有效 SHA-256 校验值，已删除并拒绝安装。"
            }
            val hashOk = runCatching {
                AppUpdateChecker.verifyFileSha256(apkFile, normalizedExpected)
            }.getOrDefault(false)
            if (!hashOk) {
                runCatching { apkFile.delete() }
                return "安装包 SHA-256 校验失败，已自动删除，请重新下载。"
            }
        }

        val pm = context.packageManager
        val signingFlags = signingInfoFlags()
        val archiveInfo = runCatching {
            getArchivePackageInfo(pm, apkFile.absolutePath, signingFlags)
        }.getOrNull() ?: run {
            runCatching { apkFile.delete() }
            return "安装包解析失败，文件可能已损坏，已删除。"
        }

        if (archiveInfo.packageName != context.packageName) {
            runCatching { apkFile.delete() }
            return "安装包身份校验失败（包名不一致），已删除并拒绝安装。"
        }

        val installedInfo = runCatching {
            getInstalledPackageInfo(context, signingFlags)
        }.getOrNull() ?: run {
            runCatching { apkFile.delete() }
            return "无法读取当前应用签名信息，已拒绝安装。"
        }

        val archiveVersionCode = extractVersionCode(archiveInfo)
        val installedVersionCode = extractVersionCode(installedInfo)
        if (archiveVersionCode <= installedVersionCode) {
            runCatching { apkFile.delete() }
            return "安装包版本校验失败（不允许降级或同版本覆盖），已删除。"
        }

        val installedCerts = extractSigningCertSha256Set(installedInfo)
        val archiveCerts = extractSigningCertSha256Set(archiveInfo)
        if (installedCerts.isEmpty() || archiveCerts.isEmpty() || archiveCerts != installedCerts) {
            runCatching { apkFile.delete() }
            return "安装包签名与当前应用不一致，已删除并拒绝安装。"
        }

        return null
    }

    fun launchInstaller(
        context: Context,
        apkFile: File,
        expectedSha256: String? = null,
        requireSha256: Boolean = false,
    ): ApkInstallLaunchResult {
        val verifyError = verifyApkBeforeInstall(
            context = context,
            apkFile = apkFile,
            expectedSha256 = expectedSha256,
            requireSha256 = requireSha256,
        )
        if (verifyError != null) {
            return ApkInstallLaunchResult.Failed(verifyError)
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
            ApkInstallLaunchResult.Failed("无法拉起系统安装器（${err.javaClass.simpleName}）")
        }
    }

    private fun signingInfoFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun getInstalledPackageInfo(context: Context, flags: Int): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, flags)
        }

    private fun getArchivePackageInfo(
        pm: PackageManager,
        archivePath: String,
        flags: Int,
    ): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                archivePath,
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(archivePath, flags)
        }

    private fun extractVersionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    private fun extractSigningCertSha256Set(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            // Strict exact signer match against apkContentsSigners (never trust unverified history entries).
            signingInfo.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        } ?: return emptySet()

        if (signatures.isEmpty()) return emptySet()
        return signatures.mapNotNull { sig ->
            val bytes = sig?.toByteArray() ?: return@mapNotNull null
            if (bytes.isEmpty()) return@mapNotNull null
            sha256Hex(bytes)
        }.toSet()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hexChars = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    private fun sanitizeApkFileName(rawName: String): String {
        var cleaned = rawName
            .replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
            .replace("..", "_")
            .trim('.', '_', '-', ' ')
        if (!cleaned.endsWith(".apk", ignoreCase = true)) {
            cleaned = if (cleaned.isBlank()) FALLBACK_APK_NAME else "${cleaned}.apk"
        }
        if (cleaned.length > 128) {
            cleaned = FALLBACK_APK_NAME
        }
        return if (isSafeApkFileName(cleaned)) cleaned else FALLBACK_APK_NAME
    }

    private fun isSafeApkFileName(name: String): Boolean {
        if (name.isEmpty() || name != name.trim() || name.length > 128) return false
        if (name == "." || name == "..") return false
        if (name.contains('/') || name.contains('\\') || name.contains("..")) return false
        if (name.any { it.code < 0x20 || it.code == 0x7F }) return false
        return name.endsWith(".apk", ignoreCase = true)
    }
}
