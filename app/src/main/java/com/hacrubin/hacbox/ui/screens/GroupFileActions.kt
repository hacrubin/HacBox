package com.hacrubin.hacbox.ui.screens

import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hacrubin.hacbox.data.db.ProxyGroupEntity
import com.hacrubin.hacbox.data.model.GroupFileExport
import com.hacrubin.hacbox.data.repo.GroupFileTooLarge
import com.hacrubin.hacbox.data.repo.HacBoxRepository
import com.hacrubin.hacbox.data.repo.InvalidGroupDependency
import com.hacrubin.hacbox.data.repo.InvalidGroupText
import com.hacrubin.hacbox.data.repo.PreparedGroupDocument
import com.hacrubin.hacbox.data.repo.groupDocumentName
import com.hacrubin.hacbox.data.repo.groupFileName
import com.hacrubin.hacbox.data.repo.readGroupDocument
import com.hacrubin.hacbox.ui.components.HacGlyph
import com.hacrubin.hacbox.ui.components.PrismMenuAction
import com.hacrubin.hacbox.ui.i18n.HacBoxStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
class GroupFileActions internal constructor(
    private val open: (Long) -> Unit,
    private val save: (ProxyGroupEntity, Boolean, Boolean) -> Unit,
) {
    internal fun importAction(
        strings: HacBoxStrings,
        group: ProxyGroupEntity? = null,
        importAsNewGroup: Boolean = group == null,
    ): PrismMenuAction {
        val importTargetId = if (importAsNewGroup) 0L else (group?.id ?: 0L)
        return PrismMenuAction(
            title = if (importAsNewGroup) strings.importLocalFile else strings.importFileToGroup,
            glyph = HacGlyph.Folder,
            onClick = { open(importTargetId) },
        )
    }

    internal fun exportSubActions(
        strings: HacBoxStrings,
        group: ProxyGroupEntity,
        includePolicies: Boolean = false,
    ): List<PrismMenuAction> = listOf(
        PrismMenuAction(strings.exportTxtFile, HacGlyph.Export) { save(group, false, false) },
        PrismMenuAction(strings.exportYamlFile, HacGlyph.Export) { save(group, true, includePolicies) },
    )

    internal fun menuItems(
        strings: HacBoxStrings,
        group: ProxyGroupEntity? = null,
        includePolicies: Boolean = false,
        importAsNewGroup: Boolean = group == null,
    ): List<PrismMenuAction> = buildList {
        add(importAction(strings, group, importAsNewGroup))
        if (group != null) {
            add(
                PrismMenuAction(
                    title = strings.exportMenuTitle,
                    glyph = HacGlyph.Export,
                    subActions = exportSubActions(strings, group, includePolicies),
                ),
            )
        }
    }
}

internal fun groupDocumentMimeTypes() = arrayOf(
    "text/plain", "application/x-yaml", "text/yaml", "application/json", "application/octet-stream", "*/*",
)

internal fun HacBoxStrings.groupFileFailure(error: Exception, fallback: String): String = when (error) {
    is GroupFileTooLarge -> groupFileTooLarge
    is InvalidGroupDependency -> groupFileDependency
    is InvalidGroupText -> groupFileInvalid
    else -> if (error.message == "unsupported routing condition for YAML export") groupYamlUnsupportedRule else fallback
}

// Keep the validated snapshot across activity recreation, never in saved instance state.
internal class PendingGroupExport : ViewModel() {
    private var preparing = false
    private var document: PreparedGroupDocument? = null

    suspend fun request(
        strings: HacBoxStrings,
        generate: suspend () -> GroupFileExport,
        launchPicker: () -> Unit,
    ): String? {
        if (preparing || document != null) return null
        preparing = true
        try {
            val prepared = withContext(Dispatchers.IO) { PreparedGroupDocument(generate()) }
            if (prepared.exported == 0) {
                return if (prepared.skipped == 0) strings.exportNoNodes else strings.groupFileExported(0, prepared.skipped)
            }
            document = prepared
            launchPicker()
            return null
        } catch (e: Exception) {
            discard()
            throw e
        } finally {
            preparing = false
        }
    }

