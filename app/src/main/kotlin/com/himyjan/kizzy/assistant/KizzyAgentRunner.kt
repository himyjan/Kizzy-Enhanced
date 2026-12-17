/*
 *
 * ******************************************************************
 * *  *  * KizzyAgentRunner.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant

import android.app.Application
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.mlkit.genai.agent.Agent
import com.google.mlkit.genai.agent.AgentCompactionConfig
import com.google.mlkit.genai.agent.AgentEvent.FunctionCall
import com.google.mlkit.genai.agent.AgentEvent.FunctionResponse
import com.google.mlkit.genai.agent.AgentEvent.TextMessage
import com.google.mlkit.genai.agent.AgentRunner
import com.google.mlkit.genai.agent.AgentSessionStore
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Content
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import com.himyjan.kizzy.assistant.model.ConversationTurnUi
import com.himyjan.kizzy.assistant.model.KizzyActionStepCategory
import com.himyjan.kizzy.assistant.model.KizzyActionStepStatus
import com.himyjan.kizzy.assistant.model.KizzyAgentUiState
import com.himyjan.kizzy.assistant.model.KizzyAssistantOverlayState
import com.himyjan.kizzy.assistant.model.KizzyHighlightedEntity
import com.himyjan.kizzy.assistant.model.ToolExecutionRecord
import com.himyjan.kizzy.assistant.model.UserActionStep
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "KizzyAgentRunner"
private const val DEFAULT_MODEL_TOKEN_LIMIT = 32_000L
private const val COMPACTION_THRESHOLD_RATIO = 0.75f
private const val MIN_COMPACTION_THRESHOLD = 4096

/**
 * ViewModel orchestrating Kizzy's on-device Discord Rich Presence assistant.
 *
 * Uses ML Kit Agent API's native Android AppFunctions integration
 * (`Agent.builder().enableAppFunctions(true)`) to let system Gemini control:
 * - Discord Rich Presence (set status, activate preset, stop presence, read status)
 * - RPC watchers (enable/disable media, manual, custom, app detection)
 * - Saved RPC profiles (create, update, delete, clone, reorder)
 * - RPC instance lifecycle (start, stop, restart instances)
 * - Allow-listed settings and feature flags
 *
 * Mirrors jetpacker's TravelAssistantViewModel pattern with real-time visual agent progress,
 * tool execution tracking, and live voice transcript.
 */
