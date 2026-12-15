package com.hacrubin.hacbox.data.repo

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.time.Instant

@Serializable
data class ApkAssetInfo(
    val assetId: String = "",
    val name: String = "",
    val size: Long = 0L,
    val downloadUrl: String = "",
    val sha256: String = "",
)

@Serializable
data class AppReleaseInfo(
    val latestTag: String = "",
    val latestVersion: String = "",
    val versionCode: Int = 0,
    val name: String = "",
    val publishedAt: String = "",
    val prerelease: Boolean = false,
    val releaseNotes: String = "",
    val htmlUrl: String = "",
    val apk: ApkAssetInfo? = null,
)

@Serializable
data class AppUpdateResult(
    val checkedAt: String = "",
    val app: AppReleaseInfo? = null,
)

data class DownloadProgress(
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

enum class InstallLaunchResult {
    LAUNCHED,
    NEED_UNKNOWN_SOURCES_PERMISSION,
}

@Serializable
internal data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val body: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("published_at") val publishedAt: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
internal data class GitHubAssetDto(
    val id: Long = 0L,
    val name: String = "",
    val size: Long = 0L,
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val digest: String = "",
)

@Serializable
internal data class ReleaseMetaAssetDto(
    val version: String = "",
    val versionCode: Int = 0,
    val apkName: String = "",
    val sha256: String = "",
)

/**
 * Open-source in-app updater backed directly by public GitHub Releases:
 * - Queries GitHub Releases REST API (`hacrubin/HacBox`)
 * - Selects the matching APK asset for the current device ABI
 * - Verifies SHA-256 checksums via GitHub asset digest, `release-meta.json`, or `SHA256SUMS.txt`
 * - Installs verified updates via Android FileProvider + PackageInstaller intent
 */
object UpdateManager {
    const val GITHUB_OWNER = "hacrubin"
    const val GITHUB_REPO = "HacBox"
    const val GITHUB_RELEASES_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"
    const val GITHUB_RELEASES_API_URL = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases?per_page=8"

    private const val CHECK_TIMEOUT_MS = 30_000L
    private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    internal fun decodeGitHubReleases(raw: String): List<GitHubReleaseDto> =
        json.decodeFromString(raw)

    suspend fun checkForUpdates(
        proxyPort: Int? = null,
        apiUrl: String = GITHUB_RELEASES_API_URL,
    ): Result<AppUpdateResult> = withContext(Dispatchers.IO) {
        try {
            val result = withTimeoutOrNull(CHECK_TIMEOUT_MS) {
                fetchRelease(apiUrl, proxyPort)
            } ?: error("检查更新超时，请稍后重试")
            Result.success(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    private suspend fun fetchRelease(apiUrl: String, proxyPort: Int?): AppUpdateResult {
        val req = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "HacBox-Updater")
            .get()
            .build()

        val releases = UpdateNetwork.executeFastGet(req, proxyPort) { text ->
            val parsed = runCatching { decodeGitHubReleases(text) }
                .getOrElse { error("GitHub Releases 响应格式无效") }
            check(parsed.all { it.draft || it.tagName.isNotBlank() }) { "GitHub Releases 缺少版本号" }
            check(parsed.all { release ->
                release.draft || release.assets.all { it.name.isNotBlank() && it.browserDownloadUrl.isNotBlank() }
            }) { "GitHub Releases 资源信息不完整" }
            parsed
        }
        val chosenRelease = selectAndroidRelease(releases.filterNot { it.draft })
            ?: return AppUpdateResult(checkedAt = Instant.now().toString())

        val supportedAbis = runCatching { Build.SUPPORTED_ABIS.toList() }.getOrDefault(emptyList())
        val apkDto = selectBestApkAsset(chosenRelease.assets, supportedAbis)
        val metaAsset = chosenRelease.assets.firstOrNull {
            it.name.equals("release-meta.json", ignoreCase = true)
        }
        val shaAsset = chosenRelease.assets.firstOrNull {
            it.name.equals("SHA256SUMS.txt", ignoreCase = true)
        } ?: chosenRelease.assets.firstOrNull {
            val lower = it.name.lowercase()
            lower.contains("sha256") && !lower.contains("desktop")
        }

        // Older releases may only have a tag. A listed manifest must survive both
        // transport and decoding before we replace the previously checked release.
        val digest = extractSha256FromDigest(apkDto?.digest.orEmpty())
        val metaDto = metaAsset?.let { asset ->
            fetchMetadata(asset, proxyPort) { text ->
                val meta = json.decodeFromString<ReleaseMetaAssetDto>(text)
                check(meta.versionCode > 0 && meta.version.isNotBlank()) { "更新版本信息不完整" }
                val matches = meta.apkName.isBlank() || meta.apkName.equals(apkDto?.name, ignoreCase = true)
                val sha = if (matches) normalizeSha256(meta.sha256) else ""
                if (apkDto != null && digest.isBlank() && shaAsset == null) {
                    check(sha.isNotEmpty()) { "未找到对应安装包的 SHA-256" }
                }
                meta.copy(sha256 = sha)
            }
        }
        var resolvedSha = digest.ifBlank { metaDto?.sha256.orEmpty() }
        if (resolvedSha.isBlank() && apkDto != null && shaAsset != null) {
            resolvedSha = fetchMetadata(shaAsset, proxyPort) { text ->
                parseSha256ForAsset(text, apkDto.name).also {
                    check(it.isNotEmpty()) { "未找到对应安装包的 SHA-256" }
                }
            }
        }
        if (apkDto != null && (apkDto.digest.isNotBlank() || metaAsset != null || shaAsset != null)) {
            check(resolvedSha.isNotEmpty()) { "安装包 SHA-256 校验信息无效，请重新检查更新" }
        }

        val latestVersion = metaDto?.version?.trim()?.takeIf { it.isNotEmpty() }
            ?: chosenRelease.tagName.trim().removePrefix("v").removePrefix("V")

        val apkInfo = apkDto?.let {
            ApkAssetInfo(
                assetId = it.id.toString(),
                name = it.name,
                size = it.size,
                downloadUrl = it.browserDownloadUrl,
                sha256 = resolvedSha,
            )
        }

        return AppUpdateResult(
            checkedAt = Instant.now().toString(),
            app = AppReleaseInfo(
                latestTag = chosenRelease.tagName.trim(),
                latestVersion = latestVersion,
                versionCode = metaDto?.versionCode ?: 0,
                name = chosenRelease.name.ifBlank { chosenRelease.tagName },
                publishedAt = chosenRelease.publishedAt,
                prerelease = chosenRelease.prerelease,
                releaseNotes = chosenRelease.body,
                htmlUrl = chosenRelease.htmlUrl.ifBlank { GITHUB_RELEASES_URL },
                apk = apkInfo,
            ),
        )
    }

    private suspend fun <T : Any> fetchMetadata(
        asset: GitHubAssetDto,
        proxyPort: Int?,
        decode: (String) -> T,
    ): T {
        check(asset.browserDownloadUrl.isNotBlank()) { "${asset.name} 缺少下载地址" }
        val request = Request.Builder()
            .url(asset.browserDownloadUrl)
            .header("User-Agent", "HacBox-Updater")
            .get()
            .build()
        return try {
            UpdateNetwork.executeFastGet(request, proxyPort, decode)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw IllegalStateException("无法读取 ${asset.name}，请重新检查更新", error)
        }
    }

    internal fun selectAndroidRelease(releases: List<GitHubReleaseDto>): GitHubReleaseDto? {
        val withApk = releases.filter { r ->
            r.assets.any { it.name.endsWith(".apk", ignoreCase = true) && it.browserDownloadUrl.isNotBlank() }
        }
        return withApk.firstOrNull { !it.prerelease } ?: withApk.firstOrNull()
    }

    internal fun selectBestApkAsset(
        assets: List<GitHubAssetDto>,
        supportedAbis: List<String>,
    ): GitHubAssetDto? {
        val apks = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) && it.browserDownloadUrl.isNotBlank()
        }
        if (apks.isEmpty()) return null
        if (apks.size == 1) return apks.first()

        for (abi in supportedAbis) {
            val lowerAbi = abi.lowercase()
            apks.firstOrNull { it.name.lowercase().contains(lowerAbi) }?.let { return it }
            if (lowerAbi == "arm64-v8a") {
                apks.firstOrNull { it.name.lowercase().contains("arm64") }?.let { return it }
            }
        }
        return apks.firstOrNull { it.name.lowercase().contains("universal") }
            ?: apks.firstOrNull { name ->
                val lower = name.name.lowercase()
                !lower.contains("armeabi") && !lower.contains("x86")
            }
            ?: apks.first()
    }

    internal fun extractSha256FromDigest(digest: String): String {
        val trimmed = digest.trim()
        val candidate = if (trimmed.startsWith("sha256:", ignoreCase = true)) {
            trimmed.substringAfter(':')
        } else {
            trimmed
        }
        return normalizeSha256(candidate)
    }

    private fun normalizeSha256(raw: String): String {
        val clean = raw.trim().lowercase()
        return if (SHA256_REGEX.matches(clean)) clean else ""
    }

    internal fun parseSha256ForAsset(text: String, targetName: String): String {
        if (text.isBlank()) return ""
        val lineRegex = Regex("^([a-fA-F0-9]{64})\\s+\\*?(.+)$")
        for (line in text.lineSequence()) {
            val m = lineRegex.matchEntire(line.trim()) ?: continue
            val hash = m.groupValues[1].lowercase()
            val file = m.groupValues[2].trim().substringAfterLast('/').substringAfterLast('\\')
            if (targetName.isBlank() || file.equals(targetName, ignoreCase = true)) {
                return hash
            }
        }
        val trimmed = text.trim()
        return if (SHA256_REGEX.matches(trimmed)) trimmed.lowercase() else ""
    }

    fun installApk(context: Context, apkFile: File): Result<InstallLaunchResult> = runCatching {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            error("安装包文件不存在")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return@runCatching InstallLaunchResult.NEED_UNKNOWN_SOURCES_PERMISSION
        }

        validateDownloadedPackage(context, apkFile)

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("", apkUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        InstallLaunchResult.LAUNCHED
    }

    @Suppress("DEPRECATION")
    private fun validateDownloadedPackage(context: Context, apk: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: error("无法读取安装包")
        check(candidate.packageName == context.packageName) { "安装包不属于 HacBox" }

        val installed = pm.getPackageInfo(context.packageName, flags)
        val newCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            candidate.longVersionCode
        } else {
            candidate.versionCode.toLong()
        }
        val currentCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            installed.longVersionCode
        } else {
            installed.versionCode.toLong()
        }
        check(newCode > currentCode) { "该安装包不是更新版本，请重新检查更新" }

        val currentCerts = signingCertDigests(installed)
        check(currentCerts.isNotEmpty() && currentCerts == signingCertDigests(candidate)) {
            "更新包签名与当前应用不一致，无法覆盖安装"
        }
    }

    @Suppress("DEPRECATION")
    private fun signingCertDigests(info: PackageInfo): Set<String> {
        val signers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            info.signatures
        }
        return signers.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    /**
     * Compares semantic version strings such as "0.2.3" vs "v0.2.10" or "1.14.6-beta.1" vs "1.14.6".
     * Returns > 0 if [remote] is newer than [local], 0 if equal, < 0 if older.
     */
    fun compareSemVer(remote: String, local: String): Int {
        val r = parseSemVer(remote)
        val l = parseSemVer(local)
        val maxLen = maxOf(r.numbers.size, l.numbers.size)
        for (i in 0 until maxLen) {
            val rv = r.numbers.getOrElse(i) { 0 }
            val lv = l.numbers.getOrElse(i) { 0 }
            if (rv != lv) return rv.compareTo(lv)
        }
        return when {
            r.preRelease.isEmpty() && l.preRelease.isEmpty() -> 0
            r.preRelease.isEmpty() -> 1 // stable > pre-release
            l.preRelease.isEmpty() -> -1
            else -> r.preRelease.compareTo(l.preRelease, ignoreCase = true)
        }
    }

    fun isNewerVersion(remote: String, local: String): Boolean {
        if (remote.isBlank() || local.isBlank()) return false
        return compareSemVer(remote, local) > 0
    }

    private data class ParsedSemVer(
        val numbers: List<Int>,
        val preRelease: String,
    )

    private fun parseSemVer(raw: String): ParsedSemVer {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore("+")
        val corePart = clean.substringBefore("-")
        val prePart = if (clean.contains("-")) clean.substringAfter("-") else ""
        val nums = corePart.split(".").map { seg ->
            seg.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
        return ParsedSemVer(nums, prePart)
    }
}
