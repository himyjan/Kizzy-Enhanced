/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * SecurePrefs.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  *  permission of yzziK(Vaibhav)
 *  *  ******************************************************************
 *
 *
 */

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.text.Charsets.UTF_8
import java.io.IOException

/**
 * Provides authenticated encryption (AEAD) for sensitive credentials stored in [Prefs].
 *
 * Keys are managed through Tink and backed by the Android Keystore so raw key material
 * is never exposed to application code or stored in plain text on disk. Legacy or
 * unencrypted values without [ENCRYPTED_PREFIX] remain readable for backward compatibility
 * and are encrypted on subsequent writes.
 *
 * Initialization is deliberately lazy: [getAead] performs double-checked locking so the
 * Android Keystore / SharedPreferences keyset is only built on first actual encryption
 * or decryption, never during Application.onCreate. This keeps cold-start on the main
 * thread free of Keystore / Disk I/O.
 */
object SecurePrefs {

    private const val TAG = "SecurePrefs"

    // Prefix distinguishes AEAD-encrypted payloads from legacy or fallback plain text.
    private const val ENCRYPTED_PREFIX = "enc:"

    // Dedicated SharedPreferences keyset name and Android Keystore master URI for Tink.
    private const val KEYSET_NAME = "kizzy_secure_prefs"
    private const val PREF_FILE_NAME = "kizzy_secure_prefs"
    private const val MASTER_KEY_URI = "android-keystore://kizzy_secure_prefs_master_key"

    // Authenticated associated data binds ciphertexts to this store's domain.
    private val ASSOCIATED_DATA = "kizzy_secure_prefs".toByteArray(UTF_8)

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
     * and logs the failure rather than crashing startup.
     *
     * This is called automatically by [initDataStore] in [Prefs] before the DataStore is
     * created, so callers generally do not need to invoke it directly.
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

