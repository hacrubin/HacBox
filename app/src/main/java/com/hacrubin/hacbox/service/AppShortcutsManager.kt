package com.hacrubin.hacbox.service

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.hacrubin.hacbox.MainActivity
import com.hacrubin.hacbox.R
import com.hacrubin.hacbox.data.model.AppLanguage
import com.hacrubin.hacbox.ui.i18n.resolveStrings

/**
 * Publishes and updates Android launcher App Shortcuts (long-press app icon & pinned home shortcuts).
 * The primary shortcut toggles the VPN/Core directly via headless [ShortcutActionActivity]
 * without opening [MainActivity], and dynamically reflects live active/standby state and app language.
 */
object AppShortcutsManager {
    const val SHORTCUT_TOGGLE_VPN = "toggle_vpn"
    const val SHORTCUT_SCAN_QR = "scan_qr"
    const val SHORTCUT_CONNECTIONS = "open_connections"

    @Volatile
    private var lastSyncedKey: Pair<Boolean, AppLanguage>? = null

    fun sync(context: Context, isActive: Boolean, language: AppLanguage) {
        val key = isActive to language
        if (lastSyncedKey == key) return
        val strings = resolveStrings(language)

        val toggleLabel = if (isActive) strings.shortcutStopProxy else strings.shortcutStartProxy
        val toggleIcon = if (isActive) R.drawable.ic_shortcut_disconnect else R.drawable.ic_shortcut_connect
        val toggleIntent = Intent(context, ShortcutActionActivity::class.java).apply {
            action = ShortcutActionActivity.ACTION_TOGGLE_VPN
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }

        val scanQrIntent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.ACTION_SHORTCUT_SCAN_QR
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

        val connectionsIntent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.ACTION_SHORTCUT_CONNECTIONS
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

        val shortcuts = listOf(
            ShortcutInfoCompat.Builder(context, SHORTCUT_TOGGLE_VPN)
                .setShortLabel(toggleLabel)
                .setLongLabel(toggleLabel)
                .setIcon(IconCompat.createWithResource(context, toggleIcon))
                .setIntent(toggleIntent)
                .setRank(0)
                .build(),
            ShortcutInfoCompat.Builder(context, SHORTCUT_SCAN_QR)
                .setShortLabel(strings.shortcutScanQr)
                .setLongLabel(strings.shortcutScanQr)
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_scan_qr))
                .setIntent(scanQrIntent)
                .setRank(1)
                .build(),
            ShortcutInfoCompat.Builder(context, SHORTCUT_CONNECTIONS)
                .setShortLabel(strings.shortcutConnections)
                .setLongLabel(strings.shortcutConnections)
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_connections))
                .setIntent(connectionsIntent)
                .setRank(2)
                .build(),
        )

        val ok = runCatching {
            ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
            ShortcutManagerCompat.updateShortcuts(context, shortcuts)
            true
        }.getOrDefault(false)
        if (ok) {
            lastSyncedKey = key
        }
    }
}
