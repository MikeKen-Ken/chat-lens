package com.chatlens.core.update

import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest

class AppUpdateCheckerTest {

    @Test
    fun comparesSemanticVersionsAccurately() {
        assertTrue(AppUpdateChecker.isNewerVersion("0.2.0", "v0.3.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.3.0", "0.3.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.2.0", "0.10.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.3.0-rc1", "0.3.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.3.0-rc2", "0.3.0-rc10"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.3.0-rc.2", "0.3.0-rc.10"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.3.0-1", "0.3.0-alpha"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.3.0-alpha", "0.3.0-alpha.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.3.0-rc10", "0.3.0-rc2"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.3.0", "0.3.abc"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.3.0", "v0.3.0+build.123"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.3.1", "0.3.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.3.1", "v0.3.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.3.0", "0.3.0-beta1"))
    }

    @Test
    fun checksStaticUpdateManifestAndVerifiesDownloadedApk(@TempDir tempDir: File) = runTest {
        val fakeApkBytes = "FAKE-APK-BINARY-PAYLOAD-FOR-TEST".toByteArray()
        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(fakeApkBytes)
            .joinToString("") { "%02x".format(it) }

        val server = MockWebServer()
        server.start()
        try {
            val apkUrl = server.url("/releases/download/v0.3.1/ChatLens-v0.3.1-release.apk").toString()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """
                        {
                          "tagName": "v0.3.1",
                          "versionName": "0.3.1",
                          "title": "ChatLens v0.3.1",
                          "releaseNotes": "- 改用无 API 限流的静态更新清单",
                          "htmlUrl": "https://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.3.1",
                          "publishedAt": "2026-12-15T09:20:00Z",
                          "apkName": "ChatLens-v0.3.1-release.apk",
                          "apkDownloadUrl": "$apkUrl",
                          "apkSizeBytes": ${fakeApkBytes.size},
                          "expectedSha256": "$sha256"
                        }
                        """.trimIndent(),
                    ),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/vnd.android.package-archive")
                    .setBody(String(fakeApkBytes)),
            )

            val checker = AppUpdateChecker(
                baseClient = OkHttpClient(),
                manifestUrl = server.url("/releases/latest/download/update.json").toString(),
                latestWebReleaseUrl = server.url("/releases/latest").toString(),
                releaseBaseUrl = server.url("/releases").toString(),
                enforceHttps = false,
                allowedHosts = emptySet(),
            )
            val outcome = checker.checkForUpdate("0.3.0").getOrThrow()
            assertTrue(outcome is UpdateCheckOutcome.UpdateAvailable)
            val release = (outcome as UpdateCheckOutcome.UpdateAvailable).release
            assertEquals("0.3.1", release.versionName)
            assertEquals("ChatLens-v0.3.1-release.apk", release.apkName)
            assertEquals(sha256, release.expectedSha256)

