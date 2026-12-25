package com.hacrubin.hacbox.service

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.result.ActivityResultLauncher
import androidx.core.content.ContextCompat

/**
 * Battery optimization exemption helper modeled after mainstream Android proxy clients
 * (sing-box-for-android + FlClash):
 * - Standard Android: checks PowerManager.isIgnoringBatteryOptimizations and launches
 *   ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS with ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
 *   and ACTION_APPLICATION_DETAILS_SETTINGS fallbacks.
 * - Xiaomi MIUI / HyperOS: PowerKeeper enforces its own "No restrictions" policy
 *   (MILLET_NO_RESTRICT_APP / HiddenAppsConfigActivity); prefers that policy when present
 *   and falls back to standard Android APIs on AOSP/non-PowerKeeper builds.
 * - Strictly user-initiated: never acquires WakeLocks, never schedules background timers,
 *   and never prompts unsolicited dialogs.
 */
object BatteryOptimizationHelper {

    internal const val ACTION_POWER_SAVE_WHITELIST_CHANGED =
        "android.os.action.POWER_SAVE_WHITELIST_CHANGED"
    internal const val MILLET_NO_RESTRICT_APP = "MILLET_NO_RESTRICT_APP"
    internal const val POWERKEEPER_PACKAGE = "com.miui.powerkeeper"
    internal const val POWERKEEPER_POLICY_ACTIVITY =
        "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

    internal fun isXiaomiDevice(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): Boolean {
        val m = manufacturer.trim()
        val b = brand.trim()
        return m.equals("xiaomi", ignoreCase = true) ||
            b.equals("xiaomi", ignoreCase = true) ||
            b.equals("redmi", ignoreCase = true) ||
            b.equals("poco", ignoreCase = true)
    }

    internal fun parseNoRestrictionPackages(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    internal fun resolveIgnoredState(
        xiaomiDevice: Boolean,
        xiaomiNoRestrictRaw: String?,
        packageName: String,
        powerManagerIgnored: Boolean,
    ): Boolean {
        if (xiaomiDevice && xiaomiNoRestrictRaw != null) {
            return packageName in parseNoRestrictionPackages(xiaomiNoRestrictRaw)
        }
        return powerManagerIgnored
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (!isSupported()) return true
        val appCtx = context.applicationContext
        val powerManagerIgnored = runCatching {
            appCtx.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(appCtx.packageName) == true
        }.getOrDefault(false)
        val xiaomi = isXiaomiDevice()
        val milletRaw = if (xiaomi) {
            runCatching {
                Settings.System.getString(appCtx.contentResolver, MILLET_NO_RESTRICT_APP)
            }.getOrNull()
        } else {
            null
        }
        return resolveIgnoredState(
            xiaomiDevice = xiaomi,
            xiaomiNoRestrictRaw = milletRaw,
            packageName = appCtx.packageName,
            powerManagerIgnored = powerManagerIgnored,
        )
    }

    internal enum class LaunchTarget {
        XIAOMI_POWERKEEPER,
        REQUEST_EXEMPTION_DIALOG,
        OPTIMIZATION_LIST,
        APP_DETAILS,
    }

    internal fun plannedLaunchOrder(
        xiaomiDevice: Boolean,
        currentlyIgnored: Boolean,
    ): List<LaunchTarget> = buildList {
        if (xiaomiDevice) {
            add(LaunchTarget.XIAOMI_POWERKEEPER)
        }
        if (!currentlyIgnored) {
            add(LaunchTarget.REQUEST_EXEMPTION_DIALOG)
        }
        add(LaunchTarget.OPTIMIZATION_LIST)
        add(LaunchTarget.APP_DETAILS)
    }

    @SuppressLint("BatteryLife")
    fun buildLaunchIntents(
        context: Context,
        currentlyIgnored: Boolean,
    ): List<Intent> {
        val pkg = context.packageName
        val pkgUri = Uri.parse("package:$pkg")
        val appLabel = runCatching {
            context.applicationInfo.loadLabel(context.packageManager).toString()
        }.getOrDefault("HacBox")

        return plannedLaunchOrder(
            xiaomiDevice = isXiaomiDevice(),
            currentlyIgnored = currentlyIgnored,
        ).map { target ->
            when (target) {
                LaunchTarget.XIAOMI_POWERKEEPER -> Intent()
                    .setComponent(ComponentName(POWERKEEPER_PACKAGE, POWERKEEPER_POLICY_ACTIVITY))
                    .putExtra("package_name", pkg)
                    .putExtra("package_label", appLabel)

                LaunchTarget.REQUEST_EXEMPTION_DIALOG -> Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    pkgUri,
                )

                LaunchTarget.OPTIMIZATION_LIST -> Intent(
                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                )

                LaunchTarget.APP_DETAILS -> Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    pkgUri,
                )
            }
        }
    }

    fun launchSettings(
        context: Context,
        launcher: ActivityResultLauncher<Intent>,
        currentlyIgnored: Boolean,
    ): Boolean {
        if (!isSupported()) return false
        for (intent in buildLaunchIntents(context, currentlyIgnored)) {
            val launched = try {
                launcher.launch(intent)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (launched) return true
        }
        return false
    }

    /**
     * Registers lightweight system listeners while SettingsScreen is visible so battery
     * exemption changes (e.g. from split-screen or OEM settings) refresh immediately.
     * Returns an idempotent dispose callback.
     */
    fun observeChanges(context: Context, onChanged: () -> Unit): () -> Unit {
        if (!isSupported()) return {}
        val appCtx = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                onChanged()
            }
        }
        val registeredReceiver = runCatching {
            ContextCompat.registerReceiver(
                appCtx,
                receiver,
                IntentFilter(ACTION_POWER_SAVE_WHITELIST_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            true
        }.getOrDefault(false)

        val xiaomiObserver: ContentObserver? = if (isXiaomiDevice()) {
            val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    onChanged()
                }
            }
            val registered = runCatching {
                appCtx.contentResolver.registerContentObserver(
                    Settings.System.getUriFor(MILLET_NO_RESTRICT_APP),
                    false,
                    obs,
                )
                true
            }.getOrDefault(false)
            if (registered) obs else null
        } else {
            null
        }

        return {
            if (registeredReceiver) {
                runCatching { appCtx.unregisterReceiver(receiver) }
            }
            if (xiaomiObserver != null) {
                runCatching { appCtx.contentResolver.unregisterContentObserver(xiaomiObserver) }
            }
        }
    }
}
