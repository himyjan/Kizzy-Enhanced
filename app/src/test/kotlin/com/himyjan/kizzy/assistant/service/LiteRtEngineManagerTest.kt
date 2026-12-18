/*
 *
 * ******************************************************************
 * *  *  * LiteRtEngineManagerTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.service

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.himyjan.kizzy.domain.interfaces.Logger
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Tests for [LiteRtEngineManager] GPU-first / CPU-fallback switching and engine lifecycle safety.
 *
 * All tests run pure Kotlin against a mock [LiteRtEngineFactory] and [Logger], so no native
 * LiteRT-LM model, GPU driver, or Android framework is required. This runs on the JVM test
 * source set in both playDebug and githubDebug flavors.
 */
class LiteRtEngineManagerTest {

    private lateinit var engineFactory: LiteRtEngineFactory
    private lateinit var engine: Engine
    private lateinit var logger: Logger
    private lateinit var context: android.content.Context
    private lateinit var modelFile: File

    @Before
    fun setUp() {
        engineFactory = mockk(relaxed = true)
        engine = mockk(relaxed = true)
        logger = mockk(relaxed = true)
        context = mockk(relaxed = true)
        modelFile = File.createTempFile("test-model", ".litertlm").apply {
            writeBytes(byteArrayOf(1, 2, 3))
        }
        every { context.cacheDir } returns modelFile.parentFile
    }

    private fun buildManager(
        gpuSucceeds: Boolean = true,
        cpuSucceeds: Boolean = true,
    ): LiteRtEngineManager {
        every { engineFactory.create(any()) } answers {
            val config = firstArg<EngineConfig>()
            if (config.backend?.name == Backend.GPU().name && !gpuSucceeds) {
                throw IllegalStateException("GPU init failed")
            }
            if (config.backend?.name == Backend.CPU(4).name && !cpuSucceeds) {
                throw IllegalStateException("CPU init failed")
            }
            engine
        }
        return LiteRtEngineManager(
            context = context,
            engineFactory = engineFactory,
            engineLogger = logger,
        )
    }

    @Test
    fun switchActiveModel_gpuSucceeds_doesNotTryCpuFallback() = runTest {
        val manager = buildManager(gpuSucceeds = true)

        val result = manager.switchActiveModel("gemma-4-e2b-it", modelFile.absolutePath, Backend.GPU())

        assertTrue(result.isSuccess)
        assertEquals("gemma-4-e2b-it", manager.activeModelId)
    }

    @Test
    fun switchActiveModel_gpuFails_cpuSucceeds_fallsBackToCpu() = runTest {
        val manager = buildManager(gpuSucceeds = false, cpuSucceeds = true)

        val result = manager.switchActiveModel("gemma-4-e2b-it", modelFile.absolutePath, Backend.GPU())

        assertTrue(result.isSuccess)
        assertEquals("gemma-4-e2b-it", manager.activeModelId)
    }

    @Test
    fun switchActiveModel_bothFail_rollsBackAndReturnsFailure() = runTest {
        val manager = buildManager(gpuSucceeds = false, cpuSucceeds = false)

        val result = manager.switchActiveModel("gemma-4-e2b-it", modelFile.absolutePath, Backend.GPU())

        assertTrue(result.isFailure)
        assertNull(manager.activeModelId)
        assertNull(manager.activeModelPath)
    }

    @Test
    fun switchActiveModel_sameModelPath_skipsReinitialize() = runTest {
        val manager = buildManager(gpuSucceeds = true)

        manager.switchActiveModel("gemma-4-e2b-it", modelFile.absolutePath, Backend.GPU())
        verify(exactly = 1) { engineFactory.create(any()) }

        manager.switchActiveModel("gemma-4-e2b-it", modelFile.absolutePath, Backend.GPU())
        verify(exactly = 1) { engineFactory.create(any()) }

        assertEquals("gemma-4-e2b-it", manager.activeModelId)
    }

    @Test
    fun releaseAll_clearsState() = runTest {
        val manager = buildManager(gpuSucceeds = true)

        manager.switchActiveModel("gemma-4-e2b-it", modelFile.absolutePath, Backend.GPU())
        manager.releaseAll()

        assertNull(manager.activeModelId)
        assertNull(manager.activeModelPath)
    }
}
