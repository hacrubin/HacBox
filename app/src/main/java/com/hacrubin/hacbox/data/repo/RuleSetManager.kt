package com.hacrubin.hacbox.data.repo

import android.content.Context
import com.hacrubin.hacbox.BuildConfig
import com.hacrubin.hacbox.data.db.CustomRuleSetEntity
import com.hacrubin.hacbox.data.db.RoutingRuleEntity
import com.hacrubin.hacbox.data.model.RuleSetSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.zip.InflaterInputStream
import com.hacrubin.hacbox.service.CoreBridge

/**
 * Manages bundled & updatable sing-box binary rule-sets (.srs) in filesDir/rulesets.
 * Bundled assets guarantee 100% offline-first out-of-the-box China/Global/Ad/AI/Telegram routing,
 * while updateAllRuleSets() lets users pull the latest SagerNet .srs releases on demand.
 */
object RuleSetManager {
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
    )

    suspend fun backupLocalFiles(context: Context, rawTag: String): Result<RuleSetFileBackup> = withContext(Dispatchers.IO) {
        val tag = validateTag(rawTag) ?: return@withContext Result.failure(IllegalArgumentException("Invalid rule-set tag: $rawTag"))
        val dir = rulesetDir(context)
        fun stageOne(src: File): FileBackupState {
            if (!src.exists()) return FileBackupState.Absent
            if (!src.isFile) return FileBackupState.Unreadable("${src.name} is not a regular file")
            val bak = File(dir, "${src.name}.${System.nanoTime()}.bak")
            return runCatching {
                src.inputStream().use { input ->
                    bak.outputStream().use { output -> input.copyTo(output) }
                }
                FileBackupState.Present(bak)
            }.getOrElse { err ->
                bak.delete()
                FileBackupState.Unreadable(err.message ?: "read failed")
            }
        }
        val srsState = stageOne(File(dir, "$tag.srs"))
        val jsonState = stageOne(File(dir, "$tag.json"))
        val backup = RuleSetFileBackup(tag = tag, srsState = srsState, jsonState = jsonState)
        val unreadable = buildList {
            if (srsState is FileBackupState.Unreadable) add("$tag.srs: ${srsState.reason}")
            if (jsonState is FileBackupState.Unreadable) add("$tag.json: ${jsonState.reason}")
        }
        if (unreadable.isNotEmpty()) {
            cleanupBackup(backup)
            Result.failure(IllegalStateException("Failed to back up rule-set $tag: ${unreadable.joinToString("; ")}"))
        } else {
            Result.success(backup)
        }
    }

    suspend fun restoreLocalFiles(context: Context, backup: RuleSetFileBackup): Result<Unit> = withContext(Dispatchers.IO) {
        val tag = validateTag(backup.tag) ?: return@withContext Result.failure(IllegalArgumentException("Invalid rule-set tag"))
        val dir = rulesetDir(context)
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
                            tmp.outputStream().use { output -> input.copyTo(output) }
                        }
                        if (!tmp.renameTo(dest)) {
                            // Windows/FAT/scoped fallback: copy directly only if atomic rename fails
                            dest.outputStream().use { out ->
                                tmp.inputStream().use { inp -> inp.copyTo(out) }
                            }
                            tmp.delete()
                        }
                        true
                    }.getOrDefault(false)
                    if (restored) {
                        state.backupFile.delete()
                    } else {
                        tmp.delete()
                        errors += "failed to restore ${dest.name} (backup kept at ${state.backupFile.name})"
                    }
                }
                is FileBackupState.Absent -> {
                    if (dest.exists() && !dest.delete()) {
                        errors += "failed to remove newly created ${dest.name}"
                    }
                }
            }
        }
        restoreOne(File(dir, "$tag.srs"), backup.srsState)
        restoreOne(File(dir, "$tag.json"), backup.jsonState)
        if (errors.isNotEmpty()) {
            Result.failure(IllegalStateException("Rule-set restore incomplete for $tag: ${errors.joinToString("; ")}"))
        } else {
            Result.success(Unit)
        }
    }

    suspend fun cleanupBackup(backup: RuleSetFileBackup) = withContext(Dispatchers.IO) {
        if (backup.srsState is FileBackupState.Present) backup.srsState.backupFile.delete()
        if (backup.jsonState is FileBackupState.Present) backup.jsonState.backupFile.delete()
    }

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
    private val VALID_TAG_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._!-]{0,63}$")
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

    /**
     * Copies any missing or corrupted bundled .srs files from APK assets into filesDir/rulesets.
     * Existing valid files (including user-updated newer copies) are preserved untouched.
     */
    fun ensureBundledRuleSets(context: Context): File {
        val dir = rulesetDir(context)
        val assetManager = context.assets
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
                    if (dest.exists()) dest.delete()
                    tmp.renameTo(dest)
                } else {
                    tmp.delete()
                }
            }
        }
        return dir
    }

    /**
     * Returns tag -> absolute path for every requested tag that exists as a valid .srs or .json
     * rule-set on disk. All custom rule-sets are passed as type="local" for offline-safe startup.
     */
    fun resolveRuleSetPaths(context: Context, tags: Collection<String>): Map<String, String> {
        val dir = ensureBundledRuleSets(context)
        val result = linkedMapOf<String, String>()
        for (rawTag in tags) {
            val tag = validateTag(rawTag) ?: continue
            if (result.containsKey(tag)) continue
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

    fun inspectLocalFile(context: Context, tag: String, format: String): Pair<Long, Boolean> {
        val safeTag = validateTag(tag) ?: return 0L to false
        val dir = rulesetDir(context)
        val isJson = normalizeFormat(format) == "source"
        val file = File(dir, if (isJson) "$safeTag.json" else "$safeTag.srs")
        if (!file.exists() || !file.isFile) return 0L to false
        val valid = if (isJson) isValidJsonRuleSetFile(file) else isValidSrsFile(file)
        return file.length() to valid
    }

    fun deleteLocalRuleSet(context: Context, tag: String): Result<Unit> {
        val safeTag = validateTag(tag)
            ?: return Result.failure(IllegalArgumentException("Invalid rule-set tag"))
        if (isBundledTag(safeTag)) {
            return Result.failure(IllegalArgumentException("Cannot delete bundled rule-set $safeTag"))
        }
        val dir = rulesetDir(context)
        val errs = mutableListOf<String>()
        for (ext in listOf("srs", "json")) {
            val file = File(dir, "$safeTag.$ext")
            if (file.exists() && !file.delete() && file.exists()) {
                errs += "failed to delete ${file.name}"
            }
        }
        if (errs.isNotEmpty()) {
            return Result.failure(java.io.IOException("Delete rule-set $safeTag failed: ${errs.joinToString("; ")}"))
        }
        return Result.success(Unit)
    }

    suspend fun downloadCustomRuleSet(
        context: Context,
        entry: CustomRuleSetEntity,
        source: RuleSetSource = RuleSetSource.JSDELIVR_FIRST,
        beforeCommit: () -> Unit = {},
    ): Result<CustomRuleSetEntity> = withContext(Dispatchers.IO) {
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
            val bytes = downloadFirstValid(urls, format)
                ?: error(
                    if (format == "source") "Failed to download valid JSON rule-set"
                    else "Failed to download valid binary (.srs) rule-set",
                )
            val dir = rulesetDir(context)
            val ext = if (format == "source") ".json" else ".srs"
            val altExt = if (format == "source") ".srs" else ".json"
            val dest = File(dir, "$tag$ext")
            val tmp = File(dir, "$tag.${System.nanoTime()}$ext.tmp")
            tmp.writeBytes(bytes)
            val coreErr = validateTempRuleSetWithCore(tmp, format)
            if (coreErr != null) {
                tmp.delete()
                error(coreErr)
            }
            try {
                beforeCommit()
            } catch (error: Throwable) {
                tmp.delete()
                throw error
            }
            val backup = if (dest.exists()) File(dir, "$tag.${System.nanoTime()}$ext.bak") else null
            if (backup != null && !dest.renameTo(backup)) {
                tmp.delete()
                error("Failed to stage previous rule-set backup")
            }
            if (!tmp.renameTo(dest)) {
                tmp.delete()
                backup?.renameTo(dest)
                error("Failed to save rule-set file")
            }
            backup?.delete()
            File(dir, "$tag$altExt").delete()
            entry.copy(
                tag = tag,
                name = entry.name.trim().ifBlank { tag },
                sourceType = sourceType,
                format = format,
                fileSizeBytes = bytes.size.toLong(),
                lastUpdatedMs = System.currentTimeMillis(),
                lastError = "",
            )
        }
    }

    /**
     * Downloads fresh official SagerNet binary .srs rule-sets (trying jsDelivr CDN first, then GitHub raw)
     * plus any installed custom rule-sets.
     */
    suspend fun updateAllRuleSets(
        context: Context,
        source: RuleSetSource = RuleSetSource.JSDELIVR_FIRST,
        customEntries: List<CustomRuleSetEntity> = emptyList(),
        onCustomUpdated: (suspend (CustomRuleSetEntity) -> Unit)? = null,
        failedTagsOut: MutableList<String>? = null,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = rulesetDir(context)
            var updated = 0
            for (tag in ALL_BUNDLED_TAGS) {
                var succeeded = false
                val bytes = downloadFirstValid(sagerNetUrls(tag, source), "binary")
                if (bytes != null) {
                    val dest = File(dir, "$tag.srs")
                    val tmp = File(dir, "$tag.${System.nanoTime()}.srs.tmp")
                    tmp.writeBytes(bytes)
                    if (validateTempRuleSetWithCore(tmp, "binary") != null) {
                        tmp.delete()
                    } else {
                        val backup = if (dest.exists()) File(dir, "$tag.${System.nanoTime()}.srs.bak") else null
                        if (backup != null && !dest.renameTo(backup)) {
                            tmp.delete()
                        } else if (tmp.renameTo(dest)) {
                            backup?.delete()
                            updated++
                            succeeded = true
                        } else {
                            tmp.delete()
                            backup?.renameTo(dest)
                        }
                    }
                }
                if (!succeeded) {
                    failedTagsOut?.add(tag)
                }
            }
            for (entry in customEntries) {
                if (isBundledTag(entry.tag)) continue
                val res = downloadCustomRuleSet(context, entry, source)
                res.onSuccess { fresh ->
                    updated++
                    onCustomUpdated?.invoke(fresh)
                }.onFailure { err ->
                    failedTagsOut?.add(entry.tag)
                    onCustomUpdated?.invoke(entry.copy(lastError = err.message.orEmpty()))
                }
            }
            if (updated == 0) {
                error("Failed to download rule-sets from mirror or GitHub")
            }
            updated
        }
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

    private fun downloadFirstValid(urls: List<String>, format: String): ByteArray? {
        for (url in urls) {
            val bytes = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "HacBox/${BuildConfig.VERSION_NAME} sing-box/1.14")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body ?: return@use null
                    val contentLength = body.contentLength()
                    if (contentLength > MAX_RULE_SET_BYTES) return@use null
                    val data = readBoundedBytes(body.byteStream(), MAX_RULE_SET_BYTES) ?: return@use null
                    val valid = if (format == "source") isValidJsonRuleSetBytes(data) else isValidSrsBytes(data)
                    if (valid) data else null
                }
            }.getOrNull()
            if (bytes != null) return bytes
        }
        return null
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
        val versionElem = obj["version"]
        if (versionElem != null) {
            val v = (versionElem as? JsonPrimitive)?.intOrNull ?: return false
            if (v !in 1..MAX_RULE_SET_VERSION) return false
        }
        val rules = obj["rules"] as? JsonArray ?: return false
        return rules.isNotEmpty() && rules.all { it is JsonObject }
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
