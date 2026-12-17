package com.himyjan.kizzy.feature_home.feature_home

/**
 * Result of executing a [KizzyAssistantAction] for hands-free voice, text, or agent control.
 *
 * @property spokenOrDisplayReply Concise message suitable for the bottom sheet and TTS confirmation.
 * @property navigateToRoute Optional route key to navigate to after action handling.
 * @property stateChanged True when an app setting, RPC mode, RPC instance, or scrobbler switch changed.
 */
data class KizzyAssistantExecutionResult(
    val spokenOrDisplayReply: String,
    val navigateToRoute: String? = null,
    val stateChanged: Boolean = false,
)

/**
 * Executes [KizzyAssistantAction] instances against Kizzy Enhanced state and diagnostic sources.
 *
 * Separates intent parsing from side effects so AppFunctions, ML Kit GenAI / LiteRT-LM tool or JSON
 * outputs, and deterministic fallbacks all share one consistent, auditable execution path.
 */
class KizzyAssistantExecutor(
    private val onToggleRpcFeature: (feature: String, enabled: Boolean) -> Boolean = { _, _ -> false },
    private val onEditRpcSettings: (title: String?, details: String?, state: String?, timerMode: String?) -> Boolean = { _, _, _, _ -> false },
    private val onAddRpc: (name: String?, details: String?, cloneInstance: Boolean) -> Boolean = { _, _, _ -> false },
    private val onChangeTheme: (theme: String, colorSpace: String?, customColors: List<String>) -> Boolean = { _, _, _ -> false },
    private val onChangeLanguage: (languageTag: String) -> Boolean = { _ -> false },
    private val onControlScrobbler: (provider: String, enabled: Boolean?) -> String? = { _, _ -> null },
    private val onReadDiagnosticLogs: () -> String = { "" },
) {

    /**
     * Executes a single [action] and returns a concise hands-free reply and optional route key.
     *
     * @param action Structured assistant action to perform.
     */
    fun execute(action: KizzyAssistantAction): KizzyAssistantExecutionResult = when (action) {
        is KizzyAssistantAction.SetRpcFeatureEnabled -> {
            // Confirm actual state transition rather than assuming the switch flipped.
            val applied = onToggleRpcFeature(action.feature, action.enabled)
            val verb = if (action.enabled) "Enabled" else "Disabled"
            val label = action.feature.replace("_", " ")
            KizzyAssistantExecutionResult(
                spokenOrDisplayReply = if (applied) "$verb $label." else "Could not update $label right now.",
                stateChanged = applied,
            )
        }

        is KizzyAssistantAction.EditRpcSettings -> {
            val applied = onEditRpcSettings(action.title, action.details, action.state, action.timerMode)
            KizzyAssistantExecutionResult(
                spokenOrDisplayReply = if (applied) {
                    action.title?.let { "Updated RPC status to $it." } ?: "Updated RPC settings."
                } else {
                    "RPC settings hook is not connected yet; open RPC settings to adjust fields."
                },
                stateChanged = applied,
            )
        }

        is KizzyAssistantAction.AddRpc -> {
            val applied = onAddRpc(action.name, action.details, action.cloneInstance)
            val modeLabel = if (action.cloneInstance) "cloned RPC instance" else "new RPC"
            KizzyAssistantExecutionResult(
                spokenOrDisplayReply = if (applied) {
                    action.name?.let { "Created $modeLabel: $it." } ?: "Created $modeLabel."
                } else if (action.cloneInstance) {
                    "Clone RPC hook is not connected yet."
                } else {
                    "Opening Add RPC."
                },
                navigateToRoute = if (!applied && !action.cloneInstance) "add_rpc" else null,
                stateChanged = applied,
            )
        }

        is KizzyAssistantAction.ChangeTheme -> {
            val applied = onChangeTheme(action.theme, action.colorSpace, action.customColors)
            KizzyAssistantExecutionResult(
                spokenOrDisplayReply = if (applied) "Switched theme to ${action.theme}${action.colorSpace?.let { " with color space ${it}" } ?: ""}." else "Theme switcher hook is not connected yet for ${action.theme}.",
                stateChanged = applied,
            )
        }

        is KizzyAssistantAction.ChangeLanguage -> {
            val applied = onChangeLanguage(action.languageTag)
            KizzyAssistantExecutionResult(
                spokenOrDisplayReply = if (applied) "Switched language to ${action.languageTag}." else "Language switcher hook is not connected yet for ${action.languageTag}.",
                stateChanged = applied,
            )
        }

        is KizzyAssistantAction.ControlScrobblerSwitch -> {
            val statusSummary = onControlScrobbler(action.provider, action.enabled)
            val actionLabel = when (action.enabled) {
                true -> "Enabled"
                false -> "Disabled"
                null -> "Checked"
            }
            KizzyAssistantExecutionResult(
                spokenOrDisplayReply = statusSummary ?: "$actionLabel ${action.provider} scrobbler switch.",
                stateChanged = action.enabled != null && statusSummary != null,
            )
        }

        is KizzyAssistantAction.Navigate -> KizzyAssistantExecutionResult(
            spokenOrDisplayReply = "Opening ${action.route}.",
            navigateToRoute = action.route,
            stateChanged = false,
        )

        is KizzyAssistantAction.InspectReadOnlyLogs -> {
            // Read-only inspection extracts error/failure lines without modifying the log or page.
            val combined = listOfNotNull(
                action.readOnlySnapshot?.takeIf { it.isNotBlank() },
                onReadDiagnosticLogs().takeIf { it.isNotBlank() },
            ).joinToString("\n")
            KizzyAssistantExecutionResult(
                spokenOrDisplayReply = summarizeBrokenState(combined),
                stateChanged = false,
            )
        }

        is KizzyAssistantAction.GreetOrReply -> KizzyAssistantExecutionResult(
            spokenOrDisplayReply = action.greeting,
            stateChanged = false,
        )
    }

    /**
     * Extracts actionable errors or uninitialized states from a read-only log or page snapshot.
     *
     * @param rawLog Read-only log text or screen snapshot.
     */
    fun summarizeBrokenState(rawLog: String): String {
        if (rawLog.isBlank()) {
            return "No diagnostic or read-only log entries are available to inspect right now."
        }
        val lines = rawLog.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val errorLines = lines.filter { line ->
            val l = line.lowercase()
            l.contains("error") ||
                l.contains("exception") ||
                l.contains("failed") ||
                l.contains("uninitialized") ||
                l.contains("no active") ||
                l.contains("fatal") ||
                l.contains("-101")
        }
        if (errorLines.isEmpty()) {
            return "Read-only log checked (${lines.size} lines): no obvious error or uninitialized engine markers found."
        }
        val highlights = errorLines.takeLast(3).joinToString(" | ")
        return "Found ${errorLines.size} issue line(s) in read-only log: $highlights"
    }
}