@HiltViewModel
class KizzyAgentRunner @Inject constructor(
    application: Application,
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow<KizzyAgentUiState>(KizzyAgentUiState.Idle)
    /** Emits the current assistant lifecycle state (Thinking, ExecutingTool, Success, Error). */
    val uiState: StateFlow<KizzyAgentUiState> = _uiState.asStateFlow()

    private val _overlayState =
        MutableStateFlow<KizzyAssistantOverlayState>(KizzyAssistantOverlayState.Collapsed)
    /** Emits the ambient assistant overlay state (Listening, PerformingActions, etc.). */
    val overlayState: StateFlow<KizzyAssistantOverlayState> = _overlayState.asStateFlow()

    private val _conversationTurns = MutableStateFlow<List<ConversationTurnUi>>(emptyList())
    val conversationTurns: StateFlow<List<ConversationTurnUi>> = _conversationTurns.asStateFlow()

    private val runnerMutex = Mutex()
    private var runner: AgentRunner? = null
    private var sessionId: String = UUID.randomUUID().toString()

    /**
     * System instruction that tells the on-device model what Kizzy can do and which tools to call.
     * Kept concise for small on-device models (Gemma 4 E2B / Gemini Nano).
     */
    private val agentInstructions = """
        You are Kizzy Enhanced's on-device Discord Rich Presence assistant.
        Help users manage their Discord status, RPC watchers, saved profiles, and app settings.

        Rules:
        1. Always use tools to answer questions or perform actions.
        2. When asked to set Discord status, call setCustomStatus with title, activityType, optional details/state.
        3. When asked to activate a preset, call activatePreset with the preset name.
        4. When asked to turn watchers on/off, call setWatchMode with mode and enabled.
        5. When asked to read current presence, call getPresenceStatus.
        6. When asked to stop all presence, call stopPresence.
        7. When asked to manage settings, call updateSetting with allowed keys (show_cover_art, show_channel_icon, enable_timestamps, activity_type, hide_on_pause, large_text).
        8. When asked to toggle features, call setFeatureEnabled with feature and enabled.
        9. When asked to manage profiles, call createProfile/updateProfile/deleteProfile/cloneProfile/reorderProfiles.
        10. When asked to control instances, call controlRpcInstance with instanceId and operation.
        11. Keep responses short (1-2 sentences). Plain text only, no markdown asterisks or internal IDs.
        12. Do not repeat tool calls with identical arguments. Finish turn immediately after tool results.
        13. Never ask for login, logout, OAuth, tokens, credentials, or scrobbling — those are out of scope.
        """.trimIndent()

    /**
     * Checks whether on-device model generation is supported and available.
     * Triggers download if the model is in DOWNLOADABLE state.
     */
    suspend fun isSupported(): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val model = previewGenerativeModel
                val status = model.checkStatus()
                if (status == FeatureStatus.DOWNLOADABLE) {
                    Log.i(TAG, "On-device model is DOWNLOADABLE. Starting download...")
                    model.download().collect { dStatus ->
                        Log.d(TAG, "Model download progress: $dStatus")
                    }
                    model.checkStatus() == FeatureStatus.AVAILABLE
                } else {
                    status == FeatureStatus.AVAILABLE
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error checking model support status", e)
                false
            }
        }

    /** Sample prompts shown in the idle state to help users discover capabilities. */
    val samplePrompts: List<String> =
        listOf(
            "Set my Discord status to Gaming",
            "Activate the Coding preset",
            "Turn on Media RPC watcher",
            "Stop all Discord presence",
            "Show me my current presence status",
            "Enable cover art and timestamps",
            "Create a new profile called Work Mode",
        )

    private val previewGenerativeModel: GenerativeModel by lazy {
        val previewFastConfig = generationConfig {
            modelConfig = modelConfig {
                releaseStage = ModelReleaseStage.PREVIEW
                preference = ModelPreference.FAST
            }
        }
        Generation.getClient(previewFastConfig)
    }

    private suspend fun buildCompactionConfig(): AgentCompactionConfig {
        val tokenLimit =
            try {
                previewGenerativeModel.getTokenLimit().takeIf { it > 0 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not read model token limit; using fallback", e)
                null
            } ?: DEFAULT_MODEL_TOKEN_LIMIT
        val tokenThreshold =
            (tokenLimit.toDouble() * COMPACTION_THRESHOLD_RATIO).toInt().coerceAtLeast(MIN_COMPACTION_THRESHOLD)
        return AgentCompactionConfig.withTokenThreshold(
            tokenThreshold = tokenThreshold,
            eventRetentionSize = AgentCompactionConfig.DEFAULT_EVENT_RETENTION_SIZE,
            strategy = AgentCompactionConfig.Strategy.SLIDING_WINDOW,
        )
    }

    @VisibleForTesting
    internal suspend fun getOrInitRunner(): AgentRunner = runnerMutex.withLock {
        runner
            ?: run {
                val compactionConfig = buildCompactionConfig()

                val agent =
                    Agent.builder()
                        .setName("KizzyAssistant")
                        .setInstructions(agentInstructions)
                        .setMaxTurns(6)
                        .setCompactionConfig(compactionConfig)
                        .enableAppFunctions(true)
                        .build()

                val appContext = requireNotNull(getApplication())
                val newRunner =
                    AgentRunner(
                        context = appContext,
                        agent = agent,
                        generativeModel = previewGenerativeModel,
                    )
                runner = newRunner
                newRunner
            }
    }

    /**
     * Submits a user prompt to the on-device assistant with real-time visual progress.
     * Mirrors jetpacker's sendPrompt with FunctionCall/FunctionResponse event handling.
     */
    fun sendPrompt(userPrompt: String) {
        val trimmedPrompt = userPrompt.trim()
        if (trimmedPrompt.isEmpty()) return

        val now = System.currentTimeMillis()
        Log.i(TAG, "User prompt: '$trimmedPrompt'")
        _uiState.value = KizzyAgentUiState.Thinking("Planning Kizzy actions...")

        val isAlreadyConversational = _conversationTurns.value.isNotEmpty()

        // Initialize overlay with first action step
        if (isAlreadyConversational) {
            _overlayState.value =
                KizzyAssistantOverlayState.Conversational(
                    turns = _conversationTurns.value,
                    activeSteps =
                        listOf(
                            UserActionStep(
                                category = inferInitialCategory(trimmedPrompt),
                                status = KizzyActionStepStatus.IN_PROGRESS,
                                title = inferInitialStepTitle(trimmedPrompt),
                            )
                        ),
                )
        } else {
            _overlayState.value =
                KizzyAssistantOverlayState.PerformingActions(
                    userPrompt = trimmedPrompt,
                    steps =
                        listOf(
                            UserActionStep(
                                category = inferInitialCategory(trimmedPrompt),
                                status = KizzyActionStepStatus.IN_PROGRESS,
                                title = inferInitialStepTitle(trimmedPrompt),
                            )
                        ),
                )
        }

        viewModelScope.launch {
            val currentToolExecutions = mutableListOf<ToolExecutionRecord>()
            val userActionSteps = mutableListOf<UserActionStep>()
            var activeHighlightedEntity: KizzyHighlightedEntity? = null
            val accumulatedText = StringBuilder()
            try {
                val activeRunner = getOrInitRunner()
                val session = activeRunner.getOrCreateSession(sessionId)
                session.runAsync(Content.builder().text(trimmedPrompt).build()).collect { event ->
                    when (event) {
                        is FunctionCall -> {
                            Log.i(TAG, "Agent calling tool '${event.name}' with args: ${event.args}")
                            val cleanName = cleanToolName(event.name)

                            val isDuplicate = currentToolExecutions.any { existing ->
                                val existingClean = cleanToolName(existing.name)
                                existingClean == cleanName &&
                                    areToolArgsEquivalent(cleanName, existing.args, event.args)
                            }

                            val record = ToolExecutionRecord(name = event.name, args = event.args)
                            if (!isDuplicate) {
                                currentToolExecutions.add(record)
                                userActionSteps.add(
                                    toInProgressUserStep(record.id, cleanName, event.args)
                                )
                            }

                            _uiState.value =
                                KizzyAgentUiState.ExecutingTool(
                                    toolName = event.name,
                                    args = event.args,
                                    executedTools = currentToolExecutions.toList(),
                                )
                            updateOverlay(
                                isAlreadyConversational = isAlreadyConversational,
                                userPrompt = trimmedPrompt,
                                steps = userActionSteps.toList(),
                            )
                        }
                        is FunctionResponse -> {
                            Log.i(TAG, "Tool '${event.name}' returned: ${event.response}")

                            val index = currentToolExecutions.indexOfLast { it.name == event.name }
                            if (index != -1) {
                                val updatedRecord = currentToolExecutions[index].copy(response = event.response)
                                currentToolExecutions[index] = updatedRecord
                                val stepIndex = userActionSteps.indexOfFirst { it.id == updatedRecord.id }
                                if (stepIndex != -1) {
                                    userActionSteps[stepIndex] =
                                        toCompletedUserStep(
                                            id = updatedRecord.id,
                                            cleanToolName = cleanToolName(event.name),
                                            args = updatedRecord.args,
                                            result = event.response,
                                        )
                                }
                            }

                            _uiState.value =
                                KizzyAgentUiState.ExecutingTool(
                                    toolName = event.name,
                                    args = event.response,
                                    executedTools = currentToolExecutions.toList(),
                                )
                            updateOverlay(
                                isAlreadyConversational = isAlreadyConversational,
                                userPrompt = trimmedPrompt,
                                steps = userActionSteps.toList(),
                            )

                            // Extract structured entities for UI highlighting
                            activeHighlightedEntity = extractHighlightedEntity(
                                cleanToolName = cleanToolName(event.name),
                                response = event.response,
                            )
                        }
                        is TextMessage -> {
                            if (event.isPartial) {
                                accumulatedText.append(event.text)
                            } else {
                                accumulatedText.clear()
                                accumulatedText.append(event.text)
                            }
                        }
                    }
                }

                completeTurnWithResults(
                    trimmedPrompt = trimmedPrompt,
                    rawAnswer = accumulatedText.toString(),
                    currentToolExecutions = currentToolExecutions,
                    userActionSteps = userActionSteps,
                    activeHighlightedEntity = activeHighlightedEntity,
                    isAlreadyConversational = isAlreadyConversational,
                    startTime = System.currentTimeMillis(),
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error executing Kizzy assistant turn", e)
                val isMaxTurns =
                    e is GenAiException &&
                        (e.errorCode == GenAiException.ErrorCode.MAX_TURNS_EXCEEDED || e.errorCode == -112)
                if (isMaxTurns && currentToolExecutions.isNotEmpty()) {
                    Log.w(TAG, "Agent hit max turns; completing turn gracefully.")
                    completeTurnWithResults(
                        trimmedPrompt = trimmedPrompt,
                        rawAnswer = accumulatedText.toString(),
                        currentToolExecutions = currentToolExecutions,
                        userActionSteps = userActionSteps,
                        activeHighlightedEntity = activeHighlightedEntity,
                        isAlreadyConversational = isAlreadyConversational,
                        startTime = System.currentTimeMillis(),
                    )
                } else {
                    _uiState.value = KizzyAgentUiState.Error(e.message ?: "Failed to process assistant request.")
                    _overlayState.value = KizzyAssistantOverlayState.Collapsed
                }
            }
        }
    }

    private fun updateOverlay(
        isAlreadyConversational: Boolean,
        userPrompt: String,
        steps: List<UserActionStep>,
    ) {
        if (isAlreadyConversational) {
            _overlayState.value =
                KizzyAssistantOverlayState.Conversational(
                    turns = _conversationTurns.value,
                    activeSteps = steps,
                )
        } else {
            _overlayState.value =
                KizzyAssistantOverlayState.PerformingActions(
                    userPrompt = userPrompt,
                    steps = steps,
                )
        }
    }

    private fun cleanToolName(name: String): String =
        name.removePrefix("BaseKizzyAppFunctionsAppFunctionService_")
            .removePrefix("KizzyAppFunctionsAppFunctionService_")
            .substringAfterLast('.')

    private fun areToolArgsEquivalent(toolName: String, existingArgs: Map<String, Any?>, newArgs: Map<String, Any?>): Boolean {
        if (existingArgs.size != newArgs.size) return false
        return existingArgs.all { (k, v) -> newArgs[k] == v }
    }

    private fun toInProgressUserStep(id: String, toolName: String, args: Map<String, Any?>): UserActionStep {
        return UserActionStep(
            id = id,
            category = categorizeTool(toolName),
            status = KizzyActionStepStatus.IN_PROGRESS,
            title = stepTitle(toolName, args),
        )
    }

    private fun toCompletedUserStep(
        id: String,
        cleanToolName: String,
        args: Map<String, Any?>,
        result: Map<String, Any?>,
    ): UserActionStep {
        val success = result["success"] as? Boolean ?: true
        val message = result["message"] as? String ?: ""
        return UserActionStep(
            id = id,
            category = categorizeTool(cleanToolName),
            status = if (success) KizzyActionStepStatus.COMPLETED else KizzyActionStepStatus.FAILED,
            title = stepTitle(cleanToolName, args),
            subtitle = if (success) message else "Failed: $message",
        )
    }

    private fun categorizeTool(toolName: String): KizzyActionStepCategory =
        when (toolName) {
            "setCustomStatus", "activatePreset", "stopPresence", "getPresenceStatus" -> KizzyActionStepCategory.PRESENCE
            "setWatchMode" -> KizzyActionStepCategory.WATCHER
            "updateSetting" -> KizzyActionStepCategory.SETTING
            "setFeatureEnabled" -> KizzyActionStepCategory.FEATURE
            "createProfile", "updateProfile", "deleteProfile", "cloneProfile", "reorderProfiles" -> KizzyActionStepCategory.PROFILE
            "controlRpcInstance" -> KizzyActionStepCategory.INSTANCE
            else -> KizzyActionStepCategory.PRESENCE
        }

    private fun stepTitle(toolName: String, args: Map<String, Any?>): String =
        when (toolName) {
            "setCustomStatus" -> "Set Discord status to '${args["title"]}'"
            "activatePreset" -> "Activate preset '${args["presetName"]}'"
            "stopPresence" -> "Stop all Discord presence"
            "getPresenceStatus" -> "Read presence status"
            "setWatchMode" -> "${args["mode"]} watcher ${if (args["enabled"] == true) "on" else "off"}"
            "updateSetting" -> "Update setting '${args["key"]}'"
            "setFeatureEnabled" -> "${args["feature"]} ${if (args["enabled"] == true) "enabled" else "disabled"}"
            "createProfile" -> "Create profile '${args["name"]}'"
            "updateProfile" -> "Update profile '${args["id"]}'"
            "deleteProfile" -> "Delete profile '${args["id"]}'"
            "cloneProfile" -> "Clone profile '${args["sourceId"]}'"
            "reorderProfiles" -> "Reorder profiles"
            "controlRpcInstance" -> "${args["operation"]} instance '${args["instanceId"]}'"
            else -> toolName
        }

    private fun extractHighlightedEntity(cleanToolName: String, response: Map<String, Any?>): KizzyHighlightedEntity? {
        val success = response["success"] as? Boolean ?: true
        val message = response["message"] as? String ?: ""
        return when (cleanToolName) {
            "setCustomStatus" ->
                if (success) KizzyHighlightedEntity.PresenceHighlight(status = "updated", message = message) else null
            "setWatchMode" ->
                if (success) KizzyHighlightedEntity.WatcherHighlight(
                    watcher = response["mode"]?.toString() ?: "",
                    enabled = response["enabled"] as? Boolean ?: false,
                    message = message,
                ) else null
            "createProfile" ->
                if (success) KizzyHighlightedEntity.ProfileHighlight(
                    profileName = response["name"]?.toString() ?: "",
                    operation = "created",
                    profileId = response["newId"]?.toString() ?: "",
                ) else null
            "updateProfile", "deleteProfile", "cloneProfile" ->
                if (success) KizzyHighlightedEntity.ProfileHighlight(
                    profileName = response["name"]?.toString() ?: "",
                    operation = cleanToolName,
                    profileId = response["id"]?.toString() ?: "",
                ) else null
            "controlRpcInstance" ->
                if (success) KizzyHighlightedEntity.InstanceHighlight(
                    instanceId = response["instanceId"]?.toString() ?: "",
                    operation = response["operation"]?.toString() ?: "",
                    message = message,
                ) else null
            else -> null
        }
    }

    private fun inferInitialCategory(prompt: String): KizzyActionStepCategory {
        val lower = prompt.lowercase()
        return when {
            lower.contains("status") || lower.contains("presence") || lower.contains("discord") -> KizzyActionStepCategory.PRESENCE
            lower.contains("watcher") || lower.contains("media rpc") || lower.contains("app detection") || lower.contains("manual rpc") -> KizzyActionStepCategory.WATCHER
            lower.contains("setting") || lower.contains("cover art") || lower.contains("timestamp") -> KizzyActionStepCategory.SETTING
            lower.contains("feature") || lower.contains("enable") || lower.contains("disable") -> KizzyActionStepCategory.FEATURE
            lower.contains("profile") -> KizzyActionStepCategory.PROFILE
            lower.contains("instance") || lower.contains("start") || lower.contains("stop") || lower.contains("restart") -> KizzyActionStepCategory.INSTANCE
            else -> KizzyActionStepCategory.PRESENCE
        }
    }

    private fun inferInitialStepTitle(prompt: String): String {
        val lower = prompt.lowercase()
        return when {
            lower.contains("status") -> "Set Discord status"
            lower.contains("watcher") -> "Toggle RPC watcher"
            lower.contains("setting") -> "Update setting"
            lower.contains("profile") -> "Manage RPC profile"
            lower.contains("instance") -> "Control RPC instance"
            else -> "Process request"
        }
    }

    private fun completeTurnWithResults(
        trimmedPrompt: String,
        rawAnswer: String,
        currentToolExecutions: List<ToolExecutionRecord>,
        userActionSteps: List<UserActionStep>,
        activeHighlightedEntity: KizzyHighlightedEntity?,
        isAlreadyConversational: Boolean,
        startTime: Long,
    ) {
        val finalAnswer = if (rawAnswer.isNotBlank()) rawAnswer else generateFallbackResponse(currentToolExecutions)
        val elapsedMs = System.currentTimeMillis() - startTime

        val completedTurn =
            ConversationTurnUi(
                userPrompt = trimmedPrompt,
                actionSteps = userActionSteps.toList(),
                assistantMessage = finalAnswer,
                highlightedEntity = activeHighlightedEntity,
                isStreaming = false,
            )

        if (isDirectMutation(currentToolExecutions, trimmedPrompt)) {
            _conversationTurns.value = emptyList()
            _overlayState.value =
                KizzyAssistantOverlayState.ActionCompleted(
                    userPrompt = trimmedPrompt,
                    steps = userActionSteps.toList(),
                    summaryCard = activeHighlightedEntity,
                )
        } else {
            val updatedTurns = _conversationTurns.value + completedTurn
            _conversationTurns.value = updatedTurns
            _overlayState.value = KizzyAssistantOverlayState.Conversational(turns = updatedTurns)
        }

        Log.i(TAG, "Assistant turn completed in ${elapsedMs}ms. Response: '$finalAnswer'")
        _uiState.value =
            KizzyAgentUiState.Success(
                answerText = finalAnswer,
                highlightedEntity = activeHighlightedEntity,
                toolExecutions = currentToolExecutions.toList(),
                latencyMs = elapsedMs,
                userActionSteps = userActionSteps.toList(),
            )
    }

    private fun isDirectMutation(toolExecutions: List<ToolExecutionRecord>, prompt: String): Boolean {
        val lastCleanTool =
            toolExecutions
                .lastOrNull()
                ?.name
                ?.let { cleanToolName(it) }
        val hasMutationTool =
            toolExecutions.any { record ->
                val clean = cleanToolName(record.name)
                clean in setOf("setCustomStatus", "setWatchMode", "createProfile", "updateProfile", "deleteProfile", "cloneProfile", "controlRpcInstance", "stopPresence", "activatePreset")
            }
        return toolExecutions.isNotEmpty() &&
            (lastCleanTool in setOf("setCustomStatus", "setWatchMode", "createProfile", "updateProfile", "deleteProfile", "cloneProfile", "controlRpcInstance", "stopPresence", "activatePreset") ||
                (hasMutationTool && lastCleanTool == "getPresenceStatus")) &&
            !prompt.contains("?")
    }

    private fun generateFallbackResponse(toolExecutions: List<ToolExecutionRecord>): String {
        return if (toolExecutions.isNotEmpty()) {
            "Completed ${toolExecutions.size} action(s)."
        } else {
            "Request completed."
        }
    }

    /** Starts a new voice interaction from the assistant FAB. */
    fun startVoiceAssistant(onPermissionRequired: () -> Unit) {
        if (_overlayState.value is KizzyAssistantOverlayState.Collapsed ||
            _overlayState.value is KizzyAssistantOverlayState.ActionCompleted
        ) {
            sessionId = "kizzy-session-${UUID.randomUUID()}"
            _conversationTurns.value = emptyList()
            _overlayState.value = KizzyAssistantOverlayState.Listening(liveTranscript = "")
        }
    }

    /** Collapses the ambient assistant overlay back to its idle state. */
    fun dismissOverlay() {
        sessionId = "kizzy-session-${UUID.randomUUID()}"
        _conversationTurns.value = emptyList()
        _overlayState.value = KizzyAssistantOverlayState.Collapsed
    }

    /** Opens the expanded multi-turn conversational sheet. */
    fun openConversationalOverlay() {
        _overlayState.value = KizzyAssistantOverlayState.Conversational(turns = _conversationTurns.value)
    }

}
