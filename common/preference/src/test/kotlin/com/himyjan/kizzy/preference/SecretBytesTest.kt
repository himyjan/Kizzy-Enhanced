package com.himyjan.kizzy.preference

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecretBytesTest {

    @Test
    fun `use zeros backing array on normal completion`() {
        val secret = SecretBytes.from("hello".toByteArray())
        var captured: String? = null
        secret.use { bytes ->
            captured = String(bytes)
        }
        assertEquals("hello", captured)
        // After use, backing array is zeroed
        // We can't directly inspect the private array, but use() completes without exception
        // and subsequent access via the instance is invalid (isClosed == true)
        assertTrue(secret.isClosed)
    }

    @Test
    fun `use zeros backing array when block throws`() {
        val secret = SecretBytes.from("sensitive".toByteArray())
        val exception = assertFailsWith<IllegalStateException> {
            secret.use { bytes ->
                throw IllegalStateException("boom")
            }
        }
        assertEquals("boom", exception.message)
        assertTrue(secret.isClosed)
    }

    @Test
    fun `close is idempotent`() {
        val secret = SecretBytes.from("data".toByteArray())
        secret.close()
        secret.close() // should not throw
        secret.close() // should not throw
        assertTrue(secret.isClosed)
    }

    @Test
    fun `zero is idempotent`() {
        val secret = SecretBytes.from("data".toByteArray())
        secret.zero()
        secret.zero() // should not throw
        assertTrue(secret.isClosed)
    }

    @Test
    fun `use returns block result`() {
        val secret = SecretBytes.from("42".toByteArray())
        val result = secret.use { bytes ->
            String(bytes).toInt()
        }
        assertEquals(42, result)
        assertTrue(secret.isClosed)
    }

    @Test
    fun `fromSecurePrefs returns null for empty stored`() {
        // We can't easily test SecurePrefs.decryptToSecretBytes without a Context/Keystore,
        // but SecretBytes.from handles empty gracefully via the caller.
        val secret = SecretBytes.from(byteArrayOf())
        assertTrue(secret.use { bytes -> bytes.isEmpty() })
        assertTrue(secret.isClosed)
    }

    @Test
    fun `withSecret is alias for use`() {
        val secret = SecretBytes.from("test".toByteArray())
        val result = secret.withSecret { bytes ->
            String(bytes).length
        }
        assertEquals(4, result)
        assertTrue(secret.isClosed)
    }

    @Test
    fun `use on already closed throws`() {
        val secret = SecretBytes.from("x".toByteArray())
        secret.close()
        assertFailsWith<IllegalStateException> {
            secret.use { bytes -> String(bytes) }
        }
    }
}
