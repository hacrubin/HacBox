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
import java.net.URI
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

@Serializable
internal data class StaticApkAssetDto(
    val assetId: String = "",
    val name: String = "",
    val size: Long = 0L,
    val downloadUrl: String = "",
    val sha256: String = "",
)

@Serializable
internal data class StaticAndroidReleaseDto(
    val tag: String = "",
    val version: String = "",
    val versionCode: Int = 0,
    val name: String = "",
    val publishedAt: String = "",
    val prerelease: Boolean = false,
    val releaseNotes: String = "",
    val htmlUrl: String = "",
    val assets: List<StaticApkAssetDto> = emptyList(),
)

@Serializable
internal data class StaticUpdateFeedDto(
    val schemaVersion: Int = 0,
    val generatedAt: String = "",
    val repository: String = "",
    val android: StaticAndroidReleaseDto? = null,
)

/**
 * Open-source in-app updater backed by the static GitHub Pages update feed
 * with automatic fallback to public GitHub Releases REST API:
 * - Prefers `hacrubin.github.io/HacBox/updates/latest.json` (single CDN request, no API rate limit)
 * - Falls back to GitHub Releases REST API (`hacrubin/HacBox`) if the static feed is unavailable or invalid
 * - Selects the matching APK asset for the current device ABI
 * - Verifies SHA-256 checksums via feed manifest, GitHub asset digest, `release-meta.json`, or `SHA256SUMS.txt`
 * - Installs verified updates via Android FileProvider + PackageInstaller intent
 */
object UpdateManager {
    const val GITHUB_OWNER = "hacrubin"
    const val GITHUB_REPO = "HacBox"
    const val GITHUB_RELEASES_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"
    const val GITHUB_RELEASES_API_URL = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases?per_page=20"
    const val STATIC_UPDATE_FEED_URL = "https://$GITHUB_OWNER.github.io/$GITHUB_REPO/updates/latest.json"

    private const val STATIC_FEED_SCHEMA_VERSION = 1
    private const val CHECK_TIMEOUT_MS = 30_000L
    private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    internal fun decodeGitHubReleases(raw: String): List<GitHubReleaseDto> =
        json.decodeFromString(raw)

    internal fun isPrereleaseTag(raw: String): Boolean {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore("+")
        return clean.contains("-")
    }

    internal fun compareAppReleases(
        candidateVersion: String,
        candidateCode: Int,
        referenceVersion: String,
        referenceCode: Int,
    ): Int {
        if (candidateCode > 0 && referenceCode > 0 && candidateCode != referenceCode) {
            return candidateCode.compareTo(referenceCode)
        }
        return compareSemVer(candidateVersion, referenceVersion)
    }

    internal fun isStaticFeedStaleOrConflicting(
        candidate: AppReleaseInfo,
        knownRelease: AppReleaseInfo?,
        knownDownload: UpdateDownloadState?,
    ): Boolean {
        if (knownRelease != null && knownRelease.latestVersion.isNotBlank()) {
            val cmp = compareAppReleases(
                candidateVersion = candidate.latestVersion,
                candidateCode = candidate.versionCode,
                referenceVersion = knownRelease.latestVersion,
                referenceCode = knownRelease.versionCode,
            )
            if (cmp < 0) return true
        }
        if (knownDownload != null &&
            (knownDownload.phase == DownloadPhase.READY || knownDownload.phase == DownloadPhase.PAUSED) &&
            (knownDownload.targetVersionName.isNotBlank() || knownDownload.targetVersionCode > 0)
        ) {
            val cmp = compareAppReleases(
                candidateVersion = candidate.latestVersion,
                candidateCode = candidate.versionCode,
                referenceVersion = knownDownload.targetVersionName,
                referenceCode = knownDownload.targetVersionCode,
            )
            if (cmp < 0) return true
            if (cmp == 0 && knownDownload.asset != null && candidate.apk != null && candidate.apk != knownDownload.asset) {
                return true
            }
        }
        return false
    }

