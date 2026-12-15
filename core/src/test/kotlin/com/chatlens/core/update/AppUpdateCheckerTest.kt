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
        assertTrue(AppUpdateChecker.isNewerVersion("0.2.0", "0.10.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("0.3.0-rc1", "0.3.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.3.0", "0.3.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.3.0", "v0.2.9"))
        assertFalse(AppUpdateChecker.isNewerVersion("0.3.0", "0.3.0-beta1"))
    }

    @Test
    fun checksGitHubReleaseExtractsReleaseApkAndSha256() = runTest {
        val fakeApkBytes = "FAKE-APK-BINARY-PAYLOAD-FOR-TEST".toByteArray()
        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(fakeApkBytes)
            .joinToString("") { "%02x".format(it) }

        val server = MockWebServer()
        server.start()
        try {
            val apkUrl = server.url("/downloads/ChatLens-v0.3.0-release.apk").toString()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """
                        {
                          "tag_name": "v0.3.0",
                          "name": "ChatLens v0.3.0",
                          "html_url": "https://github.com/MikeKen-Ken/chat-lens/releases/tag/v0.3.0",
                          "published_at": "2026-12-15T09:00:00Z",
                          "body": "## 更新内容\n- 支持刷新模型列表\n- SHA-256：`$sha256`",
                          "assets": [
                            {
                              "name": "ChatLens-v0.3.0-debug.apk",
                              "size": 100,
                              "browser_download_url": "https://example.com/debug.apk"
                            },
                            {
                              "name": "ChatLens-v0.3.0-release.apk",
                              "size": ${fakeApkBytes.size},
                              "browser_download_url": "$apkUrl"
                            }
                          ]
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
                latestReleaseApiUrl = server.url("/repos/MikeKen-Ken/chat-lens/releases/latest").toString(),
            )
            val outcome = checker.checkForUpdate("0.2.0").getOrThrow()
            assertTrue(outcome is UpdateCheckOutcome.UpdateAvailable)
            val release = (outcome as UpdateCheckOutcome.UpdateAvailable).release
            assertEquals("0.3.0", release.versionName)
            assertEquals("ChatLens-v0.3.0-release.apk", release.apkName)
            assertEquals(sha256, release.expectedSha256)

            val tempFile = File.createTempFile("chatlens-update-test-", ".apk")
            tempFile.deleteOnExit()
            var lastBytes = 0L
            val downloaded = checker.downloadApk(release, tempFile) { p ->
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
                latestReleaseApiUrl = server.url("/latest").toString(),
            )
            val release = AppReleaseInfo(
                tagName = "v0.3.0",
                versionName = "0.3.0",
                title = "v0.3.0",
                releaseNotes = "",
                htmlUrl = "",
                publishedAt = "",
                apkName = "ChatLens-v0.3.0-release.apk",
                apkDownloadUrl = server.url("/apk").toString(),
                apkSizeBytes = 17L,
                expectedSha256 = "0".repeat(64),
            )
            val target = File(tempDir, "ChatLens-v0.3.0-release.apk")
            val result = checker.downloadApk(release, target)
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("SHA-256"))
            assertFalse(target.exists())
        } finally {
            server.shutdown()
        }
    }
}
