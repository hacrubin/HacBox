package com.hacrubin.hacbox.data.repo

import android.content.Context
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.RuleSetSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.InflaterInputStream
import com.hacrubin.hacbox.service.CoreBridge

/**
 * Manages bundled & updatable sing-box binary rule-sets (.srs) in filesDir/rulesets.
 * Bundled assets guarantee 100% offline-first out-of-the-box China/Global/Ad/AI/Telegram routing,
 * Live replacements go through the journaled publisher shared by the UI, MCP and cloud sync.
 */
object RuleSetManager {
    /** Shared mutex serializing rule-set file publication across UI, MCP, and CloudSync. */
    internal val fileMutex = Mutex()

    private val revisionSeq = AtomicLong(0L)
    private val _revisionFlow = MutableStateFlow(0L)
    val revisionFlow: StateFlow<Long> = _revisionFlow.asStateFlow()

    internal fun notifyFilesChanged() {
        _revisionFlow.value = revisionSeq.incrementAndGet()
    }

    enum class LocalSourceStatus {
        MATCHED,
        MISMATCHED,
        LEGACY_UNKNOWN,
    }

    data class StagedRuleSet(
        val entity: CustomRuleSetEntity,
        val tempFile: File,
        val format: String,
    )

    @Serializable
    internal data class JournalTagBackup(
        val tag: String,
        val srsBackupName: String? = null,
        val jsonBackupName: String? = null,
        val srcBackupName: String? = null,
    )

    @Serializable
    internal data class JournalExpectedSource(
        val deleted: Boolean = false,
        val sourceType: String = "",
        val format: String = "",
        val url: String = "",
    )

    @Serializable
    internal data class RuleSetPublishJournal(
        val txId: String,
        val backups: List<JournalTagBackup>,
        val expectedSources: Map<String, JournalExpectedSource>,
        val stagedTempNames: List<String> = emptyList(),
        val localEdit: Boolean = false,
    )

    internal data class BatchPublishHandle(
        val dir: File,
        val journal: RuleSetPublishJournal,
        val journalFile: File,
        val backups: List<RuleSetFileBackup>,
        val stagedTempFiles: List<File>,
    )

    private const val PUBLISH_JOURNAL_FILE = ".publish-journal.json"
    private val journalJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    internal fun canonicalSourceTriple(entry: CustomRuleSetEntity): Triple<String, String, String> {
        val sourceType = entry.sourceType.trim().uppercase().ifBlank {
            if (entry.url.isBlank()) "CATALOG" else "REMOTE_URL"
        }
        val format = if (sourceType == "CATALOG") "binary" else normalizeFormat(entry.format, entry.url)
        return Triple(sourceType, format, entry.url.trim())
    }

    private fun sourceStampText(sourceType: String, format: String, url: String): String =
        "${sourceType.trim().uppercase()}\n${format.trim().lowercase()}\n${url.trim()}"

    internal fun inspectLocalSourceInDir(dir: File, entry: CustomRuleSetEntity): LocalSourceStatus {
        val safeTag = validateTag(entry.tag) ?: return LocalSourceStatus.MISMATCHED
        val stamp = File(dir, "$safeTag.src")
        if (!stamp.isFile) return LocalSourceStatus.LEGACY_UNKNOWN
        val (expectedType, expectedFmt, expectedUrl) = canonicalSourceTriple(entry)
        val expected = sourceStampText(expectedType, expectedFmt, expectedUrl)
        val actual = runCatching { stamp.readText(Charsets.UTF_8) }.getOrNull() ?: return LocalSourceStatus.MISMATCHED
        return if (actual == expected) LocalSourceStatus.MATCHED else LocalSourceStatus.MISMATCHED
    }

    fun inspectLocalSource(context: Context, entry: CustomRuleSetEntity): LocalSourceStatus =
        inspectLocalSourceInDir(rulesetDirReadOnly(context), entry)

    fun localSourceMatches(context: Context, entry: CustomRuleSetEntity): Boolean =
        inspectLocalSource(context, entry) == LocalSourceStatus.MATCHED

