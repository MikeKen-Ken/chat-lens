package com.chatlens.core.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val publishedAt: String,
    val apkName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val expectedSha256: String?,
)

sealed interface UpdateCheckOutcome {
    data class UpdateAvailable(val release: AppReleaseInfo) : UpdateCheckOutcome
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateCheckOutcome
}

data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else -1f
}

/**
 * Pure JVM updater that never hits rate-limited `api.github.com`:
 * 1. Primary: fetches static `releases/latest/download/update.json` from GitHub Releases CDN.
 * 2. Fallback: resolves `releases/latest` HTTP 302 Location (`/releases/tag/<tag>`) and optional `.sha256` asset.
 */
class AppUpdateChecker internal constructor(
    private val baseClient: OkHttpClient,
    private val manifestUrl: String,
    private val latestWebReleaseUrl: String,
    private val releaseBaseUrl: String,
) {
    constructor(
        repoOwner: String = DEFAULT_REPO_OWNER,
        repoName: String = DEFAULT_REPO_NAME,
    ) : this(
        baseClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build(),
        manifestUrl = "https://github.com/$repoOwner/$repoName/releases/latest/download/update.json",
        latestWebReleaseUrl = "https://github.com/$repoOwner/$repoName/releases/latest",
        releaseBaseUrl = "https://github.com/$repoOwner/$repoName/releases",
    )

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun checkForUpdate(currentVersionName: String): Result<UpdateCheckOutcome> = withContext(Dispatchers.IO) {
        try {
            val release = fetchFromStaticManifest(currentVersionName)
                ?: fetchFromLatestRedirect(currentVersionName)

            if (isNewerVersion(currentVersion = currentVersionName, candidateVersion = release.versionName)) {
                Result.success(UpdateCheckOutcome.UpdateAvailable(release))
            } else {
                Result.success(
                    UpdateCheckOutcome.UpToDate(
                        currentVersion = normalizeVersion(currentVersionName),
                        latestVersion = release.versionName,
                    ),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun downloadApk(
        release: AppReleaseInfo,
        destinationFile: File,
        onProgress: (DownloadProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        if (release.apkDownloadUrl.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("该版本未提供可直接下载的 APK 文件。"))
        }

        val parent = destinationFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val partFile = File.createTempFile("${destinationFile.name}.", ".part", parent)
        var cancelHandle: kotlinx.coroutines.DisposableHandle? = null

        try {
            val client = baseClient.newBuilder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(release.apkDownloadUrl)
                .header("User-Agent", "ChatLens-Android")
                .get()
                .build()

            val call = client.newCall(req)
            cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    call.cancel()
                }
            }
            val response = executeForResponse(call)
            response.use { res ->
                if (!res.isSuccessful) {
                    throw IOException("下载安装包失败 (HTTP ${res.code})")
                }
                val body = res.body ?: throw IOException("安装包响应为空。")
                val totalBytes = body.contentLength().takeIf { it > 0L } ?: release.apkSizeBytes
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastEmitNs = 0L

                onProgress(DownloadProgress(0L, totalBytes))
                body.byteStream().use { input ->
                    partFile.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read
                            val now = System.nanoTime()
                            if (now - lastEmitNs >= 80_000_000L || (totalBytes > 0L && downloaded >= totalBytes)) {
                                lastEmitNs = now
                                onProgress(DownloadProgress(downloaded, totalBytes))
                            }
                        }
                        output.flush()
                    }
                }

                if (downloaded <= 0L) {
                    throw IOException("下载的安装包为空文件。")
                }

                val expectedSha = release.expectedSha256?.trim()?.lowercase()
                if (!expectedSha.isNullOrBlank()) {
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (actualSha != expectedSha) {
                        partFile.delete()
                        throw IOException("安装包 SHA-256 校验不一致，已自动丢弃，请重试下载。")
                    }
                }

                if (destinationFile.exists()) destinationFile.delete()
                if (!partFile.renameTo(destinationFile)) {
                    partFile.copyTo(destinationFile, overwrite = true)
                    partFile.delete()
                }
                onProgress(DownloadProgress(downloaded, if (totalBytes > 0L) totalBytes else downloaded))
                Result.success(destinationFile)
            }
        } catch (ce: CancellationException) {
            partFile.delete()
            throw ce
        } catch (t: Throwable) {
            partFile.delete()
            Result.failure(t)
        } finally {
            cancelHandle?.dispose()
        }
    }

    private suspend fun fetchFromStaticManifest(currentVersionName: String): AppReleaseInfo? {
        val client = baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val req = Request.Builder()
            .url(manifestUrl)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .header("User-Agent", "ChatLens-Android/${normalizeVersion(currentVersionName)}")
            .get()
            .build()

        val response = runCatching { executeForResponse(client.newCall(req)) }.getOrNull() ?: return null
        return response.use { res ->
            if (!res.isSuccessful) {
                return@use null
            }
            val bodyText = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
            runCatching { parseManifestJson(bodyText) }.getOrNull()
        }
    }

    private suspend fun fetchFromLatestRedirect(currentVersionName: String): AppReleaseInfo {
        val noRedirectClient = baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val req = Request.Builder()
            .url(latestWebReleaseUrl)
            .header("Accept", "text/html,application/json")
            .header("Cache-Control", "no-cache")
            .header("User-Agent", "ChatLens-Android/${normalizeVersion(currentVersionName)}")
            .get()
            .build()

        val tagName = executeForResponse(noRedirectClient.newCall(req)).use { res ->
            if (res.code in 300..399) {
                val location = res.header("Location").orEmpty()
                extractTagFromLocation(location)
                    ?: throw IOException("未能从最新发布页解析版本号。")
            } else if (res.isSuccessful) {
                val bodyText = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
                val fromJson = runCatching {
                    val obj = json.parseToJsonElement(bodyText) as? JsonObject
                    (obj?.get("tag_name") as? JsonPrimitive)?.contentOrNull?.trim()
                }.getOrNull()
                fromJson?.takeIf { it.isNotBlank() }
                    ?: throw IOException("尚未发布正式 Release 版本。")
            } else if (res.code == 404) {
                throw IOException("尚未发布正式 Release 版本。")
            } else {
                throw IOException("检查更新失败 (HTTP ${res.code})")
            }
        }

        val versionName = normalizeVersion(tagName)
        val base = releaseBaseUrl.trimEnd('/')
        val apkName = "ChatLens-$tagName-release.apk"
        val apkDownloadUrl = "$base/download/$tagName/$apkName"
        val htmlUrl = "$base/tag/$tagName"

        // Avoid extra network calls when already up to date.
        if (!isNewerVersion(currentVersion = currentVersionName, candidateVersion = versionName)) {
            return AppReleaseInfo(
                tagName = tagName,
                versionName = versionName,
                title = "ChatLens $tagName",
                releaseNotes = "",
                htmlUrl = htmlUrl,
                publishedAt = "",
                apkName = apkName,
                apkDownloadUrl = apkDownloadUrl,
                apkSizeBytes = 0L,
                expectedSha256 = null,
            )
        }

        val shaUrl = "$apkDownloadUrl.sha256"
        val expectedSha = fetchOptionalSha256(shaUrl)
        val apkSize = fetchOptionalContentLength(apkDownloadUrl)

        return AppReleaseInfo(
            tagName = tagName,
            versionName = versionName,
            title = "ChatLens $tagName",
            releaseNotes = "检测到正式签名版本 $tagName，支持应用内直接下载并平滑覆盖升级。",
            htmlUrl = htmlUrl,
            publishedAt = "",
            apkName = apkName,
            apkDownloadUrl = apkDownloadUrl,
            apkSizeBytes = apkSize,
            expectedSha256 = expectedSha,
        )
    }

    private suspend fun fetchOptionalSha256(shaUrl: String): String? {
        val client = baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val req = Request.Builder()
            .url(shaUrl)
            .header("User-Agent", "ChatLens-Android")
            .get()
            .build()
        return runCatching {
            executeForResponse(client.newCall(req)).use { res ->
                if (!res.isSuccessful) return@use null
                extractSha256FromText(res.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    private suspend fun fetchOptionalContentLength(url: String): Long {
        val client = baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "ChatLens-Android")
            .head()
            .build()
        return runCatching {
            executeForResponse(client.newCall(req)).use { res ->
                if (!res.isSuccessful) return@use 0L
                res.header("Content-Length")?.toLongOrNull() ?: 0L
            }
        }.getOrDefault(0L)
    }

    internal fun parseManifestJson(bodyText: String): AppReleaseInfo {
        val root = runCatching { json.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
            ?: throw IOException("更新清单不是合法 JSON。")

        val tagName = (root["tagName"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (root["tag_name"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: ""
        if (tagName.isBlank()) {
            throw IOException("更新清单缺少 tagName。")
        }

        val versionName = (root["versionName"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let(::normalizeVersion)
            ?: normalizeVersion(tagName)
        val title = (root["title"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "ChatLens $tagName"
        val notes = (root["releaseNotes"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (root["body"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: ""
        val base = releaseBaseUrl.trimEnd('/')
        val htmlUrl = (root["htmlUrl"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "$base/tag/$tagName"
        val publishedAt = (root["publishedAt"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val apkName = (root["apkName"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "ChatLens-$tagName-release.apk"
        val apkDownloadUrl = (root["apkDownloadUrl"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "$base/download/$tagName/$apkName"
        val apkSizeBytes = (root["apkSizeBytes"] as? JsonPrimitive)?.longOrNull ?: 0L
        val expectedSha256 = (root["expectedSha256"] as? JsonPrimitive)?.contentOrNull
            ?.let(::extractSha256FromText)
            ?: extractSha256FromText(notes)

        return AppReleaseInfo(
            tagName = tagName,
            versionName = versionName,
            title = title,
            releaseNotes = notes,
            htmlUrl = htmlUrl,
            publishedAt = publishedAt,
            apkName = apkName,
            apkDownloadUrl = apkDownloadUrl,
            apkSizeBytes = apkSizeBytes,
            expectedSha256 = expectedSha256,
        )
    }

    private suspend fun executeForResponse(call: Call): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        val msg = e.message.orEmpty()
                        val friendly = when {
                            msg.contains("timeout", ignoreCase = true) ->
                                "连接 GitHub 超时，请检查网络后重试或用浏览器打开"
                            msg.contains("Unable to resolve host", ignoreCase = true) ->
                                "无法访问 GitHub，请检查网络或代理设置"
                            else -> "检查更新网络异常：${msg.ifBlank { e.javaClass.simpleName }}"
                        }
                        cont.resumeWithException(IOException(friendly, e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            },
        )
    }

    companion object {
        const val DEFAULT_REPO_OWNER = "MikeKen-Ken"
        const val DEFAULT_REPO_NAME = "chat-lens"
        const val RELEASES_PAGE_URL = "https://github.com/$DEFAULT_REPO_OWNER/$DEFAULT_REPO_NAME/releases"

        private val SHA256_REGEX = Regex("""\b([a-fA-F0-9]{64})\b""")

        fun normalizeVersion(raw: String): String =
            raw.trim().removePrefix("v").removePrefix("V")

        fun extractSha256FromText(text: String): String? =
            SHA256_REGEX.find(text)?.groupValues?.getOrNull(1)?.lowercase()

        internal fun extractTagFromLocation(location: String): String? {
            val marker = "/releases/tag/"
            val idx = location.indexOf(marker, ignoreCase = true)
            if (idx < 0) return null
            val tail = location.substring(idx + marker.length)
                .substringBefore('?')
                .substringBefore('#')
                .trimEnd('/')
                .trim()
            return tail.takeIf { it.isNotBlank() }
        }

        /**
         * Returns true iff [candidateVersion] is strictly newer than [currentVersion].
         * Supports semantic versions with optional leading 'v' and pre-release suffix.
         */
        fun isNewerVersion(currentVersion: String, candidateVersion: String): Boolean {
            val cur = parseVersion(currentVersion)
            val cand = parseVersion(candidateVersion)
            val maxLen = maxOf(cur.numbers.size, cand.numbers.size)
            for (i in 0 until maxLen) {
                val a = cur.numbers.getOrElse(i) { 0 }
                val b = cand.numbers.getOrElse(i) { 0 }
                if (b != a) return b > a
            }
            // Same numeric core: stable release > pre-release (e.g. 0.3.0 > 0.3.0-rc1)
            if (cur.preRelease != null && cand.preRelease == null) return true
            if (cur.preRelease == null && cand.preRelease != null) return false
            if (cur.preRelease != null && cand.preRelease != null) {
                return cand.preRelease > cur.preRelease
            }
            return false
        }

        private data class ParsedVersion(
            val numbers: List<Int>,
            val preRelease: String?,
        )

        private fun parseVersion(raw: String): ParsedVersion {
            val cleaned = normalizeVersion(raw)
            val dashIdx = cleaned.indexOf('-')
            val core = if (dashIdx >= 0) cleaned.substring(0, dashIdx) else cleaned
            val pre = if (dashIdx >= 0) cleaned.substring(dashIdx + 1).ifBlank { null } else null
            val nums = core.split('.').map { part ->
                part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            }
            return ParsedVersion(numbers = nums, preRelease = pre)
        }
    }
}
