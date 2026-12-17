/*
 *
 * ******************************************************************
 * *  *  * Sha256VerificationTest.kt is part of Kizzy Enhanced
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
 * Tests SHA-256 integrity verification in [`OkHttpResumableDownloader`]:
 *
 * 1. When `expectedSha256` matches the computed digest — `.part` is renamed to target.
 * 2. When `expectedSha256` mismatches — error emitted, `.part` deleted, target not created.
 *
 * Pure JVM tests using a custom [`TestHttpServer`].
 */
class Sha256VerificationTest {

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

    private fun sha256Of(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }

    @Test
    fun whenSha256Matches_promotesPartFileToTargetModelFile() = runTest {
        val payload = "VERIFIED-GEMMA-4-E2B-PAYLOAD".toByteArray(StandardCharsets.UTF_8)
        val expectedHash = sha256Of(payload).uppercase()

        val workDir = Files.createTempDirectory("dl_sha256_match").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")
        val partFile = File(workDir, "${targetFile.name}.part")

        server.enqueueFullPayload(payload)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = payload.size.toLong(),
            expectedSha256 = expectedHash,
        ).toList()

        assertTrue("Last state should be DownloadState.Completed", states.last() is DownloadState.Completed)
        assertTrue("Target model file should exist", targetFile.exists())
        assertFalse("Temporary .part file should be removed", partFile.exists())
        assertEquals(expectedHash.lowercase(), computeSha256Hex(targetFile).lowercase())
    }

    @Test
    fun whenSha256Mismatches_emitsErrorAndDoesNotRename() = runTest {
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
}
