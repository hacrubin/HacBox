package com.hacrubin.hacbox.data.repo

import android.content.Context
import android.util.AtomicFile
import com.hacrubin.hacbox.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Serializable
enum class DownloadPhase {
    IDLE,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    READY,
    FAILED,
}

@Serializable
data class UpdateDownloadState(
    val phase: DownloadPhase = DownloadPhase.IDLE,
    val asset: ApkAssetInfo? = null,
    val bytes: Long = 0L,
    val total: Long = 0L,
    val validator: String = "",
    val viaProxy: Boolean = false,
    val error: String? = null,
    val targetVersionName: String = "",
    val targetVersionCode: Int = 0,
    val testDownload: Boolean = false,
    val readyFileName: String = "",
) {
    val active: Boolean
        get() = phase == DownloadPhase.DOWNLOADING || phase == DownloadPhase.VERIFYING
}

@Serializable
data class PersistedUpdateState(
    val checkedAt: Long = 0L,
    val result: AppUpdateResult? = null,
    val download: UpdateDownloadState = UpdateDownloadState(),
)

fun isAppUpdateAvailable(
    info: AppReleaseInfo?,
    versionName: String,
    versionCode: Int,
): Boolean {
    if (info == null) return false
    return if (info.versionCode > 0 && info.versionCode != versionCode) {
        info.versionCode > versionCode
    } else {
        UpdateManager.isNewerVersion(info.latestVersion, versionName)
    }
}

enum class AutoCheckTrigger {
    STARTUP,
    FOREGROUND,
    PROXY_CONNECTED,
}

internal data class AutoCheckDecision(
    val shouldStart: Boolean = false,
    val queueProxyRetry: Boolean = false,
)

/**
 * Process-wide owner for update metadata and resumable APK download state.
 * Observing or opening the update page never triggers implicit network calls.
 */
