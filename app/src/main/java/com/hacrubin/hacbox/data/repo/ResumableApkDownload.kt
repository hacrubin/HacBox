package com.hacrubin.hacbox.data.repo

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

data class TransferProgress(
    val bytes: Long,
    val total: Long,
    val speed: Long,
    val viaProxy: Boolean,
)

/**
 * Resumable HTTP Range + If-Range APK downloader for GitHub Releases assets.
 * Partial files survive cancellation, process death, and proxy-to-direct fallback.
 */
class ResumableApkDownload {
    suspend fun download(
        url: String,
        asset: ApkAssetInfo,
        partial: File,
        proxyPort: Int?,
        initialValidator: String,
        onCall: (Call?) -> Unit,
        onValidator: (String) -> Unit,
        onProgress: (TransferProgress) -> Unit,
        onDirectBytes: (Long) -> Unit,
    ) {
        if (asset.sha256.isNotBlank()) {
            require(asset.sha256.matches(SHA256_REGEX)) { "安装包校验信息格式无效，请重新检查更新" }
        }
        var validator = initialValidator
        val routes = if (proxyPort != null) listOf(proxyPort, null) else listOf(null)
        var lastFailure: IOException? = null

        for (port in routes) {
            currentCoroutineContext().ensureActive()
            try {
                // A 416 on an incomplete local file is retried once from zero.
                for (attempt in 0..1) {
                    var offset = partial.takeIf { it.isFile }?.length() ?: 0L
                    if (asset.size > 0L && offset > asset.size) {
                        partial.delete()
                        offset = 0L
                    }
                    if (asset.size > 0L && offset == asset.size) {
                        return
                    }

                    val request = Request.Builder()
                        .url(url)
                        .header("Accept-Encoding", "identity")
                        .header("User-Agent", "HacBox-Updater/2.0")
                        .apply {
                            if (offset > 0L) {
                                header("Range", "bytes=$offset-")
                                if (validator.isNotBlank()) {
                                    header("If-Range", validator)
                                }
                            }
                        }
                        .build()

                    val call = UpdateNetwork.client(port).newCall(request)
                    onCall(call)
                    try {
                        currentCoroutineContext().ensureActive()
                        call.execute().use { response ->
                            if (response.code == 416 && attempt == 0) {
                                partial.delete()
                                validator = ""
                                onValidator(validator)
                                return@use
                            }
                            if (response.code != 200 && response.code != 206) {
                                throw IOException("下载失败（HTTP ${response.code}）")
                            }

                            val range = response.header("Content-Range")?.let { parseContentRange(it) }
                            if (response.code == 206 && (range == null || range.first != offset)) {
                                throw IOException("服务器返回的续传位置无效，请重试")
                            }

                            val append = response.code == 206 && offset > 0L
                            if (!append) {
                                // A server ignoring Range must replace, never append.
                                offset = 0L
                            }

                            val newValidator = response.header("ETag")
                                ?.takeUnless { it.startsWith("W/") }
                                ?: response.header("Last-Modified").orEmpty()
                            if (append &&
                                validator.isNotBlank() &&
                                newValidator.isNotBlank() &&
                                validator != newValidator
                            ) {
                                partial.delete()
                                throw IOException("服务器安装包已变化，请重新检查更新")
                            }
                            validator = newValidator
                            onValidator(validator)

                            val body = response.body ?: throw IOException("下载响应为空")
                            val total = range?.second?.takeIf { it > 0L }
                                ?: body.contentLength().takeIf { it >= 0L }?.let { offset + it }
                                ?: asset.size
                            if (asset.size > 0L && total > 0L && total != asset.size) {
                                throw IOException("安装包大小与更新信息不符，请重新检查更新")
                            }

                            var downloaded = offset
                            var lastBytes = offset
                            var lastTime = System.nanoTime()
                            onProgress(TransferProgress(offset, total, 0L, port != null))

                            FileOutputStream(partial, append).use { output ->
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(32 * 1024)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        output.write(buffer, 0, read)
                                        downloaded += read
                                        if (port == null) {
                                            onDirectBytes(read.toLong())
                                        }
                                        val now = System.nanoTime()
                                        if (now - lastTime >= PROGRESS_INTERVAL_NS) {
                                            val rate = (downloaded - lastBytes) * 1_000_000_000L / (now - lastTime)
                                            onProgress(TransferProgress(downloaded, total, rate, port != null))
                                            lastBytes = downloaded
                                            lastTime = now
                                        }
                                    }
                                }
                            }

                            if (total > 0L && downloaded != total) {
                                throw IOException("下载连接中断，可继续下载")
                            }
                            if (downloaded <= 0L) {
                                throw IOException("安装包为空")
                            }
                            onProgress(TransferProgress(downloaded, total, 0L, port != null))
                            return
                        }
                    } finally {
                        onCall(null)
                    }
                }
                throw IOException("无法恢复下载，请重试")
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                lastFailure = error
            }
        }
        throw lastFailure ?: IOException("下载失败，可继续下载")
    }

    companion object {
        private val SHA256_REGEX = Regex("[0-9a-fA-F]{64}")
        private val CONTENT_RANGE_REGEX = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
        private const val PROGRESS_INTERVAL_NS = 400_000_000L

        fun parseContentRange(value: String): Pair<Long, Long>? {
            val match = CONTENT_RANGE_REGEX.matchEntire(value) ?: return null
            val (start, end, total) = match.destructured
            val s = start.toLongOrNull() ?: return null
            val e = end.toLongOrNull() ?: return null
            val t = total.toLongOrNull() ?: return null
            return if (s <= e && e < t) s to t else null
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
