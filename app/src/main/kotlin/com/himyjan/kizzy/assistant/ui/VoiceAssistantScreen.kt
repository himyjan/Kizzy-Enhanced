/*
 *
 * ******************************************************************
 * *  *  * VoiceAssistantScreen.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.ui

import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import kotlin.math.min

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.himyjan.kizzy.R
import com.himyjan.kizzy.assistant.KizzyAssistantBridge
import com.himyjan.kizzy.assistant.audio.WavAudioRecorder
import com.himyjan.kizzy.assistant.model.GemmaModelSpec
import com.himyjan.kizzy.assistant.model.ModelInstallStatus
import com.himyjan.kizzy.assistant.rpc.RpcCommandDispatcher
import com.himyjan.kizzy.assistant.storage.ModelPickerOutcome
import com.himyjan.kizzy.assistant.storage.rememberModelPickerLaunchers
import com.himyjan.kizzy.assistant.voice.VoiceToRpcController
import com.himyjan.kizzy.domain.rpc.ConversationHistoryManager
import com.himyjan.kizzy.domain.rpc.ConversationEntry
import com.himyjan.kizzy.domain.rpc.ConversationRole
import com.himyjan.kizzy.domain.rpc.DiagnosticLogStore
import com.himyjan.kizzy.domain.rpc.HybridAssistantRouter
import com.himyjan.kizzy.domain.rpc.RpcSessionState
import com.himyjan.kizzy.domain.rpc.VoiceRpcTurnState
import com.himyjan.kizzy.feature_home.feature_home.DiagnosticLogPage
import com.himyjan.kizzy.feature_home.feature_home.DiagnosticLogViewModel
import com.himyjan.kizzy.feature_home.feature_home.VoiceAssistantSessionViewModel
import com.himyjan.kizzy.feature_home.feature_home.VoiceConfirmationSpeaker
import com.himyjan.kizzy.feature_home.feature_home.VoiceRpcViewModel
import com.himyjan.kizzy.preference.Prefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Top-level voice assistant screen with interactive text input, agent progress visual UI,
 * and support for single-step, multi-step, and multi-turn sessions.
 *
 * This screen combines three interaction modes into a single hands-free experience:
 *
 * 1. **Voice input**: Push-to-talk microphone capture via [WavAudioRecorder] (16 kHz mono WAV)
 *    streamed through [KizzyAssistantBridge.streamTurnAudio] to the active LiteRT-LM model.
 * 2. **Text input**: An [OutlinedTextField] where users can type RPC commands directly.
 *    Text input shares the exact same [RpcCommandDispatcher] pipeline as voice, so behavior
 *    is identical whether invoked by voice or keyboard.
 * 3. **Agent progress visual UI**: A real-time [VoiceAssistantProgressCard] that displays
 *    listening state, tool execution progress, streaming responses, and completion/failure
 *    states — modeled after Jetpacker's [AmbientTripAssistantSheet].
 *
 * Session support:
 * - **Single-step**: One prompt → one tool → result → end.
 * - **Multi-step**: One prompt → multiple dependent tools chained → result → end.
 * - **Multi-turn**: Continuing conversation with context preserved via
 *   [ConversationHistoryManager] (user prompts only, saving 40-60% context tokens).
 *
 * The screen is backend-agnostic: [HybridAssistantRouter] selects ML Kit GenAI (Gemini Nano
 * via AICore) when available on supported flagships and falls back to LiteRT-LM (Gemma 4
 * E2B) on non-AICore devices such as the Galaxy Tab S9 FE.
 *
 * @param modifier Optional [Modifier].
 * @param voiceRpcViewModel Hilt-provided [VoiceRpcViewModel] coordinating voice turns,
 *   permissions, and TTS confirmation.
 * @param sessionViewModel Hilt-provided [VoiceAssistantSessionViewModel] for multi-turn
 *   session management.
 * @param diagnosticLogViewModel Hilt-provided [DiagnosticLogViewModel] for read-only
 *   diagnostic event logging.
 * @param conversationHistoryManager Hilt-provided [ConversationHistoryManager] for
 *   context token-efficient multi-turn history.
 * @param modelManagerViewModel Hilt-provided [ModelManagerViewModel] for model status.
 * @param engineBridge Hilt-provided model/streaming bridge.
 * @param rpcDispatcher Hilt-provided validated command dispatcher.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun VoiceAssistantScreen(
    modifier: Modifier = Modifier,
    voiceRpcViewModel: VoiceRpcViewModel = hiltViewModel(),
    sessionViewModel: VoiceAssistantSessionViewModel = hiltViewModel(),
    diagnosticLogViewModel: DiagnosticLogViewModel = hiltViewModel<AssistantBridgeViewModel>().diagnosticLogViewModel,
    conversationHistoryManager: ConversationHistoryManager = hiltViewModel<AssistantBridgeViewModel>().conversationHistoryManager,
    modelManagerViewModel: ModelManagerViewModel = hiltViewModel(),
    engineBridge: KizzyAssistantBridge = hiltViewModel<AssistantBridgeViewModel>().bridge,
    rpcDispatcher: RpcCommandDispatcher = hiltViewModel<AssistantBridgeViewModel>().dispatcher,
) {
    val context = LocalContext.current
    val uiState by voiceRpcViewModel.uiState.collectAsStateWithLifecycle()
    val sessionState by sessionViewModel.sessionState.collectAsStateWithLifecycle()
    val currentSession by sessionViewModel.currentSession.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    // Collect conversation history for scrollable conversation view
    val conversationEntries by conversationHistoryManager.entries.collectAsStateWithLifecycle()

    // Text input state for typed RPC commands (shares the same pipeline as voice).
    val promptState = rememberTextFieldState()

    // Audio permission launcher for microphone access.
    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { isGranted ->
        voiceRpcViewModel.onPermissionResult(
            isGranted = isGranted,
            shouldShowRationale = true,
        )
    }

    // SAF pickers for importing a pre-downloaded .litertlm file.
    val pickerLaunchers = rememberModelPickerLaunchers { outcome ->
        when (outcome) {
            is ModelPickerOutcome.ImportedModelFile -> {
                modelManagerViewModel.onModelFileImported(
                    path = outcome.localModelPath,
                    displayName = outcome.displayName,
                )
            }
            is ModelPickerOutcome.CustomDirectorySelected -> {
                modelManagerViewModel.onCustomDirectorySelected(outcome.treeUri)
            }
            ModelPickerOutcome.Cancelled -> Unit
            is ModelPickerOutcome.Error -> {
                modelManagerViewModel.showMessage(outcome.message)
            }
        }
    }

    // Snackbar consumption for model manager messages.
    val managerUiState by modelManagerViewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(managerUiState.bannerMessage) {
        val message = managerUiState.bannerMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        modelManagerViewModel.clearBannerMessage()
    }

    val activeModelLabel = managerUiState.models
        .firstOrNull { it.spec.id == managerUiState.activeModelId }
        ?.spec?.displayName ?: stringResource(R.string.voice_assistant_no_model_active)

    val voiceController = remember(engineBridge, rpcDispatcher) {
        VoiceToRpcController(
            bridge = engineBridge,
            dispatcher = rpcDispatcher,
            recorder = WavAudioRecorder(sampleRateHz = 16_000),
        )
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.voice_assistant_screen_title),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { /* handled by NavHost */ }) {
                        Text(
                            text = "←",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                },
                actions = {
                    // ML Kit GenAI vs LiteRT-LM availability chip.
                    AssistChip(
                        onClick = { modelManagerViewModel.refreshMlKitGenAiStatus() },
                        label = {
                            Text(
                                if (managerUiState.mlKitGenAiAvailable) {
                                    stringResource(R.string.voice_assistant_engine_gemini_nano)
                                } else {
                                    stringResource(R.string.voice_assistant_engine_litert_no_aicore)
                                },
                            )
                        },
                    )
                    // Active model chip.
                    AssistChip(
                        onClick = { modelManagerViewModel.openManager() },
                        label = {
                            Text(
                                text = activeModelLabel,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ┌─────────────────────────────────────────────────────────────────┐
            // │ Agent Progress Visual UI                                      │
            // │ Real-time listening, tool execution, streaming, and status.   │
            // └─────────────────────────────────────────────────────────────────┘
            VoiceAssistantProgressCard(
                turnState = uiState.turnState,
                isSpeakingConfirmation = uiState.isSpeakingConfirmation,
                sessionState = sessionState,
                currentSession = currentSession,
                continuousMode = uiState.continuousMode,
            )

            // ┌─────────────────────────────────────────────────────────────────┐
            // │ Conversation History                                            │
            // │ Scrollable list of user prompts and agent responses.            │
            // └─────────────────────────────────────────────────────────────────┘
            if (conversationEntries.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(
                        items = conversationEntries,
                        key = { it.id },
                    ) { entry ->
                        ConversationMessageItem(
                            entry = entry,
                        )
                    }
                }
            }

            // ┌─────────────────────────────────────────────────────────────────┐
            // │ Interactive Text Input Area                                   │
            // │ Typed RPC commands share the same pipeline as voice commands. │
            // └─────────────────────────────────────────────────────────────────┘
            VoiceAssistantTextInput(
                promptState = promptState,
                onSend = {
                    val text = promptState.text.toString().trim()
                    if (text.isNotBlank()) {
                        diagnosticLogViewModel.record("Voice", "Text command: $text")
                        promptState.clearText()
                        // Add user turn to conversation history (user prompts only
                        // saved to context to save tokens).
                        conversationHistoryManager.addUserTurn(text)
                        // Execute text command through the hybrid router.
                        sessionViewModel.startOrContinueSession(text)
                    }
                },
                isEnabled = !(uiState.turnState is VoiceRpcTurnState.DownloadingModel || uiState.turnState is VoiceRpcTurnState.Transcribing || uiState.turnState is VoiceRpcTurnState.ExecutingTool || uiState.turnState is VoiceRpcTurnState.StreamingResponse),
            )

            // ┌─────────────────────────────────────────────────────────────────┐
            // │ Voice Control Bar                                             │
            // │ Push-to-talk microphone, stop, and continuous mode toggle.    │
            // └─────────────────────────────────────────────────────────────────┘
            VoiceAssistantControlBar(
                voiceRpcViewModel = voiceRpcViewModel,
                sessionViewModel = sessionViewModel,
                audioPermissionLauncher = audioPermissionLauncher,
            )

            // ┌─────────────────────────────────────────────────────────────────┐
            // │ Diagnostic Logs (compact inline view)                         │
            // └─────────────────────────────────────────────────────────────────┘
            AnimatedVisibility(
                visible = uiState.turnState != null || currentSession != null,
                enter = expandVertically() + fadeIn(animationSpec = tween(durationMillis = 150)),
                exit = shrinkVertically() + fadeOut(animationSpec = tween(durationMillis = 150)),
            ) {
                DiagnosticLogPage(
                    logStore = diagnosticLogViewModel.logStore,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .padding(top = 8.dp),
                )
            }
        }
    }

    // Permission rationale dialog.
    if (uiState.showPermissionRationaleDialog) {
        AlertDialog(
            onDismissRequest = voiceRpcViewModel::dismissRationaleDialog,
            title = { Text(stringResource(R.string.voice_assistant_microphone_permission_title)) },
            text = {
                Text(
                    stringResource(R.string.voice_assistant_microphone_permission_body),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        voiceRpcViewModel.dismissRationaleDialog()
                        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                ) {
                    Text(stringResource(R.string.voice_assistant_open_settings))
                }
            },
            dismissButton = {
                TextButton(onClick = voiceRpcViewModel::dismissRationaleDialog) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    // End session dialog when session is in terminal state.
    if (sessionState is RpcSessionState.Completed || sessionState is RpcSessionState.Failed) {
        AlertDialog(
            onDismissRequest = { sessionViewModel.endSession() },
            title = { Text(if (sessionState is RpcSessionState.Completed) stringResource(R.string.voice_assistant_turn_complete) else stringResource(R.string.voice_assistant_turn_failed)) },
            text = {
                Text(
                    if (sessionState is RpcSessionState.Completed) {
                        (sessionState as RpcSessionState.Completed).result.message
                    } else {
                        (sessionState as RpcSessionState.Failed).error
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        sessionViewModel.endSession()
                    },
                ) {
                    Text(stringResource(R.string.voice_assistant_ok))
                }
            },
        )
    }
}

/**
 * Voice assistant progress visual card showing real-time turn state.
 *
 * Displays listening, transcribing, tool execution, streaming response, completion, and
 * failure states with appropriate icons, colors, and animations — modeled after Jetpacker's
 * [ListeningAssistantBar] and [AgentEventStepper].
 *
 * @param turnState Current [VoiceRpcTurnState], or null when idle.
 * @param isSpeakingConfirmation Whether TTS is currently speaking a confirmation.
 * @param sessionState Current [RpcSessionState] for multi-turn session tracking.
 */
@Composable
fun VoiceAssistantProgressCard(
    turnState: VoiceRpcTurnState?,
    isSpeakingConfirmation: Boolean = false,
    sessionState: RpcSessionState = RpcSessionState.Idle,
    currentSession: com.himyjan.kizzy.domain.rpc.RpcSession? = null,
    continuousMode: Boolean = false,
) {
    val subtitleText: String = when (turnState) {
        VoiceRpcTurnState.Listening -> stringResource(R.string.voice_assistant_listening)
        is VoiceRpcTurnState.DownloadingModel ->
            stringResource(R.string.voice_assistant_downloading, turnState.bytesDownloaded / (1024 * 1024))
        is VoiceRpcTurnState.Transcribing -> stringResource(R.string.voice_rpc_prompt_recording, turnState.partialText)
        is VoiceRpcTurnState.ExecutingTool -> stringResource(R.string.voice_assistant_executing)
        is VoiceRpcTurnState.StreamingResponse -> turnState.partialReply
        is VoiceRpcTurnState.Completed -> turnState.reply.ifBlank {
            stringResource(R.string.voice_assistant_turn_complete)
        }
        is VoiceRpcTurnState.Failed -> turnState.reason
        null -> when (sessionState) {
            is RpcSessionState.Completed -> stringResource(R.string.voice_assistant_session_complete)
            is RpcSessionState.Failed -> stringResource(R.string.voice_assistant_session_failed_prefix) + sessionState.error
            is RpcSessionState.Pending -> stringResource(R.string.voice_assistant_preparing)
            is RpcSessionState.Executing -> stringResource(R.string.voice_assistant_executing)
            RpcSessionState.Idle -> stringResource(R.string.voice_assistant_no_active_session)
        }
    }

    val iconColor = when (turnState) {
        is VoiceRpcTurnState.Listening -> MaterialTheme.colorScheme.primary
        is VoiceRpcTurnState.DownloadingModel -> MaterialTheme.colorScheme.primary
        is VoiceRpcTurnState.Transcribing -> MaterialTheme.colorScheme.secondary
        is VoiceRpcTurnState.ExecutingTool -> MaterialTheme.colorScheme.secondary
        is VoiceRpcTurnState.StreamingResponse -> MaterialTheme.colorScheme.tertiary
        is VoiceRpcTurnState.Completed -> MaterialTheme.colorScheme.primary
        is VoiceRpcTurnState.Failed -> MaterialTheme.colorScheme.error
        null -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val containerColor = if (turnState != null || sessionState != RpcSessionState.Idle) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (turnState != null || sessionState != RpcSessionState.Idle) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(containerColor)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AssistantStatusIcon(
                    turnState = turnState,
                    tint = iconColor,
                    modifier = Modifier.size(28.dp),
                )
                Column {
                    Text(
                        text = stringResource(R.string.voice_assistant_screen_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                    )
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.8f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if ((turnState is VoiceRpcTurnState.Transcribing || turnState is VoiceRpcTurnState.ExecutingTool || turnState is VoiceRpcTurnState.StreamingResponse) ||
                    turnState is VoiceRpcTurnState.DownloadingModel ||
                    sessionState is RpcSessionState.Executing
                ) {
                    CircularWavyProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = iconColor,
                    )
                }
            }

            // Show session turn count for multi-turn sessions.
            val currentSessionTurnCount = when (val session = currentSession) {
                null -> 0
                else -> session.turns.size
            }
            if (currentSessionTurnCount > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.voice_assistant_session_turn, currentSessionTurnCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.7f),
                    )
                    Text(
                        text = "•",
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.5f),
                    )
                    Text(
                        text = if (continuousMode) stringResource(R.string.voice_assistant_continuous) else stringResource(R.string.voice_assistant_single_turn),
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.7f),
                    )
                }
            }

            // Show confirmation status when TTS is active.
            if (isSpeakingConfirmation) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "TTS",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.voice_assistant_speaking),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