class UpdateCoordinator internal constructor(
    private val dir: File,
    private val checkerWithContext: suspend (Int?, PersistedUpdateState, Boolean) -> Result<AppUpdateResult>,
    private val nowMs: () -> Long,
) {
    internal constructor(
        dir: File,
        checker: suspend (Int?) -> Result<AppUpdateResult>,
        nowMs: () -> Long,
    ) : this(
        dir = dir,
        checkerWithContext = { port, _, _ -> checker(port) },
        nowMs = nowMs,
    )

    constructor(context: Context) : this(
        dir = File(context.filesDir, "updates").apply { mkdirs() },
        checkerWithContext = { port, snapshot, silent ->
            UpdateManager.checkForUpdates(
                proxyPort = port,
                knownRelease = snapshot.result?.app,
                knownDownload = snapshot.download,
                verifyAuthoritativeOnNoUpdate = !silent,
                currentVersionName = BuildConfig.VERSION_NAME,
                currentVersionCode = BuildConfig.VERSION_CODE,
            )
        },
        nowMs = System::currentTimeMillis,
    )

    val partialFile = File(dir, "pending.apk.part")

    private val disk = AtomicFile(File(dir, "state.json"))
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<PersistedUpdateState> = _state.asStateFlow()

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _speed = MutableStateFlow(0L)
    val speed: StateFlow<Long> = _speed.asStateFlow()

    val directDownloadBytes = AtomicLong(0L)

    @Volatile
    private var activeCall: Call? = null
    private var lastDiskWrite = 0L
    private var lastAutoAttemptAtMs = 0L
    private var lastAutoFailed = false
    private var lastProxyRetryAtMs = 0L
    private var proxyRetryUsedSinceLastSuccess = false
    private var activeCheckUsedProxy = false
    private var activeCheckJob: Job? = null
    private var checkSeq = 0L
    private var pendingProxyRetry: (suspend () -> Int?)? = null
    private val activeCheckSilent = AtomicBoolean(false)
    private val installing = AtomicBoolean(false)

    private val isTransferOrInstallBusy: Boolean
        get() = _state.value.download.active || installing.get()

    fun setInstalling(active: Boolean) {
        installing.set(active)
    }

    val hasUpdate: Boolean
        get() = isAppUpdateAvailable(
            info = state.value.result?.app,
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
        )

    /**
     * Resolves the verified APK file for [download] using its version/SHA-unique filename.
     */
    fun readyFileFor(download: UpdateDownloadState): File? {
        if (download.phase != DownloadPhase.READY) return null
        if (!(download.testDownload && BuildConfig.DEBUG) && download.asset?.sha256.isNullOrBlank()) {
            return null
        }
        val name = download.readyFileName.trim()
        if (name.isEmpty() || !isSafeSingleFileName(name)) return null
        return File(dir, name).takeIf { it.isFile }
    }

    private fun cleanupStaleApkFiles(keepFileName: String? = null) {
        dir.listFiles()?.forEach { file ->
            if (file.isFile &&
                file.name.endsWith(".apk", ignoreCase = true) &&
                file.name != keepFileName
            ) {
                file.delete()
            }
        }
    }

    private fun loadState(): PersistedUpdateState = runCatching {
        val raw = disk.openRead().bufferedReader().use { it.readText() }
        val stored = json.decodeFromString<PersistedUpdateState>(raw)
        val download = stored.download
        val alreadyInstalled = isDownloadAlreadyInstalled(
            download = download,
            currentVersionName = BuildConfig.VERSION_NAME,
            currentVersionCode = BuildConfig.VERSION_CODE,
        )
        val resolvedReady = readyFileFor(download)
        when {
            (download.testDownload && !BuildConfig.DEBUG) || alreadyInstalled -> {
                partialFile.delete()
                cleanupStaleApkFiles()
                stored.copy(download = UpdateDownloadState())
            }
            download.active -> stored.copy(
                download = download.copy(
                    phase = DownloadPhase.PAUSED,
                    bytes = partialFile.takeIf { it.isFile }?.length() ?: 0L,
                ),
            )
            download.phase == DownloadPhase.READY && resolvedReady == null -> {
                cleanupStaleApkFiles()
                stored.copy(download = UpdateDownloadState())
            }
            download.phase == DownloadPhase.READY && resolvedReady != null -> {
                cleanupStaleApkFiles(keepFileName = resolvedReady.name)
                stored
            }
            else -> stored
        }
    }.getOrDefault(PersistedUpdateState())

    private fun change(
        persist: Boolean = true,
        transform: (PersistedUpdateState) -> PersistedUpdateState,
    ) = synchronized(lock) {
        val next = transform(_state.value)
        _state.value = next
        if (persist) {
            var output: FileOutputStream? = null
            try {
                output = disk.startWrite()
                output.write(json.encodeToString(next).toByteArray())
                disk.finishWrite(output)
                lastDiskWrite = System.currentTimeMillis()
            } catch (_: Exception) {
                if (output != null) {
                    disk.failWrite(output)
                }
                _error.value = "无法保存更新状态，请检查存储空间"
            }
        }
    }

    fun checkOnStartupIfDue(proxyPort: Int?) {
        checkAutoIfDue(proxyPort = proxyPort, trigger = AutoCheckTrigger.STARTUP)
    }

    fun clearPendingAutoRetries() {
        synchronized(lock) {
            pendingProxyRetry = null
        }
    }

    fun checkAutoIfDue(
        proxyPort: Int?,
        trigger: AutoCheckTrigger,
        canAutoCheck: suspend () -> Boolean = { true },
        resolveProxyPort: (suspend () -> Int?)? = null,
    ) {
        val now = nowMs()
        val effectiveResolver: suspend () -> Int? = resolveProxyPort ?: {
            if (canAutoCheck()) proxyPort else null
        }
        val launchedSeq: Long? = synchronized(lock) {
            val current = _state.value
            val evaluated = evaluateAutoCheck(
                trigger = trigger,
                proxyPort = proxyPort,
                nowMs = now,
                lastSuccessAtMs = current.checkedAt,
                lastAutoAttemptAtMs = lastAutoAttemptAtMs,
                lastAutoFailed = lastAutoFailed,
                lastProxyRetryAtMs = lastProxyRetryAtMs,
                proxyRetryUsedSinceLastSuccess = proxyRetryUsedSinceLastSuccess,
                checking = _checking.value,
                activeCheckUsedProxy = activeCheckUsedProxy,
                downloadActive = isTransferOrInstallBusy,
            )
            if (evaluated.queueProxyRetry && proxyPort != null) {
                pendingProxyRetry = effectiveResolver
                null
            } else if (evaluated.shouldStart) {
                lastAutoAttemptAtMs = now
                if (trigger == AutoCheckTrigger.PROXY_CONNECTED) {
                    lastProxyRetryAtMs = now
                    proxyRetryUsedSinceLastSuccess = true
                }
                pendingProxyRetry = null
                _checking.value = true
                activeCheckUsedProxy = proxyPort != null
                activeCheckSilent.set(true)
                ++checkSeq
            } else {
                null
            }
        }
        if (launchedSeq != null) {
            launchCheck(seq = launchedSeq, proxyPort = proxyPort, initialSilent = true)
        }
    }

    fun check(proxyPort: Int?, silent: Boolean = false) {
        val launchedSeq: Long? = synchronized(lock) {
            if (isTransferOrInstallBusy) return
            if (_checking.value) {
                if (!silent) {
                    activeCheckSilent.set(false)
                    _error.value = null
                }
                null
            } else {
                _checking.value = true
                activeCheckUsedProxy = proxyPort != null
                activeCheckSilent.set(silent)
                if (!silent) {
                    _error.value = null
                }
                ++checkSeq
            }
        }
        if (launchedSeq != null) {
            launchCheck(seq = launchedSeq, proxyPort = proxyPort, initialSilent = silent)
        }
    }

    private fun launchCheck(seq: Long, proxyPort: Int?, initialSilent: Boolean) {
        val snapshotAtStart = _state.value
        val job = scope.launch {
            var followUpResolver: (suspend () -> Int?)? = null
            try {
                val result = checkerWithContext(proxyPort, snapshotAtStart, initialSilent)
                val stale = synchronized(lock) { seq != checkSeq || isTransferOrInstallBusy }
                if (stale) return@launch
                result.fold(
                    onSuccess = { updateResult ->
                        val hasNewUpdate = isAppUpdateAvailable(
                            info = updateResult.app,
                            versionName = BuildConfig.VERSION_NAME,
                            versionCode = BuildConfig.VERSION_CODE,
                        )
                        if (!activeCheckSilent.get() && hasNewUpdate && updateResult.app?.apk?.sha256?.isBlank() == true) {
                            _error.value = "此版本缺少 SHA-256 校验信息，请前往官方发布页手动下载"
                        } else {
                            _error.value = null
                        }
                        change { current ->
                            if (seq != checkSeq || current.download.active || installing.get()) {
                                return@change current
                            }
                            val resetDownload = shouldResetStaleDownload(
                                download = current.download,
                                latestApk = updateResult.app?.apk,
                                currentVersionName = BuildConfig.VERSION_NAME,
                                currentVersionCode = BuildConfig.VERSION_CODE,
                            )
                            if (resetDownload) {
                                partialFile.delete()
                                cleanupStaleApkFiles()
                            }
                            lastAutoFailed = false
                            proxyRetryUsedSinceLastSuccess = false
                            pendingProxyRetry = null
                            current.copy(
                                result = updateResult,
                                checkedAt = nowMs(),
                                download = if (resetDownload) UpdateDownloadState() else current.download,
                            )
                        }
                    },
                    onFailure = { err ->
                        val failedAt = nowMs()
                        synchronized(lock) {
                            if (seq != checkSeq) return@synchronized
                            lastAutoFailed = true
                            if (proxyPort != null) {
                                lastProxyRetryAtMs = failedAt
                            } else {
                                // A fresh unproxied failure opens a new proxy-connected retry slot.
                                proxyRetryUsedSinceLastSuccess = false
                                if (!isTransferOrInstallBusy) {
                                    followUpResolver = pendingProxyRetry
                                    pendingProxyRetry = null
                                }
                            }
                        }
                        if (!activeCheckSilent.get()) {
                            _error.value = err.message ?: "检查更新失败"
                        }
                    },
                )
            } finally {
                synchronized(lock) {
                    if (seq == checkSeq) {
                        activeCheckSilent.set(false)
                        activeCheckUsedProxy = false
                        activeCheckJob = null
                        _checking.value = false
                    }
                }
            }
            val resolver = followUpResolver
            if (resolver != null) {
                // Re-resolve live proxy state & auto-check preference so a disconnect or switch to DIRECT aborts cleanly.
                val livePort = runCatching { resolver() }.getOrNull()
                if (livePort != null) {
                    checkAutoIfDue(
                        proxyPort = livePort,
                        trigger = AutoCheckTrigger.PROXY_CONNECTED,
                        resolveProxyPort = resolver,
                    )
                }
            }
        }
        synchronized(lock) {
            if (seq == checkSeq && _checking.value) {
                activeCheckJob = job
            }
        }
    }

    fun prepare(
        asset: ApkAssetInfo,
        testDownload: Boolean = false,
    ) {
        check((testDownload && BuildConfig.DEBUG) || asset.sha256.isNotBlank()) {
            "此版本缺少 SHA-256 校验信息，请前往官方发布页手动下载"
        }
        synchronized(lock) {
            if (_checking.value) {
                if (activeCheckSilent.get()) {
                    // User-initiated download always preempts an in-flight silent background check.
                    checkSeq++
                    activeCheckJob?.cancel()
                    activeCheckJob = null
                    activeCheckSilent.set(false)
                    activeCheckUsedProxy = false
                    pendingProxyRetry = null
                    _checking.value = false
                } else {
                    error("正在检查更新")
                }
            }
            check(!isTransferOrInstallBusy) { "更新包正在下载" }
        }
        val old = state.value.download
        val needsReset = old.asset != asset ||
            old.phase == DownloadPhase.IDLE ||
            (testDownload && old.phase == DownloadPhase.READY)
        if (needsReset) {
            partialFile.delete()
            cleanupStaleApkFiles()
            val release = state.value.result?.app?.takeIf { it.apk == asset }
            change {
                it.copy(
                    download = UpdateDownloadState(
                        phase = DownloadPhase.PAUSED,
                        asset = asset,
                        total = asset.size,
                        targetVersionName = release?.latestVersion.orEmpty(),
                        targetVersionCode = release?.versionCode ?: 0,
                        testDownload = testDownload && BuildConfig.DEBUG,
                        readyFileName = "",
                    ),
                )
            }
        }
        _error.value = null
    }

    fun pause() {
        _speed.value = 0L
        change { current ->
            if (current.download.active) {
                current.copy(
                    download = current.download.copy(
                        phase = DownloadPhase.PAUSED,
                        bytes = partialFile.takeIf { it.isFile }?.length() ?: current.download.bytes,
                    ),
                )
            } else {
                current
            }
        }
        activeCall?.cancel()
    }

    fun fail(message: String) {
        _speed.value = 0L
        change {
            it.copy(
                download = it.download.copy(
                    phase = DownloadPhase.FAILED,
                    error = message,
                ),
            )
        }
    }

    suspend fun transfer(proxyPort: Int?) {
        if (state.value.download.phase == DownloadPhase.READY) {
            return
        }
        val asset = state.value.download.asset ?: error("没有可下载的更新包")
        check(asset.downloadUrl.isNotBlank()) { "缺少安装包下载地址，请重新检查更新" }
        check((state.value.download.testDownload && BuildConfig.DEBUG) || asset.sha256.isNotBlank()) {
            "此版本缺少 SHA-256 校验信息，请前往官方发布页手动下载"
        }

        change {
            it.copy(
                download = it.download.copy(
                    phase = DownloadPhase.DOWNLOADING,
                    error = null,
                ),
            )
        }
        try {
            ResumableApkDownload().download(
                url = asset.downloadUrl,
                asset = asset,
                partial = partialFile,
                proxyPort = proxyPort,
                initialValidator = state.value.download.validator,
                onCall = { activeCall = it },
                onValidator = { validator ->
                    change { current ->
                        current.copy(download = current.download.copy(validator = validator))
                    }
                },
                onProgress = { progress ->
                    _speed.value = progress.speed
                    val shouldPersist = System.currentTimeMillis() - lastDiskWrite >= 1000L
                    change(persist = shouldPersist) { current ->
                        if (current.download.phase != DownloadPhase.DOWNLOADING) {
                            throw CancellationException("Download paused")
                        }
                        current.copy(
                            download = current.download.copy(
                                bytes = progress.bytes,
                                total = progress.total,
                                viaProxy = progress.viaProxy,
                            ),
                        )
                    }
                },
                onDirectBytes = { directDownloadBytes.addAndGet(it) },
            )
            currentCoroutineContext().ensureActive()
            change { current ->
                if (current.download.phase != DownloadPhase.DOWNLOADING) {
                    throw CancellationException("Download paused")
                }
                current.copy(download = current.download.copy(phase = DownloadPhase.VERIFYING))
            }
            val computedSha = ResumableApkDownload.sha256(partialFile)
            if (asset.sha256.isNotBlank()) {
                check(computedSha.equals(asset.sha256, ignoreCase = true)) {
                    partialFile.delete()
                    "安装包校验失败，请重新下载"
                }
            }
            currentCoroutineContext().ensureActive()
            val snapshot = state.value.download
            val targetFileName = buildReadyApkFileName(
                versionName = snapshot.targetVersionName,
                versionCode = snapshot.targetVersionCode,
                sha256 = asset.sha256.ifBlank { computedSha },
            )
            val targetReadyFile = File(dir, targetFileName)
            if (targetReadyFile.exists()) {
                targetReadyFile.delete()
            }
            check(partialFile.renameTo(targetReadyFile)) { "无法保存下载的更新包" }
            cleanupStaleApkFiles(keepFileName = targetFileName)
            change {
                it.copy(
                    download = it.download.copy(
                        phase = DownloadPhase.READY,
                        bytes = targetReadyFile.length(),
                        error = null,
                        readyFileName = targetFileName,
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            pause()
            throw cancelled
        } catch (error: Exception) {
            if (state.value.download.phase != DownloadPhase.PAUSED) {
                fail(error.message ?: "下载中断，可继续下载")
            }
        } finally {
            activeCall = null
            _speed.value = 0L
        }
    }

    companion object {
        internal const val AUTO_CHECK_SUCCESS_COOLDOWN_MS = 12L * 60L * 60L * 1000L
        internal const val AUTO_CHECK_FAILURE_RETRY_MS = 10L * 60L * 1000L
        internal const val PROXY_RETRY_MIN_INTERVAL_MS = 60L * 1000L
        private val SAFE_TOKEN_REGEX = Regex("[^A-Za-z0-9._-]+")

        internal fun evaluateAutoCheck(
            trigger: AutoCheckTrigger,
            proxyPort: Int?,
            nowMs: Long,
            lastSuccessAtMs: Long,
            lastAutoAttemptAtMs: Long,
            lastAutoFailed: Boolean,
            lastProxyRetryAtMs: Long,
            proxyRetryUsedSinceLastSuccess: Boolean,
            checking: Boolean,
            activeCheckUsedProxy: Boolean,
            downloadActive: Boolean,
        ): AutoCheckDecision {
            if (downloadActive) return AutoCheckDecision()
            if (lastSuccessAtMs > 0L &&
                nowMs >= lastSuccessAtMs &&
                nowMs - lastSuccessAtMs < AUTO_CHECK_SUCCESS_COOLDOWN_MS
            ) {
                return AutoCheckDecision()
            }
            val proxyCooling = lastProxyRetryAtMs > 0L &&
                nowMs >= lastProxyRetryAtMs &&
                nowMs - lastProxyRetryAtMs < PROXY_RETRY_MIN_INTERVAL_MS
            if (checking) {
                val canQueueProxy = trigger == AutoCheckTrigger.PROXY_CONNECTED &&
                    proxyPort != null &&
                    !activeCheckUsedProxy &&
                    !proxyRetryUsedSinceLastSuccess &&
                    !proxyCooling
                return AutoCheckDecision(shouldStart = false, queueProxyRetry = canQueueProxy)
            }
            return when (trigger) {
                AutoCheckTrigger.PROXY_CONNECTED -> {
                    val allowed = proxyPort != null &&
                        !proxyRetryUsedSinceLastSuccess &&
                        !proxyCooling
                    AutoCheckDecision(shouldStart = allowed)
                }
                AutoCheckTrigger.STARTUP,
                AutoCheckTrigger.FOREGROUND,
                -> {
                    val coolingAfterAttempt = lastAutoAttemptAtMs > 0L &&
                        nowMs >= lastAutoAttemptAtMs &&
                        nowMs - lastAutoAttemptAtMs < AUTO_CHECK_FAILURE_RETRY_MS
                    val allowed = !coolingAfterAttempt || (!lastAutoFailed && lastAutoAttemptAtMs <= 0L)
                    AutoCheckDecision(shouldStart = allowed)
                }
            }
        }

        /**
         * Builds a version- and content-unique APK filename so Android package installers
         * never hit stale FileProvider URI caches from a previously installed update.
         */
        fun buildReadyApkFileName(
            versionName: String,
            versionCode: Int,
            sha256: String,
        ): String {
            val cleanVer = versionName
                .trim()
                .removePrefix("v")
                .removePrefix("V")
                .replace(SAFE_TOKEN_REGEX, "_")
                .replace(Regex("\\.{2,}"), ".")
                .trim('_', '.')
                .take(24)
            val cleanSha = sha256
                .trim()
                .lowercase()
                .filter { it in '0'..'9' || it in 'a'..'f' }
                .take(8)
            val parts = buildList {
                add("HacBox")
                if (cleanVer.isNotEmpty()) add("v$cleanVer")
                if (versionCode > 0) add(versionCode.toString())
                if (cleanSha.isNotEmpty()) add(cleanSha)
            }
            return "${parts.joinToString("-")}.apk"
        }

        internal fun isSafeSingleFileName(name: String): Boolean =
            name.isNotEmpty() &&
                !name.contains('/') &&
                !name.contains('\\') &&
                !name.contains("..") &&
                name.endsWith(".apk", ignoreCase = true)

        internal fun isDownloadAlreadyInstalled(
            download: UpdateDownloadState,
            currentVersionName: String,
            currentVersionCode: Int,
        ): Boolean {
            if (download.testDownload) return false
            if (download.targetVersionCode <= 0 && download.targetVersionName.isBlank()) return false
            return !isAppUpdateAvailable(
                info = AppReleaseInfo(
                    latestVersion = download.targetVersionName,
                    versionCode = download.targetVersionCode,
                ),
                versionName = currentVersionName,
                versionCode = currentVersionCode,
            )
        }

        internal fun shouldResetStaleDownload(
            download: UpdateDownloadState,
            latestApk: ApkAssetInfo?,
            currentVersionName: String,
            currentVersionCode: Int,
        ): Boolean {
            if (download.active || download.phase == DownloadPhase.IDLE) return false
            if (isDownloadAlreadyInstalled(download, currentVersionName, currentVersionCode)) return true
            if (latestApk != null && download.asset != null && download.asset != latestApk) return true
            return false
        }
    }
}
