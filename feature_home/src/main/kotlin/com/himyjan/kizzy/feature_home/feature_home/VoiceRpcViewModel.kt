/*
 *
 * ******************************************************************
 * *  *  * VoiceRpcViewModel.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature_home

import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.preference.DarkThemePreference
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RPC_INSTANCE_APP_DETECTION
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.RPC_INSTANCE_MANUAL
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
import com.himyjan.kizzy.preference.RpcInstance
import com.himyjan.kizzy.preference.WideColor
import com.himyjan.kizzy.preference.WideColorSpaceKey
import com.himyjan.kizzy.preference.languages
import com.himyjan.kizzy.preference.modifyCustomThreeWideColors
import com.himyjan.kizzy.preference.modifyDarkThemePreference
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.domain.rpc.DiagnosticLogStore
import com.himyjan.kizzy.domain.rpc.HybridAssistantRouter
import com.himyjan.kizzy.domain.rpc.VoiceRpcTurnState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.Result

/**
 * UI state rendered by [VoiceRpcHomeCard] and its surrounding screen.
 *
 * All fields are read-only from the UI perspective. State transitions are driven
 * exclusively by [VoiceRpcViewModel] methods to guarantee a single source of truth
 * for voice RPC lifecycle, permission state, and confirmation playback.
 *
 * @property voiceRpcEnabled Whether voice RPC is currently active (listening, processing,
 *   or speaking a confirmation).
 * @property isSpeakingConfirmation Whether [VoiceConfirmationSpeaker] is currently talking.
 *   The microphone never opens while this is `true` (non-overlapping TTS + mic).
 * @property hasRecordAudioPermission Whether `RECORD_AUDIO` runtime permission is granted.
 * @property showPermissionRationaleDialog Whether the permission rationale dialog is visible.
 * @property turnState Current [VoiceRpcTurnState] emitted by the voice pipeline, or null when idle.
 * @property continuousMode Whether continuous hands-free mode is active. When `true`, the
 *   microphone re-arms automatically after each completed turn without user interaction.
 */
data class VoiceRpcUiState(
    val voiceRpcEnabled: Boolean = false,
    val isSpeakingConfirmation: Boolean = false,
    val hasRecordAudioPermission: Boolean = false,
    val showPermissionRationaleDialog: Boolean = false,
    val turnState: VoiceRpcTurnState? = null,
    val lastReply: String? = null,
    val continuousMode: Boolean = false,
)

/**
 * Coordinates runtime `RECORD_AUDIO` permission state, voice RPC execution via
 * [HybridAssistantRouter.executeVoiceCommand], and non-overlapping spoken confirmations via
 * [VoiceConfirmationSpeaker].
 *
 * Hands-free design principles:
 * - **Non-overlapping TTS + mic**: [confirmationSpeaker.stopSpeaking()] is always called before
 *   opening the microphone, so the mic never hears Kizzy-Enhanced's own spoken reply.
 * - **Auto re-listen**: When [continuousMode] is enabled, the microphone re-arms automatically
 *   after each completed turn, enabling true hands-free multi-command operation.
 * - **Foreground-only execution**: Voice turns run only while the app is foregrounded. On
 *   [Lifecycle.Event.ON_STOP], [stopVoiceListening] is invoked to release the microphone.
 * - **Read-only observability**: All state transitions are logged to [DiagnosticLogStore] for
 *   diagnostics on the diagnostic log page. No state mutation is possible from that page.
 * - **Permission safety**: `RECORD_AUDIO` is checked before every turn. If denied, the user is
 *   routed to system settings via the rationale dialog.
 *
 * @property context Android [Context] for permission checks and TTS initialization.
 * @property hybridAssistantRouter Routes commands through ML Kit GenAI (Gemini Nano) with
 *   LiteRT-LM fallback.
 * @property confirmationSpeaker Non-overlapping [TextToSpeech] coordinator.
 * @property diagnosticLogStore Bounded diagnostic log store for voice/AI/RPC events.
 */
