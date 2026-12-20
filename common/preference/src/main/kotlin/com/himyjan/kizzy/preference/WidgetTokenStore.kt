package com.himyjan.kizzy.preference

import android.content.Context
import android.util.Base64
import android.util.Log
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.AeadConfig2026
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.text.Charsets.UTF_8

/**
 * Per-widget bot-token storage.
 *
 * Every widget gets its **own** Tink AES256-GCM keyset, generated and protected by a
 * dedicated Android Keystore master key (`android-keystore://widget_token_<widgetId>`).
 * Rotating or deleting one widget therefore never re-encrypts or exposes another
 * widget's token, and no plaintext token is ever written into [Prefs.WIDGET_CONFIGS].
 *
 * Tokens are returned as plaintext Strings in memory only; callers must hand them
 * straight to `Authorization: Bot <token>` and never log or persist them.
 */
object WidgetTokenStore {

    private const val TAG = "WidgetTokenStore"
    private const val CIPHERTEXT_PREFIX = "enc:"

    private val aeads = ConcurrentHashMap<String, Aead>()

    private fun prefKey(widgetId: String): String = "widget_token_$widgetId"
    private fun keysetName(widgetId: String): String = "widget_token_$widgetId"
    private fun masterKeyUri(widgetId: String): String = "android-keystore://widget_token_$widgetId"

    private fun aead(context: Context, widgetId: String): Aead =
        aeads.getOrPut(widgetId) {
            @Suppress("DEPRECATION")
            AeadConfig.register()
            val handle: KeysetHandle = AndroidKeysetManager.Builder()
                .withSharedPref(context.applicationContext, keysetName(widgetId), keysetName(widgetId))
                .withMasterKeyUri(masterKeyUri(widgetId))
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .build()
                .keysetHandle
            handle.getPrimitive(AeadConfig2026.get(), Aead::class.java)
        }

    /** Encrypts [plainToken] under this widget's own keyset and stores the ciphertext. */
    fun put(context: Context, widgetId: String, plainToken: String): String? {
        if (plainToken.isBlank()) return null
        return try {
            val cipher = aead(context, widgetId).encrypt(
                plainToken.trim().toByteArray(UTF_8),
                widgetId.toByteArray(UTF_8),
            )
            val stored = CIPHERTEXT_PREFIX + Base64.encodeToString(cipher, Base64.NO_WRAP)
            Prefs[prefKey(widgetId)] = stored
            stored
        } catch (e: Exception) {
            // Never fall back to plaintext for a bot token.
            Log.w(TAG, "Failed to encrypt widget token for $widgetId", e)
            null
        }
    }

    /** Returns the decrypted token, or `null` when absent or undecryptable. */
    fun get(context: Context, widgetId: String): String? {
        val stored = Prefs[prefKey(widgetId), ""]
        if (stored.isBlank()) return null
        return try {
            if (!stored.startsWith(CIPHERTEXT_PREFIX)) {
                // Legacy plaintext entry: adopt it into this widget's keyset on read.
                put(context, widgetId, stored)
                return stored
            }
            val cipher = Base64.decode(stored.removePrefix(CIPHERTEXT_PREFIX), Base64.NO_WRAP)
            String(aead(context, widgetId).decrypt(cipher, widgetId.toByteArray(UTF_8)), UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt widget token for $widgetId", e)
            null
        }
    }

    /**
     * Removes the ciphertext, keyset and Keystore master key for one widget.
     * Other widgets' keysets and tokens are untouched.
     */
    fun delete(context: Context, widgetId: String) {
        Prefs[prefKey(widgetId)] = null
        aeads.remove(widgetId)
        try {
            context.deleteSharedPreferences(keysetName(widgetId))
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                deleteEntry(keysetName(widgetId))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove keyset for $widgetId", e)
        }
    }
}
