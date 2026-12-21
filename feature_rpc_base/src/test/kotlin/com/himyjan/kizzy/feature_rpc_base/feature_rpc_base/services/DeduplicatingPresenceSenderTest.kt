/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2026
 * *  * DeduplicatingPresenceSenderTest.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_rpc_base.services

import com.himyjan.kizzy.domain.model.rpc.DesiredPresence
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

private class FakePresenceSender : PresenceSender(
    instanceId = "test",
    kizzyRPC = null,
    oAuthSession = null,
    presenceFlow = flowOf()
) {
    var sendCount = 0
    val sentList = mutableListOf<DesiredPresence?>()

    override suspend fun sendOrClear(desired: DesiredPresence?) {
        sendCount++
        sentList.add(desired)
    }

    override fun start() {}
    override fun stop() {}
}

// Legacy unit tests kept for backward-compatibility coverage of the deprecated
// DeduplicatingPresenceSender, which is unwired in production (KizzyRPC owns dedup).
@Suppress("DEPRECATION")
class DeduplicatingPresenceSenderTest {

    @Test
    fun deduplicatesIdenticalPresences() {
        runBlocking {
            val fakeSender = FakePresenceSender()
            val deduplicatingSender = DeduplicatingPresenceSender(
                delegate = fakeSender,
                presenceFlow = flowOf()
            )

            val presence1 = DesiredPresence(name = "Song A", state = "Artist X")
            val presence2 = DesiredPresence(name = "Song A", state = "Artist X")
            val presence3 = DesiredPresence(name = "Song B", state = "Artist Y")

            deduplicatingSender.sendDeduplicated(presence1)
            deduplicatingSender.sendDeduplicated(presence2) // Duplicate, skipped

            assertEquals(1, fakeSender.sendCount)

            deduplicatingSender.sendDeduplicated(presence3) // Different, sent
            assertEquals(2, fakeSender.sendCount)
        }
    }

    @Test
    fun resetClearsPreviousState() {
        runBlocking {
            val fakeSender = FakePresenceSender()
            val deduplicatingSender = DeduplicatingPresenceSender(
                delegate = fakeSender,
                presenceFlow = flowOf()
            )

            val presence = DesiredPresence(name = "Song A", state = "Artist X")

            deduplicatingSender.sendDeduplicated(presence)
            assertEquals(1, fakeSender.sendCount)

            deduplicatingSender.reset()

            deduplicatingSender.sendDeduplicated(presence)
            assertEquals(2, fakeSender.sendCount)
        }
    }
}
