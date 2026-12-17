package com.hacrubin.hacbox.data.repo

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single shared OkHttp foundation (one Dispatcher thread pool + one bounded ConnectionPool)
 * derived via [newBuilder] across subscriptions, egress probing, rule-sets, updates, and WebDAV.
 */
internal object SharedHttpClients {
    private val initialized = AtomicBoolean(false)

    val base: OkHttpClient by lazy {
        initialized.set(true)
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(4, 90, TimeUnit.SECONDS))
            .build()
    }

    fun newBuilder(): OkHttpClient.Builder = base.newBuilder()

    fun evictIdleConnections() {
        if (!initialized.get()) return
        runCatching { base.connectionPool.evictAll() }
    }
}
