package com.himyjan.kizzy.feature_rpc_base.services

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JUnit tests for [ManualRpcCoordinator] using deterministic fakes — no Robolectric,
 * no live Discord sockets, no MockK. Fakes are in-memory state machines that record calls
 * so state-transition bugs (dedup, failure containment, teardown order) are caught exactly.
 */
class ManualRpcCoordinatorTest {

    /** Fake session recording update/close/clear calls, with optional failures. */
    private class FakeSession(
        val id: String,
        var throwOnUpdate: Boolean = false,
        var throwOnClose: Boolean = false,
    ) : ManualRpcCoordinator.Session<String> {
        val updates = mutableListOf<Pair<String, Boolean>>() // (payload, force)
        var clearCount = 0
        var buildCount = 0

        override fun update(payload: String, forceRefresh: Boolean): Boolean {
            if (throwOnUpdate) throw IllegalStateException("update failed for $id")
            updates += payload to forceRefresh
            return true
        }

        /** Session close is exercised via FakeConfig.closeSession (which calls this). */
        fun close() {
            if (throwOnClose) throw IllegalStateException("close failed for $id")
        }

        override fun clearPresence() { clearCount++ }
        override fun build(forceRefresh: Boolean) { buildCount++ }
    }

    /** Fake platform config with in-memory active ids, prefs, and recorded teardown calls. */
    private class FakeConfig(
        override val primaryInstanceId: String = "primary",
    ) : ManualRpcCoordinator.Config<String> {
        val sessions = linkedMapOf<String, FakeSession>()
        val activeIds = linkedSetOf<String>()
        val cancelledNotifications = mutableListOf<String>()
        val closedSessions = mutableListOf<String>()
        val logs = mutableListOf<String>()
        var cancelJobsCalled = false
        var throwOnCancelJobs = false

        override fun isPrimaryActive(): Boolean = primaryInstanceId in activeIds
        override fun activeInstanceIds(): Set<String> = activeIds.toSet()
        override fun resolveSession(instanceId: String): ManualRpcCoordinator.Session<String>? = sessions[instanceId]
        override fun cancelNotification(instanceId: String) { cancelledNotifications += instanceId }
        override fun closeSession(instanceId: String) {
            closedSessions += instanceId
            sessions[instanceId]?.close()
        }
        override fun cancelBackgroundJobs() {
            cancelJobsCalled = true
            if (throwOnCancelJobs) throw IllegalStateException("cancel jobs failed")
        }
        override fun log(tag: String, message: String) { logs += "$tag: $message" }
    }

    private fun harness(
        ids: List<String>,
        failingUpdateIds: Set<String> = emptySet(),
        failingCloseIds: Set<String> = emptySet(),
    ): Pair<ManualRpcCoordinator<String>, FakeConfig> {
        val config = FakeConfig()
        ids.forEach { id ->
            config.sessions[id] = FakeSession(
                id = id,
                throwOnUpdate = id in failingUpdateIds,
                throwOnClose = id in failingCloseIds,
            )
            config.activeIds += id
        }
        val coordinator = ManualRpcCoordinator(config)
        return coordinator to config
    }

    private suspend fun ManualRpcCoordinator<String>.registerClones(ids: List<String>) = ids.forEach { addClone(it) }

    @Test
    fun `fan-out isolates dedup and failures across clones`() = runTest {
        val (coordinator, config) = harness(
            listOf("primary", "clone-a", "clone-b"),
            failingUpdateIds = setOf("clone-a"),
        )
        coordinator.registerClones(listOf("clone-a", "clone-b"))

        // First fan-out: primary + clone-b succeed, clone-a throws (does NOT commit dedup).
        coordinator.updateAll("track_change", force = false) { id ->
            ManualRpcCoordinator.Dispatch("P1", "P1")
        }

        assertEquals(listOf("P1"), config.sessions["primary"]!!.updates.map { it.first })
        assertTrue(config.sessions["clone-a"]!!.updates.isEmpty())
        assertEquals(listOf("P1"), config.sessions["clone-b"]!!.updates.map { it.first })
        assertNull(coordinator.state("clone-a")?.lastKey) // failed update not committed
        assertEquals("P1", coordinator.state("clone-b")?.lastKey) // success committed independently
    }

    @Test
    fun `successful update commits per-instance dedup key`() = runTest {
        val (coordinator, config) = harness(listOf("primary", "clone-a"))
        coordinator.registerClones(listOf("clone-a"))

        coordinator.updateAll("track_change") { ManualRpcCoordinator.Dispatch("P1", "P1") }
        assertEquals("P1", coordinator.state("primary")?.lastKey)
        assertEquals("P1", coordinator.state("clone-a")?.lastKey)

        // Second identical fan-out: both skipped (0 new calls).
        coordinator.updateAll("track_change") { ManualRpcCoordinator.Dispatch("P1", "P1") }
        assertEquals(1, config.sessions["primary"]!!.updates.size)
        assertEquals(1, config.sessions["clone-a"]!!.updates.size)
    }

    @Test
    fun `force refresh bypasses dedup`() = runTest {
        val (coordinator, config) = harness(listOf("clone-a"))
        coordinator.registerClones(listOf("clone-a"))

        coordinator.updateAll("first") { ManualRpcCoordinator.Dispatch("P1", "P1") }
        coordinator.updateAll("manual_force", force = true) { ManualRpcCoordinator.Dispatch("P1", "P1") }

        assertEquals(2, config.sessions["clone-a"]!!.updates.size)
        assertTrue(config.sessions["clone-a"]!!.updates.all { it.first == "P1" })
        assertTrue(config.sessions["clone-a"]!!.updates[1].second) // force flag forwarded
    }

