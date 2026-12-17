/*
 *
 * ******************************************************************
 * *  *  * RpcCommandValidatorTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for [RpcCommandValidator] schema and domain validation. */
class RpcCommandValidatorTest {

    @Test
    fun fencedAndProseWrappedJson_parsesSetActivityAndNormalizesFields() {
        val raw = """
            Sure, setting your status now.
            ```json
            {
              "type": "set_activity",
              "patch": {
                "activityType": "playing",
                "name": "  Piano   Practice  ",
                "details": "Canon in D",
                "state": "Practicing"
              },
              "resetTimer": true
            }
            ```
        """.trimIndent()

        val result = RpcCommandValidator.parseAndValidate(raw)
        assertTrue(result is RpcValidationResult.Valid)
        val command = (result as RpcValidationResult.Valid).command as RpcCommand.SetActivity
        assertEquals("Piano Practice", command.patch.name)
        assertEquals("Canon in D", command.patch.details)
        assertEquals(RpcActivityType.PLAYING, command.patch.activityType)
        assertTrue(command.resetTimer)
    }

    @Test
    fun emptyActivityPatch_isRejected() {
        val raw = """{"type":"set_activity","patch":{}}"""
        val result = RpcCommandValidator.parseAndValidate(raw)
        assertTrue(result is RpcValidationResult.Invalid)
        assertTrue((result as RpcValidationResult.Invalid).reason.contains("at least"))
    }

    @Test
    fun countdownWithZeroDuration_isRejected() {
        val raw = """{"type":"set_timer_mode","mode":"countdown_seconds","durationSeconds":0}"""
        val result = RpcCommandValidator.parseAndValidate(raw)
        assertTrue(result is RpcValidationResult.Invalid)
        assertTrue((result as RpcValidationResult.Invalid).reason.contains("durationSeconds"))
    }

    @Test
    fun unpairedPartySize_isRejected() {
        val raw = """
            {"type":"set_activity","patch":{"name":"Co-op","partySize":2}}
        """.trimIndent()
        val result = RpcCommandValidator.parseAndValidate(raw)
        assertTrue(result is RpcValidationResult.Invalid)
        assertTrue((result as RpcValidationResult.Invalid).reason.contains("party"))
    }

    @Test
    fun validPartyPair_isAccepted() {
        val raw = """
            {"type":"set_activity","patch":{"name":"Co-op","partySize":2,"partyMax":4}}
        """.trimIndent()
        val result = RpcCommandValidator.parseAndValidate(raw)
        assertTrue(result is RpcValidationResult.Valid)
    }

    @Test
    fun controlCharactersAndOverlongFields_areSanitized() {
        val longDetails = "D".repeat(200)
        val raw = """
            {"type":"set_activity","patch":{"name":"Kizzy","details":"$longDetails","state":"a\u0000b"}}
        """.trimIndent()
        val result = RpcCommandValidator.parseAndValidate(raw)
        assertTrue(result is RpcValidationResult.Valid)
        val patch = (result as RpcValidationResult.Valid).command.asPatch()
        assertEquals(128, patch.details?.length)
        assertEquals("a b", patch.state)
    }

    @Test
    fun nonJsonOutput_isRejected() {
        val result = RpcCommandValidator.parseAndValidate("Just updating your status verbally.")
        assertTrue(result is RpcValidationResult.Invalid)
        assertTrue((result as RpcValidationResult.Invalid).reason.contains("JSON object"))
    }

    @Test
    fun unknownActivityType_isRejected() {
        val raw = """{"type":"set_activity","patch":{"name":"X","activityType":"unknown"}}"""
        val result = RpcCommandValidator.parseAndValidate(raw)
        assertTrue(result is RpcValidationResult.Invalid)
    }

    private fun RpcCommand.asPatch(): PresencePatch = when (this) {
        is RpcCommand.SetActivity -> patch
        is RpcCommand.UpdateFields -> patch
        else -> PresencePatch()
    }
}