    internal fun isTrustedDownloadUrl(
        rawUrl: String,
        allowLoopbackFeedUrl: String? = null,
    ): Boolean {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.isBlank() ||
            rawPath.contains('\\') ||
            rawPath.contains("..") ||
            rawPath.contains("%2e", ignoreCase = true) ||
            rawPath.contains("%2f", ignoreCase = true) ||
            rawPath.contains("%5c", ignoreCase = true)
        ) {
            return false
        }
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        if (scheme == "https" &&
            host == "github.com" &&
            uri.port == -1 &&
            uri.userInfo == null
        ) {
            val expectedPrefix = "/$GITHUB_OWNER/$GITHUB_REPO/releases/download/".lowercase()
            return rawPath.lowercase().startsWith(expectedPrefix) && rawPath.length > expectedPrefix.length
        }
        // Only allow a matching loopback origin when unit tests explicitly override feedUrl.
        val testOrigin = allowLoopbackFeedUrl?.let { runCatching { URI(it.trim()) }.getOrNull() }
        if (testOrigin != null &&
            testOrigin.scheme.equals("http", ignoreCase = true) &&
            testOrigin.host == "127.0.0.1" &&
            testOrigin.port > 0
        ) {
            return scheme == "http" &&
                host == "127.0.0.1" &&
                uri.port == testOrigin.port &&
                uri.userInfo == null
        }
        return false
    }

    internal fun isTrustedHtmlUrl(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.host.equals("github.com", ignoreCase = true)) return false
        if (uri.port != -1 || uri.userInfo != null) return false
        val path = uri.rawPath.orEmpty().lowercase()
        val prefix = "/$GITHUB_OWNER/$GITHUB_REPO/releases".lowercase()
        return path == prefix || path.startsWith("$prefix/")
    }

    suspend fun checkForUpdates(
        proxyPort: Int? = null,
        apiUrl: String = GITHUB_RELEASES_API_URL,
        feedUrl: String? = if (apiUrl == GITHUB_RELEASES_API_URL) STATIC_UPDATE_FEED_URL else null,
        knownRelease: AppReleaseInfo? = null,
        knownDownload: UpdateDownloadState? = null,
        verifyAuthoritativeOnNoUpdate: Boolean = false,
        currentVersionName: String = "",
        currentVersionCode: Int = 0,
    ): Result<AppUpdateResult> = withContext(Dispatchers.IO) {
        try {
            val result = withTimeoutOrNull(CHECK_TIMEOUT_MS) {
                if (!feedUrl.isNullOrBlank()) {
                    val feedResult = try {
                        fetchFromStaticFeed(feedUrl, proxyPort)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    val feedApp = feedResult?.app
                    if (feedResult != null && feedApp != null) {
                        val staleOrConflicting = isStaticFeedStaleOrConflicting(
                            candidate = feedApp,
                            knownRelease = knownRelease,
                            knownDownload = knownDownload,
                        )
                        if (staleOrConflicting) {
                            // Verify suspected rollback/stale CDN manifest against GitHub Releases API.
                            // On API failure, abort so existing READY/PAUSED downloads and known results survive.
                            fetchRelease(apiUrl, proxyPort)
                        } else if (verifyAuthoritativeOnNoUpdate &&
                            currentVersionName.isNotBlank() &&
                            !isAppUpdateAvailable(feedApp, currentVersionName, currentVersionCode)
                        ) {
                            // Manual check saw no update in the CDN feed: confirm with GitHub API,
                            // but gracefully keep the verified CDN result if the API is rate-limited.
                            try {
                                fetchRelease(apiUrl, proxyPort)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                feedResult
                            }
                        } else {
                            feedResult
                        }
                    } else {
                        fetchRelease(apiUrl, proxyPort)
                    }
                } else {
                    fetchRelease(apiUrl, proxyPort)
                }
            } ?: error("检查更新超时，请稍后重试")
            Result.success(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    private suspend fun fetchFromStaticFeed(feedUrl: String, proxyPort: Int?): AppUpdateResult {
        val supportedAbis = runCatching { Build.SUPPORTED_ABIS.toList() }.getOrDefault(emptyList())
        val req = Request.Builder()
            .url(feedUrl)
            .header("Accept", "application/json")
            .header("User-Agent", "HacBox-Updater")
            .get()
            .build()
        return UpdateNetwork.executeFastGet(req, proxyPort) { text ->
            decodeStaticFeed(
                raw = text,
                supportedAbis = supportedAbis,
                allowLoopbackFeedUrl = feedUrl.takeIf { it != STATIC_UPDATE_FEED_URL },
            )
        }
    }

    internal fun decodeStaticFeed(
        raw: String,
        supportedAbis: List<String>,
        allowLoopbackFeedUrl: String? = null,
    ): AppUpdateResult {
        val feed = runCatching { json.decodeFromString<StaticUpdateFeedDto>(raw) }
            .getOrElse { error("更新清单格式无效") }
        check(feed.schemaVersion == STATIC_FEED_SCHEMA_VERSION) { "不支持的更新清单版本" }
        val android = feed.android ?: error("更新清单缺少 Android 发布信息")
        val tag = android.tag.trim()
        val version = android.version.trim().ifBlank { tag.removePrefix("v").removePrefix("V") }
        check(tag.isNotBlank() && version.isNotBlank()) { "更新清单缺少版本号" }
        check(!android.prerelease && !isPrereleaseTag(tag) && !isPrereleaseTag(version)) {
            "稳定更新通道不接受预发布版本"
        }

        val verifiedCandidates = android.assets.mapNotNull { asset ->
            val sha = normalizeSha256(asset.sha256)
            if (asset.name.isBlank() ||
                !asset.name.endsWith(".apk", ignoreCase = true) ||
                sha.isBlank() ||
                !isTrustedDownloadUrl(asset.downloadUrl, allowLoopbackFeedUrl)
            ) {
                return@mapNotNull null
            }
            GitHubAssetDto(
                id = asset.assetId.toLongOrNull() ?: 0L,
                name = asset.name.trim(),
                size = asset.size.coerceAtLeast(0L),
                browserDownloadUrl = asset.downloadUrl.trim(),
                digest = "sha256:$sha",
            )
        }
        val best = selectBestApkAsset(verifiedCandidates, supportedAbis)
            ?: error("更新清单缺少可验证的安装包")
        val bestRaw = android.assets.firstOrNull {
            it.name.trim().equals(best.name, ignoreCase = true) &&
                it.downloadUrl.trim() == best.browserDownloadUrl
        }
        val bestSha = extractSha256FromDigest(best.digest)
        check(bestSha.isNotEmpty()) { "更新清单缺少 SHA-256 校验信息" }

        val htmlUrl = android.htmlUrl.trim().takeIf { isTrustedHtmlUrl(it) } ?: GITHUB_RELEASES_URL
        return AppUpdateResult(
            checkedAt = Instant.now().toString(),
            app = AppReleaseInfo(
                latestTag = tag,
                latestVersion = version,
                versionCode = android.versionCode.coerceAtLeast(0),
                name = android.name.trim().ifBlank { tag },
                publishedAt = android.publishedAt.trim(),
                prerelease = android.prerelease,
                releaseNotes = android.releaseNotes,
                htmlUrl = htmlUrl,
                apk = ApkAssetInfo(
                    assetId = bestRaw?.assetId?.trim().orEmpty().ifBlank { best.id.toString() },
                    name = best.name,
                    size = best.size,
                    downloadUrl = best.browserDownloadUrl,
                    sha256 = bestSha,
                ),
            ),
        )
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
        val allowLoopback = apiUrl.takeIf { it != GITHUB_RELEASES_API_URL }
        val chosenRelease = selectAndroidRelease(releases.filterNot { it.draft }, allowLoopback)
            ?: return AppUpdateResult(checkedAt = Instant.now().toString())

        val supportedAbis = runCatching { Build.SUPPORTED_ABIS.toList() }.getOrDefault(emptyList())
        val trustedAssets = chosenRelease.assets.filter {
            isTrustedDownloadUrl(it.browserDownloadUrl, allowLoopback)
        }
        val apkDto = selectBestApkAsset(trustedAssets, supportedAbis)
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
            fetchMetadata(asset, proxyPort, allowLoopback) { text ->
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
            resolvedSha = fetchMetadata(shaAsset, proxyPort, allowLoopback) { text ->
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

        val safeHtmlUrl = chosenRelease.htmlUrl.trim().takeIf { isTrustedHtmlUrl(it) } ?: GITHUB_RELEASES_URL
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
                htmlUrl = safeHtmlUrl,
                apk = apkInfo,
            ),
        )
    }

    private suspend fun <T : Any> fetchMetadata(
        asset: GitHubAssetDto,
        proxyPort: Int?,
        allowLoopbackOriginUrl: String? = null,
        decode: (String) -> T,
    ): T {
        check(asset.browserDownloadUrl.isNotBlank()) { "${asset.name} 缺少下载地址" }
        check(isTrustedDownloadUrl(asset.browserDownloadUrl, allowLoopbackOriginUrl)) {
            "${asset.name} 下载地址不受信任"
        }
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

    internal fun selectAndroidRelease(
        releases: List<GitHubReleaseDto>,
        allowLoopbackOriginUrl: String? = null,
    ): GitHubReleaseDto? {
        val withApk = releases.filter { r ->
            !r.draft &&
                !r.prerelease &&
                !isPrereleaseTag(r.tagName) &&
                r.assets.any {
                    it.name.endsWith(".apk", ignoreCase = true) &&
                        isTrustedDownloadUrl(it.browserDownloadUrl, allowLoopbackOriginUrl)
                }
        }
        return withApk.sortedWith(
            Comparator { a, b ->
                val verCmp = compareSemVer(b.tagName, a.tagName)
                if (verCmp != 0) verCmp else b.publishedAt.compareTo(a.publishedAt)
            },
        ).firstOrNull()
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
