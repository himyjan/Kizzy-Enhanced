package kizzy.gateway

import kizzy.gateway.entities.presence.Presence

/**
 * Simple presence throttle that prevents sending identical presence updates too frequently.
 *
 * Real changes (different name/details/state/assets) pass through immediately. Identical
 * updates are held until the minimum interval has elapsed since the last send.
 */
@Deprecated("Unwired legacy duplicate: KizzyRPC owns presence rate limiting")
class PresenceThrottler {

    private val MIN_SEND_INTERVAL_MS = 3_000L

    private var lastSentPresence: Presence? = null
    private var lastSentAt: Long = 0L

    /**
     * Returns the number of milliseconds to wait before sending [presence].
     * Returns 0 (or negative) when the presence can be sent immediately.
     */
    fun delayFor(now: Long, presence: Presence): Long {
        val last = lastSentPresence ?: return 0L
        val elapsed = now - lastSentAt.coerceAtLeast(0L)
        if (isSamePresence(last, presence)) {
            return (MIN_SEND_INTERVAL_MS - elapsed).coerceAtLeast(0L)
        }
        return 0L
    }

    /** Marks [presence] as sent at [now]. */
    fun markSent(now: Long, presence: Presence) {
        lastSentPresence = presence
        lastSentAt = now
    }

    private fun isSamePresence(a: Presence, b: Presence): Boolean {
        return a.activities == b.activities &&
                a.status == b.status &&
                a.since == b.since &&
                a.afk == b.afk
    }
}
