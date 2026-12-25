package com.hacrubin.hacbox.data.sync

import android.content.Context
import android.os.Build
import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.model.AppSettings
import com.hacrubin.hacbox.data.model.CloudSyncProvider
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.RuleSetSource
import com.hacrubin.hacbox.data.prefs.SettingsRepository
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.repo.RuleSetManager
import com.hacrubin.hacbox.data.repo.SharedHttpClients
import com.hacrubin.hacbox.data.repo.validateCandidateConfig
import com.hacrubin.hacbox.service.CoreController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
internal data class PendingSyncSettingsIntent(
    val txId: String,
    val expectedDbSignature: String = "",
    val remotePayloadJson: String,
    val selectedModules: List<String>,
    val nowMs: Long,
    val localProfilesBeforeCommit: List<SyncProfileDto>,
    val localGroupsBeforeCommit: List<SyncGroupDto>,
    val insertedGroupIds: List<Long> = emptyList(),
    val insertedProfileByGroup: Map<Long, List<Long>> = emptyMap(),
    val insertedGroups: List<SyncGroupDto> = emptyList(),
    val insertedProfiles: List<SyncProfileDto> = emptyList(),
    val subsApplied: Boolean = false,
)

internal fun sameRuleSetSource(previous: CustomRuleSetEntity?, current: CustomRuleSetEntity?): Boolean =
    previous?.url == current?.url && previous?.sourceType == current?.sourceType &&
        previous?.format == current?.format && previous?.mirrorAware == current?.mirrorAware &&
        previous?.name == current?.name && previous?.autoUpdateIntervalHours == current?.autoUpdateIntervalHours

internal fun publishableRuleSetTags(
    tags: Set<String>,
    expected: Map<String, CustomRuleSetEntity>,
    current: Map<String, CustomRuleSetEntity>,
    allowPartial: Boolean,
): Set<String> = tags.filterTo(linkedSetOf()) { tag ->
    val unchanged = RuleSetManager.isBundledTag(tag) || sameRuleSetSource(expected[tag], current[tag])
    check(unchanged || allowPartial) { "Rule-set source changed during download" }
    unchanged
}

internal data class RuleSetPullPlan(
    val mustRedownload: Boolean,
    val explicitlyStaleOnFailure: Boolean,
    val backfillLegacyStamp: Boolean,
)

/**
 * Pure, crash-recoverable coordinator for Android CloudSync pending-settings intent (T14)
 * and rule-set pull classification (P1-01 / T01).
 */
internal object CloudSyncPendingCommitStore {
    internal const val PENDING_SETTINGS_FILE = ".sync-pending-settings.json"

    internal fun classifyCustomRuleSetPull(
        prev: com.hacrubin.hacbox.data.db.CustomRuleSetEntity?,
        entry: com.hacrubin.hacbox.data.db.CustomRuleSetEntity,
        fileReady: Boolean,
        sourceStatus: RuleSetManager.LocalSourceStatus,
    ): RuleSetPullPlan {
        val metadataChanged = prev == null ||
            prev.url.trim() != entry.url.trim() ||
            !prev.sourceType.equals(entry.sourceType, ignoreCase = true) ||
            !prev.format.equals(entry.format, ignoreCase = true)
        val explicitlyStale = metadataChanged || sourceStatus == RuleSetManager.LocalSourceStatus.MISMATCHED
        val mustRedownload = !fileReady || explicitlyStale
        val backfillLegacyStamp = !mustRedownload && sourceStatus == RuleSetManager.LocalSourceStatus.LEGACY_UNKNOWN
        return RuleSetPullPlan(
            mustRedownload = mustRedownload,
            explicitlyStaleOnFailure = explicitlyStale,
            backfillLegacyStamp = backfillLegacyStamp,
        )
    }

