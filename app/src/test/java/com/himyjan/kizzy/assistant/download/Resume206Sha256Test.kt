/*
 *
 * ******************************************************************
 * *  *  * Resume206Sha256Test.kt is part of Kizzy Enhanced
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
 * Combined tests for HTTP 206 Partial Content resume + SHA-256 integrity verification:
 *
 * 1. A `.part` file exists on disk, server returns remaining bytes, combined
 *    SHA-256 matches — file is renamed to target.
 * 2. Same scenario but combined SHA-256 mismatches — error emitted, `.part` deleted,
 *    target not created.
 *
 * Pure JVM tests using a custom [`TestHttpServer`].
 */
class Resume206Sha256Test {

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

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }

    @Test
    fun resumes206_partialFile_verifiesCombinedSha256_andPromotesToTarget() = runTest {
        val fullPayload =
            "GEMMA-4-E2B-COMBINED-SHA256-RESUMED-PAYLOAD-1234567890"
                .toByteArray(StandardCharsets.UTF_8)
        val resumeOffset = 20
        val headBytes = fullPayload.copyOfRange(0, resumeOffset)
        val tailBytes = fullPayload.copyOfRange(resumeOffset, fullPayload.size)
        val expectedCombinedSha256 = sha256Hex(fullPayload)

        val workDir = Files.createTempDirectory("dl_resume_206_sha256").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")
        val partFile = File(workDir, "${targetFile.name}.part").apply {
            writeBytes(headBytes)
        }

        server.enqueueFullPayload(fullPayload)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = fullPayload.size.toLong(),
            expectedSha256 = expectedCombinedSha256,
        ).toList()

        assertTrue("Last state should be DownloadState.Completed", states.last() is DownloadState.Completed)
        assertTrue("Target model file should exist", targetFile.exists())
        assertFalse("Temporary .part file should be removed", partFile.exists())
        assertEquals(expectedCombinedSha256.lowercase(), computeSha256Hex(targetFile).lowercase())
        assertEquals(
            String(fullPayload, StandardCharsets.UTF_8),
            String(targetFile.readBytes(), StandardCharsets.UTF_8),
        )
    }

    @Test
    fun resumes206_partialFile_whenCombinedSha256Mismatches_rejectsRename() = runTest {
        val headBytes = "PART-ONE-".toByteArray(StandardCharsets.UTF_8)
        val tailBytes = "MISMATCHED-PART-TWO".toByteArray(StandardCharsets.UTF_8)
        val combinedBytes = headBytes + tailBytes
        val expectedDifferentHash = sha256Hex("DIFFERENT-EXPECTED-CONTENT".toByteArray(StandardCharsets.UTF_8))

        val workDir = Files.createTempDirectory("dl_resume_206_sha256_fail").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")
        val partFile = File(workDir, "${targetFile.name}.part").apply {
            writeBytes(headBytes)
        }

        server.enqueueFullPayload(combinedBytes)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = combinedBytes.size.toLong(),
            expectedSha256 = expectedDifferentHash,
        ).toList()

        val lastState = states.last()
        assertTrue("Expected DownloadState.Error on SHA-256 mismatch", lastState is DownloadState.Error)
        assertTrue(
            "Error message should mention SHA-256 mismatch",
            (lastState as DownloadState.Error).message.contains("SHA-256 mismatch"),
        )
        assertFalse("Target file must not exist on mismatch", targetFile.exists())
        assertFalse("Corrupt .part file should be deleted on mismatch", partFile.exists())
    }
}