@HiltViewModel
class VoiceRpcViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val hybridAssistantRouter: HybridAssistantRouter,
    private val confirmationSpeaker: VoiceConfirmationSpeaker,
    private val diagnosticLogStore: DiagnosticLogStore,
    private val rpcManager: RpcManager,
) : ViewModel() {

    private val TAG = "VoiceRpcViewModel"

    private val _uiState = MutableStateFlow(
        VoiceRpcUiState(
            hasRecordAudioPermission = checkRecordAudioPermission(),
        ),
    )
    /** Emits the current [VoiceRpcUiState] snapshot. */
    val uiState: StateFlow<VoiceRpcUiState> = _uiState.asStateFlow()

    private var voiceJob: Job? = null
    private var confirmationJob: Job? = null
    private var llmJob: Job? = null

    init {
        viewModelScope.launch {
            confirmationSpeaker.isSpeaking.collect { speaking ->
                _uiState.update { it.copy(isSpeakingConfirmation = speaking) }
            }
        }
    }

    /**
     * Refreshes permission state (useful when returning from system App Info settings).
     */
    fun refreshPermissionState() {
        _uiState.update { it.copy(hasRecordAudioPermission = checkRecordAudioPermission()) }
    }

    /**
     * Toggles continuous hands-free mode on or off.
     *
     * When enabled, the microphone re-arms automatically after each completed voice turn
     * without requiring user interaction. When disabled, each turn requires an explicit tap.
     *
     * @param enabled Whether continuous mode should be active.
     */
    fun setContinuousMode(enabled: Boolean) {
        diagnosticLogStore.record(
            "Voice",
            "Continuous mode ${if (enabled) "enabled" else "disabled"}",
        )
        _uiState.update { it.copy(continuousMode = enabled) }
        if (enabled && checkRecordAudioPermission() && voiceJob?.isActive != true) {
            startVoiceCommandInternal()
        }
    }

    /**
     * Handles the user tapping [VoiceRpcHomeCard] or toggling Voice RPC.
     *
     * Behavior:
     * 1. Cancels active speech synthesis so TTS and microphone never overlap.
     * 2. If a voice turn is active, stops it and returns to idle.
     * 3. If `RECORD_AUDIO` is granted, starts a new voice command turn.
     * 4. Otherwise, requests runtime permission via [onRequestSystemPermission].
     *
     * @param onRequestSystemPermission Invoked when the Compose permission launcher should open.
     */
    fun onVoiceRpcTriggered(onRequestSystemPermission: () -> Unit) {
        // Cancel active speech synthesis first so TTS and microphone never overlap.
        confirmationSpeaker.stopSpeaking()

        diagnosticLogStore.record("Voice", "Voice RPC triggered by user")

        if (voiceJob?.isActive == true) {
            stopVoiceListening()
            return
        }

        if (checkRecordAudioPermission()) {
            startVoiceCommandInternal()
        } else {
            _uiState.update { it.copy(hasRecordAudioPermission = false) }
            onRequestSystemPermission()
        }
    }

    /**
     * Handles the result returned by `ActivityResultContracts.RequestPermission()`.
     *
     * @param isGranted True if the user granted `RECORD_AUDIO`.
     * @param shouldShowRationale True if Android indicates a rationale dialog should be shown
     * when permission is denied and not permanently blocked.
     */
    fun onPermissionResult(isGranted: Boolean, shouldShowRationale: Boolean) {
        _uiState.update {
            it.copy(
                hasRecordAudioPermission = isGranted,
                showPermissionRationaleDialog = !isGranted && shouldShowRationale,
            )
        }
        if (isGranted) {
            diagnosticLogStore.record("Voice", "RECORD_AUDIO permission granted")
            startVoiceCommandInternal()
        } else {
            diagnosticLogStore.record("Voice", "RECORD_AUDIO permission denied")
            _uiState.update { it.copy(voiceRpcEnabled = false) }
        }
    }

    fun dismissRationaleDialog() {
        _uiState.update { it.copy(showPermissionRationaleDialog = false) }
    }

    /**
     * Stops the active voice turn, cancels TTS, and returns the UI to idle.
     *
     * Called when:
     * - The user taps the card while a turn is in progress.
     * - The screen is paused ([Lifecycle.Event.ON_STOP]).
     * - [VoiceRpcViewModel] is cleared ([ViewModel.onCleared]).
     */
    fun stopVoiceListening() {
        val wasActive = voiceJob?.isActive == true
        voiceJob?.cancel()
        voiceJob = null
        confirmationJob?.cancel()
        confirmationJob = null
        confirmationSpeaker.stopSpeaking()
        diagnosticLogStore.record("Voice", "Voice listening stopped by user")
        _uiState.update {
            it.copy(
                voiceRpcEnabled = false,
                isSpeakingConfirmation = false,
                turnState = null,
            )
        }
        if (wasActive) {
            speakConfirmationNonOverlapping("Voice listening cancelled", autoRelisten = false)
        }
    }

    /**
     * Starts a single voice command turn.
     *
     * Cancels any in-flight voice job and confirmation job, stops TTS, then launches
     * [HybridAssistantRouter.executeVoiceCommand] inside a coroutine. Each emitted
     * [VoiceRpcTurnState] is applied to [uiState] and logged to [DiagnosticLogStore].
     *
     * Terminal states ([VoiceRpcTurnState.Completed] and [VoiceRpcTurnState.Failed]) trigger
     * spoken confirmation via [speakConfirmationNonOverlapping]. When [continuousMode] is
     * enabled and TTS completes, the microphone re-arms automatically for the next turn.
     */
    private fun startVoiceCommandInternal() {
        voiceJob?.cancel()
        confirmationJob?.cancel()
        confirmationSpeaker.stopSpeaking()

        _uiState.update {
            it.copy(
                voiceRpcEnabled = true,
                turnState = VoiceRpcTurnState.Listening,
            )
        }

        voiceJob = viewModelScope.launch {
            hybridAssistantRouter.executeVoiceCommand().collect { state ->
                val isTerminal = state is VoiceRpcTurnState.Completed ||
                    state is VoiceRpcTurnState.Failed

                _uiState.update { current ->
                    current.copy(
                        voiceRpcEnabled = !isTerminal || current.continuousMode,
                        turnState = state,
                    )
                }

                when (state) {
                    is VoiceRpcTurnState.Listening ->
                        diagnosticLogStore.record("Voice", "Listening for voice command")
                    is VoiceRpcTurnState.Transcribing ->
                        diagnosticLogStore.record("Voice", "Transcribing: ${state.partialText}")
                    is VoiceRpcTurnState.ExecutingTool ->
                        diagnosticLogStore.record("Voice", "Executing tool: ${state.toolName}")
                    is VoiceRpcTurnState.StreamingResponse ->
                        diagnosticLogStore.record("Voice", "Streaming response: ${state.partialReply}")
                    is VoiceRpcTurnState.Completed -> {
                        diagnosticLogStore.record(
                            "Voice",
                            "Command completed: ${state.transcript} -> ${state.reply}",
                        )
                        val spokenMessage = state.reply.trim().ifEmpty {
                            "Updated RPC from ${state.transcript}"
                        }
                        speakConfirmationNonOverlapping(spokenMessage, autoRelisten = true)
                    }
                    is VoiceRpcTurnState.Failed -> {
                        diagnosticLogStore.record("Voice", "Command failed: ${state.reason}")
                        // Speak failure reason so the user knows what happened without looking.
                        speakConfirmationNonOverlapping(
                            "Voice command failed: ${state.reason}",
                            autoRelisten = true,
                        )
                    }
                    is VoiceRpcTurnState.DownloadingModel -> {
                        diagnosticLogStore.record(
                            "Voice",
                            "Downloading model: ${state.bytesDownloaded} bytes",
                        )
                    }
                }
            }
        }
    }

    /**
     * Speaks [message] via [VoiceConfirmationSpeaker] without overlapping any active TTS.
     *
     * After TTS completes, if [autoRelisten] is `true` and [continuousMode] is enabled,
     * the microphone re-arms automatically for the next voice turn.
     *
     * @param message Confirmation or failure message to speak aloud.
     * @param autoRelisten Whether to start listening again after TTS finishes (continuous mode only).
     */
    private fun speakConfirmationNonOverlapping(message: String, autoRelisten: Boolean = false) {
        confirmationJob?.cancel()
        confirmationJob = viewModelScope.launch {
            confirmationSpeaker.speakAndAwaitCompletion(message)
            if (autoRelisten && _uiState.value.continuousMode) {
                // Small delay to ensure TTS audio has fully stopped before opening the mic.
                // This prevents the microphone from picking up Kizzy-Enhanced's own voice.
                kotlinx.coroutines.delay(300L)
                if (_uiState.value.continuousMode && voiceJob?.isActive != true) {
                    diagnosticLogStore.record("Voice", "Auto re-listening for next command")
                    startVoiceCommandInternal()
                }
            }
        }
    }

    private fun checkRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Toggles a built-in RPC instance on/off by adding or removing it from the active
     * instance set. Built-in instances always exist in [Prefs.getHomeRpcInstances]; this
     * only flips their active state so presence starts/stops without mutating the
     * instance registry.
     */
    private fun toggleBuiltInRpcInstance(instanceId: String, rpcType: RpcType, enabled: Boolean) {
        if (enabled) {
            rpcManager.switchToInstance(instanceId, rpcType)
        } else {
            rpcManager.stopInstance(instanceId, rpcType)
        }
    }

    override fun onCleared() {
        voiceJob?.cancel()
        confirmationJob?.cancel()
        llmJob?.cancel()
        confirmationSpeaker.shutdown()
        super.onCleared()
    }

    /**
     * Attempts deterministic hands-free action execution before or when LLM/LiteRT-LM is unavailable.
     *
     * @param input Raw spoken transcript or text command.
     * @param readOnlyLogSnapshot Optional read-only log or screen text for diagnosis.
     * @return True if a deterministic action handled [input] and updated UI state.
     */
    fun tryExecuteDeterministicCommand(
        input: String,
        readOnlyLogSnapshot: String? = null,
    ): Boolean {
        val action = KizzyAssistantIntentParser.parse(
            rawInput = input,
            readOnlyLogContext = readOnlyLogSnapshot,
        ) ?: return false
        val executor = KizzyAssistantExecutor(
            onToggleRpcFeature = { feature, enabled ->
                val key = feature.lowercase()
                when {
                    key in setOf("media", "media rpc", "media_rpc") -> {
                        if (enabled) {
                            rpcManager.switchToInstance(RPC_INSTANCE_MEDIA, RpcType.MediaRpc)
                        } else {
                            rpcManager.stopInstance(RPC_INSTANCE_MEDIA, RpcType.MediaRpc)
                        }
                        true
                    }
                    key in setOf("voice", "voice rpc", "voice_to_rpc") -> {
                        Prefs[Prefs.VOICE_RPC_ENABLED] = enabled
                        true
                    }
                    key in setOf("manual", "manual rpc", "manual_rpc") -> {
                        toggleBuiltInRpcInstance(RPC_INSTANCE_MANUAL, RpcType.ManualRpc, enabled)
                        true
                    }
                    key in setOf("custom", "custom rpc", "custom_rpc") -> {
                        toggleBuiltInRpcInstance(RPC_INSTANCE_CUSTOM, RpcType.CustomRpc, enabled)
                        true
                    }
                    key in setOf("app detection", "app_detection", "app_detection_rpc") -> {
                        toggleBuiltInRpcInstance(RPC_INSTANCE_APP_DETECTION, RpcType.AppDetectionRpc, enabled)
                        true
                    }
                    else -> false
                }
            },
            onControlScrobbler = { service, enabled ->
                val target = service.lowercase().replace(".", "")
                if (enabled == null) {
                    return@KizzyAssistantExecutor when (target) {
                        "lastfm" -> "Last.fm is ${if (Prefs[Prefs.LASTFM_ENABLED, false]) "enabled" else "disabled"}."
                        "librefm" -> "Libre.fm is ${if (Prefs[Prefs.LIBREFM_ENABLED, false]) "enabled" else "disabled"}."
                        "listenbrainz" -> "ListenBrainz is ${if (Prefs[Prefs.LISTENBRAINZ_ENABLED, false]) "enabled" else "disabled"}."
                        else -> null
                    }
                }
                when (target) {
                    "lastfm" -> {
                        Prefs[Prefs.LASTFM_ENABLED] = enabled
                        "Last.fm ${if (enabled) "enabled" else "disabled"}."
                    }
                    "librefm" -> {
                        Prefs[Prefs.LIBREFM_ENABLED] = enabled
                        "Libre.fm ${if (enabled) "enabled" else "disabled"}."
                    }
                    "listenbrainz" -> {
                        Prefs[Prefs.LISTENBRAINZ_ENABLED] = enabled
                        "ListenBrainz ${if (enabled) "enabled" else "disabled"}."
                    }
                    else -> null
                }
            },
            onChangeTheme = { theme, colorSpace, customColors ->
                when (theme.lowercase()) {
                    "dark", "on" -> {
                        modifyDarkThemePreference(DarkThemePreference.ON)
                        true
                    }
                    "light", "off" -> {
                        modifyDarkThemePreference(DarkThemePreference.OFF)
                        true
                    }
                    "system", "follow_system" -> {
                        modifyDarkThemePreference(DarkThemePreference.FOLLOW_SYSTEM)
                        true
                    }
                    else -> {
                        val space = colorSpace?.let { WideColorSpaceKey.fromId(it) }
                            ?: WideColorSpaceKey.entries.firstOrNull {
                                theme.contains(it.id, ignoreCase = true) || theme.contains(it.label, ignoreCase = true)
                            }
                        if (space != null) {
                            val wideColors = customColors.take(3).mapNotNull { colorStr ->
                                WideColor.parse(colorStr)?.let { wc ->
                                    if (wc.space == WideColorSpaceKey.SRGB && colorSpace != null) {
                                        wc.copy(space = space)
                                    } else wc
                                }
                            }
                            when (wideColors.size) {
                                0 -> {
                                    modifyCustomThreeWideColors(
                                        primary = WideColor(space, 0.4f, 0.3f, 0.65f, 1f),
                                        enabled = true,
                                    )
                                }
                                1 -> modifyCustomThreeWideColors(primary = wideColors[0], enabled = true)
                                2 -> modifyCustomThreeWideColors(primary = wideColors[0], secondary = wideColors[1], enabled = true)
                                else -> modifyCustomThreeWideColors(
                                    primary = wideColors[0],
                                    secondary = wideColors[1],
                                    tertiary = wideColors[2],
                                    enabled = true,
                                )
                            }
                            true
                        } else {
                            false
                        }
                    }
                }
            },
            onChangeLanguage = { lang ->
                val normalized = lang.trim().lowercase()
                if (normalized == "system" || normalized == "default") {
                    Prefs[Prefs.LANGUAGE] = 0
                    true
                } else {
                    var matchedKey: Int? = null
                    for (i in 0 until languages.size()) {
                        val key = languages.keyAt(i)
                        val tag = languages.valueAt(i)
                        if (tag.equals(normalized, ignoreCase = true)) {
                            matchedKey = key
                            break
                        }
                    }
                    if (matchedKey != null) {
                        Prefs[Prefs.LANGUAGE] = matchedKey
                        true
                    } else {
                        false
                    }
                }
            },
            onReadDiagnosticLogs = {
                // Safely inspect recent diagnostic entries without mutating read-only log state.
                runCatching {
                    val store = diagnosticLogStore
                    val method = store.javaClass.methods.firstOrNull {
                        it.parameterCount == 0 && (
                            it.name.contains("snapshot", true) ||
                                it.name.contains("dump", true) ||
                                it.name.contains("entries", true) ||
                                it.name.contains("logs", true)
                        )
                    }
                    method?.invoke(store)?.toString().orEmpty()
                }.getOrDefault("")
            },
            onAddRpc = { name, details, cloneInstance ->
                val instances = Prefs.getHomeRpcInstances()
                val target = if (cloneInstance && name != null) {
                    instances.firstOrNull { it.label.equals(name, ignoreCase = true) }
                        ?: instances.firstOrNull { it.id.equals(name, ignoreCase = true) }
                } else null
                val newInstance = if (target != null) {
                    RpcInstance(
                        id = RpcInstance.newId(target.type),
                        type = target.type,
                        label = name?.takeIf { it.isNotEmpty() } ?: "${target.label} (clone)",
                        config = target.config,
                        appId = target.appId,
                        oauthIndex = target.oauthIndex,
                    )
                } else {
                    RpcInstance(
                        id = RpcInstance.newId("custom_rpc"),
                        type = "custom_rpc",
                        label = name ?: "New RPC",
                        config = details.orEmpty(),
                        appId = "",
                        oauthIndex = -1,
                    )
                }
                Prefs.addHomeRpcInstance(newInstance)
                true
            },
            onEditRpcSettings = { title, details, state, timerMode ->
                var applied = false
                if (title != null) {
                    Prefs[Prefs.MANUAL_RPC_TEMPLATE_NAME] = title
                    applied = true
                }
                if (details != null) {
                    Prefs[Prefs.MANUAL_RPC_TEMPLATE_DETAILS] = details
                    applied = true
                }
                if (state != null) {
                    Prefs[Prefs.MANUAL_RPC_TEMPLATE_STATE] = state
                    applied = true
                }
                if (timerMode != null) {
                    Prefs[Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS] = timerMode.equals("timestamps", ignoreCase = true)
                    applied = true
                }
                applied
            },
        )
        val result = executor.execute(action)
        _uiState.update {
            it.copy(
                turnState = VoiceRpcTurnState.Completed(
                    transcript = input,
                    reply = result.spokenOrDisplayReply,
                ),
                lastReply = result.spokenOrDisplayReply,
            )
        }
        val _ = runCatching {
            diagnosticLogStore.record("Assistant", "Action ${action::class.simpleName}: ${result.spokenOrDisplayReply}")
        }
        return true
    }

    /**
     * Submits a typed or agent text command through deterministic hands-free execution,
     * falling back to the on-device LLM agent (Gemma 4 E2B / LiteRT-LM) for natural language
     * understanding when no deterministic rule matches.
     *
     * @param rawPrompt Raw text command from the assistant bottom sheet.
     */
    fun submitTextCommand(rawPrompt: String) {
        val prompt = rawPrompt.trim()
        if (prompt.isEmpty()) return
        // Fast path: deterministic command parser (instant, zero-latency toggles)
        if (tryExecuteDeterministicCommand(prompt)) return
        // Smart path: fall back to on-device LLM agent for natural language
        diagnosticLogStore.record("Voice", "Fallback to LLM agent: $prompt")
        // Cancel any in-flight LLM job so rapid taps don't race or corrupt responses.
        llmJob?.cancel()
        confirmationJob?.cancel()
        confirmationSpeaker.stopSpeaking()
        _uiState.update {
            it.copy(
                voiceRpcEnabled = true,
                turnState = VoiceRpcTurnState.ExecutingTool(toolName = "llm"),
            )
        }
        llmJob = viewModelScope.launch {
            try {
                val result = hybridAssistantRouter.executeTextPrompt(
                    prompt = prompt,
                    onPartialText = { partial ->
                        _uiState.update { current ->
                            current.copy(
                                turnState = VoiceRpcTurnState.StreamingResponse(partialReply = partial),
                            )
                        }
                    },
                    onToolExecuting = { toolName ->
                        diagnosticLogStore.record("Voice", "LLM tool: $toolName")
                        _uiState.update { current ->
                            current.copy(
                                turnState = VoiceRpcTurnState.ExecutingTool(toolName = toolName),
                            )
                        }
                    },
                )
                when {
                    result.isSuccess -> {
                        val reply = result.getOrNull()?.takeIf { it.isNotEmpty() }
                            ?: "I'm not sure how to help with that."
                        _uiState.update { it.copy(
                            turnState = VoiceRpcTurnState.Completed(transcript = prompt, reply = reply),
                            lastReply = reply,
                        ) }
                    }
                    result.isFailure -> {
                        val error = result.exceptionOrNull()?.message ?: "Unknown error"
                        Log.e(TAG, "LLM error: $error")
                        diagnosticLogStore.record("Voice", "LLM error: $error")
                        _uiState.update { it.copy(
                            turnState = VoiceRpcTurnState.Completed(transcript = prompt,
                                reply = "Sorry, I couldn't process that right now. Please try again."),
                            lastReply = "Sorry, I couldn't process that right now. Please try again.",
                        ) }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "LLM exception: ${e.message}", e)
                diagnosticLogStore.record("Voice", "LLM exception: ${e.message}")
                _uiState.update { it.copy(
                    turnState = VoiceRpcTurnState.Completed(transcript = prompt,
                        reply = "Sorry, I couldn't process that right now. Please try again."),
                    lastReply = "Sorry, I couldn't process that right now. Please try again.",
                ) }
            }
        }
    }
}