    internal fun writeIntent(file: File, intent: PendingSyncSettingsIntent) {
        val parent = file.parentFile ?: error("Missing parent dir for ${file.name}")
        parent.mkdirs()
        val tmp = File(parent, "${file.name}.${System.nanoTime()}.tmp")
        try {
            val bytes = CloudSyncCompactJson.encodeToString(intent).toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    internal fun readIntent(file: File): PendingSyncSettingsIntent? {
        if (!file.exists()) return null
        // An unreadable intent is not proof that the transaction never committed.
        return CloudSyncCompactJson.decodeFromString<PendingSyncSettingsIntent>(file.readText(Charsets.UTF_8))
    }

    internal fun clearIntent(file: File) {
        check(!file.exists() || file.delete() || !file.exists()) { "Cannot retire pending settings intent" }
    }

    internal fun applyUnifiedSyncedSettings(
        cur: AppSettings,
        remote: SyncPayloadDto,
        selectedModules: Collection<String>,
        nowMs: Long,
        usedGroupsForPull: List<com.hacrubin.hacbox.data.db.ProxyGroupEntity>,
        usedProfilesForPull: List<com.hacrubin.hacbox.data.db.ProxyProfileEntity>,
        subsApplied: Boolean,
        insertedGroupIds: List<Long>,
        insertedProfileByGroup: Map<Long, List<Long>>,
        nodeRec: PreservedNodeReconciliation?,
        groupRec: PreservedGroupReconciliation?,
        txId: String = "",
    ): Pair<AppSettings, String?> {
        // P1-01 (T15 & T16): Strictly idempotent guard — if this exact transaction ID was already
        // committed to DataStore before a crash, NEVER re-apply relative node remapping!
        if (txId.isNotEmpty() && cur.lastAppliedSyncTxId == txId) {
            return cur to null
        }
        // Step 1: If subscriptions were replaced, reconcile selectedGroupId / selectedProfileId /
        // lastProfileByGroup / local overrideJson against the committed group & profile graph FIRST.
        val baseAfterSubReconcile = if (subsApplied && nodeRec != null && groupRec != null) {
            val nextSelected = CloudSyncEngine.reconcileSelectedSettings(
                cur = cur,
                nodeRec = nodeRec,
                groupRec = groupRec,
                insertedGroupIds = insertedGroupIds,
                insertedProfileByGroup = insertedProfileByGroup,
            )
            nextSelected.copy(overrideJson = nodeRec.reconcileOverrideJson(nextSelected.overrideJson))
        } else {
            cur
        }
        // Step 2: Apply the modular settings update using the EXACT same pre-commit group/profile snapshot.
        val merged = CloudSyncEngine.applyPullPayload(
            localSettings = baseAfterSubReconcile,
            remote = remote,
            selectedModules = selectedModules,
            nowMs = nowMs,
            localProfiles = usedProfilesForPull,
            localGroups = usedGroupsForPull,
        )
        // Step 3: Preserve any overrideJson imported by proxy_network (already reconciled if !subsApplied)
        // while keeping the reconciled selectedGroupId/selectedProfileId/lastProfileByGroup from Step 1.
        val candidate = merged.settings.copy(
            selectedGroupId = baseAfterSubReconcile.selectedGroupId,
            selectedProfileId = baseAfterSubReconcile.selectedProfileId,
            lastProfileByGroup = baseAfterSubReconcile.lastProfileByGroup,
            lastAppliedSyncTxId = txId.ifEmpty { cur.lastAppliedSyncTxId },
        )
        val conflict = CloudSyncEngine.validateCandidateSettings(candidate)
        return if (conflict != null) {
            val fallback = candidate.copy(
                overrideJson = baseAfterSubReconcile.overrideJson,
                policyGroupsEnabled = baseAfterSubReconcile.policyGroupsEnabled,
                allowLan = baseAfterSubReconcile.allowLan,
            )
            if (CloudSyncEngine.validateCandidateSettings(fallback) == null) {
                fallback to "kept local override/policyGroupsEnabled/allowLan ($conflict)"
            } else {
                baseAfterSubReconcile.copy(lastAppliedSyncTxId = txId.ifEmpty { cur.lastAppliedSyncTxId }) to
                    "kept all local settings ($conflict)"
            }
        } else {
            candidate to null
        }
    }

    /**
     * P1-01 & P1-03 (T14, T15, T16, T19): Strictly idempotent cold-start crash recovery.
     * Uses the authoritative Room `lastCommittedRoomTxId` (written in the same SQLite transaction
     * as business rows) instead of a partial content digest, and checks `cur.lastAppliedSyncTxId`
     * inside DataStore so repeated recovery after DataStore commit is ALWAYS a safe no-op.
     */
    internal suspend fun reconcilePendingSettings(
        intentFile: File,
        lastCommittedRoomTxId: String,
        updateSettings: suspend ((AppSettings) -> AppSettings) -> Unit,
    ): Boolean {
        val intent = readIntent(intentFile) ?: return false
        if (lastCommittedRoomTxId.isEmpty() || lastCommittedRoomTxId != intent.txId) {
            clearIntent(intentFile)
            return true
        }
        val payload = CloudSyncCompactJson.decodeFromString<SyncPayloadDto>(intent.remotePayloadJson)
        val prevGroups = intent.localGroupsBeforeCommit.map(CloudSyncMapper::fromSyncGroup)
        val prevProfiles = intent.localProfilesBeforeCommit.map(CloudSyncMapper::fromSyncProfile)
        val newGroups = intent.insertedGroups.map(CloudSyncMapper::fromSyncGroup)
        val newProfiles = intent.insertedProfiles.map(CloudSyncMapper::fromSyncProfile)
        val groupRec = if (intent.subsApplied) {
            CloudSyncEngine.reconcilePreservedGroupRefs(prevGroups, newGroups)
        } else {
            null
        }
        val nodeRec = if (intent.subsApplied) {
            CloudSyncEngine.reconcilePreservedNodeRefs(prevProfiles, newProfiles, groupRec, prevGroups, newGroups)
        } else {
            null
        }
        updateSettings { cur ->
            applyUnifiedSyncedSettings(
                cur = cur,
                remote = payload,
                selectedModules = intent.selectedModules,
                nowMs = intent.nowMs,
                usedGroupsForPull = prevGroups,
                usedProfilesForPull = prevProfiles,
                subsApplied = intent.subsApplied,
                insertedGroupIds = intent.insertedGroupIds,
                insertedProfileByGroup = intent.insertedProfileByGroup,
                nodeRec = nodeRec,
                groupRec = groupRec,
                txId = intent.txId,
            ).first
        }
        clearIntent(intentFile)
        return true
    }
}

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
    internal fun strongETag(tag: String): Boolean =
        tag.length >= 2 && tag.first() == '"' && tag.last() == '"' &&
            tag.substring(1, tag.lastIndex).all { it.code >= 33 && it != '"' && it.code != 127 }

    internal fun resolveReplaceETag(tag: String?): String? =
        tag?.trim()?.takeIf(::strongETag)
    private val mediaTypeJson = "application/json; charset=utf-8".toMediaType()
    private val mediaTypeXml = "application/xml; charset=utf-8".toMediaType()
    private val propfindBodyXml =
        """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
    private val propfindETagBodyXml =
        """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:getetag/></D:prop></D:propfind>"""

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

    private fun parentCollectionUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trimEnd('/')
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx < 0) return null
        val pathStart = trimmed.indexOf('/', schemeIdx + 3)
        if (pathStart < 0) return null
        val lastSlash = trimmed.lastIndexOf('/')
        if (lastSlash <= pathStart) return null
        return trimmed.substring(0, lastSlash)
    }

    private fun doPropfind(client: OkHttpClient, cfg: WebDavConfig, targetUrl: String): Int {
        val req = Request.Builder()
            .url(targetUrl)
            .method("PROPFIND", propfindBodyXml.toRequestBody(mediaTypeXml))
            .header("Depth", "0")
            .header("Accept-Encoding", "identity")
            .applyWebDavAuth(cfg)
            .build()
        return client.newCall(req).execute().use { it.code }
    }

    private fun sanitizeDavHref(href: String): String {
        val sb = StringBuilder(href.length)
        for (ch in href) {
            when {
                ch.code in 0x21..0x7E && ch !in "\"<>\\^`{|}" -> sb.append(ch)
                else -> {
                    for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                        sb.append(String.format("%%%02X", b.toInt() and 0xFF))
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun sameWebDavResource(a: java.net.URI, b: java.net.URI): Boolean {
        val schemeA = a.scheme?.lowercase().orEmpty()
        val schemeB = b.scheme?.lowercase().orEmpty()
        if (schemeA != schemeB) return false
        if (!a.host.orEmpty().equals(b.host.orEmpty(), ignoreCase = true)) return false
        fun effectivePort(scheme: String, port: Int): Int =
            if (port > 0) port else when (scheme) {
                "http" -> 80
                "https" -> 443
                else -> -1
            }
        if (effectivePort(schemeA, a.port) != effectivePort(schemeB, b.port)) return false
        fun normPath(path: String?): String =
            path.orEmpty().trimEnd('/').ifEmpty { "/" }
        return normPath(a.path) == normPath(b.path) && (a.rawQuery ?: "") == (b.rawQuery ?: "")
    }

    internal fun extractPropfindETag(xml: String, fileUrl: String): String? = runCatching {
        // Parse only a bounded DAV response. No DTDs or entity declarations.
        if ("<!" in xml) return null
        val root = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }.newDocumentBuilder().parse(org.xml.sax.InputSource(xml.reader())).documentElement
        fun org.w3c.dom.Node.children(name: String) =
            (0 until childNodes.length).map { childNodes.item(it) }
                .filter { it.namespaceURI == "DAV:" && it.localName == name }
        if (root.namespaceURI != "DAV:" || root.localName != "multistatus") return null
        val target = java.net.URI(fileUrl)
        val tags = mutableSetOf<String>()
        for (item in root.children("response")) {
            val href = item.children("href").singleOrNull()?.textContent?.trim().orEmpty()
            if (href.isBlank()) continue
            val resolved = runCatching { target.resolve(sanitizeDavHref(href)) }.getOrNull() ?: continue
            if (!sameWebDavResource(resolved, target)) continue
            for (stat in item.children("propstat")) {
                val status = stat.children("status").singleOrNull()?.textContent.orEmpty()
                if (status.trim().split(Regex("\\s+")).getOrNull(1) != "200") continue
                stat.children("prop").singleOrNull()?.children("getetag")?.singleOrNull()
                    ?.textContent?.trim()?.takeIf(::strongETag)?.let(tags::add)
            }
        }
        tags.singleOrNull()
    }.getOrNull()

    private fun doPropfindETag(client: OkHttpClient, cfg: WebDavConfig, fileUrl: String): String? {
        val req = Request.Builder()
            .url(fileUrl)
            .method("PROPFIND", propfindETagBodyXml.toRequestBody(mediaTypeXml))
            .header("Depth", "0")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-cache")
            .applyWebDavAuth(cfg)
            .build()
        return client.newCall(req).execute().use { resp ->
            if (resp.code == 401 || resp.code == 403) {
                throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV ETag probe failed (HTTP ${resp.code})")
            }
            if (resp.code >= 500 && resp.code != 501) {
                throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV ETag probe failed (HTTP ${resp.code})")
            }
            if (resp.code != 207 && resp.code !in 200..299) return@use null
            val body = resp.peekBody(65537L).bytes()
            if (body.size > 65536) return@use null
            extractPropfindETag(body.decodeToString(), fileUrl)
        }
    }

    private fun isMkcolDirReady(client: OkHttpClient, cfg: WebDavConfig, dirUrl: String, code: Int): Boolean {
        if (code in 200..299 || code == 405 || code == 301 || code == 302) return true
        if (code == 403 || code == 501) {
            val pfCode = runCatching { doPropfind(client, cfg, "${dirUrl.trimEnd('/')}/") }.getOrDefault(0)
            if (pfCode in 200..299 || pfCode == 207) return true
        }
        return false
    }

    private fun ensureWebDavDir(client: OkHttpClient, cfg: WebDavConfig, dirUrl: String, depth: Int = 0) {
        val mkReq = Request.Builder()
            .url("${dirUrl.trimEnd('/')}/")
            .method("MKCOL", null)
            .applyWebDavAuth(cfg)
            .build()
        val code = client.newCall(mkReq).execute().use { it.code }
        if (isMkcolDirReady(client, cfg, dirUrl, code)) return
        when {
            code == 401 || code == 403 ->
                throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP $code)")
            code == 409 && depth < 8 -> {
                val parent = parentCollectionUrl(dirUrl)
                    ?: throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV MKCOL conflict (HTTP 409)")
                ensureWebDavDir(client, cfg, parent, depth + 1)
                val retryCode = client.newCall(mkReq).execute().use { it.code }
                if (isMkcolDirReady(client, cfg, dirUrl, retryCode)) return
                if (retryCode == 401 || retryCode == 403) {
                    throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP $retryCode)")
                }
                throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV directory creation failed (HTTP $retryCode)")
            }
            else -> throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV directory creation failed (HTTP $code)")
        }
    }

    fun webDavTest(client: OkHttpClient, cfg: WebDavConfig) {
        val (baseUrl, _) = webDavUrls(cfg)
        val code = doPropfind(client, cfg, "$baseUrl/")
        when {
            code == 401 || code == 403 ->
                throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP $code)")
            code == 404 || code == 409 -> ensureWebDavDir(client, cfg, baseUrl)
            code in 200..299 || code == 207 -> return
            else -> throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV server returned HTTP $code")
        }
    }

    data class WebDavDownloadResult(
        val bytes: ByteArray,
        val etag: String? = null,
    )

    fun webDavDownloadWithMeta(client: OkHttpClient, cfg: WebDavConfig): WebDavDownloadResult =
        downloadWebDav(client, cfg, forUpdate = true)

    private fun downloadWebDav(client: OkHttpClient, cfg: WebDavConfig, forUpdate: Boolean): WebDavDownloadResult {
        val (baseUrl, fileUrl) = webDavUrls(cfg)
        val req = Request.Builder()
            .url(fileUrl)
            .get()
            .header("Accept-Encoding", "identity")
            .applyWebDavAuth(cfg)
            .build()
        client.newCall(req).execute().use { resp ->
            when {
                resp.code == 404 -> throw CloudSyncException(CloudSyncErrorCode.REMOTE_NOT_FOUND, "Cloud sync file not found")
                resp.code == 401 || resp.code == 403 ->
                    throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP ${resp.code})")
                resp.code == 409 -> {
                    val parentCode = runCatching { doPropfind(client, cfg, "$baseUrl/") }.getOrNull()
                    if (parentCode == 404 || parentCode == 409) {
                        throw CloudSyncException(CloudSyncErrorCode.REMOTE_NOT_FOUND, "Cloud sync directory not created yet")
                    }
                    if (parentCode == 401 || parentCode == 403) {
                        throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP $parentCode)")
                    }
                    if (parentCode != null && (parentCode in 200..299 || parentCode == 207)) {
                        val fileProbe = runCatching { doPropfind(client, cfg, fileUrl) }.getOrNull()
                        if (fileProbe == 404 || fileProbe == 409) {
                            throw CloudSyncException(CloudSyncErrorCode.REMOTE_NOT_FOUND, "Cloud sync file not found")
                        }
                    }
                    throw CloudSyncException(
                        CloudSyncErrorCode.NETWORK_ERROR,
                        "WebDAV download failed (HTTP 409): parent directory missing or invalid path",
                    )
                }
                resp.code != 200 ->
                    throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV download failed (HTTP ${resp.code})")
            }
            val tag = resp.header("ETag")?.trim()?.takeIf(::strongETag)
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (!forUpdate || tag != null) return WebDavDownloadResult(bytes, tag)

            // A later PROPFIND cannot validate the previous body. Re-read that version.
            val expected = doPropfindETag(client, cfg, fileUrl) ?: return WebDavDownloadResult(bytes)
            val conditional = req.newBuilder().header("If-Match", expected)
                .header("Cache-Control", "no-cache").build()
            client.newCall(conditional).execute().use { fresh ->
                when (fresh.code) {
                    200 -> Unit
                    412, 404 -> throw CloudSyncException(CloudSyncErrorCode.CONFLICT, "WebDAV snapshot changed")
                    401, 403 -> throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed")
                    501 -> return WebDavDownloadResult(bytes)
                    else -> throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "Conditional GET failed (HTTP ${fresh.code})")
                }
                val data = fresh.body?.bytes() ?: ByteArray(0)
                val actual = fresh.header("ETag")?.trim()?.takeIf(::strongETag)
                    ?: doPropfindETag(client, cfg, fileUrl)
                if (actual != expected) throw CloudSyncException(
                    CloudSyncErrorCode.CONFLICT, "WebDAV snapshot changed during download",
                )
                return WebDavDownloadResult(data, expected)
            }
        }
    }

    fun webDavDownload(client: OkHttpClient, cfg: WebDavConfig): ByteArray =
        downloadWebDav(client, cfg, forUpdate = false).bytes

    fun webDavUploadConditional(
        client: OkHttpClient,
        cfg: WebDavConfig,
        data: ByteArray,
        expectedETag: String? = null,
        createOnly: Boolean = false,
        baseDigest: ByteArray? = null,
    ) {
        val (baseUrl, fileUrl) = webDavUrls(cfg)
        ensureWebDavDir(client, cfg, baseUrl)

        // Recheck on every transport attempt, including a retry after MKCOL.
        fun putOnce(): Int {
            val tag = if (baseDigest != null && expectedETag == null && !createOnly) {
                val latest = try {
                    webDavDownloadWithMeta(client, cfg)
                } catch (e: CloudSyncException) {
                    if (e.code != CloudSyncErrorCode.REMOTE_NOT_FOUND) throw e
                    throw CloudSyncException(CloudSyncErrorCode.CONFLICT, "Cloud backup was removed during push")
                }
                if (!java.security.MessageDigest.getInstance("SHA-256").digest(latest.bytes).contentEquals(baseDigest)) {
                    throw CloudSyncException(CloudSyncErrorCode.CONFLICT, "Cloud backup changed during push")
                }
                resolveReplaceETag(latest.etag)
            } else expectedETag
            val builder = Request.Builder().url(fileUrl).put(data.toRequestBody(mediaTypeJson)).applyWebDavAuth(cfg)
            when {
                createOnly -> builder.header("If-None-Match", "*")
                tag != null -> builder.header("If-Match", tag)
            }
            val writer = if (tag == null && !createOnly) {
                client.newBuilder().retryOnConnectionFailure(false).build()
            } else client
            return writer.newCall(builder.build()).execute().use { it.code }
        }
        var code = putOnce()
        if (code == 409) {
            ensureWebDavDir(client, cfg, baseUrl)
            code = putOnce()
        }
        when {
            code == 412 ->
                throw CloudSyncException(
                    CloudSyncErrorCode.CONFLICT,
                    "Cloud backup was modified concurrently by another device (HTTP 412)",
                )
            code == 401 || code == 403 ->
                throw CloudSyncException(CloudSyncErrorCode.AUTH_REQUIRED, "WebDAV authentication failed (HTTP $code)")
            code !in 200..299 ->
                throw CloudSyncException(CloudSyncErrorCode.NETWORK_ERROR, "WebDAV upload failed (HTTP $code)")
        }
    }

    fun webDavUpload(client: OkHttpClient, cfg: WebDavConfig, data: ByteArray) =
        webDavUploadConditional(client, cfg, data, expectedETag = null, createOnly = false)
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
                e.code == CloudSyncErrorCode.CONFLICT ||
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
    private val context: Context,
    private val repository: HacBoxRepository,
    private val settingsRepository: SettingsRepository,
    private val coreController: CoreController,
) {
    private val syncMutex = Mutex()
    // Covers each UI / MCP file backup, DB edit and possible rollback as a single writer.
    // VPN reload must not take this lock: a writer can be waiting for that reload.
    private val ruleSetMutationMutex = Mutex()

    internal suspend fun <T> withRuleSetMutation(preview: Boolean = false, action: suspend () -> T): T =
        ruleSetMutationMutex.withLock {
            withContext(Dispatchers.IO) {
                if (!preview) recoverInterruptedSyncLocked()
                action()
            }
        }

    internal suspend fun <T> updateRuleSets(action: suspend () -> Result<T>): Result<T> =
        try {
            action()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    // Caller holds ruleSetMutationMutex. Downloads finish before taking the configuration,
    // settings, file and Room locks. Release all four before waiting for a service reload.
    internal suspend fun publishLocalRuleSets(
        tags: Set<String>,
        staged: Map<String, RuleSetManager.StagedRuleSet> = emptyMap(),
        awaitReload: Boolean,
        authorize: () -> Unit = {},
        edit: suspend (File) -> Unit,
    ) {
        require(tags.isNotEmpty())
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val dir = RuleSetManager.rulesetDir(context)
        var previous = emptyList<CustomRuleSetEntity>()
        suspend fun commit(
            files: Map<String, RuleSetManager.StagedRuleSet>,
            restoring: Boolean,
            change: suspend (File) -> Unit,
        ): RuleSetManager.BatchPublishHandle = repository.configurationMutex.withLock {
            settingsRepository.withWriteLock { live, _ ->
                RuleSetManager.fileMutex.withLock {
                    if (!restoring) {
                        authorize()
                        previous = repository.getAllCustomRuleSets().filter {
                            RuleSetManager.validateTag(it.tag) in tags
                        }
                    }
                    val txId = UUID.randomUUID().toString()
                    val handle = RuleSetManager.beginBatchPublishInDir(
                        dir, files, emptyList(), emptyList(), emptyList(), emptyList(),
                        txId = txId, localTags = tags,
                    )
                    try {
                        repository.commitRuleSetEdit(txId) {
                            change(dir)
                            if (!restoring && live.policyGroupsEnabled && live.overrideJson.isNotBlank()) {
                                val required = com.hacrubin.hacbox.service.CoreBridge
                                    .overrideRuleSetsIgnoringMode(live.overrideJson).filter { it in tags }
                                if (required.isNotEmpty()) {
                                    val paths = RuleSetManager.resolveRuleSetPathsInDir(
                                        dir, required, repository.getAllCustomRuleSets(),
                                    )
                                    com.hacrubin.hacbox.data.repo.checkOverrideRuleSets(required, paths.keys)
                                }
                            }
                            if (!restoring) {
                                if (coreController.coreState.value in setOf(CoreState.RUNNING, CoreState.STARTING)) {
                                    repository.validateCandidateConfig(context, live).getOrThrow()
                                }
                                authorize()
                            }
                        }
                    } catch (failure: Throwable) {
                        RuleSetManager.rollbackBatchPublishInDir(handle).exceptionOrNull()?.let(failure::addSuppressed)
                        throw failure
                    }
                    // Once Room has committed, leave a failed journal retirement to recovery.
                    RuleSetManager.commitBatchPublishInDir(handle, keepBackups = awaitReload && !restoring)
                    handle
                }
            }
        }
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            val published = commit(staged, false, edit)
            if (!awaitReload) return@withContext
            try {
                check(coreController.reloadAndAwaitIfRunning(context)) {
                    coreController.lastError.value ?: "Rule-set live reload failed"
                }
            } catch (failure: Throwable) {
                // Compensate in a new journaled transaction. Never reuse a committed txId.
                try {
                    commit(emptyMap(), true) {
                        published.backups.forEach { backup ->
                            RuleSetManager.restoreLocalFilesInDir(dir, backup, keepBackup = true).getOrThrow()
                        }
                        tags.filterNot(RuleSetManager::isBundledTag).forEach { repository.deleteCustomRuleSet(it) }
                        previous.forEach { repository.saveCustomRuleSet(it) }
                    }
                    coreController.reloadIfRunning(context)
                } catch (rollback: Throwable) {
                    failure.addSuppressed(rollback)
                    throw failure
                }
                published.backups.forEach(RuleSetManager::cleanupBackupInDir)
                throw failure
            }
            published.backups.forEach(RuleSetManager::cleanupBackupInDir)
        }
    }

    internal suspend fun refreshLocalRuleSets(
        entries: List<CustomRuleSetEntity>,
        source: RuleSetSource,
        awaitReload: Boolean,
        allowPartial: Boolean = false,
        expected: Map<String, CustomRuleSetEntity> = entries.associateBy { it.tag },
        beforePublish: suspend (Set<String>) -> Unit = {},
        recordFailures: Boolean = true,
        authorize: () -> Unit = {},
        withDownloadProxy: suspend (suspend (Int) -> Unit) -> Unit = { download -> download(0) },
    ): List<CustomRuleSetEntity> {
        val staged = linkedMapOf<String, RuleSetManager.StagedRuleSet>()
        val failed = mutableListOf<CustomRuleSetEntity>()
        try {
            withDownloadProxy { proxyPort ->
                for (entry in entries) {
                    authorize()
                    val result = RuleSetManager.fetchStagedRuleSet(context, entry, source, proxyPort)
                    val failure = result.exceptionOrNull()
                    if (failure != null) {
                        if (!allowPartial || failure is kotlinx.coroutines.CancellationException) throw failure
                        if (recordFailures) failed += entry.copy(lastError = failure.message.orEmpty())
                        continue
                    }
                    val file = result.getOrThrow()
                    if (file.entity.tag in staged) {
                        RuleSetManager.cleanupStagedRuleSet(file)
                        error("Duplicate rule-set tag")
                    }
                    staged[file.entity.tag] = file
                }
            }
            check(staged.isNotEmpty()) { "Failed to download rule-sets" }
            return withRuleSetMutation {
                authorize()
                // Keep skipped files in staged for cleanup, outside the publish journal.
                val current = repository.getAllCustomRuleSets().associateBy { it.tag }
                val failedTags = failed.mapNotNull { RuleSetManager.validateTag(it.tag) }
                val accepted = publishableRuleSetTags(staged.keys + failedTags, expected, current, allowPartial)
                val ready = staged.filterKeys { it in accepted }
                if (ready.isEmpty()) return@withRuleSetMutation emptyList()
                val saved = ready.values.map { it.entity }
                beforePublish(ready.keys)
                publishLocalRuleSets(accepted, ready, awaitReload, authorize) {
                    saved.filterNot { RuleSetManager.isBundledTag(it.tag) }
                        .forEach { repository.saveCustomRuleSet(it) }
                    failed.filter { it.tag in accepted }.forEach { entry ->
                        current[entry.tag]?.let { repository.saveCustomRuleSet(it.copy(lastError = entry.lastError)) }
                    }
                }
                saved
            }
        } finally {
            staged.values.forEach(RuleSetManager::cleanupStagedRuleSet)
        }
    }

    internal suspend fun updateAllLocalRuleSets(source: RuleSetSource, includeCustom: Boolean) = updateRuleSets {
        val entries = RuleSetManager.ALL_BUNDLED_TAGS.map { CustomRuleSetEntity(tag = it, sourceType = "CATALOG") } +
            if (includeCustom) repository.getAllCustomRuleSets().filterNot { RuleSetManager.isBundledTag(it.tag) }
            else emptyList()
        val updated = refreshLocalRuleSets(entries, source, awaitReload = true, allowPartial = true)
        Result.success(updated.size to (entries.size - updated.size))
    }

    internal suspend fun saveLocalRuleSet(entry: CustomRuleSetEntity, source: RuleSetSource) = updateRuleSets {
        require(!RuleSetManager.isBundledTag(entry.tag))
        val expected = repository.getAllCustomRuleSets().associateBy { it.tag }
        Result.success(refreshLocalRuleSets(listOf(entry), source, awaitReload = true, expected = expected).single())
    }

    internal suspend fun deleteLocalRuleSet(rawTag: String) = updateRuleSets {
        withRuleSetMutation { removeLocalRuleSet(rawTag, awaitReload = true) }
        Result.success(Unit)
    }

    internal suspend fun checkRuleSetRemoval(rawTag: String) {
        val tag = requireNotNull(RuleSetManager.validateTag(rawTag))
        require(!RuleSetManager.isBundledTag(tag))

        val references = repository.getAllRules().filter { rule ->
            rule.enabled && com.hacrubin.hacbox.data.parser.SingBoxConfigBuilder.splitTokens(rule.ruleSets)
                .any { it.equals(tag, true) }
        }
        check(references.isEmpty()) {
            "Rule-set $tag is in use by " + references.take(3).joinToString { it.name.ifBlank { "#${it.id}" } }
        }
        val curSettings = repository.settings.current()
        if (curSettings.policyGroupsEnabled && curSettings.overrideJson.isNotBlank()) {
            val overrideTags = com.hacrubin.hacbox.service.CoreBridge.overrideRuleSetsIgnoringMode(curSettings.overrideJson)
            check(overrideTags.none { it.equals(tag, ignoreCase = true) }) {
                "Rule-set $tag is in use by config override"
            }
        }
    }

    internal suspend fun removeLocalRuleSet(tag: String, awaitReload: Boolean, authorize: () -> Unit = {}) {
        publishLocalRuleSets(setOf(tag), awaitReload = awaitReload, authorize = authorize) { dir ->
            checkRuleSetRemoval(tag)
            RuleSetManager.deleteLocalRuleSetInDir(dir, tag).getOrThrow()
            repository.deleteCustomRuleSet(tag)
        }
    }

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

    private suspend fun collectLocalSyncState(settings: AppSettings): AndroidSyncState {
        val snap = repository.readSyncSnapshot()
        return AndroidSyncState(
            settings = settings,
            groups = snap.groups,
            profiles = snap.profiles,
            rules = snap.rules,
            routingProfiles = snap.routingProfiles,
            policyGroups = snap.policyGroups,
            customRuleSets = snap.customRuleSets,
        )
    }

    suspend fun inspectRemote(): CloudRemoteMeta = withContext(Dispatchers.IO) {
        val s = settingsRepository.current()
        val local = collectLocalSyncState(s)
        try {
            val raw = downloadRaw(s)
            CloudSyncEngine.inspectWithLocal(raw, s.syncEncryptionPassword, local)
        } catch (e: CloudSyncException) {
            if (e.code == CloudSyncErrorCode.REMOTE_NOT_FOUND) {
                CloudRemoteMeta(
                    exists = false,
                    modules = SyncModuleIds.ALL.map { id ->
                        RemoteModuleInfo(
                            id = id,
                            scope = if (id == SyncModuleIds.PER_APP) SyncModuleIds.SCOPE_PLATFORM else SyncModuleIds.SCOPE_SHARED,
                            present = false,
                            compatible = false,
                            localCount = when (id) {
                                SyncModuleIds.SUBSCRIPTIONS -> local.profiles.size
                                SyncModuleIds.POLICY_GROUPS -> local.policyGroups.size
                                SyncModuleIds.ROUTING -> local.rules.size
                                SyncModuleIds.CUSTOM_RULESETS -> local.customRuleSets.size
                                SyncModuleIds.PER_APP -> local.settings.perAppPackages.size
                                else -> 1
                            },
                        )
                    },
                )
            } else {
                throw e
            }
        }
    }

    private fun pendingSettingsFile(): File =
        File(context.filesDir, CloudSyncPendingCommitStore.PENDING_SETTINGS_FILE)

    /**
     * T04 & T14: Recovers any interrupted rule-set publish journal or pending DataStore commit
     * after an unexpected process termination so on-disk rule-sets, Room DB, and DataStore
     * converge cleanly on cold start.
     */
    suspend fun recoverInterruptedSync() = syncMutex.withLock {
        ruleSetMutationMutex.withLock {
            withContext(Dispatchers.IO) {
                recoverInterruptedSyncLocked()
            }
        }
    }

    private suspend fun recoverInterruptedSyncLocked() = repository.configurationMutex.withLock {
        recoverUnderConfigurationLock()
    }

    internal suspend fun recoverUnderConfigurationLock() {
        val lastCommittedTxId = repository.getLastCommittedSyncTxId()
        RuleSetManager.fileMutex.withLock {
            RuleSetManager.recoverPendingJournal(
                context,
                repository.getAllCustomRuleSets(),
                lastCommittedTxId,
                cleanupOrphanedBackups = true,
            )
        }
        CloudSyncPendingCommitStore.reconcilePendingSettings(
            intentFile = pendingSettingsFile(),
            lastCommittedRoomTxId = lastCommittedTxId,
            updateSettings = { transform -> settingsRepository.update(transform) },
        )
    }

    private suspend fun <T> publishConfiguration(
        action: suspend (AppSettings, suspend (AppSettings) -> Unit) -> T,
    ): T = ruleSetMutationMutex.withLock {
        repository.configurationMutex.withLock {
            // A local edit may have left a journal while the cloud request was in flight.
            // Reconcile before advancing the shared Room transaction marker, even if
            // this particular pull does not include custom rule sets.
            recoverUnderConfigurationLock()
            settingsRepository.withWriteLock { live, publish ->
                // Cancellation between a successful Room commit and the caller observing its
                // result must never run the pre-commit file rollback branch.
                RuleSetManager.fileMutex.withLock {
                    withContext(kotlinx.coroutines.NonCancellable) { action(live, publish) }
                }
            }
        }
    }

    suspend fun push(selectedModules: Collection<String>? = null): CloudSyncPushResult = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            recoverInterruptedSyncLocked()
            val devName = deviceName()
            // Recompose after conflicts, including changes detected with weak validators.
            for (attempt in 1..3) {
                val s = settingsRepository.current()
                var prevPayload: SyncPayloadDto? = null
                var remoteETag: String? = null
                var baseDigest: ByteArray? = null
                var remoteExisted = false

                try {
                    val dl = downloadRawWithMeta(s)
                    prevPayload = CloudSyncCrypto.decodeEnvelope(dl.bytes, s.syncEncryptionPassword)
                    remoteETag = CloudSyncTransport.resolveReplaceETag(dl.etag)
                    if (remoteETag == null) {
                        baseDigest = java.security.MessageDigest.getInstance("SHA-256").digest(dl.bytes)
                    }
                    remoteExisted = true
                } catch (e: CloudSyncException) {
                    if (e.code == CloudSyncErrorCode.CONFLICT && attempt < 3) continue
                    if (e.code != CloudSyncErrorCode.REMOTE_NOT_FOUND) {
                        throw e
                    }
                }

                val local = repository.configurationMutex.withLock {
                    collectLocalSyncState(settingsRepository.current())
                }
                val targetModules = selectedModules ?: local.settings.syncModules
                val (payload, pushedModules) = CloudSyncEngine.composePushPayload(
                    local = local,
                    prevRemote = prevPayload,
                    selectedModules = targetModules,
                    deviceName = devName,
                )
                if (pushedModules.isEmpty()) {
                    throw CloudSyncException(
                        CloudSyncErrorCode.INVALID_DATA,
                        "Selected modules have newer versions in cloud backup; update HacBox before pushing",
                    )
                }
                val encoded = CloudSyncCrypto.encodeEnvelope(payload, s.syncEncryptionPassword)
                try {
                    uploadRawConditional(
                        s = s,
                        data = encoded,
                        expectedETag = remoteETag,
                        createOnly = !remoteExisted,
                        baseDigest = baseDigest,
                    )
                } catch (e: CloudSyncException) {
                    if (e.code == CloudSyncErrorCode.CONFLICT && attempt < 3) {
                        continue
                    }
                    throw e
                }

                settingsRepository.update { cur ->
                    cur.copy(
                        syncProvider = CloudSyncProvider.WEBDAV,
                        syncLastAtMs = payload.updatedAtMs,
                        syncLastDevice = devName,
                    )
                }
                val meta = CloudSyncEngine.inspectWithLocal(encoded, s.syncEncryptionPassword, local)
                return@withContext CloudSyncPushResult(meta = meta, modules = pushedModules)
            }
            throw CloudSyncException(
                CloudSyncErrorCode.CONFLICT,
                "Cloud backup was modified concurrently by another device; please retry",
            )
        }
    }

    suspend fun pull(selectedModules: Collection<String>? = null): CloudSyncPullResult = syncMutex.withLock {
        val stagedByTag = LinkedHashMap<String, RuleSetManager.StagedRuleSet>()
        try {
            pullStaged(selectedModules, stagedByTag)
        } finally {
            stagedByTag.values.forEach(RuleSetManager::cleanupStagedRuleSet)
        }
    }

    private suspend fun pullStaged(
        selectedModules: Collection<String>?,
        stagedByTag: MutableMap<String, RuleSetManager.StagedRuleSet>,
    ): CloudSyncPullResult =
        withContext(Dispatchers.IO) {
            recoverInterruptedSyncLocked()
            val s = settingsRepository.current()
            val raw = downloadRaw(s)
            val payload = CloudSyncCrypto.decodeEnvelope(raw, s.syncEncryptionPassword)
            val targetModules = selectedModules ?: s.syncModules
            val localSnapBeforePull = repository.readSyncSnapshot()
            val previewOutcome = CloudSyncEngine.applyPullPayload(
                localSettings = s,
                remote = payload,
                selectedModules = targetModules,
                localProfiles = localSnapBeforePull.profiles,
                localGroups = localSnapBeforePull.groups,
                localRules = localSnapBeforePull.rules,
                localPolicyGroups = localSnapBeforePull.policyGroups,
            )
            if (SyncModuleIds.PROXY_NETWORK in previewOutcome.appliedModules ||
                SyncModuleIds.POLICY_GROUPS in previewOutcome.appliedModules
            ) {
                CloudSyncEngine.validateCandidateSettings(previewOutcome.settings)?.let { err ->
                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, err)
                }
            }

            // P1-01 & P1-02 (Android): Pre-download and stage all missing/changed/mismatched custom
            // rule-sets OUTSIDE locks, preserving valid legacy files (no `.src`) whose DB source
            // did not change by scheduling a `.src` backfill instead of deleting on network failure.
            val prevRuleSetsList = localSnapBeforePull.customRuleSets
            val prevRuleSetsByTag = prevRuleSetsList.associateBy { it.tag }
            val failedByTag = LinkedHashMap<String, Pair<String, Boolean>>() // tag -> (errMsg, explicitlyStale)
            val backfillStamps = mutableListOf<com.hacrubin.hacbox.data.db.CustomRuleSetEntity>()
            val reusableReadyTags = HashSet<String>()
            val failedRuleSets = mutableListOf<String>()

            if (previewOutcome.customRuleSets != null) {
                val effectiveSource = previewOutcome.settings.ruleSetSource
                for (entry in previewOutcome.customRuleSets) {
                    if (RuleSetManager.isBundledTag(entry.tag)) continue
                    val prev = prevRuleSetsByTag[entry.tag]
                    val sourceStatus = RuleSetManager.inspectLocalSource(context, entry)
                    val (_, ready) = RuleSetManager.inspectLocalFileReadOnly(context, entry.tag, entry.format)
                    val plan = CloudSyncPendingCommitStore.classifyCustomRuleSetPull(
                        prev = prev,
                        entry = entry,
                        fileReady = ready,
                        sourceStatus = sourceStatus,
                    )
                    if (plan.backfillLegacyStamp) {
                        backfillStamps += entry
                    }
                    if (!plan.mustRedownload) {
                        reusableReadyTags += entry.tag.trim().lowercase()
                        continue
                    }
                    val fetched = RuleSetManager.fetchStagedRuleSet(context, entry, effectiveSource)
                    val staged = fetched.getOrNull()
                    if (staged != null) {
                        stagedByTag[entry.tag] = staged
                    } else {
                        failedByTag[entry.tag] = (fetched.exceptionOrNull()?.message ?: "Download failed") to plan.explicitlyStaleOnFailure
                        failedRuleSets += entry.tag
                    }
                }
            }

            val finalCustomRuleSets = previewOutcome.customRuleSets?.map { entry ->
                val staged = stagedByTag[entry.tag]
                val failed = failedByTag[entry.tag]
                when {
                    staged != null -> staged.entity
                    failed != null -> entry.copy(lastError = failed.first, lastUpdatedMs = 0L)
                    else -> entry
                }
            }

            // P1-01, P1-02, P1-03 & P1-04: Acquire settingsRepository.withWriteLock -> fileMutex ->
            // Room tx in strict acyclic lock order, sharing ONE unified `txId` across WAL journal,
            // Room `SyncTxStateEntity`, and DataStore `lastAppliedSyncTxId`, and validating required
            // rule-sets against LIVE settings (including `policy_groups`-only pulls!).
            val txId = UUID.randomUUID().toString()
            val intentFile = pendingSettingsFile()
            val payloadJson = CloudSyncCompactJson.encodeToString(SyncPayloadDto.serializer(), payload)
            val commitResult = publishConfiguration { liveSettings, commitSettingsLocked ->
                var batchHandle: RuleSetManager.BatchPublishHandle? = null
                var roomCommitted = false
                try {
                    val dir = RuleSetManager.rulesetDir(context)
                    val keptTags = finalCustomRuleSets?.map { it.tag }?.toSet().orEmpty()
                    val removeTags = if (finalCustomRuleSets != null) {
                        (prevRuleSetsByTag.keys - keptTags).filterNot(RuleSetManager::isBundledTag)
                    } else {
                        emptyList()
                    }
                    val staleFailedTags = if (finalCustomRuleSets != null) {
                        failedByTag.entries
                            .filter { it.value.second && !RuleSetManager.isBundledTag(it.key) }
                            .map { it.key }
                    } else {
                        emptyList()
                    }
                    val candidateAvailableRuleSets = LinkedHashSet<String>().apply {
                        addAll(RuleSetManager.ALL_BUNDLED_TAGS)
                        if (finalCustomRuleSets != null) {
                            for (entry in finalCustomRuleSets) {
                                val tag = RuleSetManager.validateTag(entry.tag) ?: continue
                                if (RuleSetManager.isBundledTag(tag)) continue
                                if (tag in reusableReadyTags) {
                                    val (_, ready) = RuleSetManager.inspectLocalFileReadOnly(context, tag, entry.format)
                                    if (!ready || RuleSetManager.inspectLocalSource(context, entry) == RuleSetManager.LocalSourceStatus.MISMATCHED) {
                                        throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, "Rule-set changed during download: $tag")
                                    }
                                }
                                if (stagedByTag.containsKey(entry.tag) || tag in reusableReadyTags) {
                                    add(tag)
                                }
                            }
                        } else {
                            for (existing in prevRuleSetsList) {
                                val tag = RuleSetManager.validateTag(existing.tag) ?: continue
                                if (RuleSetManager.isBundledTag(tag)) continue
                                val (_, ready) = RuleSetManager.inspectLocalFileReadOnly(context, existing.tag, existing.format)
                                if (ready && RuleSetManager.inspectLocalSource(context, existing) != RuleSetManager.LocalSourceStatus.MISMATCHED) {
                                    add(tag)
                                }
                            }
                        }
                    }

                    val committed = repository.commitSelectiveSyncAtomically(
                        txId = txId,
                        prepareInTransaction = { liveSnap ->
                            if (liveSnap.customRuleSets != prevRuleSetsList) {
                                throw CloudSyncException(
                                    CloudSyncErrorCode.INVALID_DATA,
                                    "Custom rule-sets were modified concurrently during cloud sync; please retry",
                                )
                            }
                            // P1-04 & P1-05 (T08/T20): Recompute node/group mappings against BOTH
                            // LIVE Room snapshot AND LIVE settings under write coordination!
                            val liveOutcome = CloudSyncEngine.applyPullPayload(
                                localSettings = liveSettings,
                                remote = payload,
                                selectedModules = targetModules,
                                nowMs = previewOutcome.settings.syncLastAtMs,
                                localProfiles = liveSnap.profiles,
                                localGroups = liveSnap.groups,
                                localRules = liveSnap.rules,
                                localPolicyGroups = liveSnap.policyGroups,
                            )
                            if (SyncModuleIds.PROXY_NETWORK in liveOutcome.appliedModules ||
                                SyncModuleIds.POLICY_GROUPS in liveOutcome.appliedModules
                            ) {
                                CloudSyncEngine.validateCandidateSettings(liveOutcome.settings)?.let { err ->
                                    throw CloudSyncException(CloudSyncErrorCode.INVALID_DATA, err)
                                }
                            }
                            val bootstrapDeferredRuleSets = if (
                                coreController.coreState.value !in setOf(CoreState.RUNNING, CoreState.STARTING) &&
                                liveSnap.profiles.isEmpty() &&
                                liveSnap.customRuleSets.isEmpty() &&
                                failedRuleSets.isNotEmpty()
                            ) {
                                failedRuleSets.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
                            } else {
                                emptySet()
                            }
                            HacBoxRepository.SyncTransactionPlan(
                                outcome = liveOutcome,
                                customRuleSets = finalCustomRuleSets,
                                candidateAvailableRuleSets = if (
                                    finalCustomRuleSets != null ||
                                        liveOutcome.rules != null ||
                                        liveOutcome.routingProfiles != null ||
                                        liveOutcome.groupsAndProfiles != null ||
                                        liveOutcome.policyGroups != null ||
                                        SyncModuleIds.POLICY_GROUPS in liveOutcome.appliedModules ||
                                        SyncModuleIds.PROXY_NETWORK in liveOutcome.appliedModules
                                ) {
                                    candidateAvailableRuleSets
                                } else {
                                    null
                                },
                                deferredMissingRuleSets = bootstrapDeferredRuleSets,
                                liveSettingsBeforeCommit = liveSettings,
                                finalSettingsBuilder = { insertedGroupIds, insertedProfileByGroup, nodeRec, groupRec ->
                                    CloudSyncPendingCommitStore.applyUnifiedSyncedSettings(
                                        cur = liveSettings,
                                        remote = payload,
                                        selectedModules = targetModules,
                                        nowMs = liveOutcome.settings.syncLastAtMs,
                                        usedGroupsForPull = liveSnap.groups,
                                        usedProfilesForPull = liveSnap.profiles,
                                        subsApplied = liveOutcome.groupsAndProfiles != null,
                                        insertedGroupIds = insertedGroupIds,
                                        insertedProfileByGroup = insertedProfileByGroup,
                                        nodeRec = nodeRec,
                                        groupRec = groupRec,
                                        txId = txId,
                                    )
                                },
                            )
                        },
                        beforeSqlCommit = { res, postSnap ->
                            // T14/T15/T19: Persist crash-recovery intent sharing the EXACT `txId`
                            // BEFORE SQLite commits `SyncTxStateEntity(txId)`.
                            CloudSyncPendingCommitStore.writeIntent(
                                intentFile,
                                PendingSyncSettingsIntent(
                                    txId = txId,
                                    expectedDbSignature = res.postDbSignature,
                                    remotePayloadJson = payloadJson,
                                    selectedModules = SyncModuleIds.normalize(targetModules),
                                    nowMs = res.appliedOutcome.settings.syncLastAtMs,
                                    localProfilesBeforeCommit = res.usedProfilesForPull.map(CloudSyncMapper::toSyncProfile),
                                    localGroupsBeforeCommit = res.usedGroupsForPull.map(CloudSyncMapper::toSyncGroup),
                                    insertedGroupIds = res.insertedGroupIds,
                                    insertedProfileByGroup = res.insertedProfileByGroup,
                                    insertedGroups = res.insertedGroups.map(CloudSyncMapper::toSyncGroup),
                                    insertedProfiles = res.insertedProfiles.map(CloudSyncMapper::toSyncProfile),
                                    subsApplied = res.appliedOutcome.groupsAndProfiles != null,
                                ),
                            )
                            if (finalCustomRuleSets != null) {
                                batchHandle = RuleSetManager.beginBatchPublishInDir(
                                    dir = dir,
                                    stagedByTag = stagedByTag,
                                    removeTags = removeTags,
                                    staleFailedTags = staleFailedTags,
                                    backfillStamps = backfillStamps,
                                    expectedFinalEntries = postSnap.customRuleSets,
                                    txId = txId,
                                )
                            }
                        },
                    )
                    roomCommitted = true
                    batchHandle?.let { RuleSetManager.commitBatchPublishInDir(it) }
                    batchHandle = null
                    commitSettingsLocked(committed.finalSettings)
                    CloudSyncPendingCommitStore.clearIntent(intentFile)
                    committed
                } catch (t: Throwable) {
                    // Roll back ONLY if Room did NOT commit; if Room already committed
                    // `SyncTxStateEntity(txId)`, keep pending intent on disk so startup
                    // recovery idempotently completes the DataStore update instead of dropping it.
                    if (!roomCommitted) {
                        batchHandle?.let { handle ->
                            RuleSetManager.rollbackBatchPublishInDir(handle).exceptionOrNull()?.let(t::addSuppressed)
                        }
                        runCatching { CloudSyncPendingCommitStore.clearIntent(intentFile) }.exceptionOrNull()?.let(t::addSuppressed)
                    }
                    throw t
                }
            }

            // P2-04: Keep appliedModules truthful to what was actually persisted (Room entities &
            // non-conflicting settings were applied), while conflictWarning details preserved fields.
            CloudSyncPullResult(
                groups = commitResult.appliedOutcome.groupsAndProfiles?.first?.size ?: 0,
                profiles = commitResult.appliedOutcome.groupsAndProfiles?.second?.size ?: 0,
                rules = commitResult.appliedOutcome.rules?.size ?: 0,
                deviceName = payload.deviceName,
                platform = payload.platform,
                updatedAtMs = payload.updatedAtMs,
                appliedModules = commitResult.appliedOutcome.appliedModules,
                failedRuleSets = failedRuleSets,
                conflictWarning = commitResult.conflictWarning,
            )
        }

    private fun downloadRawWithMeta(s: AppSettings): CloudSyncTransport.WebDavDownloadResult {
        val cfg = requireWebDavConfig(s)
        return executeWithFallback(clientsFor(s, proxyFirst = false)) { client ->
            CloudSyncTransport.webDavDownloadWithMeta(client, cfg)
        }
    }

    private fun downloadRaw(s: AppSettings): ByteArray {
        val cfg = requireWebDavConfig(s)
        return executeWithFallback(clientsFor(s, proxyFirst = false)) { client ->
            CloudSyncTransport.webDavDownload(client, cfg)
        }
    }

    private fun uploadRawConditional(
        s: AppSettings,
        data: ByteArray,
        expectedETag: String?,
        createOnly: Boolean,
        baseDigest: ByteArray?,
    ) {
        val cfg = requireWebDavConfig(s)
        executeWithFallback(clientsFor(s, proxyFirst = false)) { client ->
            CloudSyncTransport.webDavUploadConditional(client, cfg, data, expectedETag, createOnly, baseDigest)
        }
    }
}