    suspend fun save(
        strings: HacBoxStrings,
        onMissing: () -> Unit = {},
        write: (PreparedGroupDocument) -> Unit,
    ): String {
        val prepared = document
        document = null
        if (prepared == null) {
            withContext(Dispatchers.IO) { runCatching { onMissing() } }
            throw IllegalStateException("Pending export document unavailable")
        }
        try {
            withContext(Dispatchers.IO) { write(prepared) }
            return strings.groupFileExported(prepared.exported, prepared.skipped)
        } finally {
            prepared.clear()
        }
    }

    fun discard() {
        document?.clear()
        document = null
    }

    override fun onCleared() = discard()
}

@Composable
internal fun rememberGroupFileActions(
    repository: HacBoxRepository,
    policyMode: Boolean,
    strings: HacBoxStrings,
    snackbar: SnackbarHostState,
    onImported: (Long) -> Unit,
): GroupFileActions {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val pending = viewModel<PendingGroupExport>()
    val scope = rememberCoroutineScope()
    // The picker can recreate the activity. Persist the target only, never the document.
    var targetId by rememberSaveable { mutableLongStateOf(0L) }
    var withPolicies by rememberSaveable { mutableStateOf(false) }

    fun runFileOperation(failure: String, operation: suspend () -> String?) {
        scope.launch {
            val message = try {
                operation()
            } catch (e: CancellationException) {
                throw e
            } catch (_: ActivityNotFoundException) {
                strings.documentPickerUnavailable
            } catch (e: Exception) {
                strings.groupFileFailure(e, failure)
            }
            if (message != null) snackbar.showSnackbar(message)
        }
    }

    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val groupId = targetId
        val mode = if (withPolicies) "FULL_CONFIG" else "NODES_ONLY"
        runFileOperation(strings.groupImportFailed) {
            val imported = withContext(Dispatchers.IO) {
                val name = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
                    }
                }.getOrNull().orEmpty()
                val content = readGroupDocument(checkNotNull(resolver.openInputStream(uri)))
                repository.importRawFullConfig(groupDocumentName(name), content, mode, groupId).getOrThrow()
            }
            onImported(imported.groupId)
            strings.groupFileImported(imported.nodeCount, imported.groupCount, imported.ruleCount)
        }
    }

    fun export(uri: Uri?) {
        if (uri == null) {
            pending.discard()
            return
        }
        val querySize: () -> Long? = {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
                }
            } else {
                null
            }
        }
        val deleteEmpty: () -> Unit = { DocumentsContract.deleteDocument(resolver, uri) }
        runFileOperation(strings.groupExportFailed) {
            pending.save(
                strings,
                onMissing = {
                    if (runCatching { querySize() == 0L }.getOrDefault(false)) {
                        deleteEmpty()
                    }
                },
            ) { document ->
                document.writeTo(
                    size = querySize,
                    deleteEmpty = deleteEmpty,
                    open = { mode -> resolver.openOutputStream(uri, mode) },
                )
            }
        }
    }

    val txt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain"), ::export)
    val yaml = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-yaml"), ::export)

    return remember(open, txt, yaml, policyMode, strings, pending) {
        GroupFileActions(
            open = { groupId ->
                runFileOperation(strings.groupImportFailed) {
                    targetId = groupId
                    withPolicies = policyMode && groupId <= 0L
                    open.launch(groupDocumentMimeTypes())
                    null
                }
            },
            save = { group, isYaml, includePolicies ->
                runFileOperation(strings.groupExportFailed) {
                    pending.request(strings, { repository.exportGroupFile(group.id, isYaml, includePolicies) }) {
                        (if (isYaml) yaml else txt).launch(groupFileName(group.name, isYaml))
                    }
                }
            },
        )
    }
}
