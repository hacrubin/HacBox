package com.hacrubin.hacbox.service

import android.app.Activity
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.hacrubin.hacbox.HacBoxApp
import com.hacrubin.hacbox.ui.i18n.resolveStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Transparent headless Activity strictly matching NekoBox's VpnRequestActivity:
 * invoked ONLY when starting VPN from the Quick Settings Tile before system VPN consent
 * has been granted. Shows only Android's system VPN consent dialog without ever opening MainActivity.
 */
class VpnRequestActivity : ComponentActivity() {

    private val requestVpnLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val app = application as HacBoxApp
        if (result.resultCode == Activity.RESULT_OK) {
            app.coreController.start(this)
        } else {
            CoroutineScope(Dispatchers.Main).launch {
                val lang = app.settingsRepository.current().language
                Toast.makeText(
                    this@VpnRequestActivity,
                    resolveStrings(lang).vpnPermissionDenied,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent == null) {
            (application as HacBoxApp).coreController.start(this)
            finish()
        } else {
            requestVpnLauncher.launch(prepareIntent)
        }
    }
}
