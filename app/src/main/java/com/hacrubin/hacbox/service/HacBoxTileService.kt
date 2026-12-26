package com.hacrubin.hacbox.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ServiceMode
import com.hacrubin.hacbox.ui.components.neutralizeRegionFlagsForDisplay
import com.hacrubin.hacbox.ui.i18n.resolveStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Quick Settings Tile strictly aligned with NekoBoxForAndroid's TileService:
 * - Single tap toggles VPN/Core directly in place without ever opening MainActivity.
 * - Only if system VPN permission has never been granted yet does it launch headless transparent
 *   VpnRequestActivity for the Android consent dialog.
 * - Long press opens MainActivity via AndroidManifest QS_TILE_PREFERENCES intent filter.
 * - Live StateFlow collection updates tile active/inactive visual state & active node name immediately.
 */
class HacBoxTileService : TileService() {

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listenJob: Job? = null

    @Volatile
    private var cachedSelectedName: String = ""

    companion object {
        fun requestTileRefresh(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, HacBoxTileService::class.java))
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        val app = application as HacBoxApp
        listenJob?.cancel()
        listenJob = tileScope.launch {
            combine(
                app.coreController.coreState,
                app.coreController.activeProfileName,
                app.settingsRepository.settingsFlow,
            ) { state, activeName, settings ->
                Triple(state, activeName, settings)
            }.collect { (state, activeName, settings) ->
                val strings = resolveStrings(settings.language)
                val resolvedName = if (settings.outboundMode == OutboundMode.DIRECT) {
                    strings.modeDirect
                } else {
                    activeName.ifBlank {
                        val selected = if (settings.selectedProfileId > 0L) {
                            app.repository.getProfile(settings.selectedProfileId)?.name.orEmpty()
                        } else {
                            ""
                        }
                        cachedSelectedName = selected
                        selected
                    }
                }
                renderTile(
                    state = state,
                    nodeName = resolvedName,
                    connectingLabel = strings.statusConnecting,
                    connectedLabel = strings.statusConnected,
                    standbyLabel = strings.statusStandby,
                )
            }
        }
    }

    override fun onStopListening() {
        listenJob?.cancel()
        listenJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        listenJob?.cancel()
        tileScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { toggle() }
        } else {
            toggle()
        }
    }

    private fun toggle() {
        val app = application as HacBoxApp
        val state = app.coreController.coreState.value
        if (state == CoreState.RUNNING || state == CoreState.STARTING) {
            renderTile(
                state = CoreState.STOPPING,
                nodeName = "",
                connectingLabel = "",
                connectedLabel = "",
                standbyLabel = "",
            )
            app.coreController.stop(this)
            return
        }

        if (state != CoreState.STOPPED) return

        tileScope.launch {
            val settings = app.settingsRepository.current()
            val strings = resolveStrings(settings.language)
            val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
            val selectedProfile = if (!isDirectMode && settings.selectedProfileId > 0L) {
                app.repository.getProfile(settings.selectedProfileId)
            } else {
                null
            }
            if (!isDirectMode && selectedProfile == null) {
                Toast.makeText(this@HacBoxTileService, strings.noNodeSelectedHint, Toast.LENGTH_SHORT).show()
                renderTile(
                    state = CoreState.STOPPED,
                    nodeName = "",
                    connectingLabel = strings.statusConnecting,
                    connectedLabel = strings.statusConnected,
                    standbyLabel = strings.statusStandby,
                )
                return@launch
            }
            if (settings.serviceMode == ServiceMode.VPN && VpnService.prepare(this@HacBoxTileService) != null) {
                launchHeadlessVpnPermissionRequest()
                return@launch
            }
            val tileTitle = if (isDirectMode) strings.modeDirect else selectedProfile!!.name
            cachedSelectedName = tileTitle
            renderTile(
                state = CoreState.STARTING,
                nodeName = tileTitle,
                connectingLabel = strings.statusConnecting,
                connectedLabel = strings.statusConnected,
                standbyLabel = strings.statusStandby,
            )
            app.coreController.start(this@HacBoxTileService)
        }
    }

    private fun renderTile(
        state: CoreState,
        nodeName: String,
        connectingLabel: String,
        connectedLabel: String,
        standbyLabel: String,
    ) {
        val tile = qsTile ?: return
        val safeName = neutralizeRegionFlagsForDisplay(nodeName)
        when (state) {
            CoreState.RUNNING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = safeName.ifBlank { "HacBox" }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = connectedLabel.ifBlank { "HacBox" }
                }
            }
            CoreState.STARTING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = safeName.ifBlank { "HacBox" }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = connectingLabel.ifBlank { "HacBox" }
                }
            }
            CoreState.STOPPING -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.label = "HacBox"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = ""
                }
            }
            CoreState.STOPPED -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "HacBox"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = standbyLabel
                }
            }
        }
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    private fun launchHeadlessVpnPermissionRequest() {
        val intent = Intent(this, VpnRequestActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                2002,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        } else {
            startActivityAndCollapse(intent)
        }
    }
}
