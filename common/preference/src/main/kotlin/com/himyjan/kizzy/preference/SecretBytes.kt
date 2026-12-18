package com.himyjan.kizzy.preference

import android.content.Context
import java.io.Closeable
import kotlin.text.Charsets.UTF_8

/**
 * A handle to decrypted secret material (e.g. Discord account token, OAuth2 access/refresh
 * token) that must be explicitly zeroed from memory after use.
 *
 * Kotlin/Java `String` is immutable: once a plaintext token exists as a `String`, you
 * cannot deterministically erase it from the heap. `SecretBytes` wraps a mutable
 * `ByteArray` so callers can overwrite the bytes when the secret is no longer needed.
 *
 * ## Usage
 *
 * Direct:
 * ```kotlin
 * val secret = SecurePrefs.decryptToSecretBytes(context, stored)
 * if (secret != null) {
 *     secret.use { bytes ->
 *         val token = String(bytes, UTF_8)
 *         // use token once, e.g. attach to a single HTTP header
 *     } // bytes are zeroed here automatically
 * }
 * ```
 *
 * With [withSecret]:
 * ```kotlin
 * val header = withSecret(stored, context) { bytes ->
 *     String(bytes, UTF_8)
 * }
 * ```
 *
 * ## Engineering gotchas (read before integrating)
 *
 * - **Downstream copies still escape.** HTTP clients (Ktor/OkHttp headers), WebSocket
 *   handshakes, JSON encoders, and `String(bytes, Charset)` allocate their own `String`
 *   copies on the heap that you cannot wipe deterministically. Zeroing `SecretBytes` only
 *   protects the handle you control; treat this as defense-in-depth, not a guarantee
 *   against rooted devices with live ART/heap inspection.
 * - **`ByteArray` uses reference equality (`===`).** Do not share one `SecretBytes`
 *   instance across coroutines or store it in a `StateFlow`/`MutableStateFlow`. Mutating
 *   the wrapped array in place will not notify collectors and invites use-after-zero bugs.
 * - **Scope to single use.** Keep non-secret metadata (`hasToken`, `tokenGeneration`,
 *   `expiresAt`) in state flows, and scope the decrypted `ByteArray` to a single
 *   `use` / `try-finally` block.
 * - **Zero temporary buffers too.** Zero `Cipher.doFinal()` output and intermediate
 *   UTF-8 byte arrays in `finally`, not just the final token holder.
 * - **Reconnect races.** If you clear `OAuthSessionManager` state more aggressively after
 *   consumption, verify `MultiRpcManager`, `CustomRpcService`, and `MediaRpcService`
 *   token-refresh / reconnect paths don't treat an intentionally cleared session as a
 *   transient error that triggers recovery loops.
 *
 * @property isClosed Whether [close] or [zero] has already been called.
 */
class SecretBytes private constructor(
    private var bytes: ByteArray?,
) : Closeable {

    /**
     * Executes [block] with the wrapped bytes, then zeroes them automatically in `finally`.
     *
     * Throws [IllegalStateException] if this instance has already been [close]d.
     */
    inline fun <T> use(block: (ByteArray) -> T): T {
        if (isClosed) throw IllegalStateException("SecretBytes already closed")
        val b = getBytes() ?: throw IllegalStateException("SecretBytes bytes are null")
        return try {
            block(b)
        } finally {
            zero()
        }
    }

    /**
     * Returns the wrapped bytes, or `null` if already closed/zeroed.
     * Public so that the [inline] [use] function can access them without
     * triggering NON_PUBLIC_CALL_FROM_PUBLIC_INLINE.
     */
    public fun getBytes(): ByteArray? = bytes

    /**
     * Alias for [use]. Keeps call sites readable when the secret is consumed inline.
     */
    inline fun <T> withSecret(block: (ByteArray) -> T): T = use(block)

    /**
     * Overwrites the wrapped bytes with zeros and drops the reference.
     * After calling this, [isClosed] is `true`. Safe to call multiple times.
     */
    override fun close() {
        zero()
    }

    /**
     * Overwrites the wrapped bytes with zeros without invalidating the object.
     * Safe to call multiple times; no-op if already zeroed.
     */
    fun zero() {
        bytes?.let {
            for (i in it.indices) {
                it[i] = 0
            }
            bytes = null
        }
    }

    val isClosed: Boolean get() = bytes == null

    companion object {
        /**
         * Wraps [plaintext] in a new [SecretBytes] backed by a defensive copy.
         * The original array is not retained by this instance.
         */
        fun from(plaintext: ByteArray): SecretBytes = SecretBytes(plaintext.copyOf())

        /**
         * Decrypts [stored] via [SecurePrefs] and returns a [SecretBytes] the caller
         * must [use] or [close].
         *
         * Returns `null` if [stored] is empty or decryption fails. Unencrypted (legacy)
         * values are still wrapped so they can be zeroed after use.
         */
        fun fromSecurePrefs(context: Context, stored: String): SecretBytes? {
            if (stored.isEmpty()) return null
            val decrypted = SecurePrefs.decrypt(context, stored)
            return if (decrypted.isEmpty()) null else from(decrypted.toByteArray(UTF_8))
        }
    }
}
