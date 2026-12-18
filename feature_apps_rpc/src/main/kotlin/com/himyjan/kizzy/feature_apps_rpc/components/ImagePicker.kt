package com.himyjan.kizzy.feature_apps_rpc.components

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.PhotoPickerActionButtons
import com.himyjan.kizzy.ui.components.PhotoPickerWithCameraState
import com.himyjan.kizzy.ui.components.rememberPhotoPickerWithCamera
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog

/**
 * Local image picker for App Detection RPC override artwork.
 *
 * Mirrors the Manual/Custom RPC image picker so all three RPC modes expose the
 * same image pick + preview capability. Uses the shared [PhotoPickerWithCamera]
 * from common/components and the frosted dialog styling.
 *
 * @param visible Whether the picker dialog is shown.
 * @param onDismiss Called when the dialog is dismissed.
 * @param showProgress Whether an upload is in progress (shows a spinner on Confirm).
 * @param onImageSelected Called with the picked image [Uri].
 */
@Composable
fun ImagePicker(
    visible: Boolean,
    onDismiss: () -> Unit,
    showProgress: Boolean,
    onImageSelected: (uri: Uri) -> Unit,
) {
    val imageUri = remember { mutableStateOf<Uri?>(null) }
    val photoPickerState = rememberPhotoPickerWithCamera { uri ->
        imageUri.value = uri
    }

    if (visible) {
        UploadDialog(
            image = imageUri,
            pickerState = photoPickerState,
            onPicked = { uri -> onImageSelected(uri) },
            onDismiss = onDismiss,
            showProgress = showProgress,
        )
    }
}

@Composable
private fun UploadDialog(
    image: MutableState<Uri?>,
    pickerState: PhotoPickerWithCameraState,
    onDismiss: () -> Unit,
    showProgress: Boolean,
    onPicked: (uri: Uri) -> Unit,
) {
    val selectedUri = image.value
    FrostedAlertDialog(
        onDismissRequest = { onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.padding(20.dp),
        confirmButton = {
            if (selectedUri != null) {
                TextButton(
                    shape = RoundedCornerShape(8.dp),
                    onClick = { onPicked(selectedUri) },
                ) {
                    Text(text = stringResource(R.string.confirm))
                    if (showProgress) {
                        Spacer(modifier = Modifier.width(2.dp))
                        CircularWavyProgressIndicator(
                            progress = { Float.NaN },
                            Modifier.size(20.dp),
                        )
                    }
                }
            }
        },
        title = { Text(text = stringResource(R.string.upload_image)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                PhotoPickerActionButtons(
                    pickerState = pickerState,
                    modifier = Modifier.fillMaxWidth().padding(15.dp),
                )
                if (selectedUri != null) {
                    Spacer(modifier = Modifier.size(12.dp))
                    AsyncImage(
                        model = selectedUri,
                        contentDescription = "",
                        modifier = Modifier.size(200.dp),
                        error = rememberVectorPainter(
                            ImageVector.vectorResource(R.drawable.ic_broken_image),
                        ),
                    )
                }
            }
        },
    )
}
