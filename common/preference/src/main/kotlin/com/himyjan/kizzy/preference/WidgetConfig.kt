package com.himyjan.kizzy.preference

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A single linked Custom Profile Widget configuration.
 *
 * Kizzy Enhanced supports multiple Developer Portal applications per Discord account
 * (up to 10 apps per account). Each [WidgetConfig] stores one bot/widget pair.
 *
 * ## Security Model
 *
 * - [botToken] is a **sensitive credential**. It must be encrypted at rest using
 *   Tink AEAD (AES-256-GCM) backed by Android Keystore via [SecurePrefs].
 *   Never log, print, or transmit [botToken] in plain text.
 * - [botToken] must be kept strictly isolated from Kizzy's personal user token
 *   (used for WebSocket/RPC). Widget PATCH requests use
 *   `Authorization: Bot <bot_token>`, while gateway/WebSocket connections use the
 *   raw account token. Never mix them in the same preference key or HTTP header.
 * - [providerIssuedUserId] binds the widget to a specific linked OAuth2 identity
 *   (obtained via `application_identities.write` scope). It is not a secret.
 *
 * ## Multi-Bot Support
 *
 * A single Discord account can link multiple widget apps (one per Developer Portal
 * application). Each [WidgetConfig] instance represents one linked bot/widget pair.
 * Route updates by trigger:
 *   - Media/Last.fm track changes → Music widget config
 *   - Manual/custom RPC updates → Custom stats widget config
 *
 * Each widget gets its own independent Discord REST rate-limit bucket because each
 * bot has its own Bot Token and App ID.
 *
 * @property name Human-readable label shown in settings (e.g., "Music Widget").
 * @property appId Discord Application ID from the Developer Portal.
 * @property userId Discord user snowflake — required for the widget PATCH endpoint
 *   because Bot Token auth cannot resolve `users/me`.
 * @property providerIssuedUserId The provider-issued user ID / identity_id from
 *   OAuth2 linkage with `application_identities.write`.
 * @property botToken Encrypted at rest. Used as `Authorization: Bot <token>` for
 *   PATCH requests.
 * @property enabled Whether this widget is active for automatic updates.
 * @property trigger Which Kizzy event triggers this widget ("media", "manual", "custom").
 */
@Serializable
data class WidgetConfig(
    /** Stable per-widget id (UUID). Used as the Compose key and token-alias suffix. */
    @SerialName("widget_id")
    val widgetId: String = "",

    @SerialName("name")
    val name: String = "",

    @SerialName("app_id")
    val appId: String = "",

    @SerialName("user_id")
    val userId: String = "",

    @SerialName("provider_issued_user_id")
    val providerIssuedUserId: String = "",

    @SerialName("bot_token")
    val botToken: String = "",

    /**
     * Logical alias for this widget's encrypted token entry, e.g.
     * `widget_bot_token_<widgetId>`. The underlying AEAD key remains the single
     * Android Keystore-backed Tink keyset managed by [SecurePrefs]; the alias lets
     * rotation/deletion be scoped to one widget without touching its siblings.
     */
    @SerialName("bot_token_alias")
    val botTokenAlias: String = "",

    @SerialName("created_at")
    val createdAt: Long = 0L,

    @SerialName("is_pinned")
    val isPinned: Boolean = false,

    @SerialName("enabled")
    val enabled: Boolean = false,

    @SerialName("trigger")
    val trigger: String = "media",

    /**
     * Optional id of the [CustomRpcBoardItem] preset whose fields feed this widget's PATCH
     * payload. Empty means "no preset linked" — the caller may build a payload from live state.
     *
     * Kept as a plain id (never a token); the preset itself is stored by CustomRpcBoardManager.
     */
    @SerialName("board_id")
    val boardId: String = "",

    /** Display order for drag-and-drop reordering in settings. Lower numbers appear first. */
    @SerialName("order")
    val order: Int = 0,

    /** Auto-disabled by WidgetUpdater after [FORBIDDEN_AUTO_PAUSE_THRESHOLD] consecutive 403s.
     *
     * Kept separate from [enabled] so the UI can show different indicators:
     *   - enabled = false, autoPausedFor403 = false → user manually turned off
     *   - enabled = false, autoPausedFor403 = true → auto-paused due to repeated 403s
     *
     * Re-enabling via settings should reset this to false.
     */
    @SerialName("auto_paused_for_403")
    val autoPausedFor403: Boolean = false,
)
