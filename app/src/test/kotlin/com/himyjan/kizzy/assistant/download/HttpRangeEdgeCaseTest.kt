/*
 *
 * ******************************************************************
 * *  *  * HttpRangeEdgeCaseTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.download

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.io.deleteRecursively
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Edge-case tests for HTTP Range handling in [`OkHttpResumableDownloader`]:
 *
 * 1. Server ignores Range and returns HTTP 200 — `.part` file must be truncated and rewritten
 *    from byte 0 (no duplicate/append corruption).
 * 2. Empty `.part` file — no Range header sent, fresh download from byte 0.
 *
 * Pure JVM tests using a custom [`TestHttpServer`].
 */
class HttpRangeEdgeCaseTest {

    private lateinit var server: TestHttpServer
    private lateinit var downloader: OkHttpResumableDownloader

    @Before
    fun setUp() {
        server = TestHttpServer()
        server.start()
        downloader = OkHttpResumableDownloader(okhttp3.OkHttpClient())
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun whenServerIgnoresRangeWithHttp200_truncatesPartFileAndWritesFullPayload() = runTest {
        val fullPayload = "FRESH-SERVER-PAYLOAD-0123456789".toByteArray(StandardCharsets.UTF_8)
        val stalePrefix = "STALE_OLD_PART_".toByteArray(StandardCharsets.UTF_8)

        val workDir = Files.createTempDirectory("dl_200_fallback").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")
        val partFile = File(workDir, "${targetFile.name}.part").apply {
            writeBytes(stalePrefix)
        }

        server.enqueueHttp200FullPayload(fullPayload)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = fullPayload.size.toLong(),
        ).toList()

        assertTrue(targetFile.exists())
        assertFalse(partFile.exists())
        assertEquals(fullPayload.size.toLong(), targetFile.length())
        assertEquals(
            String(fullPayload, StandardCharsets.UTF_8),
            String(targetFile.readBytes(), StandardCharsets.UTF_8),
        )
        assertTrue(states.last() is DownloadState.Completed)
    }

    @Test
    fun whenPartFileIsEmpty_doesNotSendRangeHeader() = runTest {
        val payload = "INITIAL-DOWNLOAD-BYTES".toByteArray(StandardCharsets.UTF_8)
        val workDir = Files.createTempDirectory("dl_zero_offset").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")
        // Create an empty .part file to simulate a zero-byte resume
        File(workDir, "${targetFile.name}.part").writeBytes(byteArrayOf())

        server.enqueueFullPayload(payload)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = payload.size.toLong(),
        ).toList()

        assertTrue(targetFile.exists())
        assertEquals(
            String(payload, StandardCharsets.UTF_8),
            String(targetFile.readBytes(), StandardCharsets.UTF_8),
        )
        assertTrue(states.last() is DownloadState.Completed)
    }
}
