package com.chatlens.core.update

import com.chatlens.core.ai.isControlOrBidiChar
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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.coroutineContext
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
    private val enforceHttps: Boolean = true,
    private val allowedHosts: Set<String> = DEFAULT_ALLOWED_UPDATE_HOSTS,
    private val expectedTagLocationPrefix: String = "https://github.com/$DEFAULT_REPO_OWNER/$DEFAULT_REPO_NAME/releases/tag/",
) {
    constructor(
        repoOwner: String = DEFAULT_REPO_OWNER,
        repoName: String = DEFAULT_REPO_NAME,
    ) : this(
        baseClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
        manifestUrl = "https://github.com/$repoOwner/$repoName/releases/latest/download/update.json",
        latestWebReleaseUrl = "https://github.com/$repoOwner/$repoName/releases/latest",
        releaseBaseUrl = "https://github.com/$repoOwner/$repoName/releases",
        enforceHttps = true,
        allowedHosts = DEFAULT_ALLOWED_UPDATE_HOSTS,
        expectedTagLocationPrefix = "https://github.com/$repoOwner/$repoName/releases/tag/",
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val normalizedAllowedHosts: Set<String> = allowedHosts
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()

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
        } catch (e: IOException) {
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            Result.failure(e)
        } catch (_: Throwable) {
            Result.failure(IOException("检查更新失败，请稍后重试或前往官方 Release 页面查看。"))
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
        val expectedSha = release.expectedSha256?.trim()?.lowercase()
        if (!isValidSha256(expectedSha)) {
            return@withContext Result.failure(
                IOException("缺少合法的 APK SHA-256 校验值，已拒绝自动下载安装。请前往官方 Release 页面手动核对。"),
            )
        }
        val expectedShaBytes = hexToBytes(expectedSha!!)
        if (release.apkSizeBytes < 0L || release.apkSizeBytes > MAX_APK_BYTES) {
            return@withContext Result.failure(IOException("更新清单声明的安装包体积超出安全上限。"))
        }
        try {
            validateUpdateUrl(release.apkDownloadUrl)
        } catch (e: IOException) {
            return@withContext Result.failure(e)
        }

        val parent = destinationFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val partFile = File.createTempFile("${destinationFile.name}.", ".part", parent)

        try {
            val client = baseClient.newBuilder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(180, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val response = executeWithSafeRedirects(
                client = client,
                initialUrl = release.apkDownloadUrl,
                method = "GET",
                headers = mapOf("User-Agent" to "ChatLens-Android"),
            )
            response.use { res ->
                if (!res.isSuccessful) {
                    throw IOException("下载安装包失败 (HTTP ${res.code})")
                }
                val body = res.body ?: throw IOException("安装包响应为空。")
                val declaredLen = body.contentLength()
                if (declaredLen > MAX_APK_BYTES) {
                    throw IOException("安装包体积超过安全上限，已中止下载。")
                }
                if (release.apkSizeBytes > 0L && declaredLen > 0L && declaredLen != release.apkSizeBytes) {
                    throw IOException("安装包声明体积与更新清单不一致，已中止下载。")
                }
                val totalBytes = declaredLen.takeIf { it > 0L } ?: release.apkSizeBytes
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
                            if (read < 0) break
                            if (read == 0) continue
                            downloaded += read
                            if (downloaded > MAX_APK_BYTES) {
                                throw IOException("安装包体积超过安全上限，已中止下载。")
                            }
                            if (release.apkSizeBytes > 0L && downloaded > release.apkSizeBytes) {
                                throw IOException("安装包实际体积超出更新清单声明，已自动丢弃。")
                            }
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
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
                if (release.apkSizeBytes > 0L && downloaded != release.apkSizeBytes) {
                    partFile.delete()
                    throw IOException("安装包实际体积与更新清单不一致，已自动丢弃。")
                }

                val actualShaBytes = digest.digest()
                if (!MessageDigest.isEqual(actualShaBytes, expectedShaBytes)) {
                    partFile.delete()
                    throw IOException("安装包 SHA-256 校验不一致，已自动丢弃，请重试下载。")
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
        } catch (e: IOException) {
            partFile.delete()
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            partFile.delete()
            Result.failure(e)
        } catch (_: Throwable) {
            partFile.delete()
            Result.failure(IOException("下载安装包失败，请稍后重试。"))
        }
    }

    private suspend fun fetchFromStaticManifest(currentVersionName: String): AppReleaseInfo? {
        val validInitialUrl = runCatching { validateUpdateUrl(manifestUrl) }.getOrNull() ?: return null
        val client = baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val response = try {
            executeWithSafeRedirects(
                client = client,
                initialUrl = validInitialUrl.toString(),
                method = "GET",
                headers = mapOf(
                    "Accept" to "application/json",
                    "Cache-Control" to "no-cache",
                    "User-Agent" to "ChatLens-Android/${normalizeVersion(currentVersionName)}",
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        return response.use { res ->
            if (!res.isSuccessful) {
                return@use null
            }
            val body = res.body ?: return@use null
            val bodyText = runCatching { readBoundedUtf8(body, MAX_MANIFEST_BYTES) }.getOrNull() ?: return@use null
            runCatching { parseManifestJson(bodyText) }.getOrNull()
        }
    }

    private suspend fun fetchFromLatestRedirect(currentVersionName: String): AppReleaseInfo {
        val validUrl = validateUpdateUrl(latestWebReleaseUrl)
        val noRedirectClient = baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val req = Request.Builder()
            .url(validUrl)
            .header("Accept", "text/html,application/json")
            .header("Cache-Control", "no-cache")
            .header("User-Agent", "ChatLens-Android/${normalizeVersion(currentVersionName)}")
            .get()
            .build()

        val tagName = executeCallCancellable(noRedirectClient, req).use { res ->
            if (res.code in 300..399) {
                val location = res.header("Location").orEmpty()
                extractTagFromLocation(location, expectedTagLocationPrefix)
                    ?: throw IOException("未能从最新发布页解析合法版本号。")
            } else if (res.isSuccessful) {
                val body = res.body ?: throw IOException("尚未发布正式 Release 版本。")
                val bodyText = readBoundedUtf8(body, MAX_MANIFEST_BYTES)
                val fromJson = runCatching {
                    val obj = json.parseToJsonElement(bodyText) as? JsonObject
                    (obj?.get("tag_name") as? JsonPrimitive)?.contentOrNull?.trim()
                }.getOrNull()
                fromJson?.takeIf { TAG_NAME_REGEX.matches(it) }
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
        validateUpdateUrl(apkDownloadUrl)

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
        val validUrl = runCatching { validateUpdateUrl(shaUrl) }.getOrNull() ?: return null
        val client = baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        return runCatching {
            executeWithSafeRedirects(
                client = client,
                initialUrl = validUrl.toString(),
                method = "GET",
                headers = mapOf("User-Agent" to "ChatLens-Android"),
            ).use { res ->
                if (!res.isSuccessful) return@use null
                val body = res.body ?: return@use null
                val text = readBoundedUtf8(body, MAX_SHA256_BYTES)
                extractSha256FromText(text)
            }
        }.getOrNull()
    }

    private suspend fun fetchOptionalContentLength(url: String): Long {
        val validUrl = runCatching { validateUpdateUrl(url) }.getOrNull() ?: return 0L
        val client = baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        return runCatching {
            executeWithSafeRedirects(
                client = client,
                initialUrl = validUrl.toString(),
                method = "HEAD",
                headers = mapOf("User-Agent" to "ChatLens-Android"),
            ).use { res ->
                if (!res.isSuccessful) return@use 0L
                val len = res.header("Content-Length")?.toLongOrNull() ?: 0L
                if (len in 1L..MAX_APK_BYTES) len else 0L
            }
        }.getOrDefault(0L)
    }

    private suspend fun executeWithSafeRedirects(
        client: OkHttpClient,
        initialUrl: String,
        method: String,
        headers: Map<String, String>,
    ): Response {
        var currentUrl = validateUpdateUrl(initialUrl)
        for (hop in 0..MAX_REDIRECT_HOPS) {
            coroutineContext.ensureActive()
            val reqBuilder = Request.Builder().url(currentUrl)
            headers.forEach { (name, value) -> reqBuilder.header(name, value) }
            if (method.equals("HEAD", ignoreCase = true)) {
                reqBuilder.head()
            } else {
                reqBuilder.get()
            }
            val res = executeCallCancellable(client, reqBuilder.build())
            if (res.code in setOf(301, 302, 303, 307, 308)) {
                val location = res.header("Location").orEmpty().trim()
                res.close()
                if (location.isEmpty()) {
                    throw IOException("更新服务返回了无效的重定向地址。")
                }
                if (hop >= MAX_REDIRECT_HOPS) {
                    throw IOException("更新请求重定向次数超过上限（最多 $MAX_REDIRECT_HOPS 跳）。")
                }
                if (location.any { it.isWhitespace() || isControlOrBidiChar(it) || it == '\\' }) {
                    throw IOException("更新重定向地址包含非法字符。")
                }
                val resolved = currentUrl.resolve(location)
                    ?: throw IOException("更新重定向地址无法解析。")
                currentUrl = validateUpdateUrl(resolved.toString())
                continue
            }
            return res
        }
        throw IOException("更新请求重定向次数超过上限。")
    }

    private suspend fun executeCallCancellable(client: OkHttpClient, request: Request): Response {
        val call = client.newCall(request)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                call.cancel()
            }
        }
        return try {
            executeForResponse(call)
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun validateUpdateUrl(rawUrl: String): HttpUrl {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) {
            throw IOException("更新链接为空或超过长度上限。")
        }
        if (trimmed.any { it.isWhitespace() || isControlOrBidiChar(it) || it == '\\' }) {
            throw IOException("更新链接包含非法字符。")
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: throw IOException("更新链接格式不合法。")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw IOException("更新链接仅支持 HTTP/HTTPS 协议。")
        }
        if (uri.rawUserInfo != null || uri.rawFragment != null) {
            throw IOException("更新链接不允许包含账号信息或锚点。")
        }
        val httpUrl = trimmed.toHttpUrlOrNull()
            ?: throw IOException("更新链接格式不合法。")
        if (httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty() || httpUrl.fragment != null) {
            throw IOException("更新链接不允许包含账号信息或锚点。")
        }
        if (enforceHttps && !httpUrl.isHttps) {
            throw IOException("更新链接必须使用 HTTPS 协议。")
        }
        if (normalizedAllowedHosts.isNotEmpty() && httpUrl.host.lowercase() !in normalizedAllowedHosts) {
            throw IOException("更新链接域名不在官方白名单内。")
        }
        return httpUrl
    }

    private fun validateHtmlUrl(rawUrl: String): String {
        val httpUrl = validateUpdateUrl(rawUrl)
        if (enforceHttps) {
            if (httpUrl.query != null) {
                throw IOException("更新详情页链接不允许包含查询参数。")
            }
            val encodedPath = httpUrl.encodedPath.lowercase()
            if (encodedPath.contains("..") || encodedPath.contains("%2e") || encodedPath.contains("%2f") || encodedPath.contains("%5c")) {
                throw IOException("更新详情页链接包含非法路径。")
            }
            val baseParsed = validateUpdateUrl(releaseBaseUrl)
            val basePath = baseParsed.encodedPath.trimEnd('/').lowercase()
            if (!httpUrl.host.equals(baseParsed.host, ignoreCase = true) ||
                (encodedPath != basePath && !encodedPath.startsWith("$basePath/"))
            ) {
                throw IOException("更新详情页链接不在官方 Release 路径内。")
            }
        }
        return httpUrl.toString()
    }

    internal fun parseManifestJson(bodyText: String): AppReleaseInfo {
        if (bodyText.length > MAX_MANIFEST_BYTES) {
            throw IOException("更新清单体积超过安全上限。")
        }
        val root = runCatching { json.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
            ?: throw IOException("更新清单不是合法 JSON。")

        val tagName = (root["tagName"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (root["tag_name"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: ""
        if (!TAG_NAME_REGEX.matches(tagName)) {
            throw IOException("更新清单缺少合法 tagName。")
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
        val rawHtmlUrl = (root["htmlUrl"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "$base/tag/$tagName"
        val htmlUrl = validateHtmlUrl(rawHtmlUrl)
        val publishedAt = (root["publishedAt"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val rawApkName = (root["apkName"] as? JsonPrimitive)?.contentOrNull?.trim()
        val apkName = if (rawApkName.isNullOrBlank()) {
            "ChatLens-$tagName-release.apk"
        } else {
            rawApkName
        }
        if (!isSafeApkFileName(apkName)) {
            throw IOException("更新清单中的安装包文件名不合法。")
        }
        val rawApkDownloadUrl = (root["apkDownloadUrl"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "$base/download/$tagName/$apkName"
        val apkDownloadUrl = validateUpdateUrl(rawApkDownloadUrl).toString()
        val apkSizeBytes = (root["apkSizeBytes"] as? JsonPrimitive)?.longOrNull ?: 0L
        if (apkSizeBytes < 0L || apkSizeBytes > MAX_APK_BYTES) {
            throw IOException("更新清单中的安装包大小非法。")
        }
        val rawExpectedSha256 = (root["expectedSha256"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        val expectedSha256 = rawExpectedSha256?.takeIf(::isValidSha256)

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

    private fun readBoundedUtf8(body: ResponseBody, maxBytes: Int): String {
        val declared = body.contentLength()
        if (declared > maxBytes) {
            throw IOException("响应体积超过安全上限。")
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val out = ByteArrayOutputStream(minOf(maxBytes, 4096))
        val buffer = ByteArray(4096)
        var total = 0
        body.byteStream().use { input ->
            while (true) {
                val remaining = maxBytes - total + 1
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IOException("响应体积超过安全上限。")
                }
                out.write(buffer, 0, read)
            }
        }
        return String(out.toByteArray(), charset)
    }

    private suspend fun executeForResponse(call: Call): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        val msg = e.message.orEmpty()
                        val friendly = when {
                            e is SocketTimeoutException || msg.contains("timeout", ignoreCase = true) ->
                                "连接 GitHub 超时，请检查网络后重试或用浏览器打开"
                            e is UnknownHostException || msg.contains("Unable to resolve host", ignoreCase = true) ->
                                "无法访问 GitHub，请检查网络或代理设置"
                            e is SSLException ->
                                "安全连接（TLS）校验失败，已拒绝连接，请检查系统时间或网络环境"
                            else -> "检查更新网络异常，请稍后重试或前往官方 Release 页面查看"
                        }
                        cont.resumeWithException(IOException(friendly))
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
        const val MAX_REDIRECT_HOPS = 5
        const val MAX_MANIFEST_BYTES = 256 * 1024
        const val MAX_SHA256_BYTES = 4 * 1024
        const val MAX_APK_BYTES = 200L * 1024L * 1024L
        private const val MAX_URL_LENGTH = 2048

        val DEFAULT_ALLOWED_UPDATE_HOSTS: Set<String> = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com",
        )

        private val SHA256_FULL_REGEX = Regex("""^[0-9a-f]{64}$""")
        private val SHA256_LINE_REGEX = Regex("""^([0-9a-fA-F]{64})(?:\s+\*?[^\r\n]+)?$""")
        private val TAG_NAME_REGEX = Regex("""^v?[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z-]+)*$""")
        private val PURE_DIGITS_REGEX = Regex("""^[0-9]+$""")
        private val IDENTIFIER_RUN_REGEX = Regex("""([0-9]+|[^0-9]+)""")

        fun normalizeVersion(raw: String): String =
            raw.trim().removePrefix("v").removePrefix("V")

        fun isValidSha256(value: String?): Boolean {
            if (value == null) return false
            return SHA256_FULL_REGEX.matches(value.trim().lowercase())
        }

        fun verifyFileSha256(file: File, expectedSha256: String): Boolean {
            if (!isValidSha256(expectedSha256)) return false
            if (!file.isFile || !file.canRead()) return false
            val fileLen = file.length()
            if (fileLen <= 0L || fileLen > MAX_APK_BYTES) return false
            return runCatching {
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_APK_BYTES) return@runCatching false
                        digest.update(buffer, 0, read)
                    }
                    if (total <= 0L) return@runCatching false
                }
                MessageDigest.isEqual(digest.digest(), hexToBytes(expectedSha256.trim().lowercase()))
            }.getOrDefault(false)
        }

        fun isAllowedReleaseBrowserUrl(
            rawUrl: String,
            repoOwner: String = DEFAULT_REPO_OWNER,
            repoName: String = DEFAULT_REPO_NAME,
        ): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return false
            if (trimmed.any { it.isWhitespace() || isControlOrBidiChar(it) || it == '\\' }) return false
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
            if (uri.scheme?.lowercase() != "https") return false
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return false
            val httpUrl = trimmed.toHttpUrlOrNull() ?: return false
            if (!httpUrl.isHttps) return false
            if (httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty()) return false
            if (httpUrl.query != null || httpUrl.fragment != null) return false
            if (!httpUrl.host.equals("github.com", ignoreCase = true)) return false
            val lowerPath = httpUrl.encodedPath.lowercase()
            if (lowerPath.contains("..") || lowerPath.contains("%2e") || lowerPath.contains("%2f") || lowerPath.contains("%5c")) {
                return false
            }
            val requiredBase = "/${repoOwner.lowercase()}/${repoName.lowercase()}/releases"
            return lowerPath == requiredBase || lowerPath.startsWith("$requiredBase/")
        }

        fun extractSha256FromText(text: String): String? {
            if (text.length > MAX_SHA256_BYTES) return null
            val nonBlankLines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(2).toList()
            if (nonBlankLines.size != 1) return null
            return SHA256_LINE_REGEX.matchEntire(nonBlankLines[0])?.groupValues?.getOrNull(1)?.lowercase()
        }

        internal fun extractTagFromLocation(
            location: String,
            expectedPrefix: String = "https://github.com/$DEFAULT_REPO_OWNER/$DEFAULT_REPO_NAME/releases/tag/",
        ): String? {
            val trimmed = location.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || isControlOrBidiChar(it) || it == '\\' }) {
                return null
            }
            if (trimmed.contains('?') || trimmed.contains('#')) {
                return null
            }
            val normalizedPrefix = if (expectedPrefix.endsWith('/')) expectedPrefix else "$expectedPrefix/"
            if (!trimmed.startsWith(normalizedPrefix, ignoreCase = true)) {
                return null
            }
            val tail = trimmed.substring(normalizedPrefix.length).trimEnd('/')
            if (tail.isEmpty() || tail.contains('/') || tail.contains("..")) {
                return null
            }
            return tail.takeIf { TAG_NAME_REGEX.matches(it) }
        }

        private fun isSafeApkFileName(name: String): Boolean {
            if (name.isBlank() || name.length > 128) return false
            if (name.contains('/') || name.contains('\\') || name.contains("..")) return false
            if (name.any { isControlOrBidiChar(it) }) return false
            return name.endsWith(".apk", ignoreCase = true)
        }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        /**
         * Returns true iff [candidateVersion] is strictly newer than [currentVersion].
         * Follows SemVer 2.0 numeric core and per-identifier pre-release precedence
         * (with natural numeric comparison inside alphanumeric tokens such as rc10 > rc2).
         * Returns false on malformed versions rather than coercing non-numeric parts to 0.
         */
        fun isNewerVersion(currentVersion: String, candidateVersion: String): Boolean {
            val cur = parseVersion(currentVersion) ?: return false
            val cand = parseVersion(candidateVersion) ?: return false
            val maxLen = maxOf(cur.numbers.size, cand.numbers.size)
            for (i in 0 until maxLen) {
                val a = cur.numbers.getOrElse(i) { 0 }
                val b = cand.numbers.getOrElse(i) { 0 }
                if (b != a) return b > a
            }
            // Same numeric core: stable release > pre-release (e.g. 0.3.0 > 0.3.0-rc1)
            if (cur.preReleaseIds.isNotEmpty() && cand.preReleaseIds.isEmpty()) return true
            if (cur.preReleaseIds.isEmpty() && cand.preReleaseIds.isNotEmpty()) return false
            if (cur.preReleaseIds.isEmpty() && cand.preReleaseIds.isEmpty()) return false
            return comparePreRelease(cand.preReleaseIds, cur.preReleaseIds) > 0
        }

        private data class ParsedVersion(
            val numbers: List<Int>,
            val preReleaseIds: List<String>,
        )

        private fun parseVersion(raw: String): ParsedVersion? {
            val cleaned = normalizeVersion(raw).substringBefore('+')
            if (cleaned.isEmpty()) return null
            val dashIdx = cleaned.indexOf('-')
            val core = if (dashIdx >= 0) cleaned.substring(0, dashIdx) else cleaned
            val pre = if (dashIdx >= 0) cleaned.substring(dashIdx + 1) else ""
            if (core.isEmpty()) return null
            val coreParts = core.split('.')
            val nums = ArrayList<Int>(coreParts.size)
            for (part in coreParts) {
                if (part.isEmpty() || !PURE_DIGITS_REGEX.matches(part)) return null
                val parsed = part.toIntOrNull() ?: return null
                nums.add(parsed)
            }
            val preIds = if (dashIdx >= 0) {
                if (pre.isEmpty()) return null
                val parts = pre.split('.')
                if (parts.any { it.isEmpty() || !it.all { ch -> ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' || ch == '-' } }) {
                    return null
                }
                parts
            } else {
                emptyList()
            }
            return ParsedVersion(numbers = nums, preReleaseIds = preIds)
        }

        private fun comparePreRelease(a: List<String>, b: List<String>): Int {
            val minLen = minOf(a.size, b.size)
            for (i in 0 until minLen) {
                val cmp = comparePreReleaseIdentifier(a[i], b[i])
                if (cmp != 0) return cmp
            }
            return a.size.compareTo(b.size)
        }

        private fun comparePreReleaseIdentifier(a: String, b: String): Int {
            val aNum = PURE_DIGITS_REGEX.matches(a)
            val bNum = PURE_DIGITS_REGEX.matches(b)
            if (aNum && bNum) return compareUnsignedDecimalStrings(a, b)
            if (aNum) return -1
            if (bNum) return 1

            val aRuns = IDENTIFIER_RUN_REGEX.findAll(a).map { it.value }.toList()
            val bRuns = IDENTIFIER_RUN_REGEX.findAll(b).map { it.value }.toList()
            val minRuns = minOf(aRuns.size, bRuns.size)
            for (i in 0 until minRuns) {
                val ra = aRuns[i]
                val rb = bRuns[i]
                val raNum = PURE_DIGITS_REGEX.matches(ra)
                val rbNum = PURE_DIGITS_REGEX.matches(rb)
                val cmp = when {
                    raNum && rbNum -> compareUnsignedDecimalStrings(ra, rb)
                    else -> ra.compareTo(rb)
                }
                if (cmp != 0) return cmp
            }
            return aRuns.size.compareTo(bRuns.size)
        }

        private fun compareUnsignedDecimalStrings(a: String, b: String): Int {
            val na = a.trimStart('0').ifEmpty { "0" }
            val nb = b.trimStart('0').ifEmpty { "0" }
            if (na.length != nb.length) return na.length.compareTo(nb.length)
            return na.compareTo(nb)
        }
    }
}
