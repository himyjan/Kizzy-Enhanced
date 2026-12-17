/*
 *
 * ******************************************************************
 * *  *  * ModelCatalogSpecTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests verifying distinct E2B/E4B catalog entries that never collide. */
class ModelCatalogSpecTest {

    @Test
    fun catalog_containsBothE2bAndE4b() {
        val specs = ModelCatalogRepository.DEFAULT_SPECS
        assertEquals(2, specs.size)
        assertTrue(specs.any { it.id == ModelCatalogRepository.GEMMA_4_E2B_ID })
        assertTrue(specs.any { it.id == ModelCatalogRepository.GEMMA_4_E4B_ID })
    }

    @Test
    fun e2bAndE4b_haveDistinctIdsFileNamesAndUrls() {
        val specs = ModelCatalogRepository.DEFAULT_SPECS
        val e2b = specs.first { it.id == ModelCatalogRepository.GEMMA_4_E2B_ID }
        val e4b = specs.first { it.id == ModelCatalogRepository.GEMMA_4_E4B_ID }

        assertTrue(e2b.id != e4b.id)
        assertTrue(e2b.fileName != e4b.fileName)
        assertTrue(e2b.downloadUrl != e4b.downloadUrl)
        assertTrue(e2b.expectedBytes != e4b.expectedBytes)
    }

    @Test
    fun e4b_isLargerAndRequiresMoreRamThanE2b() {
        val specs = ModelCatalogRepository.DEFAULT_SPECS
        val e2b = specs.first { it.id == ModelCatalogRepository.GEMMA_4_E2B_ID }
        val e4b = specs.first { it.id == ModelCatalogRepository.GEMMA_4_E4B_ID }

        assertTrue(e4b.expectedBytes > e2b.expectedBytes)
        assertTrue(e4b.minRamGb > e2b.minRamGb)
    }

    @Test
    fun catalog_hasAuthoritativeSizesAndSha256() {
        val specs = ModelCatalogRepository.DEFAULT_SPECS
        val e2b = specs.first { it.id == ModelCatalogRepository.GEMMA_4_E2B_ID }
        val e4b = specs.first { it.id == ModelCatalogRepository.GEMMA_4_E4B_ID }

        assertEquals(2_481_831_936L, e2b.expectedBytes)
        assertEquals(3_486_040_064L, e4b.expectedBytes)
        assertEquals(64, e2b.expectedSha256.length)
        assertEquals(64, e4b.expectedSha256.length)
    }

    @Test
    fun partFileNames_areUniquePerModel() {
        val specs = ModelCatalogRepository.DEFAULT_SPECS
        val partNames = specs.map { "${it.fileName}.part" }
        assertEquals(partNames.size, partNames.toSet().size)
    }
}