    private fun writeTextAtomicallySynced(dest: File, text: String) {
        val dir = dest.parentFile ?: error("Missing parent dir for ${dest.name}")
        dir.mkdirs()
        val tmp = File(dir, "${dest.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(text.toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    internal fun writeSourceStampInDir(dir: File, tag: String, sourceType: String, format: String, url: String) {
        writeTextAtomicallySynced(File(dir, "$tag.src"), sourceStampText(sourceType, format, url))
    }

    private const val ASSETS_DIR = "rulesets"
    private const val LOCAL_DIR = "rulesets"
    // Matches locked sing-box@v1.14.6 constant.RuleSetVersionCurrent = 5 (supports v1..v5).
    private const val MAX_RULE_SET_VERSION = 5

    sealed interface FileBackupState {
        data class Present(val backupFile: File) : FileBackupState
        data object Absent : FileBackupState
        data class Unreadable(val reason: String) : FileBackupState
    }

    data class RuleSetFileBackup(
        val tag: String,
        val srsState: FileBackupState,
        val jsonState: FileBackupState,
        val srcState: FileBackupState = FileBackupState.Absent,
    )

    internal fun backupLocalFilesInDir(dir: File, rawTag: String): Result<RuleSetFileBackup> {
        val tag = validateTag(rawTag) ?: return Result.failure(IllegalArgumentException("Invalid rule-set tag: $rawTag"))
        dir.mkdirs()
        fun stageOne(src: File): FileBackupState {
            if (!src.exists()) return FileBackupState.Absent
            if (!src.isFile) return FileBackupState.Unreadable("${src.name} is not a regular file")
            val bak = File(dir, "${src.name}.${System.nanoTime()}.bak")
            return runCatching {
                src.inputStream().use { input ->
                    FileOutputStream(bak).use { output ->
                        input.copyTo(output)
                        output.flush()
                        output.fd.sync()
                    }
                }
                FileBackupState.Present(bak)
            }.getOrElse { err ->
                bak.delete()
                FileBackupState.Unreadable(err.message ?: "read failed")
            }
        }
        val srsState = stageOne(File(dir, "$tag.srs"))
        val jsonState = stageOne(File(dir, "$tag.json"))
        val srcState = stageOne(File(dir, "$tag.src"))
        val backup = RuleSetFileBackup(tag = tag, srsState = srsState, jsonState = jsonState, srcState = srcState)
        val unreadable = buildList {
            if (srsState is FileBackupState.Unreadable) add("$tag.srs: ${srsState.reason}")
            if (jsonState is FileBackupState.Unreadable) add("$tag.json: ${jsonState.reason}")
            if (srcState is FileBackupState.Unreadable) add("$tag.src: ${srcState.reason}")
        }
        return if (unreadable.isNotEmpty()) {
            cleanupBackupInDir(backup)
            Result.failure(IllegalStateException("Failed to back up rule-set $tag: ${unreadable.joinToString("; ")}"))
        } else {
            Result.success(backup)
        }
    }

    internal fun restoreLocalFilesInDir(dir: File, backup: RuleSetFileBackup, keepBackup: Boolean = false): Result<Unit> {
        val tag = validateTag(backup.tag) ?: return Result.failure(IllegalArgumentException("Invalid rule-set tag"))
        dir.mkdirs()
        val errors = mutableListOf<String>()
        fun restoreOne(dest: File, state: FileBackupState) {
            when (state) {
                is FileBackupState.Unreadable -> {
                    // Never delete or alter a file whose pre-change contents could not be read.
                    errors += "refused to alter ${dest.name} (${state.reason})"
                }
                is FileBackupState.Present -> {
                    val tmp = File(dir, "${dest.name}.${System.nanoTime()}.restore")
                    val restored = runCatching {
                        state.backupFile.inputStream().use { input ->
                            FileOutputStream(tmp).use { output ->
                                input.copyTo(output)
                                output.flush()
                                output.fd.sync()
                            }
                        }
                        Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        true
                    }.getOrDefault(false)
                    if (restored) {
                        if (!keepBackup) state.backupFile.delete()
                    } else {
                        tmp.delete()
                        errors += "failed to restore ${dest.name} (backup kept at ${state.backupFile.name})"
                    }
                }
                is FileBackupState.Absent -> {
                    if (dest.exists() && !dest.delete() && dest.exists()) {
                        errors += "failed to remove newly created ${dest.name}"
                    }
                }
            }
        }
        restoreOne(File(dir, "$tag.srs"), backup.srsState)
        restoreOne(File(dir, "$tag.json"), backup.jsonState)
        restoreOne(File(dir, "$tag.src"), backup.srcState)
        return if (errors.isNotEmpty()) {
            Result.failure(IllegalStateException("Rule-set restore incomplete for $tag: ${errors.joinToString("; ")}"))
        } else {
            Result.success(Unit)
        }
    }

    internal fun cleanupBackupInDir(backup: RuleSetFileBackup) {
        if (backup.srsState is FileBackupState.Present) backup.srsState.backupFile.delete()
        if (backup.jsonState is FileBackupState.Present) backup.jsonState.backupFile.delete()
        if (backup.srcState is FileBackupState.Present) backup.srcState.backupFile.delete()
    }

    internal fun deleteLocalRuleSetInDir(dir: File, rawTag: String): Result<Unit> {
        val safeTag = validateTag(rawTag)
            ?: return Result.failure(IllegalArgumentException("Invalid rule-set tag"))
        if (isBundledTag(safeTag)) {
            return Result.failure(IllegalArgumentException("Cannot delete bundled rule-set $safeTag"))
        }
        val errs = mutableListOf<String>()
        for (ext in listOf("srs", "json", "src")) {
            val file = File(dir, "$safeTag.$ext")
            if (file.exists() && !file.delete() && file.exists()) {
                errs += "failed to delete ${file.name}"
            }
        }
        if (errs.isNotEmpty()) {
            return Result.failure(java.io.IOException("Delete rule-set $safeTag failed: ${errs.joinToString("; ")}"))
        }
        notifyFilesChanged()
        return Result.success(Unit)
    }

    /**
     * P1-02 (Android): Whole-batch transactional file publisher backed by an on-disk WAL journal.
     * Backs up EVERY touched tag (.srs/.json/.src) and writes `.publish-journal.json` BEFORE
     * mutating any live file. Backups remain intact until [commitBatchPublishInDir] is called
     * AFTER Room commits; any error or process crash before commit restores the entire batch.
     */
    internal fun beginBatchPublishInDir(
        dir: File,
        stagedByTag: Map<String, StagedRuleSet>,
        removeTags: Collection<String>,
        staleFailedTags: Collection<String>,
        backfillStamps: Collection<CustomRuleSetEntity>,
        expectedFinalEntries: Collection<CustomRuleSetEntity>,
        txId: String = UUID.randomUUID().toString(),
        localTags: Set<String> = emptySet(),
        beforeTagPublish: ((String) -> Unit)? = null,
    ): BatchPublishHandle {
        dir.mkdirs()
        val journalFile = File(dir, PUBLISH_JOURNAL_FILE)
        check(!journalFile.exists()) { "Unfinished rule-set recovery" }
        val touchedTags = LinkedHashSet<String>()
        require(localTags.all { validateTag(it) == it })
        if (localTags.isNotEmpty()) {
            require(txId.isNotBlank() && localTags.containsAll(stagedByTag.keys))
            touchedTags.addAll(localTags)
        }
        removeTags.mapNotNull(::validateTag).filterNot(::isBundledTag).forEach { touchedTags += it }
        stagedByTag.keys.mapNotNull(::validateTag).filterNot(::isBundledTag).forEach { touchedTags += it }
        staleFailedTags.mapNotNull(::validateTag).filterNot(::isBundledTag).forEach { touchedTags += it }
        backfillStamps.mapNotNull { validateTag(it.tag) }.filterNot(::isBundledTag).forEach { touchedTags += it }

        val backups = mutableListOf<RuleSetFileBackup>()
        try {
            for (tag in touchedTags) {
                backups += backupLocalFilesInDir(dir, tag).getOrThrow()
            }
        } catch (t: Throwable) {
            backups.forEach(::cleanupBackupInDir)
            throw t
        }

        val finalByTag = expectedFinalEntries.associateBy { validateTag(it.tag).orEmpty() }
        val expectedSources = LinkedHashMap<String, JournalExpectedSource>(touchedTags.size)
        for (tag in touchedTags) {
            val finalEntry = finalByTag[tag]
            if (finalEntry == null) {
                expectedSources[tag] = JournalExpectedSource(deleted = true)
            } else {
                val (st, fmt, url) = canonicalSourceTriple(finalEntry)
                expectedSources[tag] = JournalExpectedSource(
                    deleted = false,
                    sourceType = st,
                    format = fmt,
                    url = url,
                )
            }
        }
        val journalBackups = backups.map { bk ->
            JournalTagBackup(
                tag = bk.tag,
                srsBackupName = (bk.srsState as? FileBackupState.Present)?.backupFile?.name,
                jsonBackupName = (bk.jsonState as? FileBackupState.Present)?.backupFile?.name,
                srcBackupName = (bk.srcState as? FileBackupState.Present)?.backupFile?.name,
            )
        }
        val stagedTemps = stagedByTag.values.map { it.tempFile }
        val journal = RuleSetPublishJournal(
            txId = txId,
            backups = journalBackups,
            expectedSources = expectedSources,
            stagedTempNames = stagedTemps.map { it.name },
            localEdit = localTags.isNotEmpty(),
        )
        val handle = BatchPublishHandle(
            dir = dir,
            journal = journal,
            journalFile = journalFile,
            backups = backups,
            stagedTempFiles = stagedTemps,
        )

        try {
            writeTextAtomicallySynced(journalFile, journalJson.encodeToString(journal))
            for (tag in removeTags.mapNotNull(::validateTag).filterNot(::isBundledTag)) {
                beforeTagPublish?.invoke(tag)
                deleteLocalRuleSetInDir(dir, tag).getOrThrow()
            }
            for ((rawTag, staged) in stagedByTag) {
                val tag = validateTag(rawTag) ?: error("Invalid rule-set tag: $rawTag")
                if (isBundledTag(tag) && tag !in localTags) continue
                require(tag == staged.entity.tag && (!isBundledTag(tag) || staged.format == "binary"))
                beforeTagPublish?.invoke(tag)
                val ext = if (staged.format == "source") ".json" else ".srs"
                val altExt = if (staged.format == "source") ".srs" else ".json"
                val dest = File(dir, "$tag$ext")
                Files.move(staged.tempFile.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                Files.deleteIfExists(File(dir, "$tag$altExt").toPath())
                if (!isBundledTag(tag)) {
                    val (st, fmt, url) = canonicalSourceTriple(staged.entity)
                    writeSourceStampInDir(dir, tag, st, fmt, url)
                }
            }
            for (tag in staleFailedTags.mapNotNull(::validateTag).filterNot(::isBundledTag)) {
                beforeTagPublish?.invoke(tag)
                deleteLocalRuleSetInDir(dir, tag).getOrThrow()
            }
            for (entry in backfillStamps) {
                val tag = validateTag(entry.tag) ?: continue
                if (isBundledTag(tag)) continue
                beforeTagPublish?.invoke(tag)
                val (st, fmt, url) = canonicalSourceTriple(entry)
                writeSourceStampInDir(dir, tag, st, fmt, url)
            }
        } catch (t: Throwable) {
            rollbackBatchPublishInDir(handle).exceptionOrNull()?.let(t::addSuppressed)
            throw t
        }
        return handle
    }

    internal fun commitBatchPublishInDir(handle: BatchPublishHandle, keepBackups: Boolean = false) {
        check(!handle.journalFile.exists() || handle.journalFile.delete()) { "Could not retire rule-set journal" }
        if (!keepBackups) handle.backups.forEach(::cleanupBackupInDir)
        handle.stagedTempFiles.forEach { runCatching { it.delete() } }
        notifyFilesChanged()
    }

    internal fun rollbackBatchPublishInDir(handle: BatchPublishHandle): Result<Unit> {
        val errs = mutableListOf<String>()
        for (bk in handle.backups) {
            restoreLocalFilesInDir(handle.dir, bk, keepBackup = true).exceptionOrNull()?.let { errs += it.message.orEmpty() }
        }
        handle.stagedTempFiles.forEach { runCatching { it.delete() } }
        if (errs.isEmpty()) {
            return runCatching { commitBatchPublishInDir(handle) }
        }
        return Result.failure(IllegalStateException(errs.joinToString("; ")))
    }

    /**
     * P1-02 & P1-03 (T04/T19): Crash recovery invoked ONLY under [fileMutex] at startup / sync entry,
     * NEVER from read-only preview or VPN path resolution.
     * Determines whether Room committed using the authoritative Room `lastCommittedTxId`
     * (written inside the exact same SQLite transaction as the business rows).
     */
    internal fun recoverPendingJournalInDir(
        dir: File,
        currentDbRuleSets: Collection<CustomRuleSetEntity>,
        lastCommittedTxId: String? = null,
        cleanupOrphanedBackups: Boolean = false,
    ): Boolean {
        val journalFile = File(dir, PUBLISH_JOURNAL_FILE)
        if (!journalFile.isFile) {
            if (cleanupOrphanedBackups) {
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && file.name.endsWith(".bak")) {
                        runCatching { file.delete() }
                    }
                }
            }
            return false
        }
        val journal = journalJson.decodeFromString<RuleSetPublishJournal>(journalFile.readText(Charsets.UTF_8))
        val tags = journal.backups.map { it.tag }
        check(tags.toSet() == journal.expectedSources.keys && tags.size == journal.expectedSources.size &&
            tags.all { validateTag(it) == it && (journal.localEdit || !isBundledTag(it)) }) { "Invalid publication journal tags" }
        fun safeName(name: String, suffix: String) =
            name == File(name).name && '\\' !in name && name.endsWith(suffix)
        check(journal.stagedTempNames.all { safeName(it, ".tmp") }) { "Invalid staged filename" }
        for (backup in journal.backups) {
            fun checkBackup(name: String?, ext: String) {
                check(name == null || (safeName(name, ".bak") && name.startsWith("${backup.tag}.$ext."))) {
                    "Invalid rule-set backup name"
                }
            }
            checkBackup(backup.srsBackupName, "srs")
            checkBackup(backup.jsonBackupName, "json")
            checkBackup(backup.srcBackupName, "src")
        }
        // A local snapshot can intentionally restore a missing file or legacy stamp.
        // Only the Room transaction marker can distinguish it from an interrupted edit.
        check(!journal.localEdit || lastCommittedTxId != null)
        val roomCommitted = if (lastCommittedTxId != null) {
            lastCommittedTxId.isNotEmpty() && lastCommittedTxId == journal.txId
        } else {
            val dbByTag = currentDbRuleSets.associateBy { validateTag(it.tag).orEmpty() }
            journal.expectedSources.all { (tag, expected) ->
                val actual = dbByTag[tag]
                if (expected.deleted) {
                    actual == null
                } else {
                    if (actual == null) {
                        false
                    } else {
                        val (st, fmt, url) = canonicalSourceTriple(actual)
                        st == expected.sourceType && fmt == expected.format && url == expected.url
                    }
                }
            }
        }
        val backups = journal.backups.map { jb ->
            fun toState(name: String?): FileBackupState =
                if (name.isNullOrBlank()) FileBackupState.Absent
                else File(dir, name).let { f ->
                    if (f.isFile) FileBackupState.Present(f) else FileBackupState.Unreadable("missing backup $name")
                }
            RuleSetFileBackup(
                tag = jb.tag,
                srsState = toState(jb.srsBackupName),
                jsonState = toState(jb.jsonBackupName),
                srcState = toState(jb.srcBackupName),
            )
        }
        if (roomCommitted && !journal.localEdit) {
            for ((tag, expected) in journal.expectedSources) {
                if (expected.deleted) {
                    deleteLocalRuleSetInDir(dir, tag).getOrThrow()
                } else {
                    val expectedFile = File(dir, if (expected.format == "source") "$tag.json" else "$tag.srs")
                    if (expectedFile.isFile) {
                        writeSourceStampInDir(dir, tag, expected.sourceType, expected.format, expected.url)
                    }
                }
            }
        } else if (!roomCommitted) {
            // Keep every backup until the entire rollback has succeeded. A second crash
            // can then replay the same journal, including already restored tags.
            for (bk in backups) restoreLocalFilesInDir(dir, bk, keepBackup = true).getOrThrow()
        }
        check(journalFile.delete()) { "Could not retire recovered rule-set journal" }
        backups.forEach(::cleanupBackupInDir)
        journal.stagedTempNames.forEach { name -> runCatching { File(dir, name).delete() } }
        return true
    }

