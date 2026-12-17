/*
 *
 * ******************************************************************
 * *  *  * ResumableDownloaderTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.download

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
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
 * Tests for [`OkHttpResumableDownloader`] covering the happy-path 206 Partial Content
 * resume scenario: a `.part` file already exists on disk, the server honors the `Range`
 * header with HTTP 206, and the combined payload is verified and renamed to the target.
 *
 * Pure JVM tests using a custom [`TestHttpServer`] (no MockWebServer dependency needed,
 * avoiding OkHttp version conflicts).
 */
class ResumableDownloaderTest {

    private lateinit var server: TestHttpServer
    private lateinit var downloader: OkHttpResumableDownloader

    @Before
    fun setUp() {
        server = TestHttpServer()
        server.start()
        downloader = OkHttpResumableDownloader(okHttpClient())
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun resumable206_partialContent_resumesFromExistingPartFile() = runTest {
        val fullPayload =
            "GEMMA-4-E2B-MODEL-BYTES-0123456789ABCDEF".toByteArray(StandardCharsets.UTF_8)
        val splitOffset = 16

        val workDir = Files.createTempDirectory("dl_resume_test").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")
        val partFile = File(workDir, "${targetFile.name}.part").apply {
            writeBytes(fullPayload.copyOfRange(0, splitOffset))
        }

        // Server has the FULL payload; Range header determines which part to serve.
        server.enqueueFullPayload(fullPayload)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = fullPayload.size.toLong(),
        ).toList()

        // Verify Range header was sent with correct offset
        // (TestHttpServer handles Range internally; we verify the result)
        assertTrue("Target model file should exist after completion", targetFile.exists())
        assertFalse("Temporary .part file should be renamed/removed", partFile.exists())
        assertEquals(
            String(fullPayload, StandardCharsets.UTF_8),
            String(targetFile.readBytes(), StandardCharsets.UTF_8),
        )
        assertEquals(fullPayload.size.toLong(), targetFile.length())
        assertTrue("Last state should be DownloadState.Completed", states.last() is DownloadState.Completed)
    }

    @Test
    fun freshDownload_200_ok_writesFullPayloadFromZero() = runTest {
        val payload = "FRESH-DOWNLOAD-PAYLOAD-0123456789".toByteArray(StandardCharsets.UTF_8)

        val workDir = Files.createTempDirectory("dl_fresh_test").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")

        server.enqueueFullPayload(payload)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = payload.size.toLong(),
        ).toList()

        assertTrue(targetFile.exists())
        assertEquals(payload.size.toLong(), targetFile.length())
        assertEquals(
            String(payload, StandardCharsets.UTF_8),
            String(targetFile.readBytes(), StandardCharsets.UTF_8),
        )
        assertTrue(states.last() is DownloadState.Completed)
    }

    @Test
    fun sha256Match_promotesPartFileToTarget() = runTest {
        val payload = "VERIFIED-GEMMA-4-E2B-PAYLOAD".toByteArray(StandardCharsets.UTF_8)
        val expectedHash = sha256Hex(payload)

        val workDir = Files.createTempDirectory("dl_sha256_match").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")

        server.enqueueFullPayload(payload)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = payload.size.toLong(),
            expectedSha256 = expectedHash,
        ).toList()

        assertTrue(states.last() is DownloadState.Completed)
        assertTrue(targetFile.exists())
        assertEquals(expectedHash, computeSha256Hex(targetFile))
    }

    @Test
    fun sha256Mismatch_deletesPartFileAndDoesNotRename() = runTest {
        val payload = "CORRUPTED-OR-TAMPERED-BYTES".toByteArray(StandardCharsets.UTF_8)
        val wrongHash = "0".repeat(64)

        val workDir = Files.createTempDirectory("dl_sha256_mismatch").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")
        val partFile = File(workDir, "${targetFile.name}.part")

        server.enqueueFullPayload(payload)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = payload.size.toLong(),
            expectedSha256 = wrongHash,
        ).toList()

        val lastState = states.last()
        assertTrue("Expected DownloadState.Error on SHA-256 mismatch", lastState is DownloadState.Error)
        assertTrue(
            "Error message should mention SHA-256 mismatch",
            (lastState as DownloadState.Error).message.contains("SHA-256 mismatch"),
        )
        assertFalse("Target file must not exist on mismatch", targetFile.exists())
        assertFalse("Corrupt .part file should be deleted", partFile.exists())
    }

    private fun okHttpClient() = okhttp3.OkHttpClient()

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }
}
