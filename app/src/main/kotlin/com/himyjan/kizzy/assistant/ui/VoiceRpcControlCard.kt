/*
 *
 * ******************************************************************
 * *  *  * VoiceRpcControlCard.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.ui
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

import androidx.compose.runtime.mutableStateOf

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.himyjan.kizzy.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.himyjan.kizzy.assistant.model.ModelInstallStatus
import com.himyjan.kizzy.assistant.voice.VoiceRpcUiState
import com.himyjan.kizzy.assistant.voice.VoiceToRpcController
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Push-to-talk card that observes [VoiceToRpcController] and [ModelManagerViewModel],
 * handles RECORD_AUDIO runtime permission, and opens the model manager when no model is
 * installed or the user taps the active-model chip.
 *
 * @param voiceController Controller for recording → inference → RPC dispatch.
 * @param modelManagerViewModel Supplies model install/active state.
 * @param modifier Optional [Modifier].
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun VoiceRpcControlCard(
    voiceController: VoiceToRpcController,
    modelManagerViewModel: ModelManagerViewModel,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val voiceState by voiceController.uiState.collectAsState()
    val managerState by modelManagerViewModel.uiState.collectAsState()

    var activeTurnJob by remember { mutableStateOf<Job?>(null) }

    val activeModel = managerState.models.firstOrNull { it.isActive }
    val hasUsableModel = managerState.models.any {
        it.status == ModelInstallStatus.INSTALLED || it.status == ModelInstallStatus.UPDATE_AVAILABLE
    }
    // Compute active engine and model guidance for quick user clarity.
    val whatToUseLabel = when {
        managerState.mlKitGenAiAvailable -> stringResource(R.string.voice_rpc_use_gemini_nano)
        activeModel != null -> stringResource(R.string.voice_rpc_use_litert_model, activeModel.spec.displayName)
        else -> stringResource(R.string.voice_rpc_use_litert_install)
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && hasUsableModel) voiceController.startPushToTalk()
    }

    fun requestStartRecording() {
        if (!hasUsableModel) {
            modelManagerViewModel.openManager()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        voiceController.startPushToTalk()
    }

    fun stopAndRunTurn() {
        activeTurnJob?.cancel()
        activeTurnJob = scope.launch { voiceController.finishPushToTalkAndRunTurn() }
    }

    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(R.string.voice_rpc_card_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = stringResource(R.string.voice_rpc_what_it_does),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.voice_rpc_what_to_use_prefix, whatToUseLabel),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.voice_rpc_controls_header), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AssistChip(
                    onClick = { modelManagerViewModel.openManager() },
                    label = {
                        Text(
                            text = activeModel?.spec?.displayName
                                ?: if (hasUsableModel) stringResource(R.string.voice_rpc_select_model) else stringResource(R.string.voice_rpc_install_model),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }

            VoiceRpcStatusBanner(
                state = voiceState,
                hasUsableModel = hasUsableModel,
                onCancelProcessing = { activeTurnJob?.cancel() },
                onOpenModelManager = { modelManagerViewModel.openManager() },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PushToTalkMicButton(
                    isRecording = voiceState is VoiceRpcUiState.Recording,
                    isProcessing = voiceState is VoiceRpcUiState.Processing,
                    enabled = hasUsableModel && voiceState !is VoiceRpcUiState.Processing,
                    onPressStart = { requestStartRecording() },
                    onPressRelease = {
                        if (voiceState is VoiceRpcUiState.Recording) {
                            stopAndRunTurn()
                        } else {
                            voiceController.cancelPushToTalk()
                        }
                    },
                )

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when (voiceState) {
                            VoiceRpcUiState.Idle ->
                                if (hasUsableModel) stringResource(R.string.voice_rpc_prompt_idle_ready)
                                else stringResource(R.string.voice_rpc_prompt_idle_setup)
                            VoiceRpcUiState.Recording -> stringResource(R.string.voice_rpc_prompt_recording)
                            is VoiceRpcUiState.Processing -> stringResource(R.string.voice_rpc_prompt_processing)
                            is VoiceRpcUiState.Completed -> stringResource(R.string.voice_rpc_prompt_completed)
                            is VoiceRpcUiState.Error -> stringResource(R.string.voice_rpc_prompt_error)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!hasUsableModel) {
                        TextButton(onClick = { modelManagerViewModel.openManager() }) {
                            Text(stringResource(R.string.voice_rpc_open_model_manager))
                        }
                    } else if (voiceState is VoiceRpcUiState.Recording) {
                        TextButton(onClick = { voiceController.cancelPushToTalk() }) {
                            Text(stringResource(R.string.voice_rpc_cancel_recording))
                        }
                    }
                }
            }
        }
    }
}

/** Circular press-and-hold mic button; releases trigger a voice turn. */
@Composable
private fun PushToTalkMicButton(
    isRecording: Boolean,
    isProcessing: Boolean,
    enabled: Boolean,
    onPressStart: () -> Unit,
    onPressRelease: () -> Unit,
) {
    val containerColor = when {
        isRecording -> MaterialTheme.colorScheme.error
        isProcessing -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.primary
    }
    val contentColor = when {
        isRecording -> MaterialTheme.colorScheme.onError
        isProcessing -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onPrimary
    }

    Surface(
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier.size(56.dp).pointerInput(enabled) {
            if (!enabled) return@pointerInput
            detectTapGestures(
                onPress = {
                    onPressStart()
                    try { awaitRelease() } finally { onPressRelease() }
                },
            )
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            when {
                isProcessing -> CircularWavyProgressIndicator(Modifier.size(24.dp))
                isRecording -> Text(stringResource(R.string.voice_rpc_mic_rec), style = MaterialTheme.typography.labelSmall)
                else -> Text(stringResource(R.string.voice_rpc_mic_idle), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/** Status banner for recording / processing / completed / error voice states. */
@Composable
private fun VoiceRpcStatusBanner(
    state: VoiceRpcUiState,
    hasUsableModel: Boolean,
    onCancelProcessing: () -> Unit,
    onOpenModelManager: () -> Unit,
) {
    AnimatedVisibility(visible = !hasUsableModel || state !is VoiceRpcUiState.Idle) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = when (state) {
                is VoiceRpcUiState.Error -> MaterialTheme.colorScheme.errorContainer
                is VoiceRpcUiState.Completed -> MaterialTheme.colorScheme.secondaryContainer
                else -> MaterialTheme.colorScheme.surfaceContainerHighest
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            when {
                !hasUsableModel -> Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(stringResource(R.string.voice_rpc_no_local_model), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = onOpenModelManager) { Text(stringResource(R.string.voice_rpc_manage)) }
                }

                state is VoiceRpcUiState.Recording ->
                    Text(stringResource(R.string.voice_rpc_capturing_wav), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))

                state is VoiceRpcUiState.Processing -> Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(state.partialResponse.ifBlank { stringResource(R.string.voice_rpc_thinking) }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onCancelProcessing) { Text(stringResource(R.string.voice_rpc_stop)) }
                }

                state is VoiceRpcUiState.Completed -> Column(Modifier.padding(12.dp)) {
                    state.rpcSummary?.let {
                        Text(it, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                    }
                    Text(state.modelText, style = MaterialTheme.typography.bodySmall)
                }

                state is VoiceRpcUiState.Error -> Text(
                    state.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
    }
}
