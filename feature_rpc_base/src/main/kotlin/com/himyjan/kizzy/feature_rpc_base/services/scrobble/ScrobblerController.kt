package com.himyjan.kizzy.feature_rpc_base.services.scrobble

import com.himyjan.kizzy.data.di.ApplicationScope
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.feature_rpc_base.services.ScrobblerService
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LASTFM_API_KEY
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LASTFM_SECRET
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LIBREFM_API_KEY
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.DEFAULT_LIBREFM_SECRET
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFMandLibreFM
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFMandLibreFMApiClient
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LastFmException
import com.himyjan.kizzy.feature_rpc_base.services.lastfm.LibreFMandLibreFM
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.ListenBrainz
import com.himyjan.kizzy.feature_rpc_base.services.listenbrainz.ListenBrainzException
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.feature_rpc_base.services.koito.KoitoScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.koito.SubmitKoitoResult
import com.himyjan.kizzy.feature_rpc_base.services.maloja.MalojaScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.maloja.SubmitMalojaResult
import com.himyjan.kizzy.feature_rpc_base.services.pleroma.PleromaScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.pleroma.SubmitPleromaResult
import com.himyjan.kizzy.feature_rpc_base.services.rocksky.RockskyScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.rocksky.SubmitRockskyResult
import com.himyjan.kizzy.feature_rpc_base.services.teal.TealMbids
import com.himyjan.kizzy.feature_rpc_base.services.teal.TealScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.teal.TealSession
import com.himyjan.kizzy.feature_rpc_base.services.teal.SubmitTealResult
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val SCROBBLE_RETRY_BACKOFF: Duration = 60.seconds
// Now-playing state is ephemeral: retry quickly after a transient failure so a single
// dropped request cannot cost the user the whole song's "scrobbling now" state.
private val NOW_PLAYING_RETRY_BACKOFF: Duration = 10.seconds
private val UNSUPPORTED_INSTANCE_BACKOFF: Duration = 60.minutes
private val MIN_SCROBBLE_TRACK_DURATION: Duration = 30.seconds
private val MAX_SCROBBLE_THRESHOLD: Duration = 240.seconds

