package com.himyjan.kizzy.feature_home.feature_home

/**
 * Strongly typed actions the voice or text assistant can execute across Kizzy Enhanced.
 *
 * Covers the 4 RPC modes (Media, Manual, Custom, App Detection), editing/cloning RPCs,
 * Last.fm/Libre.fm/ListenBrainz switches, theme/language changes, and read-only log checks.
 */
sealed interface KizzyAssistantAction {

    /**
     * Enables or disables one of the 4 RPC feature switches or voice assistant toggle.
     *
     * @property feature Canonical key: media_rpc, manual_rpc, custom_rpc, app_detection_rpc, or voice_to_rpc.
     * @property enabled Target enabled state for the switch.
     */
    data class SetRpcFeatureEnabled(
        val feature: String,
        val enabled: Boolean,
    ) : KizzyAssistantAction

    /**
     * Edits or updates RPC fields, timer mode, activity type, or scrobbling behavior.
     *
     * @property title Optional activity or status title.
     * @property details Optional secondary activity details line.
     * @property state Optional activity state line.
     * @property timerMode Optional timer mode identifier.
     */
    data class EditRpcSettings(
        val title: String? = null,
        val details: String? = null,
        val state: String? = null,
        val timerMode: String? = null,
    ) : KizzyAssistantAction

    /**
     * Adds a new RPC entry or creates a clone instance from an existing RPC configuration.
     *
     * @property name Optional presence name, source RPC name, or clone label.
     * @property details Optional activity details for the new or cloned RPC instance.
     * @property cloneInstance True when cloning an existing RPC instance rather than starting blank.
     */
    data class AddRpc(
        val name: String? = null,
        val details: String? = null,
        val cloneInstance: Boolean = false,
    ) : KizzyAssistantAction

    /**
     * Switches the application theme mode or visual appearance preset.
     *
     * @property theme Target theme identifier such as dark, light, system, or frosted.
     */
    data class ChangeTheme(
        val theme: String,
        val colorSpace: String? = null,
        val customColors: List<String> = emptyList(),
    ) : KizzyAssistantAction

    /**
     * Switches the application locale or display language.
     *
     * @property languageTag Target language or BCP-47 tag such as any of the 88 app locales or 140 E2B languages, BCP-47 tag, or system.
     */
    data class ChangeLanguage(
        val languageTag: String,
    ) : KizzyAssistantAction

    /**
     * Toggles or queries built-in scrobbling switches for Last.fm, Libre.fm, or ListenBrainz.
     *
     * @property provider Target provider name (lastfm, librefm, listenbrainz, or all).
     * @property enabled Null to report status; true/false to turn the built-in switch on or off.
     */
    data class ControlScrobblerSwitch(
        val provider: String,
        val enabled: Boolean?,
    ) : KizzyAssistantAction

    /**
     * Requests navigation to a destination route identifier or screen key.
     *
     * @property route Target route identifier string.
     */
    data class Navigate(
        val route: String,
    ) : KizzyAssistantAction

    /**
     * Inspects recent read-only diagnostic/log entries to summarize broken states or errors.
     *
     * @property readOnlySnapshot Optional read-only text or log buffer captured from a screen/log view.
     */
    data class InspectReadOnlyLogs(
        val readOnlySnapshot: String? = null,
    ) : KizzyAssistantAction

    /**
     * Responds hands-free to greetings or general conversational turns without mutating app state.
     *
     * @property greeting Spoken/display reply for the user.
     */
    data class GreetOrReply(
        val greeting: String,
    ) : KizzyAssistantAction
}

/**
 * Parses natural voice or text commands into a structured [KizzyAssistantAction] for hands-free control.
 *
 * Acts as a deterministic fallback when ML Kit GenAI or LiteRT-LM is uninitialized or when
 * explicit RPC, clone, scrobbler, theme, language, or log-inspection commands are given.
 */
object KizzyAssistantIntentParser {

    /**
     * Parses a raw user transcript or text prompt into a [KizzyAssistantAction], or null if unrecognized.
     *
     * @param rawInput Raw voice transcript or typed text command.
     * @param readOnlyLogContext Optional read-only log/page text currently available for inspection.
     */
    fun parse(rawInput: String, readOnlyLogContext: String? = null): KizzyAssistantAction? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase()

        // Inspect read-only logs or ask what is broken before mutating any toggles.
        if (
            lower.contains("what is broken") ||
            lower.contains("what's broken") ||
            lower.contains("check log") ||
            lower.contains("read log") ||
            lower.contains("error log") ||
            text.contains("哪裡有問題") ||
            text.contains("日誌") ||
            text.contains("錯誤")
        ) {
            return KizzyAssistantAction.InspectReadOnlyLogs(readOnlySnapshot = readOnlyLogContext)
        }

