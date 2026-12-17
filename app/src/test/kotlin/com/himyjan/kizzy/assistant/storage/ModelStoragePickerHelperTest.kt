/*
 *
 * ******************************************************************
 * *  *  * ModelStoragePickerHelperTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.storage

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure JVM tests for filename sanitization (no Robolectric needed).
 * SAF URI permission/stream-copy tests require an Android environment and are covered on-device.
 */
class ModelStoragePickerHelperTest {

    @Test
    fun sanitizeModelFileName_stripsUnsafeCharactersAndPathSeparators() {
        val raw = "../../evil/gemma 4 (E4B) [v1]?.litertlm"
        val expected = "gemma_4__E4B___v1__.litertlm"
        assertEquals(expected, sanitizeModelFileNameInternal(raw))
    }

    @Test
    fun sanitizeModelFileName_appendsLitertlmSuffixWhenMissing() {
        assertEquals("my_model.litertlm", sanitizeModelFileNameInternal("my model"))
        assertEquals("model.bin.litertlm", sanitizeModelFileNameInternal("model.bin"))
    }

    @Test
    fun sanitizeModelFileName_keepsValidNameAsIs() {
        assertEquals(
            "gemma-4-E2B-it.litertlm",
            sanitizeModelFileNameInternal("gemma-4-E2B-it.litertlm"),
        )
    }
}