/**
 * Voice assistant interactive text input area.
 *
 * Typed RPC commands share the exact same [RpcCommandDispatcher] pipeline as voice commands,
 * so behavior is identical whether invoked by voice or keyboard. The input field is disabled
 * while a voice turn is actively processing to prevent concurrent command conflicts.
 *
 * @param promptText Current text input value.
 * @param onPromptChange Callback for text input changes.
 * @param onSend Callback invoked when the user sends a non-blank command.
 * @param isEnabled Whether the input field is enabled.
 */
@Composable
fun VoiceAssistantTextInput(
    promptState: TextFieldState,
    onSend: () -> Unit,
    isEnabled: Boolean = true,
) {
    val hasText = promptState.text.isNotEmpty()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.OutlinedTextField(
            state = promptState,
            placeholder = {
                Text(
                    text = stringResource(R.string.voice_assistant_type_command),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            leadingIcon = {
                Text(
                    text = ">",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            trailingIcon = {
                if (hasText) {
                    IconButton(
                        onClick = { promptState.clearText() },
                    ) {
                        Text(
                            text = "✕",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            lineLimits = TextFieldLineLimits.SingleLine,
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 4.dp),
            enabled = isEnabled,
        )
        androidx.compose.foundation.layout.Spacer(modifier = Modifier.size(8.dp))
        Button(
            onClick = onSend,
            enabled = hasText && isEnabled,
        ) {
            Text(text = stringResource(R.string.voice_assistant_send))
        }
    }
}

/**
 * Voice assistant control bar with push-to-talk microphone, stop, and continuous mode toggle.
 *
 * @param voiceRpcViewModel Hilt-provided [VoiceRpcViewModel].
 * @param sessionViewModel Hilt-provided [VoiceAssistantSessionViewModel].
 * @param audioPermissionLauncher Activity result launcher for RECORD_AUDIO permission.
 */
@Composable
fun VoiceAssistantControlBar(
    voiceRpcViewModel: VoiceRpcViewModel,
    sessionViewModel: VoiceAssistantSessionViewModel,
    audioPermissionLauncher: androidx.activity.result.ActivityResultLauncher<String>,
) {
    val uiState by voiceRpcViewModel.uiState.collectAsStateWithLifecycle()
    val sessionState by sessionViewModel.sessionState.collectAsStateWithLifecycle()
    val currentSession by sessionViewModel.currentSession.collectAsStateWithLifecycle()

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Push-to-talk microphone button.
        val micColor = when {
            (uiState.turnState is VoiceRpcTurnState.Listening) ->
                MaterialTheme.colorScheme.error
            (uiState.turnState is VoiceRpcTurnState.DownloadingModel || uiState.turnState is VoiceRpcTurnState.Transcribing || uiState.turnState is VoiceRpcTurnState.ExecutingTool || uiState.turnState is VoiceRpcTurnState.StreamingResponse) ->
                MaterialTheme.colorScheme.surfaceVariant
            else -> MaterialTheme.colorScheme.primary
        }
        val micContentColor = when {
            (uiState.turnState is VoiceRpcTurnState.Listening) ->
                MaterialTheme.colorScheme.onError
            (uiState.turnState is VoiceRpcTurnState.DownloadingModel || uiState.turnState is VoiceRpcTurnState.Transcribing || uiState.turnState is VoiceRpcTurnState.ExecutingTool || uiState.turnState is VoiceRpcTurnState.StreamingResponse) ->
                MaterialTheme.colorScheme.onSurfaceVariant
            else -> MaterialTheme.colorScheme.onPrimary
        }

        FilledIconButton(
            onClick = {
                voiceRpcViewModel.onVoiceRpcTriggered {
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            enabled = !(uiState.turnState is VoiceRpcTurnState.DownloadingModel || uiState.turnState is VoiceRpcTurnState.Transcribing || uiState.turnState is VoiceRpcTurnState.ExecutingTool || uiState.turnState is VoiceRpcTurnState.StreamingResponse),
            shape = CircleShape,
            colors =
                androidx.compose.material3.IconButtonDefaults.filledIconButtonColors(
                    containerColor = micColor,
                ),
        ) {
            Text(
                text = if (uiState.turnState is VoiceRpcTurnState.Listening) "REC" else "MIC",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = micContentColor,
                maxLines = 1,
            )
        }

        // Stop button.
        if ((uiState.turnState is VoiceRpcTurnState.Listening) ||
            (uiState.turnState is VoiceRpcTurnState.DownloadingModel || uiState.turnState is VoiceRpcTurnState.Transcribing || uiState.turnState is VoiceRpcTurnState.ExecutingTool || uiState.turnState is VoiceRpcTurnState.StreamingResponse)
        ) {
            IconButton(
                onClick = { voiceRpcViewModel.stopVoiceListening() },
            ) {
                Text(
                    text = "■",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        // End session button (only when session is active).
        if (currentSession != null &&
            sessionState !is RpcSessionState.Completed &&
            sessionState !is RpcSessionState.Failed
        ) {
            OutlinedButton(
                onClick = { sessionViewModel.endSession() },
            ) {
                Text(text = stringResource(R.string.voice_assistant_end_session))
            }
        }

        // Continuous mode toggle.
        androidx.compose.material3.Switch(
            checked = uiState.continuousMode,
            onCheckedChange = { voiceRpcViewModel.setContinuousMode(it) },
            colors = androidx.compose.material3.SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.primary,
                checkedTrackColor = MaterialTheme.colorScheme.primaryContainer,
            ),
        )
        Text(
            text = stringResource(R.string.voice_assistant_continuous),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Spacer composable used for layout spacing.
 */
@Composable
private fun Spacer(modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Spacer(modifier = modifier)
}


@Composable
private fun AssistantStatusIcon(
    turnState: VoiceRpcTurnState?,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val label = when (turnState) {
        VoiceRpcTurnState.Listening -> "Mic"
        is VoiceRpcTurnState.DownloadingModel -> "DL"
        is VoiceRpcTurnState.Transcribing -> "STT"
        is VoiceRpcTurnState.ExecutingTool -> "RPC"
        is VoiceRpcTurnState.StreamingResponse -> "AI"
        is VoiceRpcTurnState.Completed -> "OK"
        is VoiceRpcTurnState.Failed -> "!"
        null -> "AI"
    }
    androidx.compose.foundation.layout.Box(
        modifier = modifier
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.15f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = tint,
            maxLines = 1,
        )
    }
}

/**
 * Displays a single conversation turn as a chat bubble.
 *
 * User messages are right-aligned; assistant responses are left-aligned.
 */
@Composable
private fun ConversationMessageItem(entry: ConversationEntry) {
    val isUser = entry.role == ConversationRole.USER
    val containerColor = if (isUser) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val contentColor = if (isUser) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) {
            Arrangement.End
        } else {
            Arrangement.Start
        },
    ) {
        Column(
            modifier = Modifier
                .width(IntrinsicSize.Max)
                .padding(vertical = 4.dp),
        ) {
            Text(
                text = entry.content,
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
                modifier = Modifier
                    .padding(12.dp)
                    .background(containerColor)
                    .clip(RoundedCornerShape(16.dp)),
                maxLines = Int.MAX_VALUE,
            )
            Text(
                text = entry.content.substring(0, min(entry.content.length, 5)),
                style = MaterialTheme.typography.labelSmall,
                color = contentColor.copy(alpha = 0.5f),
                modifier = Modifier
                    .padding(start = 12.dp, end = 12.dp, bottom = 4.dp)
                    .align(if (isUser) Alignment.End else Alignment.Start),
            )
        }
    }
}
