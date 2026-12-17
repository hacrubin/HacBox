package com.hacrubin.hacbox.service

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.hacrubin.hacbox.HacBoxApp

/**
 * Non-exported main-process IPC endpoint queried by `:dashboard` ([com.hacrubin.hacbox.ui.screens.SingBoxDashboardActivity])
 * to fetch the authoritative runtime controller snapshot (state, live port, live secret, run epoch).
 *
 * Using a non-exported [ContentProvider] guarantees that even when Android recreates `:dashboard`
 * after the main process was killed in background, the system wakes the main process cleanly and
 * returns fresh state instead of relying on stale launch Intent extras or dynamic broadcast receivers.
 */
class DashboardRuntimeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val app = context?.applicationContext as? HacBoxApp ?: return null
        return when (method) {
            METHOD_GET_RUNTIME_SNAPSHOT -> app.queryDashboardRuntimeBundle()
            else -> null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        internal const val METHOD_GET_RUNTIME_SNAPSHOT = "get_runtime_snapshot"

        internal fun authorityUri(context: Context): Uri =
            Uri.parse("content://${context.packageName}.dashboard.runtime")
    }
}
