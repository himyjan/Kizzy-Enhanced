/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * ApkVerifier.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.data.update

import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Verifies file integrity using SHA-256 digests.
 */
@Singleton
class ApkVerifier @Inject constructor() {

    private val BUFFER_SIZE = 8192

    /**
     * Streams [file] through SHA-256 and compares the lowercase hex digest with
     * [expectedHexSha256].
     *
     * Returns `false` when the file is missing, unreadable, the expected hash is blank,
     * or the computed digest does not match (case-insensitive).
     */
    fun verifySha256(file: File, expectedHexSha256: String): Boolean {
        if (!file.exists() || !file.canRead() || expectedHexSha256.isBlank()) {
            return false
        }

        val digest: MessageDigest
        try {
            digest = MessageDigest.getInstance("SHA-256")
        } catch (_: Exception) {
            return false
        }

        val buffer = ByteArray(BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }

        val actualHex = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
        return actualHex.equals(expectedHexSha256.trim(), ignoreCase = true)
    }
}