                // Use explicit AeadConfig2026.get() instead of RegistryConfiguration.get()
                // so primitive resolution is deterministic and only includes AEAD algorithms.
                aead = keysetManager.getKeysetHandle().getPrimitive(AeadConfig2026.get(), Aead::class.java)
                encryptionUnavailable = false
            } catch (e: IOException) {
                // Corrupted or truncated keyset — fail cleanly instead of unchecked runtime crash.
                Log.w(TAG, "Keyset read failed (corrupted/truncated keyset); encryption unavailable", e)
                encryptionUnavailable = true
                aead = null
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
     * Lazily initializes and returns the AEAD primitive.
     *
     * This is the single entry point for all encryption / decryption. On first call it
     * builds the AndroidKeysetManager (which touches SharedPreferences and AndroidKeyStore),
     * so callers must not invoke this on the Main thread during cold start.
     *
     * Subsequent calls return the cached instance under no lock (volatile read).
     *
     * @return The configured Tink [Aead] primitive backed by Android Keystore.
     */
    fun getAead(context: Context): Aead {
        aead?.let { return it }
        return synchronized(lock) {
            aead ?: buildAead(context.applicationContext).also {
                aead = it
            }
        }
    }

    /**
     * Non-blocking warm-up: initializes the AEAD primitive on a background thread.
     *
     * Call this from a background coroutine (e.g. Dispatchers.IO) when you know encrypted
     * preferences will be needed soon, so the first real encryption doesn't pay the
     * Keyset build cost on the user's critical path.
     *
     * No-op if the AEAD primitive has already been initialized.
     */
    suspend fun warmUp(context: Context) {
        if (aead != null) return
        withContext(Dispatchers.IO) {
            getAead(context)
        }
    }

    private fun buildAead(appContext: Context): Aead {
        AeadConfig.register()
        val keysetHandle: KeysetHandle = try {
            AndroidKeysetManager.Builder()
                .withSharedPref(appContext, PREF_FILE_NAME, KEYSET_NAME)
                .withMasterKeyUri(MASTER_KEY_URI)
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .build()
                .keysetHandle
        } catch (e: IOException) {
            // Corrupted or truncated keyset — fail cleanly instead of unchecked runtime crash.
            Log.w(TAG, "Keyset read failed (corrupted/truncated keyset); encryption unavailable", e)
            encryptionUnavailable = true
            return object : Aead {
                override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray =
                    throw IllegalStateException("Encryption unavailable")
                override fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray =
                    throw IllegalStateException("Encryption unavailable")
            }
        }
        // Use explicit AeadConfig2026.get() instead of RegistryConfiguration.get()
        // so primitive resolution is deterministic and only includes AEAD algorithms.
        return try {
            keysetHandle.getPrimitive(AeadConfig2026.get(), Aead::class.java)
        } catch (e: IOException) {
            Log.w(TAG, "Keyset read failed (corrupted/truncated keyset); encryption unavailable", e)
            encryptionUnavailable = true
            object : Aead {
                override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray =
                    throw IllegalStateException("Encryption unavailable")
                override fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray =
                    throw IllegalStateException("Encryption unavailable")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Tink primitive creation failed; encryption unavailable", e)
            encryptionUnavailable = true
            object : Aead {
                override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray =
                    throw IllegalStateException("Encryption unavailable")
                override fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray =
                    throw IllegalStateException("Encryption unavailable")
            }
        }
    }

    /**
     * Encrypts [plainText] with AES256-GCM and returns a prefixed Base64 payload.
     *
     * Keys are managed through Tink and backed by the Android Keystore so raw key material
     * is never exposed to application code or stored in plain text on disk.
     *
     * Returns `null` when AEAD is unavailable so callers can decide whether to store
     * a fallback or skip overwriting existing values.
     *
     * The ciphertext is authenticated (AEAD) — any tampering will cause decryption to fail.
     * Associated data binds the ciphertext to this store's domain so ciphertexts cannot be
     * swapped between different SecurePrefs instances.
     */
    fun encrypt(context: Context, plainText: String): String? {
        if (plainText.isEmpty()) return plainText
        val primitive = getAead(context)
        return try {
            val cipherText = primitive.encrypt(
                plainText.toByteArray(UTF_8),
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
     * Delegates to [decryptToSecretBytes] so GCM/IV/error handling never diverges between
     * the `String` and `SecretBytes` paths. The returned plaintext `String` is a live copy
     * on the heap and cannot be deterministically wiped—prefer [decryptToSecretBytes] at
     * auth-header / IDENTIFY call sites where you can zero after a single use.
     *
     * If decryption fails (such as after a Keystore key invalidation or corrupted payload),
     * logs the error and returns an empty string so invalid ciphertext is never treated as
     * a raw token.
     */
    @Deprecated(
        "Use decryptToSecretBytes(context, stored) instead so the plaintext ByteArray can " +
        "be zeroed after a single use. This String overload cannot be deterministically wiped.",
        ReplaceWith("decryptToSecretBytes(context, stored)?.use { String(it, UTF_8) } ?: \"\""),
    )
    fun decrypt(context: Context, stored: String): String {
        return decryptToSecretBytes(context, stored)?.use { bytes ->
            String(bytes, UTF_8)
        } ?: ""
    }

    /**
     * Decrypts [stored] if it carries [ENCRYPTED_PREFIX]; returns unprefixed values as-is,
     * wrapped in a [SecretBytes] so the caller can zero the plaintext after use.
     *
     * If decryption fails (such as after a Keystore key invalidation or corrupted payload),
     * logs the error and returns `null` so invalid ciphertext is never treated as a raw token.
     *
     * The returned [SecretBytes] must be [use]d or [close]d to zero the underlying bytes.
     * Do not store the [SecretBytes] instance in a [StateFlow] or retain it across
     * coroutines: `ByteArray` uses reference equality, and mutating it in place will not
     * notify collectors.
     *
     * @return `null` if [stored] is empty or decryption fails; otherwise a zeroable
     *         [SecretBytes] handle containing the plaintext bytes.
     */
    fun decryptToSecretBytes(context: Context, stored: String): SecretBytes? {
        if (stored.isEmpty()) return null
        if (!stored.startsWith(ENCRYPTED_PREFIX)) {
            return SecretBytes.from(stored.toByteArray(UTF_8))
        }

        val primitive = getAead(context)
        return try {
            val encodedPayload = stored.removePrefix(ENCRYPTED_PREFIX)
            val cipherText = Base64.decode(encodedPayload, Base64.NO_WRAP)
            val plain = String(primitive.decrypt(cipherText, ASSOCIATED_DATA), UTF_8)
            SecretBytes.from(plain.toByteArray(UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt value; Keystore key may have changed or data is invalid", e)
            null
        }
    }

    /** Returns `true` if [stored] uses the encrypted prefix format (`enc:`). */
    fun isEncrypted(stored: String): Boolean = stored.startsWith(ENCRYPTED_PREFIX)

    /** Returns `true` if encryption is available (Keystore initialized successfully). */
    fun isEncryptionAvailable(): Boolean = !encryptionUnavailable && aead != null
}
