/*
 *
 * ******************************************************************
 * *  *  * AssistantActionPipelineTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.action

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for [AssistantActionValidator] and snapshot/rollback in [AssistantActionDispatcher]. */
class AssistantActionPipelineTest {

    @Test
    fun authAndScrobblingRequests_areRejectedBeforeParsing() {
        listOf(
            "Please log out of Discord",
            "Set up last.fm scrobbling with token abc",
            "Sign in with OAuth",
        ).forEach { raw ->
            val result = AssistantActionValidator.parseAndValidate(raw)
            assertTrue(result is AssistantActionValidationResult.Invalid)
            assertTrue(
                (result as AssistantActionValidationResult.Invalid).reason.contains("not available")
            )
        }
    }

    @Test
    fun updateSetting_allOnlyListedKey() {
        val valid = AssistantActionValidator.parseAndValidate(
            """{"type":"update_setting","key":"show_cover_art","value":"true"}"""
        )
        assertTrue(valid is AssistantActionValidationResult.Valid)

        val invalid = AssistantActionValidator.parseAndValidate(
            """{"type":"update_setting","key":"discord_token","value":"secret"}"""
        )
        assertTrue(invalid is AssistantActionValidationResult.Invalid)
    }

    @Test
    fun profileCreate_sanitizesNameAndRejectsBlank() {
        val valid = AssistantActionValidator.parseAndValidate(
            """{"type":"profile_create","profile":{"name":"  My   Profile  ","type":"custom_rpc"}}"""
        )
        assertTrue(valid is AssistantActionValidationResult.Valid)
        assertEquals(
            "My Profile",
            (valid as AssistantActionValidationResult.Valid)
                .action.asProfileCreate().profile.name,
        )

        val blank = AssistantActionValidator.parseAndValidate(
            """{"type":"profile_create","profile":{"name":"   "}}"""
        )
        assertTrue(blank is AssistantActionValidationResult.Invalid)
    }

    @Test
    fun controlInstance_validatesInstanceId() {
        val valid = AssistantActionValidator.parseAndValidate(
            """{"type":"control_instance","instanceId":"custom_rpc_instance_1","operation":"restart"}"""
        )
        assertTrue(valid is AssistantActionValidationResult.Valid)

        val invalid = AssistantActionValidator.parseAndValidate(
            """{"type":"control_instance","instanceId":"bad id!\u0000","operation":"start"}"""
        )
        assertTrue(invalid is AssistantActionValidationResult.Invalid)
    }

    @Test
    fun dispatcher_appliesValidAction() = runTest {
        val sink = FakeSink()
        val dispatcher = AssistantActionDispatcher(sink)
        val outcome = dispatcher.dispatchRawOutput(
            """{"type":"update_setting","key":"show_cover_art","value":"true"}"""
        )
        assertTrue(outcome is AssistantActionOutcome.Applied)
        assertTrue(sink.updatedSettings["show_cover_art"] == "true")
        assertTrue(sink.captureCount == 1)
        assertFalse(sink.restoreCount > 0)
    }

    @Test
    fun dispatcher_rollsBackOnMutationFailure() = runTest {
        val sink = FakeSink(failOnSetting = true)
        val dispatcher = AssistantActionDispatcher(sink)
        val outcome = dispatcher.dispatchRawOutput(
            """{"type":"update_setting","key":"show_cover_art","value":"true"}"""
        )
        assertTrue(outcome is AssistantActionOutcome.MutationFailed)
        assertEquals(1, sink.captureCount)
        assertEquals(1, sink.restoreCount)
    }

    @Test
    fun voiceRpcFeature_togglesAndRollsBack() = runTest {
        val sink = FakeSink(initialVoiceRpc = false)
        val dispatcher = AssistantActionDispatcher(sink)

        val enable = dispatcher.dispatchRawOutput(
            """{"type":"set_feature_enabled","feature":"voice_rpc","enabled":true}"""
        )
        assertTrue(enable is AssistantActionOutcome.Applied)
        assertEquals(true, sink.featureFlags[AssistantFeature.VOICE_RPC])

        // A failing VOICE_RPC toggle must restore the previously captured false state.
        val failing = FakeSink(failOnFeature = true, initialVoiceRpc = false)
        val failingDispatcher = AssistantActionDispatcher(failing)
        val failed = failingDispatcher.dispatchRawOutput(
            """{"type":"set_feature_enabled","feature":"voice_rpc","enabled":true}"""
        )
        assertTrue(failed is AssistantActionOutcome.MutationFailed)
        assertEquals(false, failing.featureFlags[AssistantFeature.VOICE_RPC])
    }

    @Test
    fun dispatcher_rollsBackOnProfileFailure() = runTest {
        val sink = FakeSink(failOnProfile = true)
        val dispatcher = AssistantActionDispatcher(sink)
        val outcome = dispatcher.dispatchRawOutput(
            """{"type":"profile_delete","id":"custom_rpc_instance_1"}"""
        )
        assertTrue(outcome is AssistantActionOutcome.MutationFailed)
        assertEquals(1, sink.restoreCount)
    }

    private fun AssistantAction.asProfileCreate(): AssistantAction.ProfileCreate =
        this as AssistantAction.ProfileCreate

    /** In-memory fake sink that records operations and can inject failures. */
    private class FakeSink(
        val failOnSetting: Boolean = false,
        val failOnProfile: Boolean = false,
        val failOnFeature: Boolean = false,
        initialVoiceRpc: Boolean = false,
    ) : AssistantActionSink {
        var captureCount = 0
        var restoreCount = 0
        val updatedSettings = mutableMapOf<String, String>()
        val deletedProfiles = mutableListOf<String>()
        val featureFlags = mutableMapOf<AssistantFeature, Boolean>(
            AssistantFeature.VOICE_RPC to initialVoiceRpc,
        )

        override suspend fun captureSnapshot(): AssistantActionSnapshot {
            captureCount++
            return AssistantActionSnapshot(features = featureFlags.toMap())
        }

        override suspend fun restoreSnapshot(snapshot: AssistantActionSnapshot) {
            restoreCount++
            featureFlags.clear()
            featureFlags.putAll(snapshot.features)
        }

        override suspend fun updateSetting(key: String, value: String) {
            if (failOnSetting) throw IllegalStateException("Prefs write failed")
            updatedSettings[key] = value
        }

        override suspend fun setFeatureEnabled(feature: AssistantFeature, enabled: Boolean) {
            if (failOnFeature) throw IllegalStateException("Feature toggle failed")
            featureFlags[feature] = enabled
        }
        override suspend fun createProfile(draft: ProfileDraft) = ProfileMutationResult("new-id")
        override suspend fun updateProfile(id: String, patch: ProfilePatch) = Unit

        override suspend fun deleteProfile(id: String) {
            if (failOnProfile) throw IllegalStateException("Profile delete failed")
            deletedProfiles += id
        }

        override suspend fun reorderProfiles(orderedIds: List<String>) = Unit
        override suspend fun cloneProfile(sourceId: String, newName: String) = ProfileMutationResult("clone-id")
        override suspend fun controlInstance(instanceId: String, operation: RpcInstanceOperation) = Unit
    }
}
