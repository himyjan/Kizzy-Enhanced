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
import jakarta.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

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
    private val componentName: ComponentName,
    @ApplicationContext private val context: Context,
    private val logger: Logger,
    private val soundCloudArtworkResolver: SoundCloudArtworkResolver,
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

    // Art resolution performs metadata reads and HTML scraping. Cache it per unchanged song
    // so repeated presence ticks for the same track don't re-run that work every second.
    private data class CachedArt<T>(val value: T, val timestamp: Long)

    private val coverArtCache = ConcurrentHashMap<String, CachedArt<RpcImage?>>()
    private val channelAvatarUrlCache = ConcurrentHashMap<String, CachedArt<String?>>()

    private fun <T> peekArtCache(
        cache: ConcurrentHashMap<String, CachedArt<T>>,
        key: String,
    ): CachedArt<T>? {
        val entry = cache[key] ?: return null
        val ttl = if (entry.value == null) NEGATIVE_ART_TTL_MS else ART_CACHE_TTL_MS
        if (System.currentTimeMillis() - entry.timestamp > ttl) {
            cache.remove(key, entry)
            return null
        }
        return entry
    }

    private fun <T> putArtCache(
        cache: ConcurrentHashMap<String, CachedArt<T>>,
        key: String,
        value: T,
    ) {
        if (cache.size >= MAX_ART_CACHE_ENTRIES) {
            val now = System.currentTimeMillis()
            cache.entries.removeIf { now - it.value.timestamp > ART_CACHE_TTL_MS }
            while (cache.size >= MAX_ART_CACHE_ENTRIES) {
                val oldest = cache.entries.minByOrNull { it.value.timestamp }?.key ?: break
                cache.remove(oldest)
            }
        }
        cache[key] = CachedArt(value, System.currentTimeMillis())
    }

    companion object {
        private const val ART_CACHE_TTL_MS = 10L * 60L * 1_000L
        // A failed art/channel-avatar resolution for an unchanged song must not re-run the
        // slow HTML search on every presence tick. 15s caused a fresh DuckDuckGo request
        // ~every 15-30s; 2 min keeps retries possible while removing the per-tick churn.
        private const val NEGATIVE_ART_TTL_MS = 2L * 60L * 1_000L
        private const val MAX_ART_CACHE_ENTRIES = 128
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
        // When multiple sessions are paused/stopped (none actively playing), prefer the most
        // recently updated one so switching media apps (e.g. Edge -> Spotify) updates the
        // presence instead of staying pinned to the first session in the list.
        val sortedSessions = sessions.sortedWith(
            compareBy<MediaController>(
                { isPlaybackActive(it.playbackState?.state) },
                { it.playbackState?.lastPositionUpdateTime ?: 0L },
            ).reversed()
        )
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
        val duration = try {
            metadata.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
        } catch (_: Exception) {
            0L
        }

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

        // Resolve artist URL first so it can assist YouTube / channel lookups.
        val artistUrl = metadataResolver.getArtistUrl(metadata, pkg)

        // Resolve YouTube video metadata once per session build so watch URL, ID, and thumbnail are shared.
        val resolvedYouTubeVideo = if (MediaServiceResolver.isYouTube(pkg)) {
            metadataResolver.resolveYouTubeVideo(metadata, listOfNotNull(artistUrl))
        } else {
            null
        }
        val resolvedVideoId = resolvedYouTubeVideo?.let { YouTubeResolver.extractVideoId(it.watchUrl) }

        val appIcon = RpcImage.ApplicationIcon(pkg, context)
        val coverArt: RpcImage? = resolveCoverArt(
            showCoverArt = showCoverArt,
            metadata = metadata,
            pkg = pkg,
            title = title,
            artist = author,
            album = album,
            resolvedYouTubeVideoId = resolvedVideoId,
        )

        // For SoundCloud and StreetVoice, try to resolve large image from provider artwork if cover art failed.
        val providerLargeImage = when {
            MediaServiceResolver.isSoundCloud(pkg) && coverArt == null && showCoverArt -> {
                soundCloudArtworkResolver.resolveByTrackAndArtist(title = title, artist = author).artworkImage
            }
            MediaServiceResolver.isStreetVoice(pkg) && coverArt == null && showCoverArt -> {
                val mediaUrl = metadataResolver.getTrackUrl(metadata, pkg)
                    ?: metadataResolver.getDirectMediaUrl(metadata, pkg)
                    ?: resolvedYouTubeVideo?.watchUrl
                    ?: metadataResolver.getMediaUrl(metadata, pkg)
                metadataResolver.harvestProviderArtworkUrl(metadata, pkg, mediaUrl)?.let { RpcImage.ExternalImage(it) }
            }
            else -> null
        }

        val showChannelIcon = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_SHOW_CHANNEL_ICON, instanceId), false]
        val showAppIconSmall = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_APP_ICON, instanceId), false]
        val showPlaybackIconSmall = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_SHOW_PLAYBACK_STATE, instanceId), false]

        val avatarCacheKey = "$pkg|$title|$author|$showChannelIcon"
        val channelAvatarUrl = if (showChannelIcon) {
            val cached = peekArtCache(channelAvatarUrlCache, avatarCacheKey)
            if (cached != null) {
                cached.value
            } else {
                val resolved = metadataResolver.getChannelIconUrl(
                    metadata = metadata,
                    packageName = pkg,
                    extraValues = listOfNotNull(artistUrl, resolvedYouTubeVideo?.watchUrl),
                )
                putArtCache(channelAvatarUrlCache, avatarCacheKey, resolved)
                resolved
            }
        } else {
            null
        }

        // Fallback for SoundCloud: if channel avatar wasn't resolved from profile HTML,
        // try the dedicated SoundCloud resolver which extracts username from track URL.
        val soundCloudChannelUrl = if (channelAvatarUrl == null && MediaServiceResolver.isSoundCloud(pkg)) {
            metadataResolver.getSoundCloudChannelAvatarUrl(metadata, pkg)
        } else {
            null
        }

        // Fallback for StreetVoice: if channel avatar wasn't resolved from profile HTML,
        // try the dedicated StreetVoice resolver which extracts channel ID from track URL.
        val streetVoiceChannelUrl = if (channelAvatarUrl == null && MediaServiceResolver.isStreetVoice(pkg)) {
            metadataResolver.getStreetVoiceChannelAvatarUrl(metadata, pkg)
        } else {
            null
        }

        // Fallback for Spotify: if channel avatar wasn't resolved, try the dedicated
        // Spotify resolver (artist profile HTML i.scdn.co, then DuckDuckGo harvest).
        // Spotify can play through non-Spotify packages (e.g. Edge browser), so check
        // metadata URLs too, not just the package name.
        val isSpotifySession = MediaServiceResolver.isSpotify(pkg) ||
            metadata.getString("android.media.metadata.SOURCE_URL")?.contains("spotify.com", ignoreCase = true) == true ||
            metadata.getString("android.media.metadata.MEDIA_URI")?.contains("spotify.com", ignoreCase = true) == true ||
            metadata.getString("android.media.metadata.MEDIA_ID")?.contains("spotify.com", ignoreCase = true) == true ||
            metadata.getString("spotify_url")?.contains("spotify.com", ignoreCase = true) == true
        val spotifyChannelUrl = if (channelAvatarUrl == null && isSpotifySession) {
            metadataResolver.getSpotifyChannelAvatarUrl(metadata, pkg)
        } else {
            null
        }

        // Prioritize remote channel avatar > app icon > playback state icon.
        val channelAvatar = channelAvatarUrl ?: soundCloudChannelUrl ?: streetVoiceChannelUrl ?: spotifyChannelUrl
        val smallImageRpc: RpcImage? = when {
            channelAvatar != null -> RpcImage.ExternalImage(channelAvatar)
            showAppIconSmall -> appIcon
            showPlaybackIconSmall -> playbackStateIcon(playbackState)
            else -> null
        }

        // Keep small hover text aligned with whichever small image slot was selected.
        val smallTextRpc: String? = when {
            channelAvatar != null -> title.takeIf { it.isNotBlank() }
            showAppIconSmall -> appName
            showPlaybackIconSmall -> playbackStateLabel(playbackState)
            else -> null
        }

        val mediaUrl = metadataResolver.getTrackUrl(metadata, pkg)
            ?: metadataResolver.getDirectMediaUrl(metadata, pkg)
            ?: resolvedYouTubeVideo?.watchUrl
            ?: metadataResolver.getMediaUrl(metadata, pkg)
        val detailsUrl = mediaUrl
        val smallImageChannelUrl = artistUrl ?: channelAvatarUrl
        val albumUrl = metadataResolver.getAlbumUrl(metadata, pkg)
        val playlistUrl = metadataResolver.getPlaylistUrl(metadata, pkg)

        val albumText = album?.takeIf { it.isNotBlank() }
        val playlistName = metadataResolver.getPlaylistName(metadata)
        val largeTextIsPlaylist = albumText == null && !playlistName.isNullOrBlank()
        val largeTextValue = when {
            albumText != null -> albumText.takeIf { albumEnabled }
            else -> playlistName
        }

        val isMusic = album != null || author.isNotBlank()

        val commonRpc = CommonRpc(
            name = rpcName,
            details = title,
            state = stateLine,
            detailsUrl = detailsUrl,
            stateUrl = artistUrl,
            largeImage = coverArt ?: providerLargeImage,
            smallImage = smallImageRpc,
            largeText = largeTextValue,
            smallText = smallTextRpc,
            largeUrl = mediaUrl,
            packageName = "$title::$pkg",
            startOffset = elapsedOffset,
            endOffset = remainingOffset,
            mediaUrl = mediaUrl,
            smallImageChannelUrl = smallImageChannelUrl,
            albumUrl = albumUrl,
            playlistUrl = playlistUrl,
            channelUrl = artistUrl,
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
            // Keep the provider artwork fallback (SoundCloud/StreetVoice avatar) in the
            // payload. Manual RPC reads RichMediaMetadata.coverArt, so dropping the
            // fallback here made it show the app icon instead of the track artwork.
            coverArt = coverArt ?: providerLargeImage,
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
            stateUrl = artistUrl,
            artistUrl = artistUrl,
            albumUrl = albumUrl,
            playlistUrl = playlistUrl,
            channelUrl = artistUrl,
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
     * Falls back to a YouTube video thumbnail URL or SoundCloud artwork lookup when session metadata lacks an artwork URL.
     */
    private suspend fun resolveCoverArt(
        showCoverArt: Boolean,
        metadata: MediaMetadata,
        pkg: String,
        title: String,
        artist: String,
        album: String?,
        resolvedYouTubeVideoId: String?,
    ): RpcImage? {
        if (!showCoverArt) {
            logger.v("MediaImage", "'$title': cover art disabled by preference")
            return null
        }

        // Pull artwork directly from the active session first: the notification/session
        // bitmap and MediaMetadata art match the exact release playing, whereas remote
        // search frequently mismatches remixes, live versions, singles, and regional
        // releases. Only when no usable local bitmap exists do we fall back to search.
        val localBitmap = metadataResolver.getLocalCoverArt(
            metadata = metadata,
            packageName = pkg,
            title = title,
            artist = artist,
        )
        val hasLocalArt = localBitmap != null

        // Include artist, album, and local-art presence in the cache key so distinct
        // releases sharing a title never collide, and a newly available local bitmap
        // invalidates a previously cached remote result.
        val cacheKey = "$pkg|$title|$artist|${album.orEmpty()}|$resolvedYouTubeVideoId|local=$hasLocalArt"
        peekArtCache(coverArtCache, cacheKey)?.let { return it.value }

        // 1. Prefer the exact local notification/session artwork. BitmapImage scales,
        //    deduplicates, uploads once per track, and caches in RpcImage.resolveImage().
        if (localBitmap != null) {
            logger.v("MediaImage", "'$title': using local notification/session cover art for $pkg")
            val localImage = RpcImage.BitmapImage(
                context = context,
                bitmap = localBitmap,
                packageName = pkg,
                title = title,
                isSmallImage = false,
            )
            putArtCache(coverArtCache, cacheKey, localImage)
            return localImage
        }

        // 2. Fall back to a remote/search-resolved URL or YouTube thumbnail only when no
        //    usable local bitmap exists.
        val remoteCoverUrl = metadataResolver.getCoverArtUrl(
            metadata = metadata,
            packageName = pkg,
            resolvedVideoId = resolvedYouTubeVideoId,
        ) ?: resolvedYouTubeVideoId?.takeIf(YouTubeResolver::isValidVideoId)
            ?.let { "https://i.ytimg.com/vi/$it/maxresdefault.jpg" }

            ?: if (MediaServiceResolver.isSoundCloud(pkg)) soundCloudArtworkResolver.resolveByTrackAndArtist(title = title, artist = artist).artworkImage?.image else null

        val remoteCover = remoteCoverUrl?.trim()?.takeIf { it.isNotEmpty() }?.toRpcImage()
        if (remoteCover != null) {
            logger.v("MediaImage", "'$title': using fallback remote cover URL $remoteCoverUrl for $pkg")
        } else {
            logger.v(
                "MediaImage",
                "'$title': no local, notification, or YouTube cover art for $pkg; omitting large image",
            )
        }
        putArtCache(coverArtCache, cacheKey, remoteCover)
        return remoteCover
    }
}