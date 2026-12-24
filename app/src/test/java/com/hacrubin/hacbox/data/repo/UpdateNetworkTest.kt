package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.OutboundMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class UpdateNetworkTest {
    private val hash = "a1".repeat(32)

    private data class Reply(
        val text: String,
        val status: Int = 200,
        val delayMs: Long = 0,
        val truncate: Boolean = false,
    )

    // Accept both origin-form and absolute-form GETs so the two routes can run
    // independently on loopback without changing the machine's proxy settings.
    private class Endpoint(val reply: (String) -> Reply) : Closeable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val url = "http://127.0.0.1:$port"
        val paths = CopyOnWriteArrayList<String>()

        private val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val reader = socket.getInputStream().bufferedReader()
                        val line = reader.readLine() ?: return@use
                        while (!reader.readLine().isNullOrEmpty()) {
                            // Consume the request headers.
                        }
                        val path = URI(line.split(' ')[1]).path
                        paths.add(path)
                        val response = reply(path)
                        val bytes = response.text.toByteArray()
                        val output = socket.getOutputStream()
                        val headers = "HTTP/1.1 ${response.status} Test\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        output.write(headers.toByteArray())
                        output.write(bytes, 0, 1)
                        output.flush()
                        if (response.delayMs > 0) Thread.sleep(response.delayMs)
                        if (!response.truncate) output.write(bytes, 1, bytes.size - 1)
                    }
                } catch (_: IOException) {
                    // Cancellation can close an in-flight socket or the accept loop.
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }

        override fun close() {
            server.close()
            worker.interrupt()
            worker.join(1000)
        }
    }

    private val trustedReleaseBase = "https://github.com/hacrubin/HacBox/releases/download/v1.2.3"

    private fun release(base: String, extra: String = ""): String = """
        [{
          "tag_name":"v1.2.3",
          "assets":[
            {"name":"app.apk","browser_download_url":"$base/package","size":42}
            $extra
          ]
        }]
    """.trimIndent()

    @Test
    fun directModeAndStoppedCoreBypassLocalProxy() {
        val settings = AppSettings(mixedPort = 8080)
        assertNull(UpdateNetwork.proxyPort(settings.copy(outboundMode = OutboundMode.DIRECT), CoreState.RUNNING))
        assertNull(UpdateNetwork.proxyPort(settings, CoreState.STOPPED))
        assertEquals(8080, UpdateNetwork.proxyPort(settings, CoreState.RUNNING))
    }

    @Test
    fun splitBodySurvivesAlternatingProxyAndDirectChecks() = runBlocking {
        val json = release(trustedReleaseBase)
        Endpoint { Reply(json, delayMs = 80) }.use { origin ->
            Endpoint { Reply(json, delayMs = 80) }.use { proxy ->
                for (port in listOf(proxy.port, null, null, proxy.port)) {
                    val release = UpdateManager.checkForUpdates(port, origin.url).getOrThrow().app
                    assertEquals("1.2.3", release?.latestVersion)
                }
                assertEquals(2, proxy.paths.size)
                assertEquals(2, origin.paths.size)
            }
        }
    }

    @Test
    fun proxyErrorsAndInvalidBodiesFallBackToDirect() = runBlocking {
        val json = release(trustedReleaseBase)
        val failures = listOf(
            Reply(json, truncate = true),
            Reply("<html>sign in</html>"),
            Reply("""[{"tag_name":"v1","assets":[{"name":"app.apk"}]}]"""),
            Reply("{}", status = 403),
            Reply("{}", status = 503),
        )
        Endpoint { Reply(json) }.use { origin ->
            for (failure in failures) {
                Endpoint { failure }.use { proxy ->
                    val result = UpdateManager.checkForUpdates(proxy.port, origin.url).getOrThrow()
                    assertEquals("1.2.3", result.app?.latestVersion)
                    assertEquals(1, proxy.paths.size)
                }
            }
            assertEquals(failures.size, origin.paths.size)
        }
    }

    @Test
    fun directCanWinWhileProxyBodyIsStillPending() = runBlocking {
        val json = release(trustedReleaseBase)
        Endpoint { Reply(json, delayMs = 60) }.use { origin ->
            Endpoint { Reply(json, delayMs = 6000) }.use { proxy ->
                val result = withTimeout(4000) {
                    UpdateManager.checkForUpdates(proxy.port, origin.url).getOrThrow()
                }
                assertEquals("1.2.3", result.app?.latestVersion)
                assertEquals(1, origin.paths.size)
            }
        }
    }

    @Test
    fun cancelledCheckDoesNotStartFallbackOrReturnFailure() = runBlocking {
        val started = CompletableDeferred<Unit>()
        Endpoint { Reply("[]") }.use { origin ->
            Endpoint {
                started.complete(Unit)
                Reply("[]", delayMs = 5000)
            }.use { proxy ->
                val check = async { UpdateManager.checkForUpdates(proxy.port, origin.url) }
                withTimeout(3000) { started.await() }
                withTimeout(1000) { check.cancelAndJoin() }
                assertTrue(check.isCancelled)
                assertTrue(origin.paths.isEmpty())
            }
        }
    }

    @Test
    fun manifestAndChecksumsAreValidatedBeforeWinning() = runBlocking {
        val manifest = """{"version":"1.2.3","versionCode":123,"apkName":"app.apk"}"""
        Endpoint { path ->
            when (path) {
                "/meta" -> Reply(manifest, delayMs = 50)
                else -> Reply("$hash  app.apk\n", delayMs = 50)
            }
        }.use { origin ->
            val assets = """
                ,{"name":"release-meta.json","browser_download_url":"${origin.url}/meta"}
                ,{"name":"SHA256SUMS.txt","browser_download_url":"${origin.url}/sums"}
            """.trimIndent()
            Endpoint { path ->
                when (path) {
                    "/meta" -> Reply("{}")
                    "/sums" -> Reply("$hash  another-app.apk")
                    else -> Reply(release(origin.url, assets))
                }
            }.use { proxy ->
                val release = UpdateManager.checkForUpdates(proxy.port, origin.url).getOrThrow().app
                assertEquals(123, release?.versionCode)
                assertEquals(hash, release?.apk?.sha256)
                assertEquals(listOf("/meta", "/sums"), origin.paths.toList())
            }
        }
    }

    @Test
    fun manifestMustMatchTheSelectedApkWhenItIsTheOnlyChecksumSource() = runBlocking {
        val meta = """{"version":"1.2.3","versionCode":123,"apkName":"app.apk","sha256":"$hash"}"""
        Endpoint { Reply(meta) }.use { origin ->
            val assets = """,{"name":"release-meta.json","browser_download_url":"${origin.url}/meta"}"""
            Endpoint { path ->
                if (path == "/meta") Reply(meta.replace("app.apk", "old-app.apk")) else Reply(release(origin.url, assets))
            }.use { proxy ->
                val release = UpdateManager.checkForUpdates(proxy.port, origin.url).getOrThrow().app
                assertEquals(hash, release?.apk?.sha256)
                assertEquals(listOf("/meta"), origin.paths.toList())
            }
        }
    }

    @Test
    fun unavailableMetadataCannotSilentlyReplaceAValidRelease() = runBlocking {
        for (file in listOf("release-meta.json", "SHA256SUMS.txt")) {
            lateinit var base: String
            Endpoint { path ->
                val asset = """,{"name":"$file","browser_download_url":"$base/info"}"""
                if (path == "/info") Reply("{}", status = 503) else Reply(release(base, asset))
            }.use { origin ->
                base = origin.url
                val result = UpdateManager.checkForUpdates(null, base)
                assertFalse(result.isSuccess)
                assertTrue(result.exceptionOrNull()?.message.orEmpty().contains(file))
            }
        }
    }

    @Test
    fun dualFailurePrefersHttpStatusErrorOverTransportNoise() = runBlocking {
        Endpoint { Reply("truncated", truncate = true) }.use { origin ->
            Endpoint { Reply("{}", status = 403) }.use { proxy ->
                val result = UpdateManager.checkForUpdates(proxy.port, origin.url)
                assertFalse(result.isSuccess)
                assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("频率受限"))
            }
        }
        Endpoint { Reply("{}", status = 503) }.use { origin ->
            Endpoint { Reply("truncated", truncate = true) }.use { proxy ->
                val result = UpdateManager.checkForUpdates(proxy.port, origin.url)
                assertFalse(result.isSuccess)
                assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("503"))
            }
        }
    }

    @Test
    fun staticFeedWinsInSingleRequestWithoutCallingGitHubApi() = runBlocking {
        assertEquals(
            "https://hacrubin.github.io/HacBox/updates/latest.json",
            UpdateManager.STATIC_UPDATE_FEED_URL,
        )
        val downloadUrl = "https://github.com/hacrubin/HacBox/releases/download/v2.0.0/HacBox-v2.0.0-arm64-v8a.apk"
        val feedJson = """
            {
              "schemaVersion": 1,
              "generatedAt": "2026-12-18T12:00:00Z",
              "android": {
                "tag": "v2.0.0",
                "version": "2.0.0",
                "versionCode": 20099,
                "name": "HacBox v2.0.0",
                "releaseNotes": "Fast CDN feed",
                "htmlUrl": "https://github.com/hacrubin/HacBox/releases/tag/v2.0.0",
                "assets": [
                  {
                    "assetId": "777",
                    "name": "HacBox-v2.0.0-arm64-v8a.apk",
                    "size": 123456,
                    "downloadUrl": "$downloadUrl",
                    "sha256": "$hash"
                  }
                ]
              }
            }
        """.trimIndent()
        Endpoint { Reply(feedJson) }.use { feed ->
            Endpoint { Reply(release(trustedReleaseBase)) }.use { api ->
                val result = UpdateManager.checkForUpdates(null, api.url, "${feed.url}/updates/latest.json").getOrThrow()
                assertEquals("2.0.0", result.app?.latestVersion)
                assertEquals(20099, result.app?.versionCode)
                assertEquals(hash, result.app?.apk?.sha256)
                assertEquals(downloadUrl, result.app?.apk?.downloadUrl)
                assertEquals(1, feed.paths.size)
                assertTrue(api.paths.isEmpty())
            }
        }
    }

    @Test
    fun invalidOrUntrustedStaticFeedFallsBackToGitHubApi() = runBlocking {
        val badFeeds = listOf(
            Reply("not found", status = 404),
            Reply("<html>captive portal</html>"),
            Reply("""{"schemaVersion":2,"android":{"tag":"v9.0.0","version":"9.0.0","assets":[]}}"""),
            // Missing SHA-256 must be rejected on static feed
            Reply(
                """
                {"schemaVersion":1,"android":{"tag":"v9.0.0","version":"9.0.0","assets":[
                  {"name":"HacBox-v9.0.0-arm64-v8a.apk","downloadUrl":"https://github.com/hacrubin/HacBox/releases/download/v9.0.0/HacBox-v9.0.0-arm64-v8a.apk","sha256":""}
                ]}}
                """.trimIndent(),
            ),
            // Foreign download host must be rejected
            Reply(
                """
                {"schemaVersion":1,"android":{"tag":"v9.0.0","version":"9.0.0","assets":[
                  {"name":"HacBox-v9.0.0-arm64-v8a.apk","downloadUrl":"https://evil.example/HacBox-v9.0.0-arm64-v8a.apk","sha256":"$hash"}
                ]}}
                """.trimIndent(),
            ),
            // Path traversal in GitHub download URL must be rejected
            Reply(
                """
                {"schemaVersion":1,"android":{"tag":"v9.0.0","version":"9.0.0","assets":[
                  {"name":"HacBox-v9.0.0-arm64-v8a.apk","downloadUrl":"https://github.com/hacrubin/HacBox/releases/download/v9.0.0/../../other/repo.apk","sha256":"$hash"}
                ]}}
                """.trimIndent(),
            ),
        )
        Endpoint { Reply(release(trustedReleaseBase)) }.use { api ->
            for (bad in badFeeds) {
                Endpoint { bad }.use { feed ->
                    val res = UpdateManager.checkForUpdates(null, api.url, "${feed.url}/latest.json").getOrThrow()
                    assertEquals("1.2.3", res.app?.latestVersion)
                }
            }
            assertEquals(badFeeds.size, api.paths.size)
        }
    }

    @Test
    fun staticFeedSanitizesUntrustedHtmlUrlAndRacesProxyAgainstDirect() = runBlocking {
        val validFeed = """
            {
              "schemaVersion": 1,
              "android": {
                "tag": "v2.1.0",
                "version": "2.1.0",
                "versionCode": 21099,
                "htmlUrl": "https://evil.example/phish",
                "assets": [
                  {
                    "assetId": "888",
                    "name": "HacBox-v2.1.0-arm64-v8a.apk",
                    "size": 1000,
                    "downloadUrl": "https://github.com/hacrubin/HacBox/releases/download/v2.1.0/HacBox-v2.1.0-arm64-v8a.apk",
                    "sha256": "$hash"
                  }
                ]
              }
            }
        """.trimIndent()
        Endpoint { Reply(validFeed) }.use { feed ->
            Endpoint { Reply("<html>proxy portal</html>") }.use { proxy ->
                Endpoint { Reply("[]") }.use { api ->
                    val res = UpdateManager.checkForUpdates(proxy.port, api.url, "${feed.url}/latest.json").getOrThrow()
                    assertEquals("2.1.0", res.app?.latestVersion)
                    assertEquals(UpdateManager.GITHUB_RELEASES_URL, res.app?.htmlUrl)
                    assertEquals(1, proxy.paths.size)
                    assertEquals(1, feed.paths.size)
                    assertTrue(api.paths.isEmpty())
                }
            }
        }
    }

    @Test
    fun staleStaticFeedVerifiesAgainstGitHubApiAndProtectsExistingDownload() = runBlocking {
        val staleFeed = """
            {
              "schemaVersion": 1,
              "android": {
                "tag": "v1.0.0",
                "version": "1.0.0",
                "versionCode": 10099,
                "assets": [
                  {
                    "assetId": "10",
                    "name": "HacBox-v1.0.0-arm64-v8a.apk",
                    "size": 100,
                    "downloadUrl": "https://github.com/hacrubin/HacBox/releases/download/v1.0.0/HacBox-v1.0.0-arm64-v8a.apk",
                    "sha256": "$hash"
                  }
                ]
              }
            }
        """.trimIndent()
        val knownRelease = AppReleaseInfo(latestTag = "v1.2.3", latestVersion = "1.2.3", versionCode = 12399)
        val pausedDownload = UpdateDownloadState(
            phase = DownloadPhase.PAUSED,
            targetVersionName = "1.2.3",
            targetVersionCode = 12399,
            asset = ApkAssetInfo(assetId = "20", name = "app.apk", sha256 = hash),
        )

        // When GitHub API fails, stale feed must fail rather than downgrading or wiping paused download.
        Endpoint { Reply(staleFeed) }.use { feed ->
            Endpoint { Reply("{}", status = 503) }.use { api ->
                val res = UpdateManager.checkForUpdates(
                    proxyPort = null,
                    apiUrl = api.url,
                    feedUrl = "${feed.url}/latest.json",
                    knownRelease = knownRelease,
                    knownDownload = pausedDownload,
                )
                assertFalse(res.isSuccess)
                assertEquals(1, api.paths.size)
            }
        }

        // When GitHub API confirms the newer 1.2.3 release, it wins over the stale feed.
        Endpoint { Reply(staleFeed) }.use { feed ->
            Endpoint { Reply(release(trustedReleaseBase)) }.use { api ->
                val res = UpdateManager.checkForUpdates(
                    proxyPort = null,
                    apiUrl = api.url,
                    feedUrl = "${feed.url}/latest.json",
                    knownRelease = knownRelease,
                    knownDownload = pausedDownload,
                ).getOrThrow()
                assertEquals("1.2.3", res.app?.latestVersion)
                assertEquals(1, api.paths.size)
            }
        }
    }

    @Test
    fun stableChannelExcludesPrereleaseOnlyFeedsAndApiResponses() = runBlocking {
        val betaApi = """
            [{
              "tag_name": "v1.5.0-beta.1",
              "prerelease": true,
              "assets": [{"name": "HacBox-v1.5.0-beta.1-arm64-v8a.apk", "browser_download_url": "https://github.com/hacrubin/HacBox/releases/download/v1.5.0-beta.1/beta.apk"}]
            }]
        """.trimIndent()
        val betaFeed = """
            {
              "schemaVersion": 1,
              "android": {
                "tag": "v1.5.0-beta.1",
                "version": "1.5.0-beta.1",
                "prerelease": true,
                "assets": [{
                  "name": "HacBox-v1.5.0-beta.1-arm64-v8a.apk",
                  "downloadUrl": "https://github.com/hacrubin/HacBox/releases/download/v1.5.0-beta.1/HacBox-v1.5.0-beta.1-arm64-v8a.apk",
                  "sha256": "$hash"
                }]
              }
            }
        """.trimIndent()
        Endpoint { Reply(betaFeed) }.use { feed ->
            Endpoint { Reply(betaApi) }.use { api ->
                val res = UpdateManager.checkForUpdates(null, api.url, "${feed.url}/latest.json").getOrThrow()
                assertNull(res.app)
            }
        }
    }

    @Test
    fun githubApiFallbackRejectsUntrustedDownloadUrlsSanitizesHtmlUrlAndPicksHighestSemVer() = runBlocking {
        val apiPayload = """
            [
              {
                "tag_name": "v1.2.0",
                "html_url": "https://evil.example/phish",
                "assets": [{
                  "name": "HacBox-v1.2.0-arm64-v8a.apk",
                  "browser_download_url": "https://github.com/hacrubin/HacBox/releases/download/v1.2.0/HacBox-v1.2.0-arm64-v8a.apk",
                  "digest": "sha256:$hash"
                }]
              },
              {
                "tag_name": "v1.10.0",
                "html_url": "https://evil.example/phish-v10",
                "assets": [{
                  "name": "HacBox-v1.10.0-arm64-v8a.apk",
                  "browser_download_url": "https://github.com/hacrubin/HacBox/releases/download/v1.10.0/HacBox-v1.10.0-arm64-v8a.apk",
                  "digest": "sha256:$hash"
                }]
              },
              {
                "tag_name": "v9.9.9",
                "html_url": "https://github.com/hacrubin/HacBox/releases/tag/v9.9.9",
                "assets": [{
                  "name": "HacBox-v9.9.9-arm64-v8a.apk",
                  "browser_download_url": "https://evil.example/HacBox-v9.9.9-arm64-v8a.apk",
                  "digest": "sha256:$hash"
                }]
              }
            ]
        """.trimIndent()
        Endpoint { Reply(apiPayload) }.use { api ->
            val res = UpdateManager.checkForUpdates(null, api.url, null).getOrThrow()
            assertEquals("1.10.0", res.app?.latestVersion)
            assertEquals(UpdateManager.GITHUB_RELEASES_URL, res.app?.htmlUrl)
        }

        // Untrusted SHA256SUMS.txt URL must fail closed rather than silently skipping checksum resolution.
        val evilMetaPayload = """
            [{
              "tag_name": "v2.0.0",
              "assets": [
                {
                  "name": "HacBox-v2.0.0-arm64-v8a.apk",
                  "browser_download_url": "https://github.com/hacrubin/HacBox/releases/download/v2.0.0/HacBox-v2.0.0-arm64-v8a.apk"
                },
                {
                  "name": "SHA256SUMS.txt",
                  "browser_download_url": "https://evil.example/SHA256SUMS.txt"
                }
              ]
            }]
        """.trimIndent()
        Endpoint { Reply(evilMetaPayload) }.use { api ->
            val res = UpdateManager.checkForUpdates(null, api.url, null)
            assertFalse(res.isSuccess)
        }
    }
}
