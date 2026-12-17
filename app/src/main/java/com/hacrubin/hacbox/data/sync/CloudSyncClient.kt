package com.hacrubin.hacbox.data.sync

import android.os.Build
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CloudSyncProvider
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.prefs.SettingsRepository
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.repo.SharedHttpClients
import com.hacrubin.hacbox.service.CoreController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class WebDavConfig(
    val baseUrl: String,
    val username: String,
    val password: String,
    val fileName: String,
)

/**
 * Low-level HTTP transport for WebDAV cloud sync.
 */
object CloudSyncTransport {
    private val mediaTypeJson = "application/json; charset=utf-8".toMediaType()
    private val mediaTypeXml = "application/xml; charset=utf-8".toMediaType()
    private val propfindBodyXml =
        """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""

    internal fun webDavUrls(cfg: WebDavConfig): Pair<String, String> {
        var base = cfg.baseUrl.trim()
        if (base.isEmpty()) {
            throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "WebDAV URL is required")
        }
        if (!base.startsWith("http://", ignoreCase = true) && !base.startsWith("https://", ignoreCase = true)) {
            base = "https://$base"
        }
        base = base.trimEnd('/')
        if (base.endsWith(".json", ignoreCase = true)) {
            val idx = base.lastIndexOf('/')
            if (idx > 8) {
                return base.substring(0, idx) to base
            }
        }
        val fileName = cfg.fileName.trim().ifEmpty { AppSettings.DEFAULT_SYNC_FILE_NAME }.trimStart('/')
        val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        return base to "$base/$encodedName"
    }

    private fun Request.Builder.applyWebDavAuth(cfg: WebDavConfig): Request.Builder {
        header("User-Agent", "HacBox-CloudSync/1.0")
        if (cfg.username.trim().isNotEmpty() || cfg.password.isNotEmpty()) {
            header("Authorization", Credentials.basic(cfg.username.trim(), cfg.password, Charsets.UTF_8))
        }
        return this
    }

    fun webDavTest(client: OkHttpClient, cfg: WebDavConfig) {
        val (baseUrl, _) = webDavUrls(cfg)
        val req = Request.Builder()
            .url("$baseUrl/")
            .method("PROPFIND", propfindBodyXml.toRequestBody(mediaTypeXml))
            .header("Depth", "0")
            .applyWebDavAuth(cfg)
            .build()
        client.newCall(req).execute().use { resp ->
            when {
                resp.code == 401 || resp.code == 403 ->
                    throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP ${resp.code})")
                resp.code == 404 -> {
                    val mkReq = Request.Builder()
                        .url("$baseUrl/")
                        .method("MKCOL", null)
                        .applyWebDavAuth(cfg)
                        .build()
                    client.newCall(mkReq).execute().use { mkResp ->
                        if (mkResp.code in 200..299 || mkResp.code == 405) return
                        throw CloudSyncException(
                            CloudSyncErrorCode.NETWORK_ERROR,
                            "WebDAV directory not found and MKCOL failed (HTTP ${mkResp.code})",
                        )
                    }
                }
                resp.code in 200..299 || resp.code == 207 -> return
                else -> throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV server returned HTTP ${resp.code}")
            }
        }
    }

    fun webDavDownload(client: OkHttpClient, cfg: WebDavConfig): ByteArray {
        val (_, fileUrl) = webDavUrls(cfg)
        val req = Request.Builder()
            .url(fileUrl)
            .get()
            .applyWebDavAuth(cfg)
            .build()
        client.newCall(req).execute().use { resp ->
            when {
                resp.code == 404 -> throw CloudSyncException(CloudSyncErrorCode.REMOTE_NOT_FOUND, "Cloud sync file not found")
                resp.code == 401 || resp.code == 403 ->
                    throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP ${resp.code})")
                resp.code !in 200..299 ->
                    throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV download failed (HTTP ${resp.code})")
            }
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    fun webDavUpload(client: OkHttpClient, cfg: WebDavConfig, data: ByteArray) {
        val (baseUrl, fileUrl) = webDavUrls(cfg)
        val mkReq = Request.Builder()
            .url("$baseUrl/")
            .method("MKCOL", null)
            .applyWebDavAuth(cfg)
            .build()
        runCatching {
            client.newCall(mkReq).execute().use { mkResp ->
                if (mkResp.code == 401 || mkResp.code == 403) {
                    throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP ${mkResp.code})")
                }
            }
        }.onFailure {
            if (it is CloudSyncException) throw it
        }

        val putReq = Request.Builder()
            .url(fileUrl)
            .put(data.toRequestBody(mediaTypeJson))
            .applyWebDavAuth(cfg)
            .build()
        client.newCall(putReq).execute().use { resp ->
            when {
                resp.code == 401 || resp.code == 403 ->
                    throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP ${resp.code})")
                resp.code !in 200..299 ->
                    throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV upload failed (HTTP ${resp.code})")
            }
        }
    }
}

private fun <T> executeWithFallback(
    clients: List<OkHttpClient>,
    block: (OkHttpClient) -> T,
): T {
    var lastError: Throwable? = null
    for ((idx, client) in clients.withIndex()) {
        try {
            return block(client)
        } catch (e: CloudSyncException) {
            if (e.code == CloudSyncErrorCode.REMOTE_NOT_FOUND ||
                e.code == CloudSyncErrorCode.AUTH_REQUIRED ||
                e.code == CloudSyncErrorCode.PASSWORD_REQUIRED ||
                e.code == CloudSyncErrorCode.DECRYPT_FAILED ||
                e.code == CloudSyncErrorCode.INVALID_DATA
            ) {
                throw e
            }
            lastError = e
            if (idx == clients.lastIndex) throw e
        } catch (e: Exception) {
            lastError = e
            if (idx == clients.lastIndex) throw e
        }
    }
    throw lastError ?: CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "No HTTP client available")
}

/**
 * High-level orchestrator for Android Cross-Platform WebDAV Cloud Sync.
 * Uses direct connection with local mixed proxy fallback when VPN is running,
 * and shares the exact same `hacbox-sync-v1.json` wire schema with HacBox Desktop.
 */
class CloudSyncManager(
    private val repository: HacBoxRepository,
    private val settingsRepository: SettingsRepository,
    private val coreController: CoreController,
) {
    private val baseClient: OkHttpClient by lazy {
        SharedHttpClients.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun clientsFor(settings: AppSettings, proxyFirst: Boolean): List<OkHttpClient> {
        val direct = baseClient.newBuilder().proxy(Proxy.NO_PROXY).build()
        val coreRunning = coreController.coreState.value == CoreState.RUNNING
        val proxyPort = settings.mixedPort.takeIf { coreRunning && it in 1..65535 }
            ?: return listOf(direct)
        val proxied = baseClient.newBuilder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort)))
            .build()
        return if (proxyFirst) listOf(proxied, direct) else listOf(direct, proxied)
    }

    private fun deviceName(): String {
        val brand = Build.BRAND?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        return when {
            model.isEmpty() -> "HacBox-Android"
            brand.isNotEmpty() && !model.startsWith(brand, ignoreCase = true) -> "$brand $model"
            else -> model
        }
    }

    private fun requireWebDavConfig(s: AppSettings): WebDavConfig {
        if (s.webdavUrl.isBlank()) {
            throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Please configure a WebDAV server first")
        }
        return WebDavConfig(s.webdavUrl, s.webdavUsername, s.webdavPassword, s.syncFileName)
    }

    suspend fun testConnection(): String = withContext(Dispatchers.IO) {
        val s = settingsRepository.current()
        val cfg = requireWebDavConfig(s)
        executeWithFallback(clientsFor(s, proxyFirst = false)) { client ->
            CloudSyncTransport.webDavTest(client, cfg)
        }
        "OK"
    }

    suspend fun inspectRemote(): CloudRemoteMeta = withContext(Dispatchers.IO) {
        val s = settingsRepository.current()
        try {
            val raw = downloadRaw(s)
            CloudSyncCrypto.parseRemoteMeta(raw)
        } catch (e: CloudSyncException) {
            if (e.code == CloudSyncErrorCode.REMOTE_NOT_FOUND) {
                CloudRemoteMeta(exists = false)
            } else {
                throw e
            }
        }
    }

    suspend fun push(): CloudSyncPushResult = withContext(Dispatchers.IO) {
        val s = settingsRepository.current()
        var existingSnapshots = emptyMap<String, kotlinx.serialization.json.JsonElement>()
        var existingDesktopOnlyRules = emptyList<SyncRoutingRuleDto>()

        // Preserve other platforms' snapshots (windows / darwin) and desktop-only process rules when updating remote.
        // Only treat REMOTE_NOT_FOUND as an empty first-time remote; propagate network/auth/decrypt errors so push
        // never silently overwrites desktop-only rules or other platforms' snapshots.
        try {
            val remoteRaw = downloadRaw(s)
            val prev = CloudSyncCrypto.decodeEnvelope(remoteRaw, s.syncEncryptionPassword)
            existingSnapshots = prev.platformSnapshots
            existingDesktopOnlyRules = prev.rules.filter { CloudSyncMapper.fromSyncRuleOrNull(it) == null }
        } catch (e: CloudSyncException) {
            if (e.code != CloudSyncErrorCode.REMOTE_NOT_FOUND) {
                throw e
            }
        }

        val groups = repository.getAllGroups()
        val profiles = repository.getAllProfiles()
        val rules = repository.getAllRules()
        val routingProfiles = repository.getAllRoutingProfiles()
        val policyGroups = repository.getAllPolicyGroups().map(repository::decodePolicyGroup)
        val devName = deviceName()
        val payload = CloudSyncMapper.buildPayload(
            settings = s,
            groups = groups,
            profiles = profiles,
            rules = rules,
            deviceName = devName,
            existingSnapshots = existingSnapshots,
            existingDesktopOnlyRules = existingDesktopOnlyRules,
            policyGroups = policyGroups,
            routingProfiles = routingProfiles,
        )
        val encoded = CloudSyncCrypto.encodeEnvelope(payload, s.syncEncryptionPassword)
        uploadRaw(s, encoded)

        settingsRepository.update { cur ->
            cur.copy(
                syncProvider = CloudSyncProvider.WEBDAV,
                syncLastAtMs = payload.updatedAtMs,
                syncLastDevice = devName,
            )
        }
        CloudSyncPushResult(meta = CloudSyncCrypto.parseRemoteMeta(encoded))
    }

    suspend fun pull(): CloudSyncPullResult = withContext(Dispatchers.IO) {
        val s = settingsRepository.current()
        val raw = downloadRaw(s)
        val payload = CloudSyncCrypto.decodeEnvelope(raw, s.syncEncryptionPassword)

        val groups = payload.groups.map(CloudSyncMapper::fromSyncGroup)
        val profiles = payload.profiles.map(CloudSyncMapper::fromSyncProfile)
        val rules = payload.rules.mapNotNull(CloudSyncMapper::fromSyncRuleOrNull)
        val syncedPolicyGroups = if (payload.policyGroups.isNotEmpty()) {
            payload.policyGroups.map(repository::encodePolicyGroup)
        } else {
            null
        }

        val syncedRoutingProfiles = if (payload.routingProfiles.isNotEmpty()) {
            payload.routingProfiles.map(CloudSyncMapper::fromSyncRoutingProfile)
        } else {
            null
        }

        repository.replaceAllFromSync(groups, profiles, rules, syncedPolicyGroups, syncedRoutingProfiles)
        settingsRepository.update { cur ->
            CloudSyncMapper.mergePayloadIntoSettings(cur, payload)
        }

        CloudSyncPullResult(
            groups = groups.size,
            profiles = profiles.size,
            rules = rules.size,
            deviceName = payload.deviceName,
            platform = payload.platform,
            updatedAtMs = payload.updatedAtMs,
        )
    }

    private fun downloadRaw(s: AppSettings): ByteArray {
        val cfg = requireWebDavConfig(s)
        return executeWithFallback(clientsFor(s, proxyFirst = false)) { client ->
            CloudSyncTransport.webDavDownload(client, cfg)
        }
    }

    private fun uploadRaw(s: AppSettings, data: ByteArray) {
        val cfg = requireWebDavConfig(s)
        executeWithFallback(clientsFor(s, proxyFirst = false)) { client ->
            CloudSyncTransport.webDavUpload(client, cfg, data)
        }
    }
}
