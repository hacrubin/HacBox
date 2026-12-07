package com.hacrubin.hacbox.data.repo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class ResumableApkDownloadTest {
    private val payload = ByteArray(128 * 1024) { (it % 251).toByte() }

    private class Headers {
        private val values = mutableMapOf<String, String>()
        fun add(key: String, value: String) { values[key.lowercase()] = value }
        fun getFirst(key: String): String? = values[key.lowercase()]
        fun lines(): String = values.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
    }

    private class HttpExchange(socket: Socket) {
        val requestHeaders = Headers()
        val responseHeaders = Headers()
        val responseBody = socket.getOutputStream()
        init {
            val reader = socket.getInputStream().bufferedReader()
            reader.readLine()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val delimiter = line.indexOf(':')
                if (delimiter > 0) requestHeaders.add(line.substring(0, delimiter), line.substring(delimiter + 1).trim())
            }
        }
        fun sendResponseHeaders(code: Int, length: Long) {
            responseHeaders.add("Content-Length", length.coerceAtLeast(0).toString())
            responseHeaders.add("Connection", "close")
            responseBody.write(("HTTP/1.1 $code Test\r\n" + responseHeaders.lines() + "\r\n").toByteArray())
            responseBody.flush()
        }
    }

    private fun withServer(handler: (HttpExchange) -> Unit, test: (String) -> Unit) {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                runCatching { server.accept().use { socket -> handler(HttpExchange(socket)) } }
            }
        }
        try { test("http://127.0.0.1:${server.localPort}") } finally { server.close(); worker.join(1000) }
    }

    private fun withPartial(prefix: Int = 0, test: (File) -> Unit) {
        val dir = Files.createTempDirectory("hacbox-download-test").toFile()
        val file = File(dir, "update.part")
        if (prefix > 0) file.writeBytes(payload.copyOf(prefix))
        try { test(file) } finally { dir.deleteRecursively() }
    }

    private fun asset(): ApkAssetInfo {
        val file = File.createTempFile("hacbox-checksum", ".bin")
        return try {
            file.writeBytes(payload)
            ApkAssetInfo(size = payload.size.toLong(), sha256 = ResumableApkDownload.sha256(file))
        } finally { file.delete() }
    }

    private fun transfer(
        url: String,
        file: File,
        validator: String = "",
        proxy: Int? = null,
        directBytes: (Long) -> Unit = {},
    ) = runBlocking {
        ResumableApkDownload().download(
            url = url,
            asset = asset(),
            partial = file,
            proxyPort = proxy,
            initialValidator = validator,
            onCall = {},
            onValidator = {},
            onProgress = {},
            onDirectBytes = directBytes,
        )
    }

    @Test fun resumesAtSavedOffsetWithIfRange() {
        val requestedRange = AtomicReference<String>()
        val requestedValidator = AtomicReference<String>()
        withServer({ ex ->
            requestedRange.set(ex.requestHeaders.getFirst("Range"))
            requestedValidator.set(ex.requestHeaders.getFirst("If-Range"))
            val offset = 32768
            ex.responseHeaders.add("Content-Range", "bytes $offset-${payload.lastIndex}/${payload.size}")
            ex.responseHeaders.add("ETag", "\"stable\"")
            ex.sendResponseHeaders(206, (payload.size - offset).toLong())
            ex.responseBody.write(payload, offset, payload.size - offset)
        }) { url -> withPartial(32768) { file ->
            transfer(url, file, "\"stable\"")
            assertArrayEquals(payload, file.readBytes())
            assertEquals("bytes=32768-", requestedRange.get())
            assertEquals("\"stable\"", requestedValidator.get())
        } }
    }

    @Test fun serverIgnoringRangeReplacesInsteadOfAppending() {
        withServer({ ex -> ex.sendResponseHeaders(200, payload.size.toLong()); ex.responseBody.write(payload) }) { url ->
            withPartial(65536) { file -> transfer(url, file); assertArrayEquals(payload, file.readBytes()) }
        }
    }

    @Test fun rejectsWrongContentRangeWithoutCorruptingPartial() {
        withServer({ ex ->
            ex.responseHeaders.add("Content-Range", "bytes 0-${payload.lastIndex}/${payload.size}")
            ex.sendResponseHeaders(206, payload.size.toLong()); ex.responseBody.write(payload)
        }) { url -> withPartial(1024) { file ->
            try { transfer(url, file); fail("Expected rejection") } catch (_: IOException) { }
            assertArrayEquals(payload.copyOf(1024), file.readBytes())
        } }
    }

    @Test fun unavailableProxyFallsBackToDirect() {
        val closedPort = ServerSocket(0).use { it.localPort }
        var direct = 0L
        withServer({ ex -> ex.sendResponseHeaders(200, payload.size.toLong()); ex.responseBody.write(payload) }) { url ->
            withPartial { file ->
                transfer(url, file, proxy = closedPort, directBytes = { direct += it })
                assertArrayEquals(payload, file.readBytes())
                assertEquals(payload.size.toLong(), direct)
            }
        }
    }

    @Test fun cancellationKeepsPartialAndNextAttemptResumes() {
        val range = AtomicReference<String>()
        withServer({ ex ->
            val header = ex.requestHeaders.getFirst("Range")
            range.set(header)
            val start = header?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            if (start > 0) ex.responseHeaders.add("Content-Range", "bytes $start-${payload.lastIndex}/${payload.size}")
            ex.sendResponseHeaders(if (start > 0) 206 else 200, (payload.size - start).toLong())
            runCatching { ex.responseBody.write(payload, start, payload.size - start) }
        }) { url -> withPartial { file ->
            try { transfer(url, file, directBytes = { throw CancellationException("pause") }); fail("Expected pause") }
            catch (_: CancellationException) { }
            val saved = file.length()
            assertTrue(saved in 1 until payload.size.toLong())
            transfer(url, file)
            assertEquals("bytes=$saved-", range.get())
            assertArrayEquals(payload, file.readBytes())
        } }
    }

    @Test fun range416RestartsIncompleteDownloadOnce() {
        withServer({ ex ->
            if (ex.requestHeaders.getFirst("Range") != null) ex.sendResponseHeaders(416, -1)
            else { ex.sendResponseHeaders(200, payload.size.toLong()); ex.responseBody.write(payload) }
        }) { url -> withPartial(4096) { file -> transfer(url, file); assertArrayEquals(payload, file.readBytes()) } }
    }

    @Test fun followsRedirectAcrossHostsCleanly() {
        withServer({ ex ->
            ex.sendResponseHeaders(200, payload.size.toLong()); ex.responseBody.write(payload)
        }) { target ->
            withServer({ ex -> ex.responseHeaders.add("Location", target); ex.sendResponseHeaders(302, -1) }) { origin ->
                withPartial { file -> transfer(origin, file); assertArrayEquals(payload, file.readBytes()) }
            }
        }
    }

    @Test fun persistedSnapshotContainsAvailabilityAndDownloadPosition() {
        val state = PersistedUpdateState(
            checkedAt = 100,
            result = AppUpdateResult(checkedAt = "2026-01-01T00:00:00Z", app = AppReleaseInfo(latestVersion = "0.2.3", versionCode = 203)),
            download = UpdateDownloadState(phase = DownloadPhase.PAUSED, bytes = 12345, validator = "\"v1\"", asset = asset()),
        )
        val restored = Json.decodeFromString<PersistedUpdateState>(Json.encodeToString(state))
        assertEquals(state, restored)
        assertTrue(isAppUpdateAvailable(restored.result?.app, "0.2.3-dev", 202))
        assertFalse(isAppUpdateAvailable(restored.result?.app, "0.2.3", 203))
        assertFalse(isAppUpdateAvailable(AppReleaseInfo(latestVersion = "0.2.2", versionCode = 202), "0.2.3-dev", 202))
    }
}
