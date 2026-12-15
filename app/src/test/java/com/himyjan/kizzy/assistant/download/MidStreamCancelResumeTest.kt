/*
 *
 * ******************************************************************
 * *  *  * MidStreamCancelResumeTest.kt is part of Kizzy Enhanced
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tests that canceling a download mid-stream preserves `gemma-4-E2B-it.litertlm.part` on disk
 * and that a subsequent download resumes from the saved byte offset via HTTP `Range`.
 *
 * Pure JVM tests using a custom [`TestHttpServer`] with throttled response bodies.
 */
class MidStreamCancelResumeTest {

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
    fun cancelingMidStream_preservesPartFileAndResumesFromSavedBytes() = runTest {
        val totalPayload = ByteArray(128_000) { index -> ('A' + (index % 26)).code.toByte() }
        val workDir = Files.createTempDirectory("dl_cancel_resume").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")
        val partFile = File(workDir, "${targetFile.name}.part")

        // First request: throttle the body so we can cancel mid-stream.
        server.enqueueFullPayload(totalPayload)
        server.throttleBody(32_768, 2000)

        val collectJob = launch {
            downloader.downloadModel(
                url = server.url("/gemma-4-E2B-it.litertlm"),
                targetFile = targetFile,
                expectedBytes = totalPayload.size.toLong(),
            ).collect { /* stream until canceled */ }
        }

        // Wait until partial bytes land on disk, then cancel.
        withTimeout(5_000L) {
            while (!partFile.exists() || partFile.length() == 0L) {
                kotlinx.coroutines.delay(25L)
            }
        }
        collectJob.cancel()
        collectJob.join()

        val savedPartBytes = partFile.length()
        assertTrue("Partial .part file should be non-empty after cancel", savedPartBytes > 0L)
        assertTrue("Partial download should stop before full payload", savedPartBytes < totalPayload.size.toLong())
        assertFalse("Final model file must not exist before completion", targetFile.exists())

        // Second request: server resumes from savedPartBytes using HTTP 206.
        // The TestHttpServer handles Range automatically based on the Range header sent by OkHttp.
        server.enqueueFullPayload(totalPayload)
        server.throttleBody(-1, 0) // Disable throttle for second request

        val resumedStates = mutableListOf<DownloadState>()
        downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = totalPayload.size.toLong(),
        ).collect { state ->
            resumedStates += state
        }

        assertFalse("Temporary .part file should be removed on completion", partFile.exists())
        assertTrue("Completed model file should exist", targetFile.exists())
        assertEquals(totalPayload.size.toLong(), targetFile.length())
        assertEquals(
            String(totalPayload, StandardCharsets.UTF_8),
            String(targetFile.readBytes(), StandardCharsets.UTF_8),
        )
        assertTrue("Last state should be DownloadState.Completed", resumedStates.last() is DownloadState.Completed)
    }
}
