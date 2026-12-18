package com.himyjan.kizzy.feature_rpc_base.services.scrobble

import com.himyjan.kizzy.data.di.ApplicationScope
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LASTFM_API_KEY
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LASTFM_SECRET
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LIBREFM_API_KEY
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LIBREFM_SECRET
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFMandLibreFM
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFMandLibreFMApiClient
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFmException
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LibreFMandLibreFM
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.ListenBrainz
import com.himyjan.kizzy.preference.Prefs
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val SCROBBLE_RETRY_BACKOFF: Duration = 60.seconds
private val MIN_SCROBBLE_TRACK_DURATION: Duration = 30.seconds
private val MAX_SCROBBLE_THRESHOLD: Duration = 240.seconds

private const val TAG_LASTFM = "LastFM"
private const val TAG_LIBREFM = "LibreFM"
private const val TAG_LISTENBRAINZ = "ListenBrainz"

/**
 * Normalized media snapshot consumed by [ScrobblerController].
 *
 * Deliberately decoupled from Discord RPC types (`CommonRpc`, `KizzyRPC`) and from
 * Android binder types (`MediaController`, `MediaMetadata`) so scrobbling can run in a
 * standalone service with no Discord login and be driven from any media source.
 *
 * @param title Track title.
 * @param artist Track artist (or author/channel for music metadata).
 * @param album Album name, if published by the session.
 * @param trackNumber Track number, if published by the session.
 * @param durationSec Track duration in seconds (`0` when unknown).
 * @param isPlaying Whether playback is currently active.
 * @param trackStartTimestamp Epoch seconds at which the current track started. Used as the
 *   scrobble timestamp so "listened at" reflects the real start, not the submit time.
 */
data class ScrobbleTrack(
    val title: String,
    val artist: String,
    val album: String?,
    val trackNumber: Int?,
    val durationSec: Int,
    val isPlaying: Boolean,
    val trackStartTimestamp: Long,
)

/**
 * Single owner of all music-scrobbling state and network dispatch for Last.fm, Libre.fm
 * and ListenBrainz.
 *
 * Design guarantees:
 * - **Discord-independent:** only reads [Prefs] credentials and the normalized [ScrobbleTrack];
 *   it never touches an RPC session or token, so scrobbling works in every connection mode
 *   (local IPC / OAuth2 / Gateway) and even with no Discord login at all.
 * - **Parallel providers:** each provider is dispatched in its own coroutine on the
 *   application scope. The three clients are distinct objects with distinct OkHttp-backed
 *   [kotlinx.coroutines] clients, so no socket/connection pool is shared between providers.
 * - **No self-racing:** all mutable dedup/retry state is guarded by [stateMutex]; each
 *   Last.fm-compatible client's session init is serialized by its own [Mutex]. Per-provider
 *   `inFlight` flags prevent duplicate now-playing/scrobble submits for the same track.
 * - **Cancellation-safe:** `CancellationException` is always rethrown; transient failures are
 *   recorded in `retryAfter` backoff rather than retried in a tight loop.
 */
