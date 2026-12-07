package com.hacrubin.hacbox.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.MainActivity
import com.hacrubin.hacbox.R
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.repo.DownloadPhase
import com.hacrubin.hacbox.ui.i18n.HacBoxStrings
import com.hacrubin.hacbox.ui.i18n.StringsZhCn
import com.hacrubin.hacbox.ui.i18n.resolveStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Foreground service driving resumable APK downloads independently of the Compose screen lifecycle.
 */
class UpdateDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = Mutex()
    private var transfer: Job? = null
    private var transferStartId = 0
    private val app: HacBoxApp
        get() = application as HacBoxApp
    private var strings: HacBoxStrings = StringsZhCn

    @OptIn(FlowPreview::class)
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "HacBox updates", NotificationManager.IMPORTANCE_LOW),
        )
        scope.launch {
            combine(app.updates.state, app.updates.speed) { _, _ -> Unit }
                .sample(1000L)
                .collect {
                    if (app.updates.state.value.download.active) {
                        notifyState()
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService invocation must promote immediately before disk/network work.
        promote()
        scope.launch {
            commands.withLock {
                if (intent?.action == ACTION_PAUSE) {
                    app.updates.pause()
                    transfer?.cancelAndJoin()
                    stopForeground(STOP_FOREGROUND_DETACH)
                    notifyState()
                    stopSelfResult(startId)
                    return@withLock
                }
                transferStartId = startId
                if (transfer?.isActive == true) return@withLock

                val settings = app.settingsRepository.current()
                strings = resolveStrings(settings.language)
                promote()
                transfer = scope.launch {
                    try {
                        val proxyPort = settings.mixedPort
                            .coerceIn(1024, 65535)
                            .takeIf { app.coreController.coreState.value == CoreState.RUNNING }
                        app.updates.transfer(proxyPort)
                    } catch (_: CancellationException) {
                        app.updates.pause()
                    } catch (error: Exception) {
                        app.updates.fail(error.message ?: "下载失败，可继续下载")
                    } finally {
                        stopForeground(STOP_FOREGROUND_DETACH)
                        notifyState()
                        stopSelfResult(transferStartId)
                    }
                }
            }
        }
        return START_REDELIVER_INTENT
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        app.updates.pause()
        transfer?.cancel()
        stopForeground(STOP_FOREGROUND_DETACH)
        notifyState()
        stopSelf()
    }

    override fun onDestroy() {
        if (app.updates.state.value.download.active) {
            app.updates.pause()
        }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promote() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(ID, buildNotification())
        }
    }

    private fun notifyState() {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val download = app.updates.state.value.download
        val openIntent = PendingIntent.getActivity(
            this,
            40,
            Intent(this, MainActivity::class.java)
                .putExtra("open_updates", true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = when (download.phase) {
            DownloadPhase.DOWNLOADING -> {
                val routeLabel = if (download.viaProxy) strings.updateViaProxy else strings.updateViaDirect
                "${FormatUtils.formatBytes(download.bytes)} / ${FormatUtils.formatBytes(download.total)} · ${FormatUtils.formatSpeed(app.updates.speed.value)} · $routeLabel"
            }
            DownloadPhase.VERIFYING -> strings.updateVerifying
            DownloadPhase.READY -> if (download.testDownload) strings.updateTestReady else strings.updateReady
            DownloadPhase.PAUSED -> "${strings.updatePaused} · ${FormatUtils.formatBytes(download.bytes)} / ${FormatUtils.formatBytes(download.total)}"
            DownloadPhase.FAILED -> download.error ?: strings.updateRetry
            else -> strings.downloadingUpdate
        }

        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_qs_tile)
            .setContentTitle(strings.updateCenterTitle)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(download.active)
            .setAutoCancel(!download.active)
            .apply {
                if (download.phase == DownloadPhase.DOWNLOADING || download.phase == DownloadPhase.VERIFYING) {
                    val percent = if (download.total > 0L) (download.bytes * 100 / download.total).toInt() else 0
                    val indeterminate = download.total <= 0L || download.phase == DownloadPhase.VERIFYING
                    setProgress(100, percent, indeterminate)
                }
                when (download.phase) {
                    DownloadPhase.DOWNLOADING -> {
                        addAction(0, strings.updatePause, serviceActionIntent(ACTION_PAUSE, 41))
                    }
                    DownloadPhase.PAUSED, DownloadPhase.FAILED -> {
                        addAction(0, strings.updateResume, serviceActionIntent(ACTION_RESUME, 42))
                    }
                    DownloadPhase.READY -> {
                        val readyLabel = if (download.testDownload) {
                            strings.updateTestReady
                        } else {
                            strings.installDownloadedBtn
                        }
                        addAction(0, readyLabel, openIntent)
                    }
                    else -> Unit
                }
            }
            .build()
    }

    private fun serviceActionIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getForegroundService(
            this,
            requestCode,
            Intent(this, UpdateDownloadService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    companion object {
        const val ACTION_RESUME = "com.hacrubin.hacbox.UPDATE_RESUME"
        const val ACTION_PAUSE = "com.hacrubin.hacbox.UPDATE_PAUSE"
        private const val CHANNEL = "hacbox_updates"
        private const val ID = 2002

        fun resume(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, UpdateDownloadService::class.java).setAction(ACTION_RESUME),
            )
        }

        fun pause(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, UpdateDownloadService::class.java).setAction(ACTION_PAUSE),
            )
        }
    }
}
