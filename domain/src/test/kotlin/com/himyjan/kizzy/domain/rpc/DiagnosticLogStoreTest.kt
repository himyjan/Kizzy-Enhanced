/*
 *
 * ******************************************************************
 * *  *  * DiagnosticLogStoreTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.domain.rpc

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for [DiagnosticLogStore] verifying bounded ring buffer behavior,
 * sensitive token redaction, and clear semantics.
 */
class DiagnosticLogStoreTest {

    private lateinit var store: DiagnosticLogStore

    @Before
    fun setUp() {
        store = DiagnosticLogStore()
    }

    @After
    fun tearDown() {
    }

    @Test
    fun `record appends entries in order`() {
        store.record("Voice", "Listening started")
        store.record("MLKit", "Gemini Nano ready")
        store.record("LiteRT", "Fallback to CPU backend")

        val entries = store.entries.value
        assertEquals(3, entries.size)
        assertEquals("Voice", entries[0].tag)
        assertEquals("Listening started", entries[0].message)
        assertEquals("MLKit", entries[1].tag)
        assertEquals("LiteRT", entries[2].tag)
    }

    @Test
    fun `ring buffer drops oldest entries when exceeding max`() {
        // DiagnosticLogStore.MAX_ENTRIES is 150; use a smaller effective cap by
        // recording many entries and verifying the oldest are gone.
        for (i in 1..200) {
            store.record("Test", "Message $i")
        }

        val entries = store.entries.value
        assertEquals(150, entries.size)
        // Oldest entries (1..50) should have been dropped
        assertTrue(entries.all { it.message != "Message 1" })
        assertTrue(entries.all { it.message != "Message 50" })
        // Newest entries should be present
        assertEquals("Message 200", entries.last().message)
        assertEquals("Test", entries.last().tag)
    }

    @Test
    fun `clear removes all entries`() {
        store.record("Voice", "Test entry")
        assertEquals(1, store.entries.value.size)

        store.clear()
        assertEquals(0, store.entries.value.size)
    }

    @Test
    fun `redacts sensitive token patterns`() {
        store.record("Voice", "token=abc123secret")
        store.record("MLKit", "authorization=Bearer xyz")
        store.record("LiteRT", "cookie=session_id=123")
        store.record("Router", "normal message without secrets")

        val entries = store.entries.value
        assertEquals("token=[REDACTED]", entries[0].message)
        assertEquals("authorization=[REDACTED]", entries[1].message)
        assertEquals("cookie=[REDACTED]", entries[2].message)
        assertEquals("normal message without secrets", entries[3].message)
    }

    @Test
    fun `redaction is case insensitive`() {
        store.record("Voice", "TOKEN=secret123")
        store.record("MLKit", "Authorization=Bearer xyz")

        val entries = store.entries.value
        assertEquals("TOKEN=[REDACTED]", entries[0].message)
        assertEquals("Authorization=[REDACTED]", entries[1].message)
    }

    @Test
    fun `entries are stored in insertion order`() {
        store.record("First", "Entry one")
        store.record("Second", "Entry two")

        val entries = store.entries.value
        // entries are in insertion order (oldest first)
        assertEquals("Entry one", entries.first().message)
        assertEquals("Entry two", entries.last().message)
    }
}
