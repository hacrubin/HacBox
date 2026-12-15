package com.hacrubin.hacbox.data.repo

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.hacrubin.hacbox.data.model.ExternalControllerSettings
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Unpacks the bundled SagerNet/sing-box-dashboard assets (`assets/sb-dashboard/`) into
 * sing-box's working directory (`noBackupFilesDir/sing-box/sb-dashboard`) with per-file
 * size + SHA-256 manifest verification and paired atomic swap + rollback.
 *
 * Intentionally omits `.etag` inside the unpacked directory so sing-box serves it as
 * user-provided offline files (`dashboardUserProvided`) without attempting runtime GitHub fetches.
 */
object SingBoxDashboardAssets {
    private const val ASSETS_DIR = ExternalControllerSettings.DASHBOARD_PATH
    private const val INDEX_FILE = "index.html"
    private const val MANIFEST_STAMP_PREFIX = "stamp="
    private val indexAssetRefRegex = Regex("""(?i)(?:src|href)\s*=\s*["']\./(assets/[^"'?#]+)["']""")
    private val sha256HexRegex = Regex("^[0-9a-f]{64}$")
    private val lock = Any()

    internal data class ManifestEntry(
        val relPath: String,
        val size: Long,
        val sha256: String,
    )

    private fun workDir(context: Context): File = File(context.noBackupFilesDir, "sing-box")
    private fun dashboardDir(context: Context): File = File(workDir(context), ASSETS_DIR)
    private fun manifestFile(context: Context): File = File(workDir(context), "$ASSETS_DIR.manifest")
    private fun legacyStampFile(context: Context): File = File(workDir(context), "$ASSETS_DIR.stamp")

