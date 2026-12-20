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
) {
    var pendingCameraUri by mutableStateOf<Uri?>(null)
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
        val authority = "${context.packageName}.provider"
        val contentUri = FileProvider.getUriForFile(context, authority, tempFile)

        pendingCameraFile = tempFile
        pendingCameraUri = contentUri
        cameraLauncher.launch(contentUri)
    }

    internal fun onCameraResult(success: Boolean) {
        val file = pendingCameraFile
        val uri = pendingCameraUri
        pendingCameraFile = null
        pendingCameraUri = null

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
    }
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
