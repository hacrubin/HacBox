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
        val json = release("http://127.0.0.1")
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
        val json = release("http://127.0.0.1")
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
        val json = release("http://127.0.0.1")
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
}