private const val TAG_LASTFM = "LastFM"
private const val TAG_LIBREFM = "LibreFM"
private const val TAG_LISTENBRAINZ = "ListenBrainz"
private const val TAG_TEALFM = "teal.fm"
private const val TAG_KOITO = "Koito"
private const val TAG_ROCKSKY = "Rocksky"
private const val TAG_MALOJA = "Maloja"
private const val TAG_PLEROMA = "Pleroma"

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
    private val tealScrobbleClient: TealScrobbleClient,
    private val koitoScrobbleClient: KoitoScrobbleClient,
    private val rockskyScrobbleClient: RockskyScrobbleClient,
    private val malojaScrobbleClient: MalojaScrobbleClient,
    private val pleromaScrobbleClient: PleromaScrobbleClient,
) {

    private val stateMutex = Mutex()

    /** Set by the notification Exit action; blocks all provider dispatch until re-enabled. */
    @Volatile
    private var stoppedByUser = false

    /** Dedicated scope for in-flight provider requests so Exit can cancel them immediately. */
    @Volatile
    private var providerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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

    // teal.fm (AT Protocol) state — identity is handle/DID/PDS, credentials are session JWTs.
    private var tealFmScrobbledIdentity: String? = null
    private var tealFmScrobbleInFlight: String? = null
    private var tealFmScrobbleRetryAfter: Long = 0L
    private var tealFmMissingConfigLogged = false
    private val tealFmMutex = Mutex()

    // Koito (ListenBrainz-compatible) state.
    private var koitoScrobbledIdentity: String? = null
    private var koitoNowPlayingIdentity: String? = null
    private var koitoScrobbleInFlight: String? = null
    private var koitoNowPlayingInFlight: String? = null
    private var koitoScrobbleRetryAfter: Long = 0L
    private var koitoNowPlayingRetryAfter: Long = 0L
    private var koitoMissingConfigLogged = false

    // Rocksky (AT Protocol) state.
    private var rockskyScrobbledIdentity: String? = null
    private var rockskyScrobbleInFlight: String? = null
    private var rockskyScrobbleRetryAfter: Long = 0L
    private var rockskyMissingConfigLogged = false
    private val rockskyMutex = Mutex()

    // Maloja (self-hosted) state.
    private var malojaScrobbledIdentity: String? = null
    private var malojaScrobbleInFlight: String? = null
    private var malojaScrobbleRetryAfter: Long = 0L
    private var malojaMissingConfigLogged = false

    // Pleroma (federated, experimental) state.
    private var pleromaScrobbledIdentity: String? = null
    private var pleromaScrobbleInFlight: String? = null
    private var pleromaScrobbleRetryAfter: Long = 0L
    private var pleromaMissingConfigLogged = false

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
    /**
     * Immediately stops all scrobbling: cancels in-flight provider requests and clears
     * dedup/now-playing state. Called by the scrobbler notification's Exit action.
     */
    fun stopAll() {
        stoppedByUser = true
        val oldScope = providerScope
        providerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        oldScope.cancel()
        appScope.launch {
            stateMutex.withLock {
                clearNowPlayingLocked()
                resetIdentityLocked()
                activeIdentity = null
            }
        }
    }

    fun onMediaState(track: ScrobbleTrack?) {
        // Exit disables all scrobbler prefs; also guard here so MediaRpcService and the
        // standalone scrobbler service can never dispatch a late scrobble after Exit.
        if (stoppedByUser && !ScrobblerService.anyScrobblerEnabled()) return
        stoppedByUser = false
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
        koitoNowPlayingIdentity = null
    }

    /** Resets all per-track dedup/backoff markers when a different track becomes active. */
    private fun resetIdentityLocked() {
        lastFmScrobbledIdentity = null
        libreFmScrobbledIdentity = null
        listenBrainzScrobbledIdentity = null
        lastFmNowPlayingIdentity = null
        libreFmNowPlayingIdentity = null
        listenBrainzNowPlayingIdentity = null
        tealFmScrobbledIdentity = null
        koitoScrobbledIdentity = null
        koitoNowPlayingIdentity = null
        rockskyScrobbledIdentity = null
        malojaScrobbledIdentity = null
        pleromaScrobbledIdentity = null
        lastFmScrobbleRetryAfter = 0L
        lastFmNowPlayingRetryAfter = 0L
        libreFmScrobbleRetryAfter = 0L
        libreFmNowPlayingRetryAfter = 0L
        listenBrainzScrobbleRetryAfter = 0L
        listenBrainzNowPlayingRetryAfter = 0L
        tealFmScrobbleRetryAfter = 0L
        koitoScrobbleRetryAfter = 0L
        koitoNowPlayingRetryAfter = 0L
        rockskyScrobbleRetryAfter = 0L
        malojaScrobbleRetryAfter = 0L
        // Keep an instance-unsupported cooldown across track changes so a Pleroma instance
        // without the scrobble endpoint is not probed on every song.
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
                            lastFmNowPlayingRetryAfter = System.currentTimeMillis() + NOW_PLAYING_RETRY_BACKOFF.inWholeMilliseconds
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
                            if (sessionRejected) 0L else retryAfterMs(e, NOW_PLAYING_RETRY_BACKOFF)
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
                            libreFmNowPlayingRetryAfter = System.currentTimeMillis() + NOW_PLAYING_RETRY_BACKOFF.inWholeMilliseconds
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
                            if (sessionRejected) 0L else retryAfterMs(e, NOW_PLAYING_RETRY_BACKOFF)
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
                            listenBrainzNowPlayingRetryAfter = retryAfterMs(e, NOW_PLAYING_RETRY_BACKOFF)
                        }
                    } finally {
                        stateMutex.withLock {
                            if (listenBrainzNowPlayingInFlight == identity) listenBrainzNowPlayingInFlight = null
                        }
                    }
                }
            }
        }

        // teal.fm, Rocksky, Maloja and Pleroma have no "playing_now" endpoint: their
        // scrobble APIs write a completed play, so they are dispatched only from
        // dispatchScrobbleLocked once the listener threshold is reached. Sending them
        // here would create premature or duplicate scrobbles for every track.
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
                            if (sessionRejected) 0L else retryAfterMs(e, SCROBBLE_RETRY_BACKOFF)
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
                            if (sessionRejected) 0L else retryAfterMs(e, SCROBBLE_RETRY_BACKOFF)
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
                        listenBrainzScrobbleRetryAfter = retryAfterMs(e, SCROBBLE_RETRY_BACKOFF)
                    }
                    logger.e(TAG_LISTENBRAINZ, "Scrobble failed: ${e.message}")
                } finally {
                    stateMutex.withLock {
                        if (listenBrainzScrobbleInFlight == identity) listenBrainzScrobbleInFlight = null
                    }
                }
            }
        }

        if (Prefs[Prefs.TEALFM_ENABLED, false] && tealFmScrobbledIdentity != identity &&
            tealFmScrobbleInFlight != identity && nowMs >= tealFmScrobbleRetryAfter
        ) {
            val tealSession = resolveTealSessionLocked()
            if (tealSession == null) {
                if (!tealFmMissingConfigLogged) {
                    logger.w(TAG_TEALFM, "teal.fm scrobbling is enabled, but no session is configured")
                    tealFmMissingConfigLogged = true
                }
                tealFmScrobbledIdentity = null
            } else {
                tealFmMissingConfigLogged = false
                tealFmScrobbleInFlight = identity
                launchProvider {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            tealScrobbleClient.submitPlay(
                                session = tealSession,
                                artist = track.artist,
                                track = track.title,
                                album = track.album,
                                durationMs = durationSec.takeIf { it > 0 }?.toLong(),
                                // ScrobbleTrack.start is epoch seconds; AT Protocol ISO-8601
                                // playedTime and TID generation require epoch milliseconds.
                                timestampMs = trackStartTimestamp * 1_000L,
                                appId = null,
                                onSessionRefreshed = { refreshed ->
                                    Prefs[Prefs.TEALFM_SESSION_TOKEN] = refreshed.accessJwt
                                    Prefs[Prefs.TEALFM_REFRESH_TOKEN] = refreshed.refreshJwt
                                },
                            )
                        }
                        when (result) {
                            is SubmitTealResult.Success -> {
                                stateMutex.withLock { tealFmScrobbledIdentity = identity }
                                logger.d(TAG_TEALFM, "Scrobbled to teal.fm: ${track.artist} - ${track.title}")
                            }
                            is SubmitTealResult.SessionExpired -> {
                                logger.w(TAG_TEALFM, "teal.fm session expired: ${result.message}")
                                clearTealSessionLocked()
                            }
                            is SubmitTealResult.RateLimited -> {
                                logger.w(TAG_TEALFM, "teal.fm rate-limited, retry after ${result.retryAfterSeconds}s")
                            }
                            is SubmitTealResult.Error -> {
                                logger.e(TAG_TEALFM, "teal.fm scrobble failed: ${result.message}")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.e(TAG_TEALFM, "teal.fm scrobble failed: ${e.message}")
                        stateMutex.withLock {
                            tealFmScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                    } finally {
                        stateMutex.withLock {
                            if (tealFmScrobbleInFlight == identity) tealFmScrobbleInFlight = null
                        }
                    }
                }
            }
        }

        // ── Koito scrobble ────────────────────────────────────────────────
        if (Prefs[Prefs.KOITO_ENABLED, false] && koitoScrobbledIdentity != identity &&
            koitoScrobbleInFlight != identity && nowMs >= koitoScrobbleRetryAfter
        ) {
            val koitoClient = resolveKoitoSessionLocked() ?: run {
                if (!koitoMissingConfigLogged) {
                    logger.w(TAG_KOITO, "Koito scrobbling is enabled, but base URL or API key is not configured")
                    koitoMissingConfigLogged = true
                }
                koitoScrobbledIdentity = null
                null
            }
            if (koitoClient != null) {
                koitoMissingConfigLogged = false
                koitoScrobbleInFlight = identity
                launchProvider {
                    try {
                        val result: SubmitKoitoResult = withContext(Dispatchers.IO) {
                            koitoClient.scrobbleSingle(
                                baseUrl = Prefs[Prefs.KOITO_BASE_URL, ""].trim(),
                                apiKey = Prefs[Prefs.KOITO_API_KEY, ""].trim(),
                                artist = track.artist,
                                track = track.title,
                                timestamp = trackStartTimestamp,
                                album = track.album,
                                durationMs = durationSec.takeIf { it > 0 }?.toLong(),
                            )
                        }
                        when (result) {
                            is SubmitKoitoResult.Success -> {
                                stateMutex.withLock { koitoScrobbledIdentity = identity }
                                logger.d(TAG_KOITO, "Scrobbled to Koito: ${track.artist} - ${track.title}")
                            }
                            is SubmitKoitoResult.AuthFailure -> {
                                logger.w(TAG_KOITO, "Koito auth failure: ${result.message}")
                                clearKoitoSessionLocked()
                            }
                            is SubmitKoitoResult.RateLimited -> {
                                logger.w(TAG_KOITO, "Koito rate-limited, retry after ${result.retryAfterSeconds}s")
                            }
                            is SubmitKoitoResult.Error -> {
                                logger.e(TAG_KOITO, "Koito scrobble failed: ${result.message}")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.e(TAG_KOITO, "Koito scrobble failed: ${e.message}")
                        stateMutex.withLock {
                            koitoScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                    } finally {
                        stateMutex.withLock {
                            if (koitoScrobbleInFlight == identity) koitoScrobbleInFlight = null
                        }
                    }
                }
            }
        }

        // ── Rocksky scrobble ──────────────────────────────────────────────
        if (Prefs[Prefs.ROCKSKY_ENABLED, false] && rockskyScrobbledIdentity != identity &&
            rockskyScrobbleInFlight != identity && nowMs >= rockskyScrobbleRetryAfter
        ) {
            val rockskySession = resolveRockskySessionLocked() ?: run {
                if (!rockskyMissingConfigLogged) {
                    logger.w(TAG_ROCKSKY, "Rocksky scrobbling is enabled, but session is not configured")
                    rockskyMissingConfigLogged = true
                }
                rockskyScrobbledIdentity = null
                null
            }
            if (rockskySession != null) {
                rockskyMissingConfigLogged = false
                rockskyScrobbleInFlight = identity
                launchProvider {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            rockskyScrobbleClient.scrobble(
                                session = rockskySession,
                                artist = track.artist,
                                track = track.title,
                                album = track.album,
                                durationMs = durationSec.takeIf { it > 0 }?.toLong(),
                                // ScrobbleTrack.start is epoch seconds; Rocksky's createdAt
                                // and TID record key require epoch milliseconds.
                                timestampMs = trackStartTimestamp * 1_000L,
                                appId = null,
                                onSessionRefreshed = { refreshed ->
                                    Prefs[Prefs.ROCKSKY_SESSION_TOKEN] = refreshed.accessJwt
                                    Prefs[Prefs.ROCKSKY_REFRESH_TOKEN] = refreshed.refreshJwt
                                },
                            )
                        }
                        when (result) {
                            is SubmitRockskyResult.Success -> {
                                stateMutex.withLock { rockskyScrobbledIdentity = identity }
                                logger.d(TAG_ROCKSKY, "Scrobbled to Rocksky: ${track.artist} - ${track.title}")
                            }
                            is SubmitRockskyResult.SessionExpired -> {
                                logger.w(TAG_ROCKSKY, "Rocksky session expired: ${result.message}")
                                clearRockskySessionLocked()
                            }
                            is SubmitRockskyResult.RateLimited -> {
                                logger.w(TAG_ROCKSKY, "Rocksky rate-limited, retry after ${result.retryAfterSeconds}s")
                            }
                            is SubmitRockskyResult.Error -> {
                                logger.e(TAG_ROCKSKY, "Rocksky scrobble failed: ${result.message}")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.e(TAG_ROCKSKY, "Rocksky scrobble failed: ${e.message}")
                        stateMutex.withLock {
                            rockskyScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                    } finally {
                        stateMutex.withLock {
                            if (rockskyScrobbleInFlight == identity) rockskyScrobbleInFlight = null
                        }
                    }
                }
            }
        }

        // ── Maloja scrobble ───────────────────────────────────────────────
        if (Prefs[Prefs.MALOJA_ENABLED, false] && malojaScrobbledIdentity != identity &&
            malojaScrobbleInFlight != identity && nowMs >= malojaScrobbleRetryAfter
        ) {
            val malojaClient = resolveMalojaSessionLocked() ?: run {
                if (!malojaMissingConfigLogged) {
                    logger.w(TAG_MALOJA, "Maloja scrobbling is enabled, but base URL or API key is not configured")
                    malojaMissingConfigLogged = true
                }
                malojaScrobbledIdentity = null
                null
            }
            if (malojaClient != null) {
                malojaMissingConfigLogged = false
                malojaScrobbleInFlight = identity
                launchProvider {
                    try {
                        val result: SubmitMalojaResult = withContext(Dispatchers.IO) {
                            malojaClient.scrobble(
                                baseUrl = Prefs[Prefs.MALOJA_BASE_URL, ""].trim(),
                                apiKey = Prefs[Prefs.MALOJA_API_KEY, ""].trim(),
                                artist = track.artist,
                                track = track.title,
                                timestamp = trackStartTimestamp,
                                album = track.album,
                                durationMs = durationSec.takeIf { it > 0 }?.toLong(),
                            )
                        }
                        when (result) {
                            is SubmitMalojaResult.Success -> {
                                stateMutex.withLock { malojaScrobbledIdentity = identity }
                                logger.d(TAG_MALOJA, "Scrobbled to Maloja: ${track.artist} - ${track.title}")
                            }
                            is SubmitMalojaResult.AuthFailure -> {
                                logger.w(TAG_MALOJA, "Maloja auth failure: ${result.message}")
                                clearMalojaSessionLocked()
                            }
                            is SubmitMalojaResult.RateLimited -> {
                                logger.w(TAG_MALOJA, "Maloja rate-limited, retry after ${result.retryAfterSeconds}s")
                            }
                            is SubmitMalojaResult.Error -> {
                                logger.e(TAG_MALOJA, "Maloja scrobble failed: ${result.message}")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.e(TAG_MALOJA, "Maloja scrobble failed: ${e.message}")
                        stateMutex.withLock {
                            malojaScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                    } finally {
                        stateMutex.withLock {
                            if (malojaScrobbleInFlight == identity) malojaScrobbleInFlight = null
                        }
                    }
                }
            }
        }

        // ── Pleroma scrobble ──────────────────────────────────────────────
        if (Prefs[Prefs.PLEROMA_ENABLED, false] && pleromaScrobbledIdentity != identity &&
            pleromaScrobbleInFlight != identity && nowMs >= pleromaScrobbleRetryAfter
        ) {
            val pleromaClient = resolvePleromaSessionLocked() ?: run {
                if (!pleromaMissingConfigLogged) {
                    logger.w(TAG_PLEROMA, "Pleroma scrobbling is enabled, but base URL or OAuth token is not configured")
                    pleromaMissingConfigLogged = true
                }
                pleromaScrobbledIdentity = null
                null
            }
            if (pleromaClient != null) {
                pleromaMissingConfigLogged = false
                pleromaScrobbleInFlight = identity
                launchProvider {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            pleromaScrobbleClient.scrobble(
                                baseUrl = Prefs[Prefs.PLEROMA_BASE_URL, ""].trim(),
                                oauthToken = Prefs[Prefs.PLEROMA_OAUTH_TOKEN, ""].trim(),
                                artist = track.artist,
                                track = track.title,
                                timestamp = trackStartTimestamp,
                                album = track.album,
                                durationMs = durationSec.takeIf { it > 0 }?.toLong(),
                            )
                        }
                        when (result) {
                            is SubmitPleromaResult.Success -> {
                                stateMutex.withLock { pleromaScrobbledIdentity = identity }
                                logger.d(TAG_PLEROMA, "Scrobbled to Pleroma: ${track.artist} - ${track.title}")
                            }
                            is SubmitPleromaResult.AuthFailure -> {
                                logger.w(TAG_PLEROMA, "Pleroma auth failure: ${result.message}")
                                clearPleromaSessionLocked()
                            }
                            is SubmitPleromaResult.InstanceUnsupported -> {
                                logger.w(TAG_PLEROMA, "Pleroma scrobble not supported: ${result.message}")
                                // The OAuth token is still valid; the instance simply lacks
                                // the endpoint. Back off instead of deleting the user's token.
                                stateMutex.withLock {
                                    pleromaScrobbleRetryAfter =
                                        System.currentTimeMillis() + UNSUPPORTED_INSTANCE_BACKOFF.inWholeMilliseconds
                                }
                            }
                            is SubmitPleromaResult.RateLimited -> {
                                logger.w(TAG_PLEROMA, "Pleroma rate-limited, retry after ${result.retryAfterSeconds}s")
                            }
                            is SubmitPleromaResult.Error -> {
                                logger.e(TAG_PLEROMA, "Pleroma scrobble failed: ${result.message}")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.e(TAG_PLEROMA, "Pleroma scrobble failed: ${e.message}")
                        stateMutex.withLock {
                            pleromaScrobbleRetryAfter = System.currentTimeMillis() + SCROBBLE_RETRY_BACKOFF.inWholeMilliseconds
                        }
                    } finally {
                        stateMutex.withLock {
                            if (pleromaScrobbleInFlight == identity) pleromaScrobbleInFlight = null
                        }
                    }
                }
            }
        }
    }

    /** Honors a server-provided Retry-After before falling back to [defaultBackoff]. */
    private fun retryAfterMs(error: Exception, defaultBackoff: Duration): Long {
        val retryAfterSeconds = (error as? LastFmException)?.retryAfterSeconds
            ?: (error as? ListenBrainzException)?.retryAfterSeconds
        return System.currentTimeMillis() +
            (retryAfterSeconds?.times(1_000L) ?: defaultBackoff.inWholeMilliseconds)
    }

    /** Launches one provider operation on the application scope (parallel across providers). */
    private inline fun launchProvider(crossinline block: suspend () -> Unit) {
        providerScope.launch { block() }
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

    /**
     * Reconstructs a [TealSession] from persisted prefs (handle, DID, PDS URL, session token).
     * Returns null if any required credential is missing.
     */
    private fun resolveTealSessionLocked(): TealSession? {
        val handle = Prefs[Prefs.TEALFM_HANDLE, ""].trim()
        val did = Prefs[Prefs.TEALFM_DID, ""].trim()
        val pdsUrl = Prefs[Prefs.TEALFM_PDS_URL, ""].trim()
        val accessToken = Prefs[Prefs.TEALFM_SESSION_TOKEN, ""].trim()
        val refreshToken = Prefs[Prefs.TEALFM_REFRESH_TOKEN, ""].trim()
        if (handle.isBlank() || did.isBlank() || pdsUrl.isBlank() || accessToken.isBlank()) {
            return null
        }
        return TealSession(
            did = did,
            handle = handle,
            pds = pdsUrl,
            accessJwt = accessToken,
            refreshJwt = refreshToken,
        )
    }

    /** Clears the persisted teal.fm session token (caller must also clear handle/DID/PDS on logout). */
    private fun clearTealSessionLocked() {
        Prefs[Prefs.TEALFM_SESSION_TOKEN] = ""
    }

    // ── Koito session resolution ──────────────────────────────────────────

    private fun resolveKoitoSessionLocked(): KoitoScrobbleClient? {
        val baseUrl = Prefs[Prefs.KOITO_BASE_URL, ""].trim()
        val apiKey = Prefs[Prefs.KOITO_API_KEY, ""].trim()
        if (baseUrl.isBlank() || apiKey.isBlank()) {
            return null
        }
        return koitoScrobbleClient
    }

    private fun clearKoitoSessionLocked() {
        Prefs[Prefs.KOITO_API_KEY] = ""
    }

    // ── Rocksky session resolution ────────────────────────────────────────

    private fun resolveRockskySessionLocked(): TealSession? {
        val handle = Prefs[Prefs.ROCKSKY_HANDLE, ""].trim()
        val did = Prefs[Prefs.ROCKSKY_DID, ""].trim()
        val pdsUrl = Prefs[Prefs.ROCKSKY_PDS_URL, ""].trim()
        val accessToken = Prefs[Prefs.ROCKSKY_SESSION_TOKEN, ""].trim()
        val refreshToken = Prefs[Prefs.ROCKSKY_REFRESH_TOKEN, ""].trim()
        if (handle.isBlank() || did.isBlank() || pdsUrl.isBlank() || accessToken.isBlank()) {
            return null
        }
        return TealSession(
            did = did,
            handle = handle,
            pds = pdsUrl,
            accessJwt = accessToken,
            refreshJwt = refreshToken,
        )
    }

    private fun clearRockskySessionLocked() {
        Prefs[Prefs.ROCKSKY_SESSION_TOKEN] = ""
    }

    // ── Maloja session resolution ─────────────────────────────────────────

    private fun resolveMalojaSessionLocked(): MalojaScrobbleClient? {
        val baseUrl = Prefs[Prefs.MALOJA_BASE_URL, ""].trim()
        val apiKey = Prefs[Prefs.MALOJA_API_KEY, ""].trim()
        if (baseUrl.isBlank() || apiKey.isBlank()) {
            return null
        }
        return malojaScrobbleClient
    }

    private fun clearMalojaSessionLocked() {
        Prefs[Prefs.MALOJA_API_KEY] = ""
    }

    // ── Pleroma session resolution ────────────────────────────────────────

    private fun resolvePleromaSessionLocked(): PleromaScrobbleClient? {
        val baseUrl = Prefs[Prefs.PLEROMA_BASE_URL, ""].trim()
        val oauthToken = Prefs[Prefs.PLEROMA_OAUTH_TOKEN, ""].trim()
        if (baseUrl.isBlank() || oauthToken.isBlank()) {
            return null
        }
        return pleromaScrobbleClient
    }

    private fun clearPleromaSessionLocked() {
        Prefs[Prefs.PLEROMA_OAUTH_TOKEN] = ""
    }
}
