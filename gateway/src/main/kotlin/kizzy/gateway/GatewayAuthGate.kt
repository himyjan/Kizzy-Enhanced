package kizzy.gateway

import java.security.MessageDigest

/**
 * Terminal/error state for the Discord Gateway session, surfaced so callers (and the UI) can
 * distinguish "token rejected" from a transient network failure.
 *
 * 4004/4014 are configuration/auth failures: retrying with the same credentials only spins
 * and risks throttling. They latch until a genuinely different token is saved.
 */
sealed interface GatewaySessionState {
    data object Idle : GatewaySessionState
    data object Connecting : GatewaySessionState
    data object Identifying : GatewaySessionState
    data class Ready(val userId: Long, val sessionId: String) : GatewaySessionState
    data class NeedsReauth(val reason: String, val code: Int = 4004) : GatewaySessionState
    data class ConfigError(val code: Int, val reason: String) : GatewaySessionState
}

/** Resume cursor (session id, resume URL, last sequence) cleared on terminal auth failures. */
data class ResumeCursor(
    val sessionId: String,
    val resumeGatewayUrl: String,
    val lastSequence: Int,
)

/** Narrow transport surface the gate drives, kept as an interface for deterministic tests. */
interface GatewayTransport {
    fun cancelReconnectJobs()
    fun closeSocket(code: Int, reason: String)
    fun scheduleReconnect(delayMs: Long, allowResume: Boolean)
}

/**
 * Guards Gateway connect/reconnect against terminal auth failures.
 *
 * A 4004 (auth failed) or 4014 (disallowed intents) latches a [GatewaySessionState.NeedsReauth]
 * / [GatewaySessionState.ConfigError] state. While latched, [canOpenSocket] is false so no
 * instance opens a socket with the rejected credential. Only saving a genuinely different,
 * sanitized token clears the latch — a whitespace/quote-padded duplicate of the rejected token
 * does not, which prevents a preference reload from re-triggering IDENTIFY with the same token.
 */
class GatewayAuthGate(
    private val transport: GatewayTransport,
    private val clearResumeCursor: () -> Unit,
    private val onStateChanged: (GatewaySessionState) -> Unit,
) {
    @Volatile
    private var state: GatewaySessionState = GatewaySessionState.Idle

    private var lastRejectedTokenFingerprint: String? = null
    private var lastSeenTokenFingerprint: String? = null

    fun currentState(): GatewaySessionState = state

    /**
     * True when the gate is latched in a terminal auth/config failure for the exact
     * credential [rawToken]. Read-only: unlike [canOpenSocket], this never mutates state
     * or clears a latch, so upper layers can safely short-circuit repeated presence work.
     */
    fun isTokenRejected(rawToken: String?): Boolean {
        val current = state
        if (current !is GatewaySessionState.NeedsReauth && current !is GatewaySessionState.ConfigError) {
            return false
        }
        val sanitized = sanitizeToken(rawToken) ?: return false
        return fingerprintOf(sanitized) == lastRejectedTokenFingerprint
    }

    /**
     * Returns true when a usable token is in hand and it is not the specific credential Discord
     * rejected. The latch is keyed by token fingerprint, so switching methods/credentials (e.g.
     * Gateway → OAuth2 with a different token) is allowed to proceed — only the rejected token
     * itself is blocked.
     */
    fun canOpenSocket(rawToken: String?): Boolean {
        val sanitized = sanitizeToken(rawToken) ?: return false
        val fingerprint = fingerprintOf(sanitized)
        if (state is GatewaySessionState.NeedsReauth || state is GatewaySessionState.ConfigError) {
            if (fingerprint == lastRejectedTokenFingerprint) return false
            // A different token means the credential/method changed — clear the stale latch so
            // this fresh session can connect.
            lastSeenTokenFingerprint = fingerprint
            clearResumeCursor()
            transition(GatewaySessionState.Idle)
        }
        lastSeenTokenFingerprint = fingerprint
        return true
    }

    /**
     * Called when the user saves/updates a token. Clears a latched auth failure only when the
     * token is a sanitized, non-empty value that differs from the previously rejected one.
     */
    fun onTokenUpdated(rawToken: String?): Boolean {
        val sanitized = sanitizeToken(rawToken) ?: return false
        val fingerprint = fingerprintOf(sanitized)
        if ((state is GatewaySessionState.NeedsReauth || state is GatewaySessionState.ConfigError) &&
            fingerprint == lastRejectedTokenFingerprint
        ) {
            return false
        }
        if (state is GatewaySessionState.NeedsReauth || state is GatewaySessionState.ConfigError) {
            lastRejectedTokenFingerprint = null
        }
        lastSeenTokenFingerprint = fingerprint
        clearResumeCursor()
        transition(GatewaySessionState.Idle)
        return true
    }

    /** Handles a websocket close code, applying the terminal/transient policy. */
    fun onClose(code: Int, reason: String) {
        when (code) {
            4004 -> {
                // Latch the credential that Discord just rejected so a preference reload with
                // the same token cannot unlock reconnects. Cleared on genuine token rotation.
                lastRejectedTokenFingerprint = lastSeenTokenFingerprint
                transport.cancelReconnectJobs()
                clearResumeCursor()
                transport.closeSocket(code, reason)
                transition(
                    GatewaySessionState.NeedsReauth(
                        reason = reason.ifBlank { "Authentication failed" },
                        code = code,
                    ),
                )
            }

            4014 -> {
                // Record the credential that produced the config error so a preference reload
                // with the same token cannot re-trigger IDENTIFY; a different token still clears.
                lastRejectedTokenFingerprint = lastSeenTokenFingerprint
                transport.cancelReconnectJobs()
                clearResumeCursor()
                transport.closeSocket(code, reason)
                transition(
                    GatewaySessionState.ConfigError(
                        code = code,
                        reason = reason.ifBlank { "Disallowed intents" },
                    ),
                )
            }

            4007, 4009 -> {
                clearResumeCursor()
                if (state !is GatewaySessionState.NeedsReauth && state !is GatewaySessionState.ConfigError) {
                    transport.scheduleReconnect(delayMs = 1_000L, allowResume = false)
                }
            }

            else -> {
                if (state is GatewaySessionState.NeedsReauth || state is GatewaySessionState.ConfigError) {
                    transport.cancelReconnectJobs()
                    return
                }
                transport.scheduleReconnect(delayMs = 2_000L, allowResume = true)
            }
        }
    }

    fun onConnecting() = transition(GatewaySessionState.Connecting)
    fun onIdentifying() = transition(GatewaySessionState.Identifying)

    fun onReady(userId: Long, sessionId: String) {
        lastRejectedTokenFingerprint = null
        transition(GatewaySessionState.Ready(userId, sessionId))
    }

    /**
     * Called when the user switches connection method. Clears any latched auth failure so the
     * newly selected transport can open its socket without a stale rejected-token block.
     */
    fun onConnectionMethodChanged() {
        lastRejectedTokenFingerprint = null
        lastSeenTokenFingerprint = null
        clearResumeCursor()
        transition(GatewaySessionState.Idle)
    }

    private fun transition(next: GatewaySessionState) {
        state = next
        onStateChanged(next)
    }

    companion object {
        /** Trims whitespace, newlines and surrounding quotes; null for a blank token. */
        fun sanitizeToken(raw: String?): String? {
            val trimmed = raw?.trim()?.trim('"', '\'', '\n', '\r', ' ') ?: return null
            return trimmed.takeIf { it.isNotEmpty() }
        }

        internal fun fingerprintOf(sanitizedToken: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(sanitizedToken.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
