/*
 *
 * ******************************************************************
 * *  *  * ExpectedBytesMismatchTest.kt is part of Kizzy Enhanced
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
 * Tests size-mismatch protection: when the server closes the stream early and the downloaded
 * byte count does not match `expectedBytes`, [`OkHttpResumableDownloader`] must emit
 * [`DownloadState.Error`] and refuse to rename the incomplete `.part` file to the target.
 *
 * Pure JVM tests using a custom [`TestHttpServer`].
 */
class ExpectedBytesMismatchTest {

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
    fun whenDownloadedBytesLessThanExpected_emitsErrorAndDoesNotRename() = runTest {
        val truncatedPayload = "TRUNCATED-BYTES".toByteArray(StandardCharsets.UTF_8)
        val expectedTotalBytes = 100L

        val workDir = Files.createTempDirectory("dl_size_mismatch").toFile()
        val targetFile = File(workDir, "gemma-4-E2B-it.litertlm")
        val partFile = File(workDir, "${targetFile.name}.part")

        server.enqueueFullPayload(truncatedPayload)

        val states = downloader.downloadModel(
            url = server.url("/gemma-4-E2B-it.litertlm"),
            targetFile = targetFile,
            expectedBytes = expectedTotalBytes,
        ).toList()

        val lastState = states.last()
        assertTrue("Expected DownloadState.Error on size mismatch", lastState is DownloadState.Error)
        val errorMsg = (lastState as DownloadState.Error).message
        assertTrue(
            "Error message should mention byte counts",
            errorMsg.contains("${truncatedPayload.size}") && errorMsg.contains("$expectedTotalBytes"),
        )

        assertFalse("Truncated file must not be promoted to target", targetFile.exists())
        assertTrue("Partial .part file should remain for resume", partFile.exists())
        assertEquals(truncatedPayload.size.toLong(), partFile.length())
    }
}
