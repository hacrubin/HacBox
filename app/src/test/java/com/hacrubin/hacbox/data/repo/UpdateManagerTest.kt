package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.ui.components.formatUpdatePromptNotes
import com.hacrubin.hacbox.ui.i18n.resolveStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManagerTest {

    @Test
    fun strings_allLocalesInitializeCleanly() {
        for (lang in AppLanguage.entries) {
            val s = resolveStrings(lang)
            assertTrue(s.tabDashboard.isNotBlank())
            assertTrue(s.updateCenterTitle.isNotBlank())
            assertTrue(s.unlimitedTraffic.isNotBlank())
        }
    }

    @Test
    fun compareSemVer_handlesPrefixesAndMultiDigitSegments() {
        assertTrue(UpdateManager.compareSemVer("v0.1.10", "0.1.2") > 0)
        assertTrue(UpdateManager.compareSemVer("1.15.0", "1.14.9") > 0)
        assertEquals(0, UpdateManager.compareSemVer("v1.14.6", "1.14.6"))
        assertTrue(UpdateManager.compareSemVer("0.1.1", "0.1.2") < 0)
    }

    @Test
    fun compareSemVer_treatsStableAsNewerThanPreRelease() {
        assertTrue(UpdateManager.compareSemVer("1.14.7", "1.14.7-beta.1") > 0)
        assertTrue(UpdateManager.compareSemVer("1.14.7-beta.1", "1.14.7") < 0)
        assertTrue(UpdateManager.compareSemVer("1.14.7-beta.2", "1.14.7-beta.1") > 0)
    }

    @Test
    fun isNewerVersion_handlesBlankInputsSafely() {
        assertFalse(UpdateManager.isNewerVersion("", "0.1.1"))
        assertFalse(UpdateManager.isNewerVersion("0.1.1", ""))
        assertFalse(UpdateManager.isNewerVersion("0.1.1", "v0.1.1"))
        assertTrue(UpdateManager.isNewerVersion("v0.1.2", "0.1.1"))
    }

    @Test
    fun decodeGitHubReleases_handlesExplicitNullFieldsSafely() {
        val raw = """
            [
              {
                "tag_name": "v0.2.3",
                "name": null,
                "body": null,
                "draft": false,
                "prerelease": false,
                "published_at": null,
                "html_url": null,
                "assets": [
                  {
                    "id": 42,
                    "name": "HacBox-v0.2.3-arm64-v8a.apk",
                    "size": 12345,
                    "browser_download_url": "https://example.com/app.apk",
                    "digest": null
                  }
                ]
              }
            ]
        """.trimIndent()
        val parsed = UpdateManager.decodeGitHubReleases(raw)
        assertEquals(1, parsed.size)
        assertEquals("v0.2.3", parsed[0].tagName)
        assertEquals("", parsed[0].name)
        assertEquals("", parsed[0].body)
        assertEquals("", parsed[0].assets[0].digest)
    }

    @Test
    fun selectAndroidRelease_prefersHighestStableTrustedSemVerWithApkAsset() {
        val dl = "https://github.com/hacrubin/HacBox/releases/download"
        val releases = listOf(
            GitHubReleaseDto(
                tagName = "v0.2.4-beta.1",
                prerelease = true,
                assets = listOf(GitHubAssetDto(id = 1, name = "HacBox-v0.2.4-beta.1-arm64-v8a.apk", browserDownloadUrl = "$dl/v0.2.4-beta.1/beta.apk")),
            ),
            GitHubReleaseDto(
                tagName = "v0.2.3",
                prerelease = false,
                assets = listOf(GitHubAssetDto(id = 2, name = "HacBox-v0.2.3-arm64-v8a.apk", browserDownloadUrl = "$dl/v0.2.3/stable.apk")),
            ),
            GitHubReleaseDto(
                tagName = "v0.2.10",
                prerelease = false,
                assets = listOf(GitHubAssetDto(id = 4, name = "HacBox-v0.2.10-arm64-v8a.apk", browserDownloadUrl = "$dl/v0.2.10/newer.apk")),
            ),
            GitHubReleaseDto(
                tagName = "v0.9.9",
                prerelease = false,
                assets = listOf(GitHubAssetDto(id = 5, name = "HacBox-v0.9.9-arm64-v8a.apk", browserDownloadUrl = "https://evil.example/untrusted.apk")),
            ),
        )
        assertEquals("v0.2.10", UpdateManager.selectAndroidRelease(releases)?.tagName)
        val desktopOnly = listOf(
            GitHubReleaseDto(
                tagName = "v0.2.4",
                assets = listOf(GitHubAssetDto(id = 3, name = "HacBox-v0.2.4-win-x64.msi", browserDownloadUrl = "$dl/v0.2.4/win.msi")),
            ),
        )
        assertEquals(null, UpdateManager.selectAndroidRelease(desktopOnly))
    }

    @Test
    fun selectBestApkAsset_prefersMatchingAbiAndFallsBackToUniversal() {
        val assets = listOf(
            GitHubAssetDto(id = 1, name = "HacBox-v0.2.3-armeabi-v7a.apk", browserDownloadUrl = "https://example.com/v7a.apk"),
            GitHubAssetDto(id = 2, name = "HacBox-v0.2.3-arm64-v8a.apk", browserDownloadUrl = "https://example.com/arm64.apk"),
            GitHubAssetDto(id = 3, name = "HacBox-v0.2.3-universal.apk", browserDownloadUrl = "https://example.com/uni.apk"),
        )
        assertEquals(2L, UpdateManager.selectBestApkAsset(assets, listOf("arm64-v8a", "armeabi-v7a"))?.id)
        assertEquals(3L, UpdateManager.selectBestApkAsset(assets, listOf("x86_64"))?.id)
    }

    @Test
    fun checksumHelpers_parseDigestAndSha256Sums() {
        val hash = "0123456789abcdef".repeat(4)
        assertEquals(hash, UpdateManager.extractSha256FromDigest("sha256:${hash.uppercase()}"))
        assertEquals("", UpdateManager.extractSha256FromDigest("sha256:not-a-hash"))
        val sums = """
            ${"f".repeat(64)}  HacBox-v0.2.3-win-x64.msi
            $hash  HacBox-v0.2.3-arm64-v8a.apk
        """.trimIndent()
        assertEquals(hash, UpdateManager.parseSha256ForAsset(sums, "HacBox-v0.2.3-arm64-v8a.apk"))
        assertEquals("", UpdateManager.parseSha256ForAsset(sums, "HacBox-v0.2.3-armeabi-v7a.apk"))
        assertEquals("", UpdateManager.parseSha256ForAsset(sums, "arm64-v8a.apk"))
        assertEquals(hash, UpdateManager.parseSha256ForAsset(hash.uppercase(), "HacBox-v0.2.3-arm64-v8a.apk"))
    }

    @Test
    fun buildReadyApkFileName_isUniqueAcrossVersionsAndHashes() {
        val v015 = UpdateCoordinator.buildReadyApkFileName("v0.1.5", 105, "aabbccdd11223344")
        val v020 = UpdateCoordinator.buildReadyApkFileName("0.2.0", 200, "eeff001199887766")
        val v020Hotfix = UpdateCoordinator.buildReadyApkFileName("0.2.0", 200, "1234567890abcdef")
        assertEquals("HacBox-v0.1.5-105-aabbccdd.apk", v015)
        assertEquals("HacBox-v0.2.0-200-eeff0011.apk", v020)
        assertEquals("HacBox-v0.2.0-200-12345678.apk", v020Hotfix)
        assertTrue(v015 != v020)
        assertTrue(v020 != v020Hotfix)
    }

    @Test
    fun buildReadyApkFileName_sanitizesPathTraversalCharacters() {
        val name = UpdateCoordinator.buildReadyApkFileName("../0.2.1 beta/foo", 201, "ABCDEF012345")
        assertFalse(name.contains("/"))
        assertFalse(name.contains("\\"))
        assertFalse(name.contains(".."))
        assertTrue(UpdateCoordinator.isSafeSingleFileName(name))
        assertFalse(UpdateCoordinator.isSafeSingleFileName("../ready.apk"))
    }

    @Test
    fun shouldResetStaleDownload_clearsOldReadyApkWhenNewerReleaseArrives() {
        val asset015 = ApkAssetInfo(assetId = "1", name = "HacBox-v0.1.5.apk", size = 100L, sha256 = "a".repeat(64))
        val asset020 = ApkAssetInfo(assetId = "2", name = "HacBox-v0.2.0.apk", size = 200L, sha256 = "b".repeat(64))
        val ready015 = UpdateDownloadState(
            phase = DownloadPhase.READY,
            asset = asset015,
            targetVersionName = "0.1.5",
            targetVersionCode = 105,
            readyFileName = "HacBox-v0.1.5-105-aaaaaaaa.apk",
        )
        // New release arrives -> stale ready APK must be invalidated
        assertTrue(UpdateCoordinator.shouldResetStaleDownload(ready015, asset020, "0.1.4", 104))
        // Already running 0.1.5 -> ready APK for 0.1.5 is already installed
        assertTrue(UpdateCoordinator.shouldResetStaleDownload(ready015, asset015, "0.1.5", 105))
        // Still on 0.1.4 with matching asset -> keep ready APK
        assertFalse(UpdateCoordinator.shouldResetStaleDownload(ready015, asset015, "0.1.4", 104))
        // Active transfer -> never clobber in-flight download
        val active015 = ready015.copy(phase = DownloadPhase.DOWNLOADING)
        assertFalse(UpdateCoordinator.shouldResetStaleDownload(active015, asset020, "0.1.4", 104))
        // Even with versionCode = 0 (missing release-meta.json), matching versionName counts as installed
        val readyNoCode = ready015.copy(targetVersionCode = 0)
        assertTrue(UpdateCoordinator.isDownloadAlreadyInstalled(readyNoCode, "0.1.5", 105))
    }

    @Test
    fun startupUpdateDefaultsAndNotesFormatting() {
        assertTrue(AppSettings().autoCheckUpdate)
        assertEquals("", AppSettings().dismissedUpdateVersion)
        assertEquals(
            "Fallback note",
            formatUpdatePromptNotes("   \n  ", "Fallback note"),
        )
        assertEquals(
            "What's New\n• Fast proxy toggle\n• Cleaner UI",
            formatUpdatePromptNotes("## What's New\n- **Fast** proxy toggle\n* `Cleaner` UI\n", "Fallback"),
        )
        for (lang in AppLanguage.entries) {
            val s = resolveStrings(lang)
            assertTrue(s.trafficStatsTitle.isNotBlank())
            assertTrue(s.localProxyDialogTitle.isNotBlank())
            assertTrue(s.shortcutStartProxy.isNotBlank())
            assertTrue(s.shortcutStopProxy.isNotBlank())
            assertTrue(s.autoCheckUpdateTitle.isNotBlank())
            assertTrue(s.deleteRuleConfirmHint.isNotBlank())
        }
    }
}