        // Control built-in Last.fm, Libre.fm, and ListenBrainz on/off switches hands-free.
        val provider = when {
            lower.contains("last.fm") || lower.contains("lastfm") -> "lastfm"
            lower.contains("libre.fm") || lower.contains("librefm") -> "librefm"
            lower.contains("listenbrainz") -> "listenbrainz"
            lower.contains("scrobbl") -> "all"
            else -> null
        }
        if (provider != null) {
            val desiredEnabled = when {
                lower.contains("turn off") || lower.contains("disable") || lower.contains("stop") ||
                    text.contains("關") || text.contains("停用") -> false
                lower.contains("turn on") || lower.contains("enable") || lower.contains("start") ||
                    text.contains("開") || text.contains("啟用") -> true
                else -> null
            }
            return KizzyAssistantAction.ControlScrobblerSwitch(provider = provider, enabled = desiredEnabled)
        }

        // Handle theme switching commands.
        if (lower.contains("theme") || text.contains("主題")) {
            val targetTheme = when {
                lower.contains("dark") || text.contains("深色") || text.contains("暗色") -> "dark"
                lower.contains("light") || text.contains("淺色") || text.contains("亮色") -> "light"
                lower.contains("frost") || lower.contains("毛玻璃") -> "frosted"
                else -> "system"
            }
            return KizzyAssistantAction.ChangeTheme(theme = targetTheme)
        }

        // Handle language / locale switching commands.
        if (lower.contains("language") || lower.contains("locale") || text.contains("語言") || text.contains("語系")) {
            val targetLang = when {
                lower.contains("traditional chinese") || lower.contains("zh-tw") || lower.contains("繁體") -> "zh-TW"
                lower.contains("japanese") || lower.contains("ja") || text.contains("日文") -> "ja"
                lower.contains("english") || lower.contains("en") || text.contains("英文") -> "en"
                else -> "system"
            }
            return KizzyAssistantAction.ChangeLanguage(languageTag = targetLang)
        }

        // Handle adding a new RPC or cloning an existing RPC instance.
        val isClone = lower.contains("clone") || lower.contains("duplicate") || lower.contains("copy rpc") ||
            text.contains("複製") || text.contains("克隆")
        if (
            isClone ||
            lower.contains("add rpc") ||
            lower.contains("create rpc") ||
            lower.contains("new rpc") ||
            text.contains("新增 rpc") ||
            text.contains("新增rpc")
        ) {
            val cleanedName = text.replace(
                Regex("(?i)(clone|duplicate|copy rpc|add rpc|create rpc|new rpc|新增 *rpc|複製|克隆)"),
                "",
            ).trim().ifEmpty { null }
            return KizzyAssistantAction.AddRpc(name = cleanedName, cloneInstance = isClone)
        }

        // Handle editing RPC settings or status text.
        if (lower.contains("set status") || lower.contains("set activity") || lower.contains("edit rpc") || lower.contains("update rpc")) {
            val title = text.replace(Regex("(?i)(set status to|set activity to|set status|set activity|edit rpc|update rpc)"), "").trim().ifEmpty { null }
            return KizzyAssistantAction.EditRpcSettings(title = title)
        }

        // Handle the 4 RPC feature toggles (Media RPC, Manual RPC, Custom RPC, App Detection RPC) plus Voice to RPC.
        val feature = when {
            lower.contains("media rpc") || lower.contains("media") -> "media_rpc"
            lower.contains("app detection") || lower.contains("detection") -> "app_detection_rpc"
            lower.contains("manual rpc") || lower.contains("manual") -> "manual_rpc"
            lower.contains("custom rpc") || lower.contains("custom") -> "custom_rpc"
            lower.contains("voice to rpc") || lower.contains("voice rpc") -> "voice_to_rpc"
            else -> null
        }
        if (feature != null) {
            val enabled = when {
                lower.contains("turn off") || lower.contains("disable") || lower.contains("stop") ||
                    text.contains("關") || text.contains("停用") -> false
                else -> true
            }
            return KizzyAssistantAction.SetRpcFeatureEnabled(feature = feature, enabled = enabled)
        }

        // Handle navigation to Full Assistant.
        if (lower.contains("full assistant") || lower.contains("open assistant") || text.contains("完整助理")) {
            return KizzyAssistantAction.Navigate("assistant")
        }

        // Handle simple greetings hands-free without claiming model execution.
        if (lower in setOf("hi", "hello", "hey", "yo", "嗨", "哈囉", "你好")) {
            return KizzyAssistantAction.GreetOrReply(
                greeting = "Hi! I'm ready for hands-free control of the 4 RPC modes (Media, Manual, Custom, App Detection), adding/cloning RPCs, Last.fm/Libre.fm/ListenBrainz switches, theme, language, and log checks.",
            )
        }

        return null
    }
}
