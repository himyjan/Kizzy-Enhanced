package com.himyjan.kizzy.feature_rpc_base.services

import com.himyjan.kizzy.preference.Prefs
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies the notification Exit action disables all scrobblers and suppresses restarts. */
class ScrobblerServiceExitTest {

    @After
    fun tearDown() {
        Prefs[Prefs.SCROBBLER_MANUAL_STOP_SUPPRESSED] = false
    }

    @Test
    fun `exit disables all eight scrobblers and prevents watchdog restart`() {
        val enabledKeys = listOf(
            Prefs.LASTFM_ENABLED,
            Prefs.LIBREFM_ENABLED,
            Prefs.LISTENBRAINZ_ENABLED,
            Prefs.TEALFM_ENABLED,
            Prefs.KOITO_ENABLED,
            Prefs.ROCKSKY_ENABLED,
            Prefs.MALOJA_ENABLED,
            Prefs.PLEROMA_ENABLED,
        )
        enabledKeys.forEach { Prefs[it] = true }
        assertTrue(ScrobblerService.anyScrobblerEnabled())

        ScrobblerService.disableAllScrobblers()

        assertFalse(ScrobblerService.anyScrobblerEnabled())
        assertTrue(Prefs[Prefs.SCROBBLER_MANUAL_STOP_SUPPRESSED, false])
        enabledKeys.forEach { assertFalse(Prefs[it, false]) }
    }
}
