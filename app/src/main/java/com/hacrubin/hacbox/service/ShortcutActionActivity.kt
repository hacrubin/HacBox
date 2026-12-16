package com.hacrubin.hacbox.service

import android.app.Activity
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.data.model.CoreState
import com.hacrubin.hacbox.data.model.OutboundMode
import com.hacrubin.hacbox.data.model.ServiceMode
import com.hacrubin.hacbox.ui.i18n.resolveStrings
import kotlinx.coroutines.launch

/**
 * Headless translucent trampoline invoked by the launcher App Shortcut ("Start / Stop Proxy").
 * Toggles VPN/Core directly in place without opening [com.hacrubin.hacbox.MainActivity] or
 * appearing in Recents. Only displays Android's system VPN consent prompt when first needed.
 */
class ShortcutActionActivity : ComponentActivity() {

    companion object {
        const val ACTION_TOGGLE_VPN = "com.hacrubin.hacbox.ACTION_SHORTCUT_TOGGLE_VPN"
    }

    private val requestVpnLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val app = application as HacBoxApp
        lifecycleScope.launch {
            val strings = resolveStrings(app.settingsRepository.current().language)
            if (result.resultCode == Activity.RESULT_OK) {
                app.coreController.start(applicationContext)
                Toast.makeText(applicationContext, strings.shortcutProxyStarted, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(applicationContext, strings.vpnPermissionDenied, Toast.LENGTH_SHORT).show()
            }
            finishSilently()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action != ACTION_TOGGLE_VPN) {
            finishSilently()
            return
        }
        // Preserve in-flight VPN permission request across configuration changes.
        if (savedInstanceState != null) return

        val app = application as HacBoxApp
        val state = app.coreController.coreState.value
        lifecycleScope.launch {
            val settings = app.settingsRepository.current()
            val strings = resolveStrings(settings.language)

            when (state) {
                CoreState.RUNNING, CoreState.STARTING -> {
                    app.coreController.stop(applicationContext)
                    Toast.makeText(applicationContext, strings.shortcutProxyStopped, Toast.LENGTH_SHORT).show()
                    finishSilently()
                }
                CoreState.STOPPING -> {
                    finishSilently()
                }
                CoreState.STOPPED -> {
                    val isDirectMode = settings.outboundMode == OutboundMode.DIRECT
                    val selectedProfile = if (!isDirectMode && settings.selectedProfileId > 0L) {
                        app.repository.getProfile(settings.selectedProfileId)
                    } else {
                        null
                    }
                    if (!isDirectMode && selectedProfile == null) {
                        Toast.makeText(applicationContext, strings.noNodeSelectedHint, Toast.LENGTH_SHORT).show()
                        finishSilently()
                        return@launch
                    }
                    if (settings.serviceMode == ServiceMode.VPN) {
                        val prepareIntent = VpnService.prepare(this@ShortcutActionActivity)
                        if (prepareIntent != null) {
                            requestVpnLauncher.launch(prepareIntent)
                            return@launch
                        }
                    }
                    app.coreController.start(applicationContext)
                    Toast.makeText(applicationContext, strings.shortcutProxyStarted, Toast.LENGTH_SHORT).show()
                    finishSilently()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun finishSilently() {
        finish()
        overridePendingTransition(0, 0)
    }
}
