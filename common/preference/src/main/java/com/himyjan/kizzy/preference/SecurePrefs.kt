/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * SecurePrefs.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.preference

import android.content.Context
import android.util.Base64
import android.util.Log
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.aead.AeadConfig

/**
 * Provides authenticated encryption (AEAD) for sensitive credentials stored in [Prefs].
 *
 * Keys are managed through Tink and backed by the Android Keystore so raw key material
 * is never exposed to application code or stored in plain text on disk. Legacy or
 * unencrypted values without [ENCRYPTED_PREFIX] remain readable for backward compatibility
 * and are encrypted on subsequent writes.
 */
object SecurePrefs {

    private const val TAG = "SecurePrefs"

    // Prefix distinguishes AEAD-encrypted payloads from legacy or fallback plain text.
    private const val ENCRYPTED_PREFIX = "enc:"

    // Dedicated SharedPreferences keyset name and Android Keystore master URI for Tink.
    // prefFileName is a plain Android SharedPreferences file name (no path separators),
    // keysetName is the name of the keyset inside that file,
    // masterKeyUri is the Android Keystore URI for the master key.
    private const val KEYSET_NAME = "kizzy_secure_prefs"
    private const val PREF_FILE_NAME = "kizzy_secure_prefs"
    private const val MASTER_KEY_URI = "android-keystore://kizzy_secure_prefs_master_key"

    // Authenticated associated data binds ciphertexts to this store's domain[cite: 8].
    private val ASSOCIATED_DATA = "kizzy_secure_prefs".toByteArray(Charsets.UTF_8)

    private val lock = Any()

    @Volatile
    private var aead: Aead? = null

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var encryptionUnavailable: Boolean = false

    /**
     * Initializes the Tink AEAD primitive using the Android Keystore-backed keyset.
     *
     * Safe to call multiple times; if Keystore initialization fails (e.g., on restricted
     * devices/emulators or after a Keystore state reset), marks encryption unavailable
     * and logs the failure rather than crashing startup[cite: 8].
     */
    @Suppress("DEPRECATION")
    fun init(context: Context) {
        if (initialized) return

        synchronized(lock) {
            if (initialized) return
            try {
                // Register AEAD key templates so KeyTemplates.get("AES256_GCM") resolves.
                AeadConfig.register()
                val appContext = context.applicationContext
                val keysetManager = AndroidKeysetManager.Builder()
                    .withSharedPref(appContext, PREF_FILE_NAME, KEYSET_NAME)
                    .withMasterKeyUri(MASTER_KEY_URI)
                    .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                    .build()

                aead = keysetManager.getKeysetHandle().getPrimitive(Aead::class.java)
                encryptionUnavailable = false
            } catch (e: Exception) {
                // Record initialization failure explicitly so logcat shows why AEAD is unavailable.
                Log.w(TAG, "Android Keystore / Tink initialization failed; falling back", e)
                encryptionUnavailable = true
                aead = null
            } finally {
                initialized = true
            }
        }
    }

    /**
     * Encrypts [plainText] with AES256-GCM and returns a prefixed Base64 payload.
     *
     * Returns `null` when AEAD is unavailable so callers can decide whether to store
     * a fallback or skip overwriting existing values[cite: 8].
     */
    fun encrypt(plainText: String): String? {
        if (plainText.isEmpty()) return plainText
        val primitive = aead
        if (primitive == null) {
            if (!encryptionUnavailable) {
                Log.w(TAG, "encrypt() called before SecurePrefs.init() or without an AEAD primitive")
            }
            return null
        }

        return try {
            val cipherText = primitive.encrypt(
                plainText.toByteArray(Charsets.UTF_8),
                ASSOCIATED_DATA,
            )
            ENCRYPTED_PREFIX + Base64.encodeToString(cipherText, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to encrypt sensitive value", e)
            null
        }
    }

    /**
     * Decrypts [stored] if it carries [ENCRYPTED_PREFIX]; returns unprefixed values as-is.
     *
     * If decryption fails (such as after a Keystore key invalidation or corrupted payload),
     * logs the error and returns an empty string so invalid ciphertext is never treated as
     * a raw token[cite: 8].
     */
    fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(ENCRYPTED_PREFIX)) {
            return stored
        }

        val primitive = aead
        if (primitive == null) {
            Log.w(TAG, "Cannot decrypt encrypted value because AEAD primitive is null")
            return ""
        }

        return try {
            val encodedPayload = stored.removePrefix(ENCRYPTED_PREFIX)
            val cipherText = Base64.decode(encodedPayload, Base64.NO_WRAP)
            String(primitive.decrypt(cipherText, ASSOCIATED_DATA), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt value; Keystore key may have changed or data is invalid", e)
            ""
        }
    }

    /** Returns `true` if [stored] uses the encrypted payload format[cite: 8]. */
    fun isEncrypted(stored: String): Boolean = stored.startsWith(ENCRYPTED_PREFIX)
}