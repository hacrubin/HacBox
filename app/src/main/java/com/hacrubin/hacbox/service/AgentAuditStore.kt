package com.hacrubin.hacbox.service

import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.db.PolicyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.db.ProxyProfileEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.repo.RuleSetManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File
import java.io.FilterOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

@Serializable
internal data class AgentAction(
    val method: String,
    val scope: String,
    val success: Boolean,
    val snapshotId: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
) {
    init {
        require(method.matches(Regex("agent(/[a-zA-Z]+){2,3}")))
        require(scope in setOf("readonly", "control", "admin", "device"))
        require(snapshotId.isEmpty() || snapshotId.matches(Regex("[a-f0-9]{24}")))
    }
}

@Serializable
internal data class AgentSelection(val id: Long, val origin: Long, val tag: String, val selected: String)

@Serializable
internal data class AgentRuleOrder(val id: Long, val orderIndex: Int)

// Only a subscription refresh can change node IDs across groups. Other operations
// snapshot the affected configuration, excluding traffic history and permissions.
@Serializable
internal data class AgentSnapshot(
    val settings: JsonObject = JsonObject(emptyMap()),
    val ruleId: Long? = null,
    val rules: List<RoutingRuleEntity>? = null,
    val ruleOrders: List<AgentRuleOrder>? = null,
    val selection: AgentSelection? = null,
    val policies: List<PolicyGroupEntity>? = null,
    val groups: List<ProxyGroupEntity>? = null,
    val nodes: List<ProxyProfileEntity>? = null,
    val tags: List<String> = emptyList(),
    val entries: List<CustomRuleSetEntity> = emptyList(),
    val adminOnly: Boolean = false,
    val graph: Boolean = false,
    val overrideEdit: Boolean = false,
    val profiles: List<com.hacrubin.hacbox.data.db.RoutingProfileEntity>? = null,
) {
    init {
        require(adminOnly || entries.isEmpty() && tags.isEmpty())
        require(adminOnly || graph || (profiles == null && policies == null && nodes == null && groups == null &&
            (rules == null || ruleId != null)))
        require(adminOnly || overrideEdit || "override" !in settings)
        require(ruleId == null || rules != null && rules.all { it.id == ruleId })
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal class AgentAuditStore(noBackupFilesDir: File) {
    private val root = noBackupFilesDir.resolve("agent-snapshots")
    private val journal = noBackupFilesDir.resolve("agent-audit.jsonl")
    private val json = Json { encodeDefaults = true }

    fun audit(): List<AgentAction> = synchronized(lock) {
        if (!journal.exists()) return emptyList()
        journal.useLines { lines ->
            lines.mapNotNull { runCatching { json.decodeFromString<AgentAction>(it) }.getOrNull() }
                .toList().asReversed()
        }
    }

    fun record(action: AgentAction) = synchronized(lock) {
        val entries = audit().take(499).asReversed() + action
        journal.writeAgentPrivate { out ->
            entries.forEach { out.write((json.encodeToString(it) + "\n").toByteArray()) }
        }
        bumpVersion()
    }

    fun clearAudit() = synchronized(lock) {
        if (journal.exists()) {
            check(journal.delete() || !journal.exists()) { "Failed to clear agent audit journal" }
        }
        bumpVersion()
    }

    private fun items(): List<Pair<File, AgentAction>> = root.listFiles().orEmpty()
        .filter { it.isDirectory && it.name.matches(Regex("[a-f0-9]{24}")) }
        .mapNotNull { folder ->
            val entry = runCatching {
                json.decodeFromString<AgentAction>(folder.resolve("action.json").readText())
            }.getOrNull()
            if (entry?.snapshotId == folder.name) folder to entry else null
        }.sortedByDescending { it.second.timestampMs }

    fun list(scope: String): List<AgentAction> = synchronized(lock) {
        items().map { it.second }.filter { it.scope != "admin" || scope in setOf("admin", "device") }
    }

    private fun AgentSnapshot.files(): List<String> = tags.flatMap { tag ->
        require(RuleSetManager.validateTag(tag) == tag)
        listOf("$tag.srs", "$tag.json", "$tag.src")
    }

    fun save(method: String, scope: String, snapshot: AgentSnapshot, ruleDir: File? = null, keep: String = ""): String = synchronized(lock) {
        requireAgentPermission(!snapshot.adminOnly || scope == "admin" || scope == "device")
        val id = UUID.randomUUID().toString().replace("-", "").take(24)
        val dir = root.resolve(id)
        check(dir.mkdirs())
        try {
            snapshot.files().forEach { name ->
                val src = requireNotNull(ruleDir).resolve(name)
                if (src.exists()) dir.resolve(name).writeAgentPrivate { out -> src.inputStream().use { it.copyTo(out) } }
            }
            dir.resolve("config.gz").writeAgentPrivate { output ->
                val stream = object : FilterOutputStream(output) {
                    override fun close() = flush()
                    override fun write(bytes: ByteArray, off: Int, len: Int) = output.write(bytes, off, len)
                }
                GZIPOutputStream(stream).use { json.encodeToStream(snapshot, it) }
            }
            val entry = AgentAction(method, if (snapshot.adminOnly) "admin" else scope, true, id)
            dir.resolve("action.json").writeAgentPrivate { it.write(json.encodeToString(entry).toByteArray()) }
        } catch (error: Throwable) {
            dir.deleteRecursively()
            throw error
        }
        val previous = items().filter { it.first != dir }
        previous.filter { it.second.snapshotId != keep }
            .takeLast((previous.size - 19).coerceAtLeast(0)).forEach { it.first.deleteRecursively() }
        bumpVersion()
        id
    }

    fun load(id: String, scope: String): AgentSnapshot = synchronized(lock) {
        require(list(scope).any { it.snapshotId == id })
        GZIPInputStream(root.resolve(id).resolve("config.gz").inputStream()).use {
            json.decodeFromStream<AgentSnapshot>(it)
        }.also { requireAgentPermission(!it.adminOnly || scope in setOf("admin", "device")) }
    }

    fun restoreFiles(id: String, snapshot: AgentSnapshot, ruleDir: File) = synchronized(lock) {
        val dir = items().single { it.second.snapshotId == id }.first
        snapshot.files().forEach { name ->
            val src = dir.resolve(name)
            val dest = ruleDir.resolve(name)
            if (src.exists()) {
                dest.writeAgentPrivate { out -> src.inputStream().use { it.copyTo(out) } }
            } else {
                check(!dest.exists() || dest.delete())
            }
        }
    }

    companion object {
        private val lock = Any()
        private val versionSeq = AtomicLong(0L)
        private val _versionFlow = MutableStateFlow(0L)
        val versionFlow: StateFlow<Long> = _versionFlow.asStateFlow()
        val writes = kotlinx.coroutines.sync.Mutex()

        private fun bumpVersion() {
            _versionFlow.value = versionSeq.incrementAndGet()
        }
    }
}
