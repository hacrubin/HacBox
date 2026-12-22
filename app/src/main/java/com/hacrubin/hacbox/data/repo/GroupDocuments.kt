package com.hacrubin.hacbox.data.repo

import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.model.GroupFileExport
import com.hacrubin.hacbox.data.model.ParsedFullPolicyGroupDto
import com.hacrubin.hacbox.data.model.ParsedFullProxyDto
import okio.Buffer
import okio.source
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.CharacterCodingException

internal const val MAX_SUBSCRIPTION_BYTES = 16L * 1024L * 1024L

internal class GroupFileTooLarge : IOException()
internal class InvalidGroupText : IOException()
internal class InvalidGroupDependency : IOException()

// Names in a subscription are local, even when they resemble persisted identifiers.
internal fun normalizeImportedTargetRef(
    raw: String,
    groupTags: Set<String>,
    nodeNameToId: Map<String, Long>,
    isFinal: Boolean = false,
): String {
    val name = raw.trim()
    return when (name.uppercase()) {
        "" -> if (isFinal) "" else "proxy"
        "DIRECT", "PASS" -> "direct"
        "REJECT", "REJECT-DROP", "BLOCK" -> "block"
        else -> when {
            name in groupTags -> "pg:$name"
            name in nodeNameToId -> "node:${nodeNameToId.getValue(name)}"
            name.startsWith("pg:") && name.removePrefix("pg:") in groupTags -> name
            name.startsWith("node:") || name.startsWith("pg:") -> "block"
            isFinal && !name.equals("proxy", ignoreCase = true) -> "block"
            else -> "proxy"
        }
    }
}

// Pin a new selector's first choice so a cached selection for a same-named group cannot override it.
internal fun ParsedFullPolicyGroupDto.initialSelection(refs: List<String>): String =
    if (type.equals("selector", ignoreCase = true)) refs.firstOrNull().orEmpty() else ""

// The native parser validates the graph. Bind the returned indexes only to
// rows inserted by this transaction, including forward references.
internal fun ParsedFullProxyDto.localDetourRef(ids: List<Long>): String {
    val index = dialerProxyIndex
    if (index == null) {
        return when (dialerProxyName.trim().uppercase()) {
            "", "DIRECT", "PASS" -> ""
            else -> throw InvalidGroupDependency()
        }
    }
    val id = ids.getOrNull(index)?.takeIf { it > 0L } ?: throw InvalidGroupDependency()
    return "node:$id"
}

internal fun readGroupDocument(input: InputStream): String = input.source().use { source ->
    val bytes = Buffer()
    while (bytes.size <= MAX_SUBSCRIPTION_BYTES) {
        if (source.read(bytes, MAX_SUBSCRIPTION_BYTES + 1 - bytes.size) == -1L) break
    }
    if (bytes.size > MAX_SUBSCRIPTION_BYTES) throw GroupFileTooLarge()
    val text = try {
        bytes.readByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    } catch (_: CharacterCodingException) {
        throw InvalidGroupText()
    }
    if (text.isBlank() || text.any { it < ' ' && it !in "\t\r\n" || it == '\u007f' }) throw InvalidGroupText()
    text
}

internal enum class YamlPolicyScope { NONE, OWNED, ACTIVE }

internal fun ProxyGroupEntity.yamlPolicyScope(includePolicies: Boolean): YamlPolicyScope = when {
    !includePolicies -> YamlPolicyScope.NONE
    importMode.equals("FULL_CONFIG", ignoreCase = true) -> YamlPolicyScope.OWNED
    else -> YamlPolicyScope.ACTIVE
}

// Validate the UTF-8 payload before CreateDocument creates a file.
internal class PreparedGroupDocument(result: GroupFileExport) {
    val exported = result.exported
    val skipped = result.skipped
    private val bytes = if (exported > 0) result.content.encodeToByteArray() else byteArrayOf()

    init {
        if (bytes.size > MAX_SUBSCRIPTION_BYTES) throw GroupFileTooLarge()
        check(exported == 0 || bytes.isNotEmpty())
    }

    fun clear() = bytes.fill(0)

    fun writeTo(
        size: () -> Long?,
        deleteEmpty: () -> Unit,
        open: (String) -> OutputStream?,
    ) {
        check(exported > 0)
        fun isEmpty() = runCatching { size() == 0L }.getOrDefault(false)
        val wasEmpty = isEmpty()
        try {
            // Never retry a failed write. The provider may have accepted part of the payload.
            val output = try {
                open("wt")
            } catch (_: UnsupportedOperationException) {
                open("w")
            }
            checkNotNull(output).use { it.write(bytes) }
        } catch (e: Exception) {
            if (wasEmpty && isEmpty()) runCatching { deleteEmpty() }
            throw e
        }
    }
}

internal fun groupDocumentName(displayName: String): String =
    displayName.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
        .filterNot(Char::isISOControl).trim().trim('.').trim().take(80).trimEnd(Char::isHighSurrogate)

private val invalidFileChars = Regex("""[\\/:*?"<>|\p{Cc}]""")
private val deviceName = Regex("""(?i)^(con|prn|aux|nul|com[1-9]|lpt[1-9])$""")

internal fun groupFileName(groupName: String, yaml: Boolean): String {
    val stem = invalidFileChars.replace(groupName, "_").take(80).trimEnd(Char::isHighSurrogate)
        .trim().trim('.').trim().ifBlank { "HacBox" }
    val safe = if (deviceName.matches(stem.substringBefore('.'))) "_$stem" else stem
    return safe + if (yaml) ".yaml" else ".txt"
}
