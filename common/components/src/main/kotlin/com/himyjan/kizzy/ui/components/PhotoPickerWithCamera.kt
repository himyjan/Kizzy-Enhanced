package com.himyjan.kizzy.ui.components

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.himyjan.kizzy.resources.R
import java.io.File

/**
 * Builds a [PickVisualMediaRequest] for [ActivityResultContracts.PickVisualMedia].
 * On Android 18 Beta 1 (API 38+), enables the inline camera tile via setCameraButtonEnabled.
 */
fun buildPhotoPickerRequest(
    mediaType: ActivityResultContracts.PickVisualMedia.VisualMediaType = ActivityResultContracts.PickVisualMedia.ImageOnly,
): PickVisualMediaRequest {
    val builder = PickVisualMediaRequest.Builder()
        .setMediaType(mediaType)
    if (Build.VERSION.SDK_INT >= 38) {
        try {
            val method = builder::class.java.getMethod(
                "setCameraButtonEnabled",
                Boolean::class.javaPrimitiveType ?: java.lang.Boolean.TYPE,
            )
            method.invoke(builder, true)
        } catch (_: Throwable) {
        }
    }
    return builder.build()
}

/**
 * Manages dual photo selection workflows: Android Photo Picker (with API 38 inline camera tile)
 * and direct camera capture via [ActivityResultContracts.TakePicture] + [FileProvider] fallback.
 */
class PhotoPickerWithCameraState internal constructor(
    val context: Context,
    private val galleryLauncher: ManagedActivityResultLauncher<PickVisualMediaRequest, Uri?>,
    private val cameraLauncher: ManagedActivityResultLauncher<Uri, Boolean>,
    private val onImageSelected: (Uri) -> Unit,
    /** Survives activity recreation during the camera round-trip. */
    private val savedCameraUri: () -> String?,
    private val setSavedCameraUri: (String?) -> Unit,
) {
    var pendingCameraUri by mutableStateOf<Uri?>(savedCameraUri()?.let(Uri::parse))
        private set
    var pendingCameraFile by mutableStateOf<File?>(null)
        private set

    /**
     * Launches the system Photo Picker (with API 38 inline camera button enabled when supported).
     */
    fun launchGallery(
        mediaType: ActivityResultContracts.PickVisualMedia.VisualMediaType = ActivityResultContracts.PickVisualMedia.ImageOnly,
    ) {
        galleryLauncher.launch(buildPhotoPickerRequest(mediaType))
    }

    /**
     * Pre-allocates a temporary image file under cache/camera_captures, maps it via [FileProvider],
     * and launches the direct camera capture activity.
     */
    fun launchCamera() {
        val storageDir = File(context.cacheDir, "camera_captures").apply { mkdirs() }
        val tempFile = File(storageDir, "capture_${System.currentTimeMillis()}.jpg")
        // The manifest declares ${applicationId}.fileprovider; using ".provider" here threw
        // IllegalArgumentException and crashed the app on 拍照. Resolve the authority that is
        // actually registered so debug/suffix application IDs keep working too.
        val authority = resolveFileProviderAuthority(context)
        val contentUri = runCatching {
            FileProvider.getUriForFile(context, authority, tempFile)
        }.getOrElse {
            android.util.Log.w("PhotoPicker", "FileProvider Uri failed for $authority", it)
            tempFile.delete()
            return
        }

        pendingCameraFile = tempFile
        pendingCameraUri = contentUri
        setSavedCameraUri(contentUri.toString())
        // No camera app / blocked intent resolution must not crash the settings screen.
        runCatching {
            cameraLauncher.launch(contentUri)
        }.onFailure {
            android.util.Log.w("PhotoPicker", "Camera launch failed", it)
            pendingCameraFile = null
            pendingCameraUri = null
            setSavedCameraUri(null)
            tempFile.delete()
        }
    }

    internal fun onCameraResult(success: Boolean) {
        val file = pendingCameraFile
        val uri = pendingCameraUri ?: savedCameraUri()?.let(Uri::parse)
        pendingCameraFile = null
        pendingCameraUri = null
        setSavedCameraUri(null)

        if (success && uri != null) {
            onImageSelected(uri)
        } else {
            // Clean up temporary camera capture file on cancellation or failure
            file?.delete()
        }
    }

    internal fun cleanupPendingFile() {
        pendingCameraFile?.delete()
        pendingCameraFile = null
        pendingCameraUri = null
        setSavedCameraUri(null)
    }
}

/** Finds the registered FileProvider authority, preferring the standard `<pkg>.fileprovider`. */
private fun resolveFileProviderAuthority(context: Context): String {
    val preferred = "${context.packageName}.fileprovider"
    val providers = context.packageManager
        .queryContentProviders(context.packageName, 0, android.content.pm.PackageManager.GET_META_DATA)
    if (providers.any { it.authority == preferred }) return preferred
    return providers.firstOrNull { it.name == FileProvider::class.java.name || it.name == "androidx.core.content.FileProvider" }
        ?.authority
        ?: preferred
}

/**
 * Creates and remembers a [PhotoPickerWithCameraState] linked to the current composable lifecycle.
 */
@Composable
fun rememberPhotoPickerWithCamera(
    onImageSelected: (Uri) -> Unit,
): PhotoPickerWithCameraState {
    val context = LocalContext.current
    var stateRef by remember { mutableStateOf<PhotoPickerWithCameraState?>(null) }
    var savedCameraUri by rememberSaveable { mutableStateOf<String?>(null) }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        uri?.let { onImageSelected(it) }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success ->
        stateRef?.onCameraResult(success)
    }

    val state = remember(context, galleryLauncher, cameraLauncher, onImageSelected) {
        PhotoPickerWithCameraState(
            context = context,
            galleryLauncher = galleryLauncher,
            cameraLauncher = cameraLauncher,
            onImageSelected = onImageSelected,
            savedCameraUri = { savedCameraUri },
            setSavedCameraUri = { savedCameraUri = it },
        ).also { stateRef = it }
    }

    DisposableEffect(state) {
        onDispose {
            state.cleanupPendingFile()
        }
    }

    return state
}

/**
 * A UI button row allowing selection via Gallery (with API 38 Photo Picker inline camera support)
 * or Direct Camera Capture fallback.
 */
@Composable
fun PhotoPickerActionButtons(
    pickerState: PhotoPickerWithCameraState,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = { pickerState.launchGallery() },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
        ) {
            Text(text = stringResource(R.string.choose_from_gallery))
            Spacer(modifier = Modifier.width(6.dp))
            Icon(
                painter = painterResource(R.drawable.ic_open_in_new),
                contentDescription = null,
            )
        }
        OutlinedButton(
            onClick = { pickerState.launchCamera() },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
        ) {
            Text(text = stringResource(R.string.take_photo))
            Spacer(modifier = Modifier.width(6.dp))
            Icon(
                painter = painterResource(R.drawable.ic_image),
                contentDescription = null,
            )
        }
    }
}