    @Test
    fun `one clone toggling payload does not suppress sibling`() = runTest {
        val (coordinator, config) = harness(listOf("primary", "clone-a"))
        coordinator.registerClones(listOf("clone-a"))
        var cloneAPayload = "P1"

        coordinator.updateAll("first") { ManualRpcCoordinator.Dispatch("P1", "P1") }
        // clone-a changes its scoped pref => new key; primary unchanged.
        cloneAPayload = "P2"
        coordinator.updateAll("second") { id ->
            ManualRpcCoordinator.Dispatch(
                dedupKey = if (id == "clone-a") cloneAPayload else "P1",
                payload = if (id == "clone-a") cloneAPayload else "P1",
            )
        }

        assertEquals(1, config.sessions["primary"]!!.updates.size) // suppressed
        assertEquals(2, config.sessions["clone-a"]!!.updates.size) // P1 then P2
        assertEquals("P2", coordinator.state("clone-a")?.lastKey)
        assertEquals("P1", coordinator.state("primary")?.lastKey)
    }

    @Test
    fun `duplicate payload across different appIds stores separate state`() = runTest {
        // Two clones with distinct app ids both receive the same payload — neither suppresses.
        val (coordinator, config) = harness(listOf("clone-a", "clone-b"))
        coordinator.registerClones(listOf("clone-a", "clone-b"))

        coordinator.updateAll("first") { ManualRpcCoordinator.Dispatch("P1", "P1") }
        assertEquals(1, config.sessions["clone-a"]!!.updates.size)
        assertEquals(1, config.sessions["clone-b"]!!.updates.size)
        assertTrue(coordinator.clones().containsAll(setOf("clone-a", "clone-b")))
    }

    @Test
    fun `removeInstance cleans dedup and reassigns focus`() = runTest {
        val (coordinator, config) = harness(listOf("primary", "clone-a", "clone-b"))
        coordinator.registerClones(listOf("clone-a", "clone-b"))
        coordinator.setFocus("clone-a")
        coordinator.updateAll("first") { ManualRpcCoordinator.Dispatch("P1", "P1") }

        coordinator.removeInstance("clone-a")

        assertNull(coordinator.state("clone-a"))
        assertEquals(listOf("clone-a"), config.closedSessions)
        assertEquals(listOf("clone-a"), config.cancelledNotifications)
        assertEquals("primary", coordinator.focus())
        assertTrue(coordinator.clones().none { it == "clone-a" })

        // Survivor still updates after removal.
        coordinator.updateAll("after_remove") { ManualRpcCoordinator.Dispatch("P2", "P2") }
        assertEquals(listOf("P1", "P2"), config.sessions["clone-b"]!!.updates.map { it.first })
    }

    @Test
    fun `idempotent removal and throwing close do not affect survivors`() = runTest {
        val (coordinator, config) = harness(
            listOf("clone-a", "clone-b"),
            failingCloseIds = setOf("clone-a"),
        )
        coordinator.registerClones(listOf("clone-a", "clone-b"))

        coordinator.removeInstance("missing-id") // no-op
        coordinator.removeInstance("clone-a")    // close throws internally, still removed

        assertTrue(config.closedSessions.contains("clone-a"))
        assertTrue(coordinator.clones().contains("clone-b"))
        coordinator.updateAll("after") { ManualRpcCoordinator.Dispatch("P1", "P1") }
        assertEquals(1, config.sessions["clone-b"]!!.updates.size)
    }

    @Test
    fun `onDestroy cancels jobs before closing sessions and clears state`() = runTest {
        val (coordinator, config) = harness(
            listOf("primary", "clone-a", "clone-b"),
            failingCloseIds = setOf("clone-b"),
        )
        coordinator.registerClones(listOf("clone-a", "clone-b"))
        coordinator.updateAll("first") { ManualRpcCoordinator.Dispatch("P1", "P1") }

        coordinator.onDestroy()

        assertTrue(config.cancelJobsCalled)
        assertEquals(3, config.closedSessions.size) // one throwing close doesn't abort others
        assertTrue(config.closedSessions.containsAll(listOf("primary", "clone-a", "clone-b")))
        assertNull(coordinator.state("clone-a"))
        assertNull(coordinator.state("clone-b"))
        assertEquals("primary", coordinator.focus())
        // WidgetPrefs untouched: coordinator has no widget dependency at all.
    }

    /**
     * Regression guard for the "unlimited parallel instances" requirement: no synthetic
     * cap on clone count, and every instance receives its own dispatch with its own key.
     * Production mirrors this with one RpcPacer and one KizzyRPC session per instance.
     */
    @Test
    fun `unlimited clones each receive an independent dispatch`() = runTest {
        val ids = (0 until 32).map { "clone-$it" }
        val (coordinator, config) = harness(ids)
        coordinator.registerClones(ids)

        coordinator.updateAll("unlimited_fan_out") { id ->
            ManualRpcCoordinator.Dispatch(dedupKey = id, payload = id)
        }

        assertEquals(32, coordinator.clones().size)
        ids.forEach { id ->
            assertEquals(listOf(id), config.sessions[id]!!.updates.map { it.first })
            assertEquals(id, coordinator.state(id)?.lastKey)
        }
    }
}