    fun recoverPendingJournal(
        context: Context,
        currentDbRuleSets: Collection<CustomRuleSetEntity>,
        lastCommittedTxId: String? = null,
        cleanupOrphanedBackups: Boolean = false,
    ): Boolean = recoverPendingJournalInDir(
        rulesetDirReadOnly(context),
        currentDbRuleSets,
        lastCommittedTxId,
        cleanupOrphanedBackups = cleanupOrphanedBackups,
    )

    val BUNDLED_GEOSITE_TAGS: List<String> = listOf(
        "geosite-private",
        "geosite-cn",
        "geosite-geolocation-!cn",
        "geosite-telegram",
        "geosite-category-ai-!cn",
        "geosite-category-ads-all",
    )

    val BUNDLED_GEOIP_TAGS: List<String> = listOf(
        "geoip-cn",
    )

    val ALL_BUNDLED_TAGS: List<String> = BUNDLED_GEOSITE_TAGS + BUNDLED_GEOIP_TAGS

    data class CatalogRuleSet(
        val tag: String,
        val name: String,
        val category: String,
    )

    val RECOMMENDED_CATALOG: List<CatalogRuleSet> = listOf(
        CatalogRuleSet("geosite-openai", "OpenAI", "AI"),
        CatalogRuleSet("geosite-anthropic", "Anthropic / Claude", "AI"),
        CatalogRuleSet("geosite-google", "Google", "Global"),
        CatalogRuleSet("geosite-youtube", "YouTube", "Media"),
        CatalogRuleSet("geosite-netflix", "Netflix", "Media"),
        CatalogRuleSet("geosite-disney", "Disney+", "Media"),
        CatalogRuleSet("geosite-spotify", "Spotify", "Media"),
        CatalogRuleSet("geosite-github", "GitHub", "Dev"),
        CatalogRuleSet("geosite-apple", "Apple", "Global"),
        CatalogRuleSet("geosite-microsoft", "Microsoft", "Global"),
        CatalogRuleSet("geosite-bilibili", "Bilibili", "CN"),
        CatalogRuleSet("geosite-steam", "Steam", "Gaming"),
    )

