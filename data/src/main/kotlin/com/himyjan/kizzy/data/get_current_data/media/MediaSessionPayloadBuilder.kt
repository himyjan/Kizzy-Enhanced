package com.himyjan.kizzy.data.get_current_data.media

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.CommonRpc
import com.himyjan.kizzy.data.rpc.MediaServiceResolver
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.data.rpc.YouTubeResolver
import com.himyjan.kizzy.data.utils.toRpcImage
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.preference.Prefs
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Builds [ResolvedSession] payloads ([CommonRpc] and [RichMediaMetadata]) from active
 * Android [MediaController] sessions.
 *
 * Cover art policy:
 * - Forward public `http(s)://` URLs directly without uploading binary art.
 * - For YouTube / YouTube Music / Morphe sessions lacking an explicit metadata artwork URL,
 *   use the resolved video ID's public `https://i.ytimg.com/vi/<id>/maxresdefault.jpg` thumbnail.
 */
class MediaSessionPayloadBuilder @Inject constructor(
    private val metadataResolver: MetadataResolver,
    // Qualified nullable listener ComponentName avoids duplicate bindings with ServiceComponent.
    @com.himyjan.kizzy.data.di.MediaListenerComponent private val componentName: ComponentName? = null,
    @ApplicationContext private val context: Context,
    private val logger: Logger,
) {

    object Assets {
        private const val MEDIA_ASSETS_APP_ID = "962990036020756480"
        const val PLAY = "app-assets/$MEDIA_ASSETS_APP_ID/1300361266212241430.png"
        const val PAUSE = "app-assets/$MEDIA_ASSETS_APP_ID/1300361619490209802.png"
        const val STOP = "app-assets/$MEDIA_ASSETS_APP_ID/1300361702621188160.png"
    }

    data class ResolvedSession(
        val commonRpc: CommonRpc,
        val richMetadata: RichMediaMetadata,
    )

    /**
     * Stable channel/video identity for one playing track. YouTube channel and avatar lookups
     * use bounded, racing network queries; without locking the first complete result, the small
     * icon flips between the artist's own channel avatar and an unrelated uploader avatar on
     * later ticks. Only entries with both a channel direct link and an avatar are cached so a
     * transient track-link fallback can never freeze the wrong icon for a whole song.
     */
    private data class StableTrackIdentity(
        val resolvedVideoId: String?,
        val mediaUrl: String?,
        val artistUrl: String,
        val channelAvatarUrl: String,
        val createdAtMs: Long,
    )

    companion object {
        private const val IDENTITY_CACHE_TTL_MS = 30L * 60L * 1_000L
        private const val IDENTITY_CACHE_MAX_ENTRIES = 48
        private val stableIdentityCache = LinkedHashMap<String, StableTrackIdentity>()
        /** Deduplicates repeated VERBOSE cover-art logs for the same (pkg, title, url). */
        private val lastLoggedCoverUrl = java.util.concurrent.ConcurrentHashMap<String, String>()
    }

    /** Maps a [PlaybackState] code to its corresponding Discord asset image. */
    fun playbackStateIcon(playbackState: Int?): RpcImage = when (playbackState) {
        PlaybackState.STATE_PLAYING -> RpcImage.DiscordImage(Assets.PLAY)
        PlaybackState.STATE_PAUSED -> RpcImage.DiscordImage(Assets.PAUSE)
        PlaybackState.STATE_STOPPED -> RpcImage.DiscordImage(Assets.STOP)
        else -> RpcImage.DiscordImage(Assets.PAUSE)
    }

    /** Returns `true` when playback is actively advancing or preparing to advance. */
    fun isPlaybackActive(state: Int?): Boolean =
        state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_CONNECTING

    /**
     * Queries active media sessions on [Dispatchers.IO], prioritizes active playback states,
     * filters by enabled RPC preferences, and builds a [ResolvedSession] for the top match.
     */
    suspend fun resolveTopSession(
        instanceId: String?,
        allowExperimentalApps: Boolean,
    ): ResolvedSession? = withContext(Dispatchers.IO) {
        val mediaSessionManager =
            context.getSystemService(Service.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                ?: return@withContext null

        val sessions: List<MediaController> = try {
            mediaSessionManager.getActiveSessions(componentName)
        } catch (_: SecurityException) {
            // Expected on restricted Android builds when notification listener access is missing/revoked.
            logger.w(
                "MediaRPC",
                "MEDIA_CONTENT_CONTROL permission is signatureOrSystem on API 34+; " +
                    "regular third-party apps cannot hold it. Failing gracefully.",
            )
            emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w("MediaRPC", "Failed to query active media sessions", e)
            emptyList()
        }

        // Prefer actively playing/buffering/connecting sessions over paused or idle sessions.
        val sortedSessions = sessions.sortedByDescending { isPlaybackActive(it.playbackState?.state) }
        val skipped = mutableListOf<String>()

        for (controller in sortedSessions) {
            val pkg = controller.packageName.orEmpty().trim()
            if (pkg.isEmpty()) continue

            val enabled = if (allowExperimentalApps) {
                Prefs.isExperimentalAppEnabled(pkg, instanceId) || Prefs.isMediaAppEnabled(pkg, instanceId)
            } else {
                Prefs.isMediaAppEnabled(pkg, instanceId)
            }
            if (!enabled) {
                logger.d("MediaRPC", "Skipping session $pkg: app not enabled for media RPC")
                skipped += "$pkg (app not enabled)"
                continue
            }

            val metadata = controller.metadata
            if (metadata == null) {
                logger.d("MediaRPC", "Skipping session $pkg: no metadata object")
                skipped += "$pkg (no metadata)"
                continue
            }

            // Read title via MediaMetadataReader so non-string values never throw ClassCastException.
            val title = MediaMetadataReader.safeText(metadata, MediaMetadata.METADATA_KEY_TITLE)
            if (title == null) {
                logger.d("MediaRPC", "Skipping session $pkg: no title metadata")
                skipped += "$pkg (no title)"
                continue
            }

            return@withContext buildSessionPayload(
                controller = controller,
                metadata = metadata,
                pkg = pkg,
                title = title,
                instanceId = instanceId,
            )
        }

        logger.i("MediaRPC", "No media presence built. Sessions seen: ${skipped.joinToString(", ")}")
        null
    }

    private suspend fun buildSessionPayload(
        controller: MediaController,
        metadata: MediaMetadata,
        pkg: String,
        title: String,
        instanceId: String?,
    ): ResolvedSession {
        val appName = resolveAppName(pkg)
        val author = metadataResolver.formatArtists(metadata)
        val album = metadataResolver.getAlbum(metadata)
        val audioChannels = metadataResolver.getAudioChannels(metadata)
        val identityKey = "${pkg.lowercase()}|${title.lowercase()}|${author.lowercase()}"
        val cachedIdentity = synchronized(stableIdentityCache) {
            stableIdentityCache[identityKey]
                ?.takeIf { System.currentTimeMillis() - it.createdAtMs <= IDENTITY_CACHE_TTL_MS }
        }

        val artistEnabled = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_ARTIST_NAME, instanceId), true]
        val albumEnabled = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_ALBUM_NAME, instanceId), true]
        val showSongAsTitle = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_SHOW_SONG_AS_TITLE, instanceId), true]
        val showCoverArt = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_SHOW_COVER_ART, instanceId), true]

        val stateLine = buildList {
            if (artistEnabled) author.takeIf { it.isNotBlank() }?.let { add(it) }
            audioChannels?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.joinToString(" · ").takeIf { it.isNotEmpty() }

        val rpcName = if (showSongAsTitle) title else appName
        val playbackStateObj = controller.playbackState
        val playbackState = playbackStateObj?.state
        val position = playbackStateObj?.position?.coerceAtLeast(0L) ?: 0L

        // Clamp negative/invalid duration values so timestamp math stays bounded.
        // Some players (Edge, browsers, cast clients) publish duration as a String
        // instead of Long; MediaMetadataReader handles both so the timeline is not
        // silently dropped when getLong() throws ClassCastException.
        val duration = (MediaMetadataReader.readDurationMs(metadata) ?: 0L).coerceAtLeast(0L)

        val elapsedOffset: Duration? = computeElapsedOffset(
            playbackState = playbackState,
            positionMs = position,
            durationMs = duration,
            lastPositionUpdateTimeMs = playbackStateObj?.lastPositionUpdateTime ?: 0L,
            playbackSpeed = playbackStateObj?.playbackSpeed ?: 1f,
        )
        val remainingOffset: Duration? = if (duration > 0L && elapsedOffset != null && isPlaybackActive(playbackState)) {
            (duration.milliseconds - elapsedOffset).coerceAtLeast(Duration.ZERO)
        } else {
            null
        }

        // YouTube Music publishes the album name but neither the album link nor the video id.
        // Resolve the album playlist + per-track ids from YT Music's own browse response.
        val isYouTubeMusicPkg = MediaServiceResolver.isYouTube(pkg) &&
            (pkg.lowercase().contains("music") || pkg.lowercase().contains("ymusic"))
        // Run the two independent network lookups concurrently and cap each so a slow
        // album/artist call cannot delay the song-change presence update.
        val (rawArtistUrl, ytmAlbum) = coroutineScope {
            val artistDeferred = async {
                cachedIdentity?.artistUrl ?: withTimeoutOrNull(1_500L) {
                    metadataResolver.getArtistUrl(metadata, pkg)
                }
            }
            val albumDeferred = async {
                if (isYouTubeMusicPkg && !album.isNullOrBlank()) {
                    val resolved = withTimeoutOrNull(1_500L) {
                        metadataResolver.resolveYouTubeAlbum(author, album)
                    }
                    // Timeout on a cold cache: warm it so the next presence tick is exact
                    // without ever delaying this song-change update.
                    if (resolved == null) metadataResolver.warmYouTubeAlbum(author, album)
                    resolved
                } else {
                    null
                }
            }
            artistDeferred.await() to albumDeferred.await()
        }

        // Resolve YouTube video metadata once per session build so watch URL, ID, and thumbnail are shared.
        // Allow browser sessions (such as Edge) to resolve YouTube video metadata for cover art.
        val resolvedYouTubeVideo = if (cachedIdentity != null) {
            null // Stable identity already resolved for this track; avoid re-running volatile searches.
        } else if (MediaServiceResolver.isYouTube(pkg) || MediaServiceResolver.isBrowser(pkg)) {
            withTimeoutOrNull(2_000L) {
                metadataResolver.resolveYouTubeVideo(
                    metadata,
                    listOfNotNull(rawArtistUrl),
                    // YouTube Music apps must search YouTube Music so the album/track upload wins.
                    preferYouTubeMusic = isYouTubeMusicPkg,
                )
            }
        } else {
            null
        }
        // Auto-generated "Artist - Topic" uploaders belong to labels, not the credited
        // artist. Never use them as the channel/artist click link or small-icon source;
        // let the artist-channel lookup supply the real @handle / channel link instead.
        val artistUrl = rawArtistUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolvedYouTubeVideo?.channelUrl?.trim()?.takeIf {
                it.isNotEmpty() && resolvedYouTubeVideo?.isTopicChannel != true
            }
        // YouTube Music does not publish the video id in MediaMetadata; the active queue
        // item's mediaId is the exact track, which avoids wrong title-search matches.
        val queueVideoId = if (MediaServiceResolver.isYouTube(pkg)) {
            youTubeVideoIdFromQueue(controller, title)
        } else {
            null
        }
        val albumTrackVideoId = ytmAlbum?.trackIdsByTitle?.get(normalizeTrackTitle(title))
        val resolvedVideoId = queueVideoId
            ?: albumTrackVideoId
            ?: resolvedYouTubeVideo?.let { YouTubeResolver.extractVideoId(it.watchUrl) }
            ?: cachedIdentity?.resolvedVideoId

        val appIcon = RpcImage.ApplicationIcon(pkg, context)

        // Use one default for both scoped and unscoped reads; the UI shows this toggle
        // as OFF by default, so a TRUE fallback here silently disagreed with the switch.
        val showChannelIcon = if (instanceId != null) {
            Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_SHOW_CHANNEL_ICON, instanceId), false]
        } else {
            Prefs[Prefs.MEDIA_RPC_SHOW_CHANNEL_ICON, false]
        }
        val showAppIconSmall = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_APP_ICON, instanceId), false]
        val showPlaybackIconSmall = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_SHOW_PLAYBACK_STATE, instanceId), false]

        // The active YT Music queue item is authoritative; title search can match a
        // different song ("Liar" by another artist) even when an exact track is playing.
        // For the YouTube app, the ID resolved from this session (queue / album track /
        // video metadata) is authoritative. Prefer it over a separate title-based track
        // lookup that can return a different upload (e.g. a label's "Artist - Topic"
        // video), which would desync the track link, cover art, and channel avatar.
        val mediaUrlForExtras = cachedIdentity?.mediaUrl ?: when {
            MediaServiceResolver.isYouTube(pkg) && resolvedVideoId != null ->
                "https://youtu.be/$resolvedVideoId"
            else -> queueVideoId?.let { "https://youtu.be/$it" }
                ?: albumTrackVideoId?.let { "https://youtu.be/$it" }
                ?: metadataResolver.getTrackUrl(metadata, pkg)
                ?: metadataResolver.getDirectMediaUrl(metadata, pkg)
                ?: resolvedYouTubeVideo?.watchUrl
                ?: metadataResolver.getMediaUrl(metadata, pkg)
        }
        // Album link: host metadata first, then the YT Music album playlist (OLAK...).
        val albumUrlForExtras = metadataResolver.getAlbumUrl(metadata, pkg)
            ?: ytmAlbum?.playlistUrl

        // Cover art and channel avatar are independent network lookups. Run them in
        // parallel and bound the avatar lookup so a slow YouTube/channel request can
        // never add a multi-second delay to a song change (previously up to ~20s).
        val (coverArt, channelAvatarUrl) = coroutineScope {
            val coverDeferred = async {
                resolveCoverArt(
                    showCoverArt = showCoverArt,
                    metadata = metadata,
                    pkg = pkg,
                    title = title,
                    resolvedYouTubeVideoId = resolvedVideoId,
                    resolvedYouTubeVideo = resolvedYouTubeVideo,
                )
            }
            val channelAvatarDeferred = async {
                when {
                    !showChannelIcon -> null
                    // Reuse the locked avatar for this track so racing channel lookups cannot
                    // swap the small icon between the artist's avatar and an uploader avatar.
                    cachedIdentity != null -> cachedIdentity.channelAvatarUrl
                    else -> withTimeoutOrNull(2_500L) {
                        metadataResolver.getChannelIconUrl(
                            metadata = metadata,
                            packageName = pkg,
                            extraValues = listOfNotNull(artistUrl, resolvedYouTubeVideo?.watchUrl, mediaUrlForExtras, albumUrlForExtras), // Include media/album URLs for browser & 38-host sessions
                        )
                    }
                }
            }
            coverDeferred.await() to channelAvatarDeferred.await()
        }

        // Lock the first complete (channel link + avatar) resolution for this track. Only a
        // complete identity is cached, so a transient track-link fallback cannot freeze the
        // wrong small icon; putIfAbsent guarantees no later tick can overwrite a good lock.
        if (showChannelIcon && artistUrl != null && channelAvatarUrl != null) {
            synchronized(stableIdentityCache) {
                stableIdentityCache.putIfAbsent(
                    identityKey,
                    StableTrackIdentity(
                        resolvedVideoId = resolvedVideoId,
                        mediaUrl = mediaUrlForExtras,
                        artistUrl = artistUrl,
                        channelAvatarUrl = channelAvatarUrl,
                        createdAtMs = System.currentTimeMillis(),
                    ),
                )
                while (stableIdentityCache.size > IDENTITY_CACHE_MAX_ENTRIES) {
                    stableIdentityCache.remove(stableIdentityCache.keys.first())
                }
            }
        }

        // Prioritize remote channel avatar > app icon > playback state icon.
        // When the channel icon is enabled but its lookup timed out (cold cache), fall back
        // to the app icon so the small badge never disappears for a tick.
        val channelIconFallback = showChannelIcon
        val smallImageRpc: RpcImage? = when {
            channelAvatarUrl != null -> RpcImage.ExternalImage(channelAvatarUrl)
            showAppIconSmall -> appIcon
            showPlaybackIconSmall -> playbackStateIcon(playbackState)
            channelIconFallback -> appIcon
            else -> null
        }

        // Keep small hover text aligned with whichever small image slot was selected.
        val smallTextRpc: String? = when {
            channelAvatarUrl != null -> title.takeIf { it.isNotBlank() }
            showAppIconSmall -> appName
            showPlaybackIconSmall -> playbackStateLabel(playbackState)
            channelIconFallback -> appName
            else -> null
        }

        val mediaUrl = mediaUrlForExtras // Reuse resolved media URL across RPC and metadata payloads
        val albumUrl = metadataResolver.getAlbumUrl(metadata, pkg)
        val playlistName = metadataResolver.getPlaylistName(metadata)
        val ytmPlaylistUrl = if (isYouTubeMusicPkg && !playlistName.isNullOrBlank()) {
            val resolved = withTimeoutOrNull(1_500L) {
                metadataResolver.resolveYouTubePlaylistUrl(author, playlistName)
            }
            if (resolved == null) metadataResolver.warmYouTubePlaylist(author, playlistName)
            resolved
        } else {
            null
        }
        val playlistUrl = metadataResolver.getPlaylistUrl(metadata, pkg)
            ?: ytmPlaylistUrl
            ?: ytmAlbum?.playlistUrl
        // Album/playlist hover text and its click target.
        val albumText = album?.takeIf { it.isNotBlank() }
        val largeTextIsPlaylist = !playlistName.isNullOrBlank() && (albumText == null || ytmPlaylistUrl != null)
        val largeTextValue = when {
            largeTextIsPlaylist -> playlistName
            albumText != null -> albumText.takeIf { albumEnabled }
            else -> playlistName
        }
        val appStoreOrReleaseUrl = MediaServiceResolver.appDownloadUrl(pkg)
        // Best practice: the service's own homepage is the final direct-link fallback when a
        // session exposes no track/artist URL (artwork-only sessions on hosts without a
        // dedicated resolver). We intentionally do not synthesize search URLs or maintain
        // per-host HTML scrapers — see MediaClickLinks KDoc for the full rationale.
        val serviceUrl = MediaServiceResolver.service(pkg)?.channelUrl
        // Every clickable slot must carry a valid direct URL for all 40 supported hosts.
        // The host's own channel URL is the final fallback for sessions that expose no
        // track/artist URL at all (e.g. artwork-only StreetVoice sessions). Search-result
        // URLs are never accepted.
        val clickLinks = MediaClickLinks.resolve(
            mediaUrl = mediaUrl,
            artistUrl = artistUrl,
            albumUrl = albumUrl,
            playlistUrl = playlistUrl,
            channelAvatarUrl = channelAvatarUrl,
            appStoreUrl = appStoreOrReleaseUrl,
            serviceUrl = serviceUrl,
            showAppIcon = showAppIconSmall,
            showPlaybackIcon = showPlaybackIconSmall,
        )
        val detailsUrl = clickLinks.detailsUrl // Link track details text to the resolved media/track URL
        val stateUrl = clickLinks.stateUrl // State/artist text falls back to the track link
        val effectiveAlbumUrl = clickLinks.albumUrl
        // Playlist hover text must open the playlist, not the album.
        val effectiveLargeUrl = if (largeTextIsPlaylist) {
            listOfNotNull(ytmPlaylistUrl, playlistUrl, albumUrl)
                .firstOrNull { MediaClickLinks.isDirectLink(it) } ?: clickLinks.largeUrl
        } else {
            clickLinks.largeUrl
        }
        val smallImageChannelUrl = when {
            channelAvatarUrl != null -> clickLinks.smallUrl
            // App-icon fallback keeps a valid click target (store page or the track link).
            smallImageRpc is RpcImage.ApplicationIcon ->
                MediaServiceResolver.appDownloadUrl(pkg)?.takeIf { MediaClickLinks.isDirectLink(it) }
                    ?: clickLinks.detailsUrl
            else -> null
        }
        val resolvedSmallUrl = clickLinks.smallUrl

        val isMusic = album != null || author.isNotBlank()

        val commonRpc = CommonRpc(
            name = rpcName,
            type = if (isMusic) 2 else 0,
            details = title,
            state = stateLine,
            detailsUrl = detailsUrl,
            stateUrl = stateUrl,
            largeImage = coverArt,
            smallImage = smallImageRpc,
            largeText = largeTextValue,
            smallText = smallTextRpc,
            largeUrl = effectiveLargeUrl,
            smallUrl = resolvedSmallUrl,
            packageName = "$title::$pkg",
            startOffset = elapsedOffset,
            endOffset = remainingOffset,
            mediaUrl = mediaUrl,
            albumUrl = effectiveAlbumUrl,
            playlistUrl = playlistUrl,
            channelUrl = stateUrl,
            playbackState = playbackState,
            appPackage = pkg,
            appName = appName,
            isMusicMetadata = isMusic,
            statusDisplayType = null,
        )

        val richMetadata = RichMediaMetadata(
            appName = appName,
            packageName = pkg,
            title = title,
            artist = author,
            details = title,
            state = stateLine,
            album = album,
            playlistName = playlistName,
            largeText = largeTextValue,
            largeTextIsPlaylist = largeTextIsPlaylist,
            coverArt = coverArt,
            appIcon = appIcon,
            playbackStateIcon = playbackStateIcon(playbackState),
            smallImage = smallImageRpc,
            smallText = smallTextRpc,
            smallImageChannelUrl = smallImageChannelUrl,
            playbackState = playbackState,
            duration = duration,
            position = position,
            isMusicMetadata = isMusic,
            startOffset = elapsedOffset,
            audioChannels = audioChannels,
            allArtists = metadataResolver.getAllArtists(metadata),
            mediaUrl = mediaUrl,
            detailsUrl = detailsUrl,
            stateUrl = stateUrl,
            artistUrl = artistUrl,
            albumUrl = effectiveAlbumUrl,
            playlistUrl = playlistUrl,
            channelUrl = stateUrl,
            statusDisplayType = null,
        )

        return ResolvedSession(commonRpc = commonRpc, richMetadata = richMetadata)
    }

    private fun playbackStateLabel(playbackState: Int?): String? = when (playbackState) {
        PlaybackState.STATE_PLAYING -> "Playing"
        PlaybackState.STATE_PAUSED -> "Paused"
        PlaybackState.STATE_STOPPED -> "Stopped"
        else -> null
    }

    private fun resolveAppName(pkg: String): String =
        try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(appInfo).toString().trim().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
            ?: ActivityTypeResolver.knownAppName(pkg)
            ?: pkg

    private fun computeElapsedOffset(
        playbackState: Int?,
        positionMs: Long,
        durationMs: Long,
        lastPositionUpdateTimeMs: Long,
        playbackSpeed: Float,
    ): Duration? {
        val safePosition = positionMs.coerceAtLeast(0L)
        val safeDuration = durationMs.coerceAtLeast(0L)
        val speed = playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f

        if (safeDuration > 0L) {
            var currentPos = safePosition
            if (isPlaybackActive(playbackState) && lastPositionUpdateTimeMs > 0L) {
                val elapsedSinceUpdate = (SystemClock.elapsedRealtime() - lastPositionUpdateTimeMs).coerceAtLeast(0L)
                val deltaMs = (elapsedSinceUpdate * speed).toLong().coerceAtLeast(0L)
                currentPos = currentPos.saturatingAdd(deltaMs)
            }
            return currentPos.coerceIn(0L, safeDuration).milliseconds
        }

        if (safePosition > 0L) {
            return safePosition.milliseconds
        }
        return null
    }

    /** Adds two non-negative millisecond timestamps without overflowing `Long.MAX_VALUE`. */
    private fun Long.saturatingAdd(other: Long): Long {
        if (other <= 0L) return this
        if (Long.MAX_VALUE - this < other) return Long.MAX_VALUE
        return this + other
    }

    /**
     * Resolves a remote cover URL directly without uploading or HTML-scraping cover art.
     * Falls back to a YouTube video thumbnail URL when session metadata lacks an artwork URL.
     */
    private suspend fun resolveCoverArt(
        showCoverArt: Boolean,
        metadata: MediaMetadata,
        pkg: String,
        title: String,
        resolvedYouTubeVideoId: String?,
        resolvedYouTubeVideo: YouTubeResolver.Video? = null,
    ): RpcImage? {
        if (!showCoverArt) {
            logger.v("MediaImage", "'$title': cover art disabled by preference")
            return null
        }

        val isSoundCloudSource = MediaServiceResolver.isSoundCloud(pkg) ||
            metadataResolver.getTrackUrl(metadata, pkg)?.contains("soundcloud.com", ignoreCase = true) == true ||
            metadataResolver.getMediaUrl(metadata, pkg)?.contains("soundcloud.com", ignoreCase = true) == true // Detect SoundCloud app or browser playback
        val rawSoundCloudArt = if (isSoundCloudSource) {
            metadataResolver.lookupSoundCloudArtworkUrl(metadata, pkg)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val soundCloudTrackArt = rawSoundCloudArt
            ?.takeIf { !it.contains("sndcdn.com/avatars", ignoreCase = true) } // Prefer SoundCloud track artwork over artist avatar

        // Prefer SoundCloud track artwork or explicit cover art before YouTube thumbnail fallbacks.
        val directMetadataCoverUrl = metadataResolver.getCoverArtUrl(
            metadata = metadata,
            packageName = pkg,
            resolvedVideoId = resolvedYouTubeVideoId,
        )?.trim()?.takeIf { url ->
            url.isNotEmpty() && (!isSoundCloudSource || !url.contains("sndcdn.com/avatars", ignoreCase = true)) // Avoid avatar-only URLs as SoundCloud large cover art
        }

        // Prefer a direct remote image URL for every supported host so large images resolve
        // to mp:external links instead of a local bitmap upload. Host-page og:image is the
        // last remote option before giving up.
        val providerCoverUrl = metadataResolver.harvestProviderArtworkUrl(metadata, pkg)
            ?.trim()?.takeIf { it.isNotEmpty() }
        val remoteCoverUrl = soundCloudTrackArt
            ?: directMetadataCoverUrl
            ?: resolvedYouTubeVideo?.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: resolvedYouTubeVideoId?.takeIf(YouTubeResolver::isValidVideoId)
                ?.let { "https://i.ytimg.com/vi/$it/maxresdefault.jpg" }
            ?: providerCoverUrl
            ?: rawSoundCloudArt // Reuse already-fetched SoundCloud artwork without a second lookup

        val remoteCover = remoteCoverUrl?.trim()?.takeIf { it.isNotEmpty() }?.toRpcImage()
        if (remoteCover != null) {
            // Log only when the resolved cover actually changes for this track; media
            // sessions emit callbacks every ~1s even when the cover URL is unchanged.
            val logKey = "$pkg|$title"
            if (lastLoggedCoverUrl.put(logKey, remoteCoverUrl) != remoteCoverUrl) {
                logger.v("MediaImage", "'$title': using remote cover URL $remoteCoverUrl for $pkg")
            }
            return remoteCover
        }
        lastLoggedCoverUrl.remove("$pkg|$title")

        val bitmap = metadata.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART)
            ?: metadata.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (bitmap != null) {
            return RpcImage.BitmapImage(context = context, bitmap = bitmap, packageName = pkg, title = title, isSmallImage = false)
        }

        logger.v(
            "MediaImage",
            "'$title': no notification or YouTube remote cover URL for $pkg; omitting large image",
        )
        return null
    }
}
/**
 * Returns the YouTube video id of the queue item matching [title] (falling back to the
 * first queue item). YouTube Music exposes the exact track id here even though
 * MediaMetadata omits it, preventing wrong title-search matches for the direct link.
 */
/** Matches YouTubeResolver's title normalization for album track lookups. */
private fun normalizeTrackTitle(value: String): String =
    value.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

private fun youTubeVideoIdFromQueue(controller: MediaController, title: String): String? {
    val queue = runCatching { controller.queue }.getOrNull() ?: return null
    if (queue.isEmpty()) return null
    val match = queue.firstOrNull { it.description.title?.toString()?.trim() == title }
        ?: queue.firstOrNull { it.description.title != null }
    val mediaId = match?.description?.mediaId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return YouTubeResolver.extractVideoId(mediaId)
        ?: mediaId.takeIf(YouTubeResolver::isValidBareVideoId)
}
