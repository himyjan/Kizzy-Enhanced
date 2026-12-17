/*
 *
 * ******************************************************************
 * *  *  * VoiceRpcHomeCardHost.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature_home

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.feature_home.feature_home.VoiceRpcViewModel

/**
 * Screen-level host connecting runtime `RECORD_AUDIO` permission handling, lifecycle events,
 * and [VoiceRpcViewModel] turn state to [VoiceRpcHomeCard].
 *
 * @param eligible Whether the current device satisfies local-AI hardware/runtime requirements.
 * @param onOpenAssistant Optional callback invoked after triggering or opening the assistant flow.
 * @param modifier Optional [Modifier] applied to the hosted card.
 * @param voiceRpcViewModel Hilt-injected [VoiceRpcViewModel] managing voice turns and audio permissions.
 */
@Composable
fun VoiceRpcHomeCardHost(
    eligible: Boolean = true,
    onOpenAssistant: () -> Unit = {},
    modifier: Modifier = Modifier,
    voiceRpcViewModel: VoiceRpcViewModel = hiltViewModel(),
) {
    val uiState by voiceRpcViewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Request RECORD_AUDIO and surface a settings rationale dialog when denied with rationale.
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { isGranted ->
        val activity = context as? Activity
        val shouldShowRationale = activity?.shouldShowRequestPermissionRationale(
            Manifest.permission.RECORD_AUDIO,
        ) ?: false
        voiceRpcViewModel.onPermissionResult(
            isGranted = isGranted,
            shouldShowRationale = shouldShowRationale,
        )
    }

    // Refresh permission state on resume and stop active recognition on stop.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> voiceRpcViewModel.refreshPermissionState()
                Lifecycle.Event.ON_STOP -> voiceRpcViewModel.stopVoiceListening()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        VoiceRpcHomeCard(
            eligible = eligible,
            turnState = uiState.turnState,
            onOpenAssistant = {
                voiceRpcViewModel.onVoiceRpcTriggered(
                    onRequestSystemPermission = {
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                )
                onOpenAssistant()
            },
        )

        if (uiState.showPermissionRationaleDialog) {
            AlertDialog(
                onDismissRequest = voiceRpcViewModel::dismissRationaleDialog,
                title = { Text("Microphone permission needed") },
                text = {
                    Text(
                        "Kizzy-Enhanced uses microphone input on-device to transcribe spoken commands " +
                            "and update your Discord RPC configuration.",
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            voiceRpcViewModel.dismissRationaleDialog()
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            context.startActivity(intent)
                        },
                    ) {
                        Text("Open Settings")
                    }
                },
                dismissButton = {
                    TextButton(onClick = voiceRpcViewModel::dismissRationaleDialog) {
                        Text("Cancel")
                    }
                },
            )
        }
    }
}