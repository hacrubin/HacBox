package com.hacrubin.hacbox.service

import android.content.Context
import com.hacrubin.hacbox.libcore.Libcore
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

internal fun File.writeAgentPrivate(block: (FileOutputStream) -> Unit) {
    val dir = requireNotNull(parentFile)
    check(dir.isDirectory || dir.mkdirs())
    val temp = File.createTempFile(".mcp", ".tmp", dir)
    try {
        if (File.separatorChar == '/') {
            Files.setPosixFilePermissions(temp.toPath(), PosixFilePermissions.fromString("rw-------"))
        }
        FileOutputStream(temp).use { output ->
            block(output)
            output.fd.sync()
        }
        Files.move(temp.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temp.delete()
    }
}

@Serializable
internal data class AgentSecrets(val bearerToken: String, val funnelPathSlug: String) {
    init {
        require(Regex("hb_mcp_[a-f0-9]{64}").matches(bearerToken))
        require(Regex("[a-f0-9]{32}").matches(funnelPathSlug))
    }

    override fun toString(): String = "[private]"
}

internal class AgentSecretStore(root: File, private val generate: () -> AgentSecrets) {
    constructor(context: Context) : this(context.noBackupFilesDir, {
        Json.decodeFromString(Libcore.newAgentSecretsJson())
    })

    private val file = root.resolve("agent_mcp_secrets.json")

    private fun save(value: AgentSecrets): AgentSecrets {
        file.writeAgentPrivate { it.write(Json.encodeToString(value).toByteArray()) }
        return value
    }

    fun load(): AgentSecrets = synchronized(lock) {
        if (file.exists()) Json.decodeFromString<AgentSecrets>(file.readText()) else save(generate())
    }

    fun rotate(path: Boolean): AgentSecrets = synchronized(lock) {
        val previous = try {
            load()
        } catch (_: IllegalArgumentException) {
            // Recover unreadable JSON only on an explicit rotation, never at startup.
            return@synchronized save(generate())
        }
        val fresh = generate()
        save(
            if (path) previous.copy(funnelPathSlug = fresh.funnelPathSlug)
            else previous.copy(bearerToken = fresh.bearerToken),
        )
    }

    private companion object {
        val lock = Any()
    }
}