    private const val MAX_RULE_SET_BYTES = 32 * 1024 * 1024
    private val VALID_TAG_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._@!-]{0,63}$")
    private val jsonParser = Json { ignoreUnknownKeys = true }

    fun isBundledTag(tag: String): Boolean = tag.trim().lowercase() in ALL_BUNDLED_TAGS

    fun validateTag(raw: String): String? {
        val tag = raw.trim().lowercase()
        if (tag.isEmpty() || tag.contains("..") || !VALID_TAG_REGEX.matches(tag)) return null
        return tag
    }

    fun normalizeFormat(format: String, url: String = ""): String {
        val f = format.trim().lowercase()
        if (f == "source" || f == "json") return "source"
        if (f == "binary" || f == "srs") return "binary"
        val cleanUrl = url.trim().lowercase().substringBefore('?').substringBefore('#')
        return if (cleanUrl.endsWith(".json")) "source" else "binary"
    }

    private val httpClient: OkHttpClient by lazy {
        SharedHttpClients.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun rulesetDir(context: Context): File =
        File(context.filesDir, LOCAL_DIR).apply { mkdirs() }

    fun rulesetDirReadOnly(context: Context): File =
        File(context.filesDir, LOCAL_DIR)

    /**
     * Copies any missing or corrupted bundled .srs files from APK assets into filesDir/rulesets.
     * Existing valid files (including user-updated newer copies) are preserved untouched.
     */
    fun ensureBundledRuleSets(context: Context): File {
        val dir = rulesetDir(context)
        val assetManager = context.assets
        var extractedAny = false
        for (tag in ALL_BUNDLED_TAGS) {
            val dest = File(dir, "$tag.srs")
            if (isValidSrsFile(dest)) continue
            runCatching {
                val tmp = File(dir, "$tag.srs.tmp")
                assetManager.open("$ASSETS_DIR/$tag.srs").use { input ->
                    tmp.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                if (isValidSrsFile(tmp)) {
                    Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    extractedAny = true
                } else {
                    tmp.delete()
                }
            }
        }
        if (extractedAny) {
            notifyFilesChanged()
        }
        return dir
    }

    /**
     * Pure read-only resolver mapping every requested tag that exists as a valid .srs or .json
     * rule-set on disk to its absolute path. NEVER triggers crash recovery or modifies disk state
     * (P1-02 / T17 / T18). When [customRuleSets] is provided, refuses files whose `.src` provenance
     * stamp explicitly contradicts the DB record.
     */
    internal fun resolveRuleSetPathsInDir(
        dir: File,
        tags: Collection<String>,
        customRuleSets: Collection<CustomRuleSetEntity>? = null,
    ): Map<String, String> {
        if (!dir.isDirectory) return emptyMap()
        val dbByTag = customRuleSets?.associateBy { validateTag(it.tag).orEmpty() }
        val result = linkedMapOf<String, String>()
        for (rawTag in tags) {
            val tag = validateTag(rawTag) ?: continue
            if (result.containsKey(tag)) continue
            val dbEntry = dbByTag?.get(tag)
            if (dbEntry != null && !isBundledTag(tag)) {
                if (inspectLocalSourceInDir(dir, dbEntry) == LocalSourceStatus.MISMATCHED) {
                    // Never serve a file whose on-disk provenance contradicts the DB source URL/format.
                    continue
                }
                val (_, fmt, _) = canonicalSourceTriple(dbEntry)
                val targetFile = File(dir, if (fmt == "source") "$tag.json" else "$tag.srs")
                val valid = if (fmt == "source") isValidJsonRuleSetFile(targetFile) else isValidSrsFile(targetFile)
                if (valid) {
                    result[tag] = targetFile.absolutePath
                }
                continue
            }
            val srsFile = File(dir, "$tag.srs")
            if (isValidSrsFile(srsFile)) {
                result[tag] = srsFile.absolutePath
                continue
            }
            val jsonFile = File(dir, "$tag.json")
            if (isValidJsonRuleSetFile(jsonFile)) {
                result[tag] = jsonFile.absolutePath
            }
        }
        return result
    }

    /**
     * Strictly read-only path resolution for config previews and MCP `agent/route/explain` (P1-02).
     * Never copies bundled assets and never modifies or recovers publish journals.
     */
    fun resolveRuleSetPathsReadOnly(
        context: Context,
        tags: Collection<String>,
        customRuleSets: Collection<CustomRuleSetEntity>? = null,
    ): Map<String, String> = resolveRuleSetPathsInDir(rulesetDirReadOnly(context), tags, customRuleSets)

    fun resolveRuleSetPaths(
        context: Context,
        tags: Collection<String>,
        customRuleSets: Collection<CustomRuleSetEntity>? = null,
    ): Map<String, String> {
        val dir = ensureBundledRuleSets(context)
        return resolveRuleSetPathsInDir(dir, tags, customRuleSets)
    }

    fun inspectLocalFile(context: Context, tag: String, format: String): Pair<Long, Boolean> {
        val safeTag = validateTag(tag) ?: return 0L to false
        val dir = rulesetDir(context)
        val isJson = normalizeFormat(format) == "source"
        val file = File(dir, if (isJson) "$safeTag.json" else "$safeTag.srs")
        if (!file.exists() || !file.isFile) return 0L to false
        val valid = if (isJson) isValidJsonRuleSetFile(file) else isValidSrsFile(file)
        return file.length() to valid
    }

    fun inspectLocalFileReadOnly(context: Context, tag: String, format: String): Pair<Long, Boolean> {
        val safeTag = validateTag(tag) ?: return 0L to false
        val dir = rulesetDirReadOnly(context)
        if (!dir.isDirectory) return 0L to false
        val isJson = normalizeFormat(format) == "source"
        val file = File(dir, if (isJson) "$safeTag.json" else "$safeTag.srs")
        if (!file.exists() || !file.isFile) return 0L to false
        val valid = if (isJson) isValidJsonRuleSetFile(file) else isValidSrsFile(file)
        return file.length() to valid
    }

    /**
     * P1-09: Downloads and core-validates a custom rule-set into a temporary file WITHOUT modifying
     * live cache files or Room so cloud sync can stage all rule-sets before committing.
     */
    suspend fun fetchStagedRuleSet(
        context: Context,
        entry: CustomRuleSetEntity,
        source: RuleSetSource = RuleSetSource.JSDELIVR_FIRST,
        proxyPort: Int = 0,
    ): Result<StagedRuleSet> = withContext(Dispatchers.IO) {
        runCatching {
            val tag = validateTag(entry.tag) ?: error("Invalid rule-set tag")
            val sourceType = entry.sourceType.trim().uppercase().ifBlank {
                if (entry.url.isBlank()) "CATALOG" else "REMOTE_URL"
            }
            val format = if (sourceType == "CATALOG") {
                "binary"
            } else {
                normalizeFormat(entry.format, entry.url)
            }
            val urls = if (sourceType == "CATALOG") {
                sagerNetUrls(tag, source)
            } else {
                val rawUrl = entry.url.trim()
                val uri = runCatching { URI(rawUrl) }.getOrNull()
                val scheme = uri?.scheme?.lowercase()
                if (uri == null || (scheme != "https" && scheme != "http") || uri.host.isNullOrBlank()) {
                    error("Invalid rule-set URL: must be http(s)")
                }
                listOf(rawUrl)
            }
            val bytes = downloadFirstValid(urls, format, proxyPort)
                ?: error(
                    if (format == "source") "Failed to download valid JSON rule-set"
                    else "Failed to download valid binary (.srs) rule-set",
                )
            val dir = rulesetDir(context)
            val ext = if (format == "source") ".json" else ".srs"
            val tmp = File(dir, "$tag.${System.nanoTime()}$ext.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
            val coreErr = validateTempRuleSetWithCore(tmp, format)
            if (coreErr != null) {
                tmp.delete()
                error(coreErr)
            }
            val entity = entry.copy(
                tag = tag,
                name = entry.name.trim().ifBlank { tag },
                sourceType = sourceType,
                format = format,
                fileSizeBytes = bytes.size.toLong(),
                lastUpdatedMs = System.currentTimeMillis(),
                lastError = "",
            )
            StagedRuleSet(entity = entity, tempFile = tmp, format = format)
        }
    }

    internal fun cleanupStagedRuleSet(staged: StagedRuleSet) {
        runCatching { staged.tempFile.delete() }
    }

    // Pin the bytes behind the paths used by a single core generation. Replacing
    // a live tag (including switching formats) must not invalidate rollback JSON.
    private val runtimeGeneration = Regex("""\.runtime-[a-f0-9-]{36}""")

    internal fun pinRuntimeFiles(dir: File, paths: Map<String, String>, active: File?): Map<String, String> {
        dir.listFiles()?.filter { it.isDirectory && runtimeGeneration.matches(it.name) && !Files.isSymbolicLink(it.toPath()) && it != active }
            ?.forEach(::releaseRuntimeFiles)
        if (paths.isEmpty()) return emptyMap()
        val generation = File(dir, ".runtime-${UUID.randomUUID()}")
        check(generation.mkdir()) { "Could not create rule-set snapshot" }
        try {
            return paths.mapValues { (tag, path) ->
                val src = File(path)
                require(src.parentFile == dir && validateTag(tag) == tag &&
                    (src.name == "$tag.json" || src.name == "$tag.srs"))
                val pinned = File(generation, src.name)
                try {
                    Files.createLink(pinned.toPath(), src.toPath())
                } catch (_: Exception) {
                    // Some Android filesystems disallow hard links.
                    src.copyTo(pinned)
                }
                pinned.absolutePath
            }
        } catch (failure: Throwable) {
            releaseRuntimeFiles(generation)
            throw failure
        }
    }

    internal fun releaseRuntimeFiles(generation: File?) {
        if (generation == null || !runtimeGeneration.matches(generation.name) || Files.isSymbolicLink(generation.toPath())) return
        generation.listFiles()?.forEach { it.delete() }
        generation.delete()
    }

    private fun sagerNetUrls(tag: String, source: RuleSetSource): List<String> {
        val repo = if (tag.startsWith("geoip-")) "sing-geoip" else "sing-geosite"
        val jsDelivrUrl = "https://cdn.jsdelivr.net/gh/SagerNet/$repo@rule-set/$tag.srs"
        val githubUrl = "https://raw.githubusercontent.com/SagerNet/$repo/rule-set/$tag.srs"
        return when (source) {
            RuleSetSource.JSDELIVR_FIRST -> listOf(jsDelivrUrl, githubUrl)
            RuleSetSource.GITHUB_FIRST -> listOf(githubUrl, jsDelivrUrl)
        }
    }

    private suspend fun downloadFirstValid(urls: List<String>, format: String, proxyPort: Int): ByteArray? {
        // A bootstrap request must not retry directly if the temporary proxy fails.
        val client = if (proxyPort == 0) httpClient else httpClient.newBuilder()
            .proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", proxyPort)))
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
        for (url in urls) {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "HacBox/${BuildConfig.VERSION_NAME} sing-box/1.14")
                .build()
            val data = try {
                downloadRuleSet(client.newCall(request))
            } catch (_: java.io.IOException) {
                null
            } ?: continue
            val valid = if (format == "source") isValidJsonRuleSetBytes(data) else isValidSrsBytes(data)
            if (valid) return data
        }
        return null
    }

    private suspend fun downloadRuleSet(call: Call): ByteArray? = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                continuation.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching {
                    response.use {
                        if (!it.isSuccessful) return@use null
                        val body = it.body ?: return@use null
                        if (body.contentLength() > MAX_RULE_SET_BYTES) return@use null
                        readBoundedBytes(body.byteStream(), MAX_RULE_SET_BYTES)
                    }
                })
            }
        })
    }

    private fun readBoundedBytes(stream: java.io.InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > limit) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * Probes the candidate temporary rule-set file using the real locked libcore sing-box engine
     * whenever native JNI is available; skips gracefully on host JVM unit tests where libcore.so
     * is not loaded (strict Kotlin zlib/JSON validation still enforces structural integrity).
     */
    private fun validateTempRuleSetWithCore(tmpFile: File, format: String): String? {
        val probeConfig = buildJsonObject {
            putJsonObject("dns") {
                put("final", "dns-local")
                putJsonArray("servers") {
                    addJsonObject {
                        put("tag", "dns-local")
                        put("type", "local")
                    }
                }
            }
            putJsonArray("outbounds") {
                addJsonObject {
                    put("tag", "direct")
                    put("type", "direct")
                }
            }
            putJsonObject("route") {
                put("final", "direct")
                putJsonArray("rule_set") {
                    addJsonObject {
                        put("tag", "__hacbox_probe__")
                        put("type", "local")
                        put("format", if (format == "source") "source" else "binary")
                        put("path", tmpFile.absolutePath)
                    }
                }
            }
        }.toString()
        val res = try {
            CoreBridge.checkConfig(probeConfig)
        } catch (_: LinkageError) {
            return null
        }
        val err = res.exceptionOrNull() ?: return null
        if (err is LinkageError) return null
        return err.message ?: "sing-box failed to parse rule-set"
    }

    private fun isValidSrsFile(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 8L || file.length() > MAX_RULE_SET_BYTES) return false
        return runCatching { isValidSrsBytes(file.readBytes()) }.getOrDefault(false)
    }

    fun isValidSrsBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 8 || bytes.size > MAX_RULE_SET_BYTES) return false
        if (bytes[0] != 'S'.code.toByte() || bytes[1] != 'R'.code.toByte() || bytes[2] != 'S'.code.toByte()) {
            return false
        }
        val version = bytes[3].toInt() and 0xFF
        if (version !in 1..MAX_RULE_SET_VERSION) return false
        return runCatching {
            InflaterInputStream(ByteArrayInputStream(bytes, 4, bytes.size - 4)).use { zin ->
                val out = readBoundedBytes(zin, MAX_RULE_SET_BYTES * 2) ?: return@use false
                out.isNotEmpty()
            }
        }.getOrDefault(false)
    }

    private fun isValidJsonRuleSetFile(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 2L || file.length() > MAX_RULE_SET_BYTES) {
            return false
        }
        return runCatching { isValidJsonRuleSetBytes(file.readBytes()) }.getOrDefault(false)
    }

    fun isValidJsonRuleSetBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 2 || bytes.size > MAX_RULE_SET_BYTES) return false
        val elem = runCatching { jsonParser.parseToJsonElement(bytes.decodeToString()) }.getOrNull()
            ?: return false
        val obj = elem as? JsonObject ?: return false
        val versionElem = obj["version"] ?: return false
        val v = (versionElem as? JsonPrimitive)?.intOrNull ?: return false
        if (v !in 1..MAX_RULE_SET_VERSION) return false
        val rules = obj["rules"] as? JsonArray ?: return false
        return rules.all { it is JsonObject }
    }

    /**
     * Comprehensive NekoBox-grade out-of-the-box default routing rules.
     * Ordering: Private -> Ads (optional) -> China Domains -> China IPs -> Block QUIC (overseas only) -> Telegram -> AI -> Global Non-CN Domains.
     * Placing China Domains & China IPs BEFORE Block QUIC guarantees 100% native domestic HTTP/3 (WeChat / Douyin / Meituan / Taobao),
     * while placing Block QUIC BEFORE Telegram / AI / Global Non-CN ensures the toggle cleanly blocks overseas UDP:443 (YouTube / Google)
     * when enabled and allows overseas HTTP/3 when disabled.
     */
    fun defaultRoutingRules(): List<RoutingRuleEntity> = listOf(
        RoutingRuleEntity(
            name = PRESET_PRIVATE,
            enabled = true,
            orderIndex = 0,
            ruleSets = "geosite-private",
            outbound = "direct",
        ),
        RoutingRuleEntity(
            name = PRESET_BLOCK_ADS,
            enabled = false,
            orderIndex = 1,
            ruleSets = "geosite-category-ads-all",
            outbound = "block",
        ),
        RoutingRuleEntity(
            name = PRESET_CN_DOMAINS,
            enabled = true,
            orderIndex = 2,
            ruleSets = "geosite-cn",
            domainSuffixes = DEFAULT_CN_DOMAIN_SUFFIXES.joinToString(", "),
            outbound = "direct",
        ),
        RoutingRuleEntity(
            name = PRESET_CN_IPS,
            enabled = true,
            orderIndex = 3,
            ruleSets = "geoip-cn",
            outbound = "direct",
        ),
        RoutingRuleEntity(
            name = PRESET_BLOCK_QUIC,
            enabled = true,
            orderIndex = 4,
            ports = "443",
            network = "udp",
            outbound = "block",
        ),
        RoutingRuleEntity(
            name = PRESET_TELEGRAM,
            enabled = true,
            orderIndex = 5,
            ruleSets = "geosite-telegram",
            ipCidrs = "91.108.4.0/22, 91.108.8.0/22, 91.108.12.0/22, 91.108.16.0/22, 91.108.20.0/22, 91.108.56.0/22, 149.154.160.0/20, 91.105.192.0/23, 95.161.64.0/20, 185.76.151.0/24, 2001:b28:f23d::/48, 2001:b28:f23f::/48, 2001:67c:4e8::/48, 2001:b28:f23c::/48, 2a0a:f280::/32",
            outbound = "proxy",
        ),
        RoutingRuleEntity(
            name = PRESET_AI,
            enabled = true,
            orderIndex = 6,
            ruleSets = "geosite-category-ai-!cn",
            outbound = "proxy",
        ),
        RoutingRuleEntity(
            name = PRESET_NON_CN_DOMAINS,
            enabled = true,
            orderIndex = 7,
            ruleSets = "geosite-geolocation-!cn",
            domainSuffixes = DEFAULT_NON_CN_DOMAIN_SUFFIXES.joinToString(", "),
            outbound = "proxy",
        ),
    )

    val DEFAULT_CN_DOMAIN_SUFFIXES: List<String> = listOf(
        "cn",
        "douyin.com",
        "douyinvod.com",
        "douyinpic.com",
        "douyinliving.com",
        "douyincdn.com",
        "iesdouyin.com",
        "snssdk.com",
        "amemv.com",
        "byteimg.com",
        "bytedance.com",
        "bytetos.com",
        "byteeffecttos.com",
        "ibyteimg.com",
        "bytegoofy.com",
        "zijieapi.com",
        "toutiaoapi.com",
        "pstatp.com",
        "volcengine.com",
        "volces.com",
        "volccdn.com",
        "meituan.com",
        "meituan.net",
        "sankuai.com",
        "dpfile.com",
        "dianping.com",
        "servicewechat.com",
        "weixin.qq.com",
        "tenpay.com",
        "xiaohongshu.com",
        "xhscdn.com",
        "xhscdn.net",
        // JD (incl. in-app WebView static/HK/CDN domains omitted from older geosite-cn)
        "jd.com",
        "jd.hk",
        "360buy.com",
        "360buyimg.com",
        "3.cn",
        "jstatic.com",
        "jdcloud.com",
        "jcloudstatic.com",
        "jdcloudstatic.com",
        "jdpay.com",
        "jdl.com",
        "jdwl.com",
        "jdcdn.com",
        "jdgslb.com",
        // NetEase / 163 Mail safety net
        "163.com",
        "126.com",
        "126.net",
        "127.net",
        "yeah.net",
        "netease.com",
        "netease.im",
        "ydstatic.com",
        // Captive portal & NTP FakeIP-bypass safety net (aligned with FlClash fake-ip-filter)
        "msftconnecttest.com",
        "msftncsi.com",
        "captive.apple.com",
        "time.apple.com",
        "time.windows.com",
        "pool.ntp.org",
        "connect.rom.miui.com",
        "conn1.oppomobile.com",
        "conn2.oppomobile.com",
        "connectivitycheck.platform.hicloud.com",
        "wifi.vivo.com.cn",
    )

    val DEFAULT_NON_CN_DOMAIN_SUFFIXES: List<String> = listOf(
        // OKX & mirror/CDN domains absent from geosite-geolocation-!cn (skip dns-direct evaluate round-trip)
        "okx.com",
        "okex.com",
        "okx-dns.com",
        "okx-dns1.com",
        "okx-dns2.com",
        "okcoin.com",
        "okg.com",
        "coinall.ltd",
        "myouyi.com",
        "ouyicn.blue",
        "ouyi.art",
    )

    const val PRESET_PRIVATE = "Private & LAN Direct"
    const val PRESET_BLOCK_ADS = "Block Ads & Trackers"
    const val PRESET_BLOCK_QUIC = "Block QUIC on 443"
    const val PRESET_TELEGRAM = "Telegram"
    const val PRESET_AI = "AI Services (OpenAI / Claude / Gemini)"
    const val PRESET_CN_DOMAINS = "China Direct Domains"
    const val PRESET_NON_CN_DOMAINS = "Global Non-CN Domains"
    const val PRESET_CN_IPS = "China Direct IPs"
}