            val target = File(tempDir, "ChatLens-v0.3.1-release.apk")
            var lastBytes = 0L
            val downloaded = checker.downloadApk(release, target) { p ->
                lastBytes = p.downloadedBytes
            }.getOrThrow()
            assertEquals(fakeApkBytes.size.toLong(), lastBytes)
            assertTrue(downloaded.exists())
            assertEquals(fakeApkBytes.toList(), downloaded.readBytes().toList())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun fallsBackToWebLatestRedirectWhenManifestMissing() = runTest {
        val sha256 = "a".repeat(64)
        val server = MockWebServer()
        server.start()
        try {
            // 1. update.json returns 404 (e.g. older release without manifest)
            server.enqueue(MockResponse().setResponseCode(404))
            // 2. releases/latest returns 302 Location to tag
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "https://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.4.0"),
            )
            // 3. optional .sha256 static asset
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("$sha256  ChatLens-v0.4.0-release.apk\n"),
            )
            // 4. optional HEAD for APK size
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", "1532401"),
            )

            val checker = AppUpdateChecker(
                baseClient = OkHttpClient(),
                manifestUrl = server.url("/releases/latest/download/update.json").toString(),
                latestWebReleaseUrl = server.url("/releases/latest").toString(),
                releaseBaseUrl = server.url("/releases").toString(),
                enforceHttps = false,
                allowedHosts = emptySet(),
            )
            val outcome = checker.checkForUpdate("0.3.1").getOrThrow()
            assertTrue(outcome is UpdateCheckOutcome.UpdateAvailable)
            val release = (outcome as UpdateCheckOutcome.UpdateAvailable).release
            assertEquals("v0.4.0", release.tagName)
            assertEquals("0.4.0", release.versionName)
            assertEquals(sha256, release.expectedSha256)
            assertEquals(1532401L, release.apkSizeBytes)
            assertTrue(release.apkDownloadUrl.endsWith("/releases/download/v0.4.0/ChatLens-v0.4.0-release.apk"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun rejectsDownloadedApkWhenSha256Mismatches(@TempDir tempDir: File) = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("CORRUPTED-CONTENT"),
        )
        server.start()
        try {
            val checker = AppUpdateChecker(
                baseClient = OkHttpClient(),
                manifestUrl = server.url("/update.json").toString(),
                latestWebReleaseUrl = server.url("/releases/latest").toString(),
                releaseBaseUrl = server.url("/releases").toString(),
                enforceHttps = false,
                allowedHosts = emptySet(),
            )
            val release = AppReleaseInfo(
                tagName = "v0.3.1",
                versionName = "0.3.1",
                title = "v0.3.1",
                releaseNotes = "",
                htmlUrl = "",
                publishedAt = "",
                apkName = "ChatLens-v0.3.1-release.apk",
                apkDownloadUrl = server.url("/apk").toString(),
                apkSizeBytes = 17L,
                expectedSha256 = "0".repeat(64),
            )
            val target = File(tempDir, "ChatLens-v0.3.1-release.apk")
            val result = checker.downloadApk(release, target)
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("SHA-256"))
            assertFalse(target.exists())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun enforcesHttpsAllowlistRedirectPolicyAndMaxHops(@TempDir tempDir: File) = runTest {
        val validSha = "a".repeat(64)
        val prodChecker = AppUpdateChecker()

        val httpRelease = AppReleaseInfo(
            tagName = "v0.4.0",
            versionName = "0.4.0",
            title = "v0.4.0",
            releaseNotes = "",
            htmlUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.4.0",
            publishedAt = "",
            apkName = "ChatLens-v0.4.0-release.apk",
            apkDownloadUrl = "http://github.com/MikeKen-Ken/chat-lens/releases/download/v0.4.0/app.apk",
            apkSizeBytes = 10L,
            expectedSha256 = validSha,
        )
        assertTrue(prodChecker.downloadApk(httpRelease, File(tempDir, "a.apk")).isFailure)

        val evilHostRelease = httpRelease.copy(
            apkDownloadUrl = "https://evil.githubusercontent.com/pkg/app.apk",
        )
        assertTrue(prodChecker.downloadApk(evilHostRelease, File(tempDir, "b.apk")).isFailure)

        val downgradeChecker = AppUpdateChecker(
            baseClient = OkHttpClient.Builder()
                .addInterceptor(redirectInterceptor("http://github.com/MikeKen-Ken/chat-lens/releases/download/v0.4.0/app.apk"))
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
            manifestUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/latest/download/update.json",
            latestWebReleaseUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/latest",
            releaseBaseUrl = "https://github.com/MikeKen-Ken/chat-lens/releases",
        )
        val validHttpsRelease = httpRelease.copy(
            apkDownloadUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/download/v0.4.0/app.apk",
        )
        val downgradeRes = downgradeChecker.downloadApk(validHttpsRelease, File(tempDir, "c.apk"))
        assertTrue(downgradeRes.isFailure)
        assertTrue(downgradeRes.exceptionOrNull()?.message.orEmpty().contains("HTTPS"))

        val badHostRedirectChecker = AppUpdateChecker(
            baseClient = OkHttpClient.Builder()
                .addInterceptor(redirectInterceptor("https://attacker.githubusercontent.com/evil.apk"))
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
            manifestUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/latest/download/update.json",
            latestWebReleaseUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/latest",
            releaseBaseUrl = "https://github.com/MikeKen-Ken/chat-lens/releases",
        )
        val badHostRes = badHostRedirectChecker.downloadApk(validHttpsRelease, File(tempDir, "d.apk"))
        assertTrue(badHostRes.isFailure)
        assertTrue(badHostRes.exceptionOrNull()?.message.orEmpty().contains("白名单"))

        var hopCount = 0
        val loopChecker = AppUpdateChecker(
            baseClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    hopCount++
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://github.com/MikeKen-Ken/chat-lens/releases/download/v0.4.0/hop-$hopCount.apk")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
            manifestUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/latest/download/update.json",
            latestWebReleaseUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/latest",
            releaseBaseUrl = "https://github.com/MikeKen-Ken/chat-lens/releases",
        )
        val loopRes = loopChecker.downloadApk(validHttpsRelease, File(tempDir, "e.apk"))
        assertTrue(loopRes.isFailure)
        assertTrue(loopRes.exceptionOrNull()?.message.orEmpty().contains("重定向次数超过上限"))
        assertEquals(AppUpdateChecker.MAX_REDIRECT_HOPS + 1, hopCount)
    }

    @Test
    fun failsClosedOnMissingOrForgedSha256AndSizeMismatch(@TempDir tempDir: File) = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("VALID-PAYLOAD"))
        server.start()
        try {
            val checker = AppUpdateChecker(
                baseClient = OkHttpClient(),
                manifestUrl = server.url("/update.json").toString(),
                latestWebReleaseUrl = server.url("/releases/latest").toString(),
                releaseBaseUrl = server.url("/releases").toString(),
                enforceHttps = false,
                allowedHosts = emptySet(),
            )
            val baseRelease = AppReleaseInfo(
                tagName = "v0.3.1",
                versionName = "0.3.1",
                title = "v0.3.1",
                releaseNotes = "",
                htmlUrl = "",
                publishedAt = "",
                apkName = "ChatLens-v0.3.1-release.apk",
                apkDownloadUrl = server.url("/apk").toString(),
                apkSizeBytes = 13L,
                expectedSha256 = null,
            )
            for (badSha in listOf(null, "", "not-a-hash", "g".repeat(64))) {
                val res = checker.downloadApk(baseRelease.copy(expectedSha256 = badSha), File(tempDir, "out.apk"))
                assertTrue(res.isFailure)
                assertTrue(tempDir.listFiles().orEmpty().isEmpty())
            }
            assertEquals(0, server.requestCount)

            val payload = "VALID-PAYLOAD".toByteArray()
            val payloadSha = MessageDigest.getInstance("SHA-256")
                .digest(payload)
                .joinToString("") { "%02x".format(it) }
            val mismatchSizeRes = checker.downloadApk(
                baseRelease.copy(expectedSha256 = payloadSha, apkSizeBytes = payload.size + 5L),
                File(tempDir, "size-bad.apk"),
            )
            assertTrue(mismatchSizeRes.isFailure)
            assertTrue(tempDir.listFiles().orEmpty().isEmpty())
        } finally {
            server.shutdown()
        }

        // Manifest must never fall back to a 64-hex hash inside releaseNotes.
        val prodChecker = AppUpdateChecker()
        val forgedHash = "b".repeat(64)
        val manifest = prodChecker.parseManifestJson(
            """
            {
              "tagName": "v0.5.0",
              "releaseNotes": "checksum $forgedHash",
              "expectedSha256": "invalid"
            }
            """.trimIndent(),
        )
        assertEquals(null, manifest.expectedSha256)

        assertTrue(runCatching { prodChecker.parseManifestJson("""{"tagName":"../v0.5.0"}""") }.isFailure)
        assertTrue(runCatching { prodChecker.parseManifestJson("""{"tagName":"v0.5.0","apkName":"../evil.apk"}""") }.isFailure)
        assertTrue(runCatching { prodChecker.parseManifestJson("x".repeat(AppUpdateChecker.MAX_MANIFEST_BYTES + 1)) }.isFailure)
    }

    @Test
    fun validatesBrowserUrlsTagLocationsSha256TextAndFiles(@TempDir tempDir: File) {
        assertTrue(AppUpdateChecker.isAllowedReleaseBrowserUrl("https://github.com/MikeKen-Ken/chat-lens/releases"))
        assertTrue(AppUpdateChecker.isAllowedReleaseBrowserUrl("https://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.3.1"))
        assertFalse(AppUpdateChecker.isAllowedReleaseBrowserUrl("http://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.3.1"))
        assertFalse(AppUpdateChecker.isAllowedReleaseBrowserUrl("https://evil.com/MikeKen-Ken/chat-lens/releases/tag/v0.3.1"))
        assertFalse(AppUpdateChecker.isAllowedReleaseBrowserUrl("https://github.com/other/repo/releases/tag/v0.3.1"))
        assertFalse(AppUpdateChecker.isAllowedReleaseBrowserUrl("https://github.com/MikeKen-Ken/chat-lens/releases/../other"))
        assertFalse(AppUpdateChecker.isAllowedReleaseBrowserUrl("https://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.3.1?x=1"))
        assertFalse(AppUpdateChecker.isAllowedReleaseBrowserUrl("intent://scan/#Intent;scheme=zxing;end"))

        assertEquals(
            "v0.4.0-rc.1",
            AppUpdateChecker.extractTagFromLocation("https://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.4.0-rc.1"),
        )
        assertEquals(null, AppUpdateChecker.extractTagFromLocation("http://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.4.0"))
        assertEquals(null, AppUpdateChecker.extractTagFromLocation("https://github.com/MikeKen-Ken/chat-lens/releases/tag/../../evil"))
        assertEquals(null, AppUpdateChecker.extractTagFromLocation("https://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.4.0?x=1"))

        val hex = "c".repeat(64)
        assertEquals(hex, AppUpdateChecker.extractSha256FromText("$hex  ChatLens-v0.4.0-release.apk\n"))
        assertEquals(hex, AppUpdateChecker.extractSha256FromText(hex.uppercase()))
        assertEquals(null, AppUpdateChecker.extractSha256FromText("notes mention $hex inline"))
        assertEquals(null, AppUpdateChecker.extractSha256FromText("$hex\n$hex"))
        assertEquals(null, AppUpdateChecker.extractSha256FromText("a".repeat(AppUpdateChecker.MAX_SHA256_BYTES + 1)))

        val f = File(tempDir, "pkg.apk")
        val content = "hello-apk".toByteArray()
        f.writeBytes(content)
        val fileSha = MessageDigest.getInstance("SHA-256")
            .digest(content)
            .joinToString("") { "%02x".format(it) }
        assertTrue(AppUpdateChecker.verifyFileSha256(f, fileSha))
        assertTrue(AppUpdateChecker.verifyFileSha256(f, fileSha.uppercase()))
        assertFalse(AppUpdateChecker.verifyFileSha256(f, "0".repeat(64)))
        assertFalse(AppUpdateChecker.verifyFileSha256(f, "bad"))
        assertFalse(AppUpdateChecker.verifyFileSha256(File(tempDir, "missing.apk"), fileSha))
    }

    @Test
    fun failsFastOnNetworkIoErrorWithoutSecondFallbackRequest() = runTest {
        var calls = 0
        val failingChecker = AppUpdateChecker(
            baseClient = OkHttpClient.Builder()
                .addInterceptor {
                    calls++
                    throw java.net.SocketTimeoutException("simulated timeout")
                }
                .build(),
            manifestUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/latest/download/update.json",
            latestWebReleaseUrl = "https://github.com/MikeKen-Ken/chat-lens/releases/latest",
            releaseBaseUrl = "https://github.com/MikeKen-Ken/chat-lens/releases",
        )
        val res = failingChecker.checkForUpdate("0.18.1")
        assertTrue(res.isFailure)
        assertEquals(1, calls)
    }

    private fun redirectInterceptor(location: String): Interceptor = Interceptor { chain ->
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(302)
            .message("Found")
            .header("Location", location)
            .body("".toResponseBody("text/plain".toMediaType()))
            .build()
    }
}
