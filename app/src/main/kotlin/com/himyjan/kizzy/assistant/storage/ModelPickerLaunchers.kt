/*
 *
 * ******************************************************************
 * *  *  * ModelPickerLaunchers.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.storage

import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch

/** Wraps SAF file/folder launchers for use in Compose UI. */
class ModelPickerLaunchers(
    private val openFileLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>,
    private val openFolderLauncher: ManagedActivityResultLauncher<Uri?, Uri?>,
    private val createExportLauncher: ManagedActivityResultLauncher<String, Uri?>? = null,
) {
    /** Launches the `.litertlm` file picker. */
    fun launchModelFilePicker() {
        openFileLauncher.launch(arrayOf("*/*"))
    }

    /** Launches the custom directory picker, optionally starting at [initialUri]. */
    fun launchCustomDirectoryPicker(initialUri: Uri? = null) {
        openFolderLauncher.launch(initialUri)
    }

    /** Launches SAF document creation to export a model to [suggestedFileName]. */
    fun launchExportModel(suggestedFileName: String) {
        createExportLauncher?.launch(suggestedFileName)
    }
}

/**
 * Remembers [ModelPickerLaunchers] with SAF result handlers that import a picked file or
 * persist a chosen directory via [ModelStoragePickerHelper].
 *
 * @param onOutcome Callback receiving the import/selection result for UI state updates.
 */
@Composable
fun rememberModelPickerLaunchers(
    onOutcome: (ModelPickerOutcome) -> Unit,
): ModelPickerLaunchers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val helper = remember(context) { ModelStoragePickerHelper(context.applicationContext) }

    val openFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) {
            onOutcome(ModelPickerOutcome.Cancelled)
        } else {
            scope.launch { onOutcome(helper.importModelFileFromUri(uri)) }
        }
    }

    val openFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri: Uri? ->
        if (treeUri == null) {
            onOutcome(ModelPickerOutcome.Cancelled)
        } else {
            scope.launch { onOutcome(helper.persistCustomDirectoryUri(treeUri)) }
        }
    }

    val createExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { destUri: Uri? ->
        if (destUri == null) {
            onOutcome(ModelPickerOutcome.Cancelled)
        } else {
            scope.launch {
                onOutcome(ModelPickerOutcome.CustomDirectorySelected(destUri))
            }
        }
    }

    return remember(openFileLauncher, openFolderLauncher, createExportLauncher) {
        ModelPickerLaunchers(openFileLauncher, openFolderLauncher, createExportLauncher)
    }
}