    private fun installStamp(context: Context): String {
        val pm = context.packageManager
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull()
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info?.longVersionCode ?: 0L
        } else {
            @Suppress("DEPRECATION")
            info?.versionCode?.toLong() ?: 0L
        }
        return "${info?.lastUpdateTime ?: 0L}:$versionCode"
    }

    /**
     * Ensures the bundled dashboard is unpacked and every manifested file + `index.html`
     * asset reference matches both byte size and SHA-256 digest. Never throws; returns `true`
     * ONLY when the installed directory passes full integrity verification.
     */
    fun ensureInstalled(context: Context): Boolean = synchronized(lock) {
        val appCtx = context.applicationContext
        val root = workDir(appCtx)
        val dir = dashboardDir(appCtx)
        val manifest = manifestFile(appCtx)
        val expectedStamp = installStamp(appCtx)
        if (verifyInstalledDir(dir, manifest, expectedStamp)) {
            return true
        }
        val temp = File(root, "$ASSETS_DIR.unpack")
        val prev = File(root, "$ASSETS_DIR.prev")
        val manifestTmp = File(root, "$ASSETS_DIR.manifest.tmp")
        val manifestPrev = File(root, "$ASSETS_DIR.manifest.prev")
        var swappedDir = false
        var swappedManifest = false
        var hadPrevDir = false
        var hadPrevManifest = false
        try {
            val files = listAssetFiles(appCtx, ASSETS_DIR, "").sorted()
            if (INDEX_FILE !in files) {
                return verifyInstalledDir(dir, manifest, expectedStamp = null)
            }
            temp.deleteRecursively()
            temp.mkdirs()
            val entries = ArrayList<ManifestEntry>(files.size)
            val buf = ByteArray(16 * 1024)
            for (rel in files) {
                if (rel.startsWith(".") || "/." in rel || ".." in rel.split('/')) continue
                val target = File(temp, rel)
                target.parentFile?.mkdirs()
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                appCtx.assets.open("$ASSETS_DIR/$rel").use { input ->
                    target.outputStream().use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buf, 0, read)
                            digest.update(buf, 0, read)
                            written += read
                        }
                    }
                }
                entries.add(ManifestEntry(rel, written, digest.digest().toHexStringLower()))
            }
            if (!verifyDirectoryEntries(temp, entries) || !verifyIndexAssetRefs(temp, entries)) {
                throw IOException("unpacked sing-box dashboard failed integrity check")
            }

            val manifestContent = buildString {
                append(MANIFEST_STAMP_PREFIX).append(expectedStamp).append('\n')
                for (entry in entries) {
                    append(entry.relPath).append('\t').append(entry.size).append('\t').append(entry.sha256).append('\n')
                }
            }
            manifestTmp.writeText(manifestContent)

            // Back up both previous directory and previous manifest before mutating either so
            // any rename failure rolls back both cleanly as a pair.
            prev.deleteRecursively()
            manifestPrev.delete()
            if (manifest.exists()) {
                hadPrevManifest = manifest.renameTo(manifestPrev)
                if (!hadPrevManifest) {
                    throw IOException("failed to stage previous dashboard manifest")
                }
            }
            if (dir.exists()) {
                hadPrevDir = dir.renameTo(prev)
                if (!hadPrevDir) {
                    throw IOException("failed to stage previous dashboard dir")
                }
            }
            if (!temp.renameTo(dir)) {
                throw IOException("failed to rename ${temp.path} to ${dir.path}")
            }
            swappedDir = true
            if (!manifestTmp.renameTo(manifest)) {
                throw IOException("failed to commit dashboard manifest")
            }
            swappedManifest = true

            prev.deleteRecursively()
            manifestPrev.delete()
            legacyStampFile(appCtx).delete()
            true
        } catch (_: Exception) {
            temp.deleteRecursively()
            manifestTmp.delete()
            if (swappedDir) {
                dir.deleteRecursively()
            }
            if (swappedManifest) {
                manifest.delete()
            }
            if (hadPrevDir && prev.exists() && !dir.exists()) {
                prev.renameTo(dir)
            }
            if (hadPrevManifest && manifestPrev.exists() && !manifest.exists()) {
                manifestPrev.renameTo(manifest)
            }
            verifyInstalledDir(dir, manifest, expectedStamp = null)
        }
    }

    internal fun verifyInstalledDir(
        dir: File,
        manifest: File,
        expectedStamp: String? = null,
    ): Boolean {
        if (!dir.isDirectory || File(dir, ".etag").exists() || !manifest.isFile) return false
        val lines = runCatching { manifest.readLines() }.getOrNull()?.filter { it.isNotBlank() } ?: return false
        if (lines.size < 2) return false
        val header = lines.first()
        if (!header.startsWith(MANIFEST_STAMP_PREFIX)) return false
        val actualStamp = header.removePrefix(MANIFEST_STAMP_PREFIX).trim()
        if (actualStamp.isEmpty()) return false
        if (expectedStamp != null && actualStamp != expectedStamp) return false

        val entries = ArrayList<ManifestEntry>(lines.size - 1)
        for (i in 1 until lines.size) {
            val parts = lines[i].split('\t')
            if (parts.size != 3) return false
            val rel = parts[0]
            val size = parts[1].toLongOrNull() ?: return false
            val sha256 = parts[2].lowercase()
            if (
                rel.isEmpty() ||
                size < 0L ||
                !sha256HexRegex.matches(sha256) ||
                rel.startsWith("/") ||
                rel.startsWith(".") ||
                "/." in rel ||
                ".." in rel.split('/')
            ) {
                return false
            }
            entries.add(ManifestEntry(rel, size, sha256))
        }
        return verifyDirectoryEntries(dir, entries) && verifyIndexAssetRefs(dir, entries)
    }

    internal fun sha256Hex(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                if (read > 0) digest.update(buf, 0, read)
            }
        }
        digest.digest().toHexStringLower()
    }.getOrNull()

    private fun ByteArray.toHexStringLower(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun verifyDirectoryEntries(dir: File, entries: List<ManifestEntry>): Boolean {
        var sawIndex = false
        for (entry in entries) {
            val file = File(dir, entry.relPath)
            if (!file.isFile || file.length() != entry.size) return false
            if (sha256Hex(file) != entry.sha256) return false
            if (entry.relPath == INDEX_FILE) {
                if (entry.size <= 0L) return false
                sawIndex = true
            }
        }
        return sawIndex
    }

    private fun verifyIndexAssetRefs(dir: File, entries: List<ManifestEntry>): Boolean {
        val index = File(dir, INDEX_FILE)
        if (!index.isFile || index.length() <= 0L) return false
        val manifestedPaths = entries.associateBy { it.relPath }
        val html = runCatching { index.readText() }.getOrNull() ?: return false
        for (match in indexAssetRefRegex.findAll(html)) {
            val rel = match.groupValues[1]
            if (".." in rel.split('/')) return false
            val manifestEntry = manifestedPaths[rel] ?: return false
            if (manifestEntry.size <= 0L) return false
            val target = File(dir, rel)
            if (!target.isFile || target.length() != manifestEntry.size) return false
        }
        return true
    }

    private fun listAssetFiles(context: Context, assetPath: String, prefix: String): List<String> {
        val out = ArrayList<String>()
        for (name in context.assets.list(assetPath).orEmpty()) {
            val childPath = "$assetPath/$name"
            val children = context.assets.list(childPath).orEmpty()
            if (children.isEmpty()) {
                out.add(prefix + name)
            } else {
                out.addAll(listAssetFiles(context, childPath, "$prefix$name/"))
            }
        }
        return out
    }
}
