package com.hacrubin.hacbox.data.repo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Call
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * HTTP client helper for GitHub Releases update checks and resumable APK downloads.
 * - Shares a single pooled OkHttpClient across requests.
 * - Prefers IPv4 addresses while preserving IPv6-only fallback.
 * - Hedges direct after a short 1.2s head-start for the local proxy when VPN is running.
 */
object UpdateNetwork {
    private const val PROXY_HEDGE_DELAY_MS = 1200L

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
    private fun metadataClient(
        proxyPort: Int?,
        readTimeoutSec: Long = 8L,
        callTimeoutSec: Long = 10L,
    ): OkHttpClient {
        val proxy = if (proxyPort != null) {
            Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort))
        } else {
            Proxy.NO_PROXY
        }
        return baseClient.newBuilder()
            .proxy(proxy)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSec, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /**
     * Hedged execution for idempotent GET update checks:
     * - VPN off: direct pooled IPv4-first request.
     * - VPN on: starts local proxy immediately; if it hasn't settled within 1.2s (or fails early),
     *   hedges direct concurrently and returns the first <500 response while cancelling the loser.
     */
    suspend fun executeFastGet(
        request: Request,
        proxyPort: Int?,
    ): Response {
        if (proxyPort == null) {
            return executeCancellable(metadataClient(null).newCall(request))
        }

        return coroutineScope {
            val winner = CompletableDeferred<Response>()
            val proxyFinishedEarly = CompletableDeferred<Unit>()
            val remaining = AtomicInteger(2)
            val fallbackResponse = AtomicReference<Response?>(null)
            val lastError = AtomicReference<Throwable?>(null)
            val activeCalls = ArrayList<Call>(2)
            val callLock = Any()

            fun completeIfExhausted() {
                if (remaining.decrementAndGet() == 0 && !winner.isCompleted) {
                    val fallback = fallbackResponse.getAndSet(null)
                    if (fallback != null) {
                        if (!winner.complete(fallback)) fallback.close()
                    } else {
                        winner.completeExceptionally(lastError.get() ?: IOException("检查更新连接超时"))
                    }
                }
            }

            fun runAttempt(port: Int?) {
                val call = metadataClient(port).newCall(request)
                synchronized(callLock) {
                    if (winner.isCompleted) {
                        call.cancel()
                        completeIfExhausted()
                        return
                    }
                    activeCalls.add(call)
                }
                try {
                    val resp = call.execute()
                    if (resp.code < 500) {
                        if (!winner.complete(resp)) {
                            resp.close()
                        }
                    } else {
                        val prev = fallbackResponse.getAndSet(resp)
                        prev?.close()
                        if (port != null) proxyFinishedEarly.complete(Unit)
                    }
                } catch (t: Throwable) {
                    if (t !is CancellationException) {
                        lastError.compareAndSet(null, t)
                    }
                    if (port != null) proxyFinishedEarly.complete(Unit)
                } finally {
                    completeIfExhausted()
                }
            }

            val proxyJob = launch(Dispatchers.IO) {
                runAttempt(proxyPort)
            }
            val directJob = launch(Dispatchers.IO) {
                val timerJob = launch {
                    delay(PROXY_HEDGE_DELAY_MS)
                    proxyFinishedEarly.complete(Unit)
                }
                try {
                    proxyFinishedEarly.await()
                } finally {
                    timerJob.cancel()
                }
                if (winner.isCompleted) {
                    completeIfExhausted()
                    return@launch
                }
                runAttempt(null)
            }

            try {
                winner.await()
            } finally {
                synchronized(callLock) {
                    activeCalls.forEach { it.cancel() }
                }
                proxyJob.cancel()
                directJob.cancel()
                fallbackResponse.getAndSet(null)?.close()
            }
        }
    }

    private suspend fun executeCancellable(call: Call): Response = coroutineScope {
        val result = CompletableDeferred<Response>()
        val job = launch(Dispatchers.IO) {
            try {
                val resp = call.execute()
                if (!result.complete(resp)) {
                    resp.close()
                }
            } catch (t: Throwable) {
                result.completeExceptionally(t)
            }
        }
        try {
            result.await()
        } catch (t: Throwable) {
            call.cancel()
            job.cancel()
            throw t
        }
    }
}
