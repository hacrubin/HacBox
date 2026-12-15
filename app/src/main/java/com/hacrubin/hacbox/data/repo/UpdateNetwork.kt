package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.OutboundMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * HTTP client helper for GitHub Releases update checks and resumable APK downloads.
 * - Shares a single pooled OkHttpClient across requests.
 * - Prefers IPv4 addresses while preserving IPv6-only fallback.
 * - Gives the local proxy a short head start before trying a direct connection.
 */
object UpdateNetwork {
    private const val PROXY_HEDGE_DELAY_MS = 1200L
    private const val MAX_METADATA_BYTES = 4L * 1024 * 1024

    private class UpdateHttpException(message: String) : IOException(message)

    private fun pickFailure(proxyErr: Throwable?, directErr: Throwable?): Throwable {
        if (proxyErr is UpdateHttpException && directErr !is UpdateHttpException) {
            return proxyErr
        }
        return directErr ?: proxyErr ?: IOException("检查更新失败")
    }

    internal fun proxyPort(settings: AppSettings, state: CoreState): Int? =
        settings.mixedPort.coerceIn(1024, 65535).takeIf {
            state == CoreState.RUNNING && settings.outboundMode != OutboundMode.DIRECT
        }

    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = Dns.SYSTEM.lookup(hostname)
            if (addresses.size <= 1) {
                return addresses
            }
            val v4 = ArrayList<InetAddress>(addresses.size)
            val others = ArrayList<InetAddress>(addresses.size)
            for (addr in addresses) {
                if (addr is Inet4Address) v4.add(addr) else others.add(addr)
            }
            return if (v4.isEmpty() || others.isEmpty()) addresses else v4 + others
        }
    }

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(ipv4FirstDns)
            .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /**
     * Streaming client for large resumable APK downloads (generous read timeout, no callTimeout cap).
     */
    fun client(proxyPort: Int?): OkHttpClient {
        val proxy = if (proxyPort != null) {
            Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
        } else {
            Proxy.NO_PROXY
        }
        return baseClient.newBuilder()
            .proxy(proxy)
            .connectTimeout(if (proxyPort != null) 8 else 10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Fast-failing pooled client for lightweight GitHub Releases API and metadata requests.
     */
    private fun metadataClient(proxyPort: Int?): OkHttpClient {
        val proxy = if (proxyPort != null) {
            Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
        } else {
            Proxy.NO_PROXY
        }
        return baseClient.newBuilder()
            .proxy(proxy)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /**
     * Give the local proxy a head start, then accept the first fully decoded result.
     * An HTTP/2 response can still fail after its headers arrive. Never hand a live
     * response to the caller while the other attempt is being cancelled.
     */
    internal suspend fun <T : Any> executeFastGet(
        request: Request,
        proxyPort: Int?,
        decode: (String) -> T,
    ): T = coroutineScope {
        if (proxyPort == null) {
            return@coroutineScope readMetadata(request, null, decode)
        }

        suspend fun attempt(port: Int?): Result<T> = try {
            Result.success(readMetadata(request, port, decode))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }

        val proxy = async { attempt(proxyPort) }
        val early = withTimeoutOrNull(PROXY_HEDGE_DELAY_MS) { proxy.await() }
        early?.getOrNull()?.let { return@coroutineScope it }

        val direct = async { attempt(null) }
        val first = select<Deferred<Result<T>>> {
            proxy.onAwait { proxy }
            direct.onAwait { direct }
        }
        val other = if (first === proxy) direct else proxy
        val firstOutcome = first.await()
        firstOutcome.getOrNull()?.let {
            other.cancel()
            return@coroutineScope it
        }
        val otherOutcome = other.await()
        otherOutcome.getOrNull()?.let { return@coroutineScope it }
        val proxyErr = if (first === proxy) firstOutcome.exceptionOrNull() else otherOutcome.exceptionOrNull()
        val directErr = if (first === direct) firstOutcome.exceptionOrNull() else otherOutcome.exceptionOrNull()
        throw pickFailure(proxyErr, directErr)
    }

    private suspend fun <T : Any> readMetadata(
        request: Request,
        proxyPort: Int?,
        decode: (String) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val call = metadataClient(proxyPort).newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (!it.isSuccessful) {
                            val message = when (it.code) {
                                403, 429 -> "GitHub API 请求频率受限，请稍后重试或开启代理后再检查"
                                404 -> "未找到更新资源"
                                502, 503 -> "GitHub 服务暂时不可用（HTTP ${it.code}）"
                                else -> "检查更新失败（HTTP ${it.code}）"
                            }
                            throw UpdateHttpException(message)
                        }
                        val body = it.body ?: throw IOException("更新响应为空")
                        if (body.source().request(MAX_METADATA_BYTES + 1)) {
                            throw IOException("更新信息过大")
                        }
                        decode(body.string())
                    }
                }
                continuation.resumeWith(result)
            }
        })
    }
}