@Singleton
class ScrobblerController @Inject constructor(
    private val logger: Logger,
    @ApplicationScope private val appScope: CoroutineScope,
) {

    private val stateMutex = Mutex()

    private var activeIdentity: String? = null
    private var trackStartTimestamp: Long = 0L

    private var lastFmScrobbledIdentity: String? = null
    private var lastFmNowPlayingIdentity: String? = null
    private var lastFmScrobbleInFlight: String? = null
    private var lastFmNowPlayingInFlight: String? = null
    private var lastFmScrobbleRetryAfter: Long = 0L
    private var lastFmNowPlayingRetryAfter: Long = 0L

    private var libreFmScrobbledIdentity: String? = null
    private var libreFmNowPlayingIdentity: String? = null
    private var libreFmScrobbleInFlight: String? = null
    private var libreFmNowPlayingInFlight: String? = null
    private var libreFmScrobbleRetryAfter: Long = 0L
    private var libreFmNowPlayingRetryAfter: Long = 0L

    private var listenBrainzScrobbledIdentity: String? = null
    private var listenBrainzNowPlayingIdentity: String? = null
    private var listenBrainzScrobbleInFlight: String? = null
    private var listenBrainzNowPlayingInFlight: String? = null
    private var listenBrainzScrobbleRetryAfter: Long = 0L
    private var listenBrainzNowPlayingRetryAfter: Long = 0L
    private var listenBrainzMissingTokenLogged = false

    private val lastFmAuth = LastFmAuthState(
        name = TAG_LASTFM,
        client = LastFMandLibreFM,
        enabledPreference = Prefs.LASTFM_ENABLED,
        apiKeyPreference = Prefs.LASTFM_API_KEY,
        secretPreference = Prefs.LASTFM_SECRET,
        usernamePreference = Prefs.LASTFM_USERNAME,
        passwordPreference = Prefs.LASTFM_PASSWORD,
        sessionKeyPreference = Prefs.LASTFM_SESSION_KEY,
    )
    private val libreFmAuth = LastFmAuthState(
        name = TAG_LIBREFM,
        client = LibreFMandLibreFM,
        enabledPreference = Prefs.LIBREFM_ENABLED,
        apiKeyPreference = Prefs.LIBREFM_API_KEY,
        secretPreference = Prefs.LIBREFM_SECRET,
        usernamePreference = Prefs.LIBREFM_USERNAME,
        passwordPreference = Prefs.LIBREFM_PASSWORD,
        sessionKeyPreference = Prefs.LIBREFM_SESSION_KEY,
    )

    private data class LastFmAuthState(
        val name: String,
        val client: LastFMandLibreFMApiClient,
        val enabledPreference: String,
        val apiKeyPreference: String,
        val secretPreference: String,
        val usernamePreference: String,
        val passwordPreference: String,
        val sessionKeyPreference: String,
        var retryAfter: Long = 0L,
        var missingConfigLogged: Boolean = false,
        val mutex: Mutex = Mutex(),
    )

    /**
     * Called whenever the media state changes. [track] is `null` when playback stops or no
     * eligible media session remains, which clears the now-playing markers.
     *
     * State is updated synchronously under [stateMutex]; the three network dispatches are
     * launched independently so providers never block one another or share a socket.
     */
    fun onMediaState(track: ScrobbleTrack?) {
        appScope.launch {
            stateMutex.withLock {
                if (track == null) {
                    clearNowPlayingLocked()
                    activeIdentity = null
                    return@withLock
                }

                val identity = "${track.artist}\u001f${track.title}"
                val nowMs = System.currentTimeMillis()
                val nowSec = nowMs / 1_000L

                if (activeIdentity != identity) {
                    activeIdentity = identity
                    trackStartTimestamp = track.trackStartTimestamp
                    resetIdentityLocked()
                }

                val isPlaying = track.isPlaying
                val trackDuration = track.durationSec.seconds
                val elapsedDuration = if (isPlaying) {
                    (nowSec - trackStartTimestamp).coerceAtLeast(0L).seconds
                } else {
                    Duration.ZERO
                }
                val durationSec = track.durationSec
                val threshold = if (trackDuration > Duration.ZERO) {
                    minOf(trackDuration / 2, MAX_SCROBBLE_THRESHOLD)
                } else {
                    MAX_SCROBBLE_THRESHOLD
                }
                val eligibleToScrobble = isPlaying &&
                    (trackDuration == Duration.ZERO || trackDuration >= MIN_SCROBBLE_TRACK_DURATION) &&
                    elapsedDuration >= threshold

                dispatchNowPlayingLocked(
                    identity = identity,
                    isPlaying = isPlaying,
                    nowMs = nowMs,
                    track = track,
                    durationSec = durationSec,
                )
                dispatchScrobbleLocked(
                    identity = identity,
                    eligibleToScrobble = eligibleToScrobble,
                    nowMs = nowMs,
                    track = track,
                    durationSec = durationSec,
                )
            }
        }
    }

    private fun clearNowPlayingLocked() {
        lastFmNowPlayingIdentity = null
        libreFmNowPlayingIdentity = null
        listenBrainzNowPlayingIdentity = null
    }

    /** Resets all per-track dedup/backoff markers when a different track becomes active. */
    private fun resetIdentityLocked() {
        lastFmScrobbledIdentity = null
        libreFmScrobbledIdentity = null
        listenBrainzScrobbledIdentity = null
        lastFmNowPlayingIdentity = null
        libreFmNowPlayingIdentity = null
        listenBrainzNowPlayingIdentity = null
        lastFmScrobbleRetryAfter = 0L
        lastFmNowPlayingRetryAfter = 0L
        libreFmScrobbleRetryAfter = 0L
        libreFmNowPlayingRetryAfter = 0L
        listenBrainzScrobbleRetryAfter = 0L
        listenBrainzNowPlayingRetryAfter = 0L
    }

    private fun dispatchNowPlayingLocked(
        identity: String,
        isPlaying: Boolean,
        nowMs: Long,
        track: ScrobbleTrack,
        durationSec: Int,
    ) {
        if (!isPlaying) return

        val lastFmEnabled = Prefs[lastFmAuth.enabledPreference, false]
        if (lastFmEnabled && lastFmNowPlayingIdentity != identity &&
            lastFmNowPlayingInFlight != identity && nowMs >= lastFmNowPlayingRetryAfter
        ) {
            lastFmNowPlayingInFlight = identity
            lastFmNowPlayingIdentity = identity
            launchProvider {
                try {
                    if (ensureLastFmCompatibleSession(lastFmAuth)) {
                        val sent = withContext(Dispatchers.IO) {
                            lastFmAuth.client.updateNowPlaying(
                                track.artist, track.title, track.album, track.trackNumber,
                                durationSec.takeIf { it > 0 },
                            )
                        }
                        if (!sent) throw IllegalStateException("Last.fm did not accept the now-playing update")
                        logger.d(TAG_LASTFM, "Now-playing updated for ${track.artist} - ${track.title}")
                    } else {
                        stateMutex.withLock {
                            lastFmNowPlayingIdentity = null
                            lastFmNowPlayingRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e(TAG_LASTFM, "Now-playing update failed: ${e.message}")
                    val sessionRejected = invalidateSessionIfRejected(lastFmAuth, e)
                    stateMutex.withLock {
                        lastFmNowPlayingIdentity = null
                        lastFmNowPlayingRetryAfter =
                            if (sessionRejected) 0L else System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    }
                } finally {
                    stateMutex.withLock {
                        if (lastFmNowPlayingInFlight == identity) lastFmNowPlayingInFlight = null
                    }
                }
            }
        }

        val libreFmEnabled = Prefs[libreFmAuth.enabledPreference, false]
        if (libreFmEnabled && libreFmNowPlayingIdentity != identity &&
            libreFmNowPlayingInFlight != identity && nowMs >= libreFmNowPlayingRetryAfter
        ) {
            libreFmNowPlayingInFlight = identity
            libreFmNowPlayingIdentity = identity
            launchProvider {
                try {
                    if (ensureLastFmCompatibleSession(libreFmAuth)) {
                        val sent = withContext(Dispatchers.IO) {
                            libreFmAuth.client.updateNowPlaying(
                                track.artist, track.title, track.album, track.trackNumber,
                                durationSec.takeIf { it > 0 },
                            )
                        }
                        if (!sent) throw IllegalStateException("Libre.fm did not accept the now-playing update")
                        logger.d(TAG_LIBREFM, "Now-playing updated for ${track.artist} - ${track.title}")
                    } else {
                        stateMutex.withLock {
                            libreFmNowPlayingIdentity = null
                            libreFmNowPlayingRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e(TAG_LIBREFM, "Now-playing update failed: ${e.message}")
                    val sessionRejected = invalidateSessionIfRejected(libreFmAuth, e)
                    stateMutex.withLock {
                        libreFmNowPlayingIdentity = null
                        libreFmNowPlayingRetryAfter =
                            if (sessionRejected) 0L else System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    }
                } finally {
                    stateMutex.withLock {
                        if (libreFmNowPlayingInFlight == identity) libreFmNowPlayingInFlight = null
                    }
                }
            }
        }

        if (Prefs[Prefs.LISTENBRAINZ_ENABLED, false] && listenBrainzNowPlayingIdentity != identity &&
            listenBrainzNowPlayingInFlight != identity && nowMs >= listenBrainzNowPlayingRetryAfter
        ) {
            val userToken = Prefs[Prefs.LISTENBRAINZ_USER_TOKEN, ""]
            if (userToken.isBlank()) {
                if (!listenBrainzMissingTokenLogged) {
                    logger.w(TAG_LISTENBRAINZ, "Scrobbling is enabled, but the user token is missing")
                    listenBrainzMissingTokenLogged = true
                }
                listenBrainzNowPlayingIdentity = null
            } else {
                listenBrainzMissingTokenLogged = false
                ListenBrainz.init(userToken)
                listenBrainzNowPlayingInFlight = identity
                listenBrainzNowPlayingIdentity = identity
                launchProvider {
                    try {
                        val sent = withContext(Dispatchers.IO) {
                            ListenBrainz.updateNowPlaying(
                                track.artist, track.title, track.album, durationSec.takeIf { it > 0 },
                            )
                        }
                        if (!sent) throw IllegalStateException("ListenBrainz did not accept the now-playing update")
                        logger.d(TAG_LISTENBRAINZ, "Now-playing updated for ${track.artist} - ${track.title}")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.e(TAG_LISTENBRAINZ, "Now-playing update failed: ${e.message}")
                        stateMutex.withLock {
                            listenBrainzNowPlayingIdentity = null
                            listenBrainzNowPlayingRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                    } finally {
                        stateMutex.withLock {
                            if (listenBrainzNowPlayingInFlight == identity) listenBrainzNowPlayingInFlight = null
                        }
                    }
                }
            }
        }
    }

    private fun dispatchScrobbleLocked(
        identity: String,
        eligibleToScrobble: Boolean,
        nowMs: Long,
        track: ScrobbleTrack,
        durationSec: Int,
    ) {
        if (!eligibleToScrobble) return

        if (Prefs[lastFmAuth.enabledPreference, false] && lastFmScrobbledIdentity != identity &&
            lastFmScrobbleInFlight != identity && nowMs >= lastFmScrobbleRetryAfter
        ) {
            lastFmScrobbleInFlight = identity
            launchProvider {
                try {
                    if (!ensureLastFmCompatibleSession(lastFmAuth)) {
                        stateMutex.withLock {
                            lastFmScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                        return@launchProvider
                    }
                    val sent = withContext(Dispatchers.IO) {
                        lastFmAuth.client.scrobble(
                            artist = track.artist,
                            track = track.title,
                            timestamp = trackStartTimestamp,
                            album = track.album,
                            trackNumber = track.trackNumber,
                            duration = durationSec.takeIf { it > 0 },
                        )
                    }
                    if (sent) {
                        stateMutex.withLock { lastFmScrobbledIdentity = identity }
                        logger.d(TAG_LASTFM, "Scrobbled ${track.artist} - ${track.title}")
                    } else {
                        stateMutex.withLock {
                            lastFmScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                        logger.w(TAG_LASTFM, "Scrobble failed for ${track.artist} - ${track.title}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val sessionRejected = invalidateSessionIfRejected(lastFmAuth, e)
                    stateMutex.withLock {
                        lastFmScrobbleRetryAfter =
                            if (sessionRejected) 0L else System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    }
                    logger.e(TAG_LASTFM, "Scrobble failed: ${e.message}")
                } finally {
                    stateMutex.withLock {
                        if (lastFmScrobbleInFlight == identity) lastFmScrobbleInFlight = null
                    }
                }
            }
        }

        if (Prefs[libreFmAuth.enabledPreference, false] && libreFmScrobbledIdentity != identity &&
            libreFmScrobbleInFlight != identity && nowMs >= libreFmScrobbleRetryAfter
        ) {
            libreFmScrobbleInFlight = identity
            launchProvider {
                try {
                    if (!ensureLastFmCompatibleSession(libreFmAuth)) {
                        stateMutex.withLock {
                            libreFmScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                        return@launchProvider
                    }
                    val sent = withContext(Dispatchers.IO) {
                        libreFmAuth.client.scrobble(
                            artist = track.artist,
                            track = track.title,
                            timestamp = trackStartTimestamp,
                            album = track.album,
                            trackNumber = track.trackNumber,
                            duration = durationSec.takeIf { it > 0 },
                        )
                    }
                    if (sent) {
                        stateMutex.withLock { libreFmScrobbledIdentity = identity }
                        logger.d(TAG_LIBREFM, "Scrobbled ${track.artist} - ${track.title}")
                    } else {
                        stateMutex.withLock {
                            libreFmScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                        logger.w(TAG_LIBREFM, "Scrobble failed for ${track.artist} - ${track.title}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val sessionRejected = invalidateSessionIfRejected(libreFmAuth, e)
                    stateMutex.withLock {
                        libreFmScrobbleRetryAfter =
                            if (sessionRejected) 0L else System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    }
                    logger.e(TAG_LIBREFM, "Scrobble failed: ${e.message}")
                } finally {
                    stateMutex.withLock {
                        if (libreFmScrobbleInFlight == identity) libreFmScrobbleInFlight = null
                    }
                }
            }
        }

        if (Prefs[Prefs.LISTENBRAINZ_ENABLED, false] && listenBrainzScrobbledIdentity != identity &&
            listenBrainzScrobbleInFlight != identity && nowMs >= listenBrainzScrobbleRetryAfter
        ) {
            val userToken = Prefs[Prefs.LISTENBRAINZ_USER_TOKEN, ""]
            if (userToken.isBlank()) return
            ListenBrainz.init(userToken)
            listenBrainzScrobbleInFlight = identity
            launchProvider {
                try {
                    val sent = withContext(Dispatchers.IO) {
                        ListenBrainz.scrobble(
                            artist = track.artist,
                            track = track.title,
                            timestamp = trackStartTimestamp,
                            album = track.album,
                            duration = durationSec.takeIf { it > 0 },
                        )
                    }
                    if (sent) {
                        stateMutex.withLock { listenBrainzScrobbledIdentity = identity }
                        logger.d(TAG_LISTENBRAINZ, "Scrobbled ${track.artist} - ${track.title}")
                    } else {
                        stateMutex.withLock {
                            listenBrainzScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                        logger.w(TAG_LISTENBRAINZ, "Scrobble failed for ${track.artist} - ${track.title}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    stateMutex.withLock {
                        listenBrainzScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                    }
                    logger.e(TAG_LISTENBRAINZ, "Scrobble failed: ${e.message}")
                } finally {
                    stateMutex.withLock {
                        if (listenBrainzScrobbleInFlight == identity) listenBrainzScrobbleInFlight = null
                    }
                }
            }
        }
    }

    /** Launches one provider operation on the application scope (parallel across providers). */
    private inline fun launchProvider(crossinline block: suspend () -> Unit) {
        appScope.launch { block() }
    }

    private suspend fun ensureLastFmCompatibleSession(auth: LastFmAuthState): Boolean =
        auth.mutex.withLock {
            if (!Prefs[auth.enabledPreference, false]) return@withLock false

            val configuredKey = Prefs[auth.apiKeyPreference, ""]
            val configuredSecret = Prefs[auth.secretPreference, ""]
            val defaultKey = when (auth.name) {
                TAG_LASTFM -> DEFAULT_LASTFM_API_KEY
                TAG_LIBREFM -> DEFAULT_LIBREFM_API_KEY
                else -> ""
            }
            val defaultSecret = when (auth.name) {
                TAG_LASTFM -> DEFAULT_LASTFM_SECRET
                TAG_LIBREFM -> DEFAULT_LIBREFM_SECRET
                else -> ""
            }
            val apiKey = configuredKey.takeIf { it.isNotBlank() } ?: defaultKey
            val apiSecret = configuredSecret.takeIf { it.isNotBlank() } ?: defaultSecret
            if (apiKey.isBlank() || apiSecret.isBlank()) {
                auth.client.sessionKey = null
                if (!auth.missingConfigLogged) {
                    logger.w(auth.name, "Scrobbling is enabled, but API key or secret is not configured")
                    auth.missingConfigLogged = true
                }
                return@withLock false
            }

            auth.missingConfigLogged = false
            auth.client.init(apiKey, apiSecret)
            val savedSessionKey = Prefs[auth.sessionKeyPreference, ""]
            if (savedSessionKey.isNotBlank()) {
                auth.client.sessionKey = savedSessionKey
                return@withLock true
            }
            auth.client.sessionKey = null

            val now = System.currentTimeMillis()
            if (now < auth.retryAfter) return@withLock false

            val username = Prefs[auth.usernamePreference, ""]
            val password = Prefs[auth.passwordPreference, ""]
            if (username.isBlank() || password.isBlank()) {
                logger.w(auth.name, "Scrobbling is enabled, but username or password is missing")
                auth.retryAfter = now + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                return@withLock false
            }

            val session = try {
                withContext(Dispatchers.IO) {
                    auth.client.getMobileSession(username, password)
                }
            } catch (e: LastFmException) {
                logger.e(auth.name, "Authentication failed: ${e.message}")
                null
            }
            if (session == null) {
                logger.w(auth.name, "Could not obtain a scrobbling session; retrying in one minute")
                auth.retryAfter = now + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                return@withLock false
            }

            auth.client.sessionKey = session.key
            Prefs[auth.sessionKeyPreference] = session.key
            auth.retryAfter = 0L
            true
        }

    private suspend fun invalidateSessionIfRejected(auth: LastFmAuthState, error: Exception): Boolean {
        if ((error as? LastFmException)?.code != 9) return false
        auth.mutex.withLock {
            auth.client.sessionKey = null
            Prefs[auth.sessionKeyPreference] = ""
            auth.retryAfter = 0L
        }
        return true
    }
}
