package com.chatlens.core.update

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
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
}
