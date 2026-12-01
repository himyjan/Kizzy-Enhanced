package com.my.kizzy.data.get_current_data.media

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import androidx.core.net.toUri
import com.my.kizzy.data.rpc.ActivityTypeResolver
import com.my.kizzy.data.rpc.CommonRpc
import com.my.kizzy.data.rpc.MediaServiceResolver
import com.my.kizzy.data.rpc.RpcImage
import com.my.kizzy.domain.model.rpc.ActivityTimestamps
import com.my.kizzy.domain.model.rpc.ActivityAssets
import com.my.kizzy.data.rpc.YouTubeResolver
import com.my.kizzy.data.utils.toRpcImage
import com.my.kizzy.domain.interfaces.Logger
import com.my.kizzy.preference.Prefs
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Shared session inspector and metadata builder used by [GetCurrentPlayingMedia] and
 * [GetCurrentPlayingMediaAll] so session sorting, timestamp calculation, cover art,
 * avatar resolution, and link generation stay consistent.
 */
class MediaSessionPayloadBuilder @Inject constructor(
    private val metadataResolver: MetadataResolver,
    private val componentName: ComponentName,
    @ApplicationContext private val context: Context,
    private val logger: Logger,
) {

    object Assets {
        // These assets belong to the original Kizzy Discord application — do not change this ID.
        private const val MEDIA_ASSETS_APP_ID = "962990036020756480"
        const val PLAY = "app-assets/$MEDIA_ASSETS_APP_ID/1300361266212241430.png"
        const val PAUSE = "app-assets/$MEDIA_ASSETS_APP_ID/1300361619490209802.png"
        const val STOP = "app-assets/$MEDIA_ASSETS_APP_ID/1300361702621188160.png"
    }

    data class ResolvedSession(
        val commonRpc: CommonRpc,
        val richMetadata: RichMediaMetadata,
    )

    fun playbackStateIcon(playbackState: Int?): RpcImage = when (playbackState) {
        PlaybackState.STATE_PLAYING -> RpcImage.DiscordImage(Assets.PLAY)
        PlaybackState.STATE_PAUSED -> RpcImage.DiscordImage(Assets.PAUSE)
        PlaybackState.STATE_STOPPED -> RpcImage.DiscordImage(Assets.STOP)
        else -> RpcImage.DiscordImage(Assets.PAUSE)
    }

    fun isPlaybackActive(state: Int?): Boolean =
        state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_CONNECTING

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

        // Active sessions take priority so a paused session does not shadow live playback.
        val sortedSessions = sessions.sortedByDescending { isPlaybackActive(it.playbackState?.state) }
        val skipped = mutableListOf<String>()

        for (controller in sortedSessions) {
            val pkg = controller.packageName.orEmpty()
            if (pkg.isBlank()) continue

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

            val title = runCatching {
                metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()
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
        val playbackState = controller.playbackState?.state
        val position = controller.playbackState?.position?.coerceAtLeast(0L) ?: 0L
        val duration = runCatching {
            metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)
        }.getOrDefault(0L)

        val mediaTimestamps = computeTimestamps(
            playbackState = playbackState,
            positionMs = position,
            durationMs = duration,
            lastPositionUpdateTimeMs = controller.playbackState?.lastPositionUpdateTime ?: 0L,
            playbackSpeed = controller.playbackState?.playbackSpeed ?: 1f,
        )

        val appIcon = RpcImage.ApplicationIcon(pkg, context)
        val (coverArt, decodedBitmap) = resolveCoverArt(
            showCoverArt = showCoverArt,
            metadata = metadata,
            pkg = pkg,
            title = title,
            album = album,
        )

        logger.d(
            "MediaRPC",
            "Session '$pkg' title='$title' artist='$author' album=$album " +
                "playbackState=$playbackState coverArt=${coverArt != null}",
        )

        val showChannelIcon = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_SHOW_CHANNEL_ICON, instanceId), false]
        val showAppIconSmall = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_APP_ICON, instanceId), false]
        val showPlaybackIconSmall = Prefs[Prefs.scopedKey(Prefs.MEDIA_RPC_SHOW_PLAYBACK_STATE, instanceId), false]

        val channelAvatarUrl = if (showChannelIcon) {
            when {
                MediaServiceResolver.isYouTube(pkg) -> metadataResolver.getChannelAvatarUrl(metadata, pkg)
                MediaServiceResolver.isStreetVoice(pkg) -> metadataResolver.getStreetVoiceChannelAvatarUrl(metadata, pkg)
                MediaServiceResolver.isSoundCloud(pkg) -> metadataResolver.getSoundCloudChannelAvatarUrl(metadata, pkg)
                else -> null
            }
        } else {
            null
        }

        val smallImageRpc: RpcImage? = when {
            channelAvatarUrl != null -> RpcImage.ExternalImage(channelAvatarUrl)
            showAppIconSmall -> appIcon
            showPlaybackIconSmall -> playbackStateIcon(playbackState)
            else -> null
        }
        val smallTextRpc: String? = when {
            channelAvatarUrl != null -> title.takeIf { it.isNotBlank() }
            showAppIconSmall -> appName
            else -> null
        }

        val mediaUrl = metadataResolver.getDirectMediaUrl(metadata, pkg)
            ?: metadataResolver.getMediaUrl(metadata, pkg)
        val detailsUrl = mediaUrl
            ?: MediaServiceResolver.mediaSearchUrl(pkg, title)
            ?: MediaServiceResolver.browserSearchUrl(title)
        val artistUrl = metadataResolver.getArtistUrl(metadata, pkg)
            ?: MediaServiceResolver.artistUrl(pkg, author)
        val smallImageChannelUrl = if (channelAvatarUrl != null) {
            artistUrl.takeIf { YouTubeResolver.isYoutubeFamilyUrl(it) }
        } else {
            null
        }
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
            largeImage = coverArt,
            smallImage = smallImageRpc,
            largeText = largeTextValue,
            smallText = smallTextRpc,
            largeUrl = mediaUrl,
            packageName = "$title::$pkg",
            timestamps = ActivityTimestamps(start = mediaTimestamps?.start?.div(1000), end = mediaTimestamps?.end?.div(1000)),
            mediaUrl = mediaUrl,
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
            timestamps = mediaTimestamps,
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

        if (decodedBitmap != null) {
            logger.v("MediaImage", "'$title': resolved decoded bitmap cover for $pkg")
        }

        return ResolvedSession(commonRpc = commonRpc, richMetadata = richMetadata)
    }

    private fun resolveAppName(pkg: String): String =
        runCatching {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(appInfo).toString().trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
            ?: ActivityTypeResolver.knownAppName(pkg)
            ?: pkg

    private fun computeTimestamps(
        playbackState: Int?,
        positionMs: Long,
        durationMs: Long,
        lastPositionUpdateTimeMs: Long,
        playbackSpeed: Float,
    ): ActivityTimestamps? {
        if (durationMs > 0L) {
            var currentPos = positionMs
            if (isPlaybackActive(playbackState) && lastPositionUpdateTimeMs > 0L) {
                val elapsedSinceUpdate = (SystemClock.elapsedRealtime() - lastPositionUpdateTimeMs).coerceAtLeast(0L)
                val speed = playbackSpeed.takeIf { it > 0f } ?: 1f
                currentPos += (elapsedSinceUpdate * speed).toLong()
            }
            val clampedPos = currentPos.coerceIn(0L, durationMs)
            val now = System.currentTimeMillis()
            val start = now - clampedPos
            return ActivityTimestamps(start = start / 1000, end = (start + durationMs) / 1000)
        }
        if (positionMs > 0L) {
            val now = System.currentTimeMillis()
            return ActivityTimestamps(start = (now - positionMs) / 1000)
        }
        return null
    }

    private fun resolveCoverArt(
        showCoverArt: Boolean,
        metadata: MediaMetadata,
        pkg: String,
        title: String,
        album: String?,
    ): Pair<RpcImage?, Bitmap?> {
        if (!showCoverArt) {
            logger.v("MediaImage", "'$title': cover art disabled by preference")
            return null to null
        }

        val artworkUri = metadataResolver.getArtworkUri(metadata)
        val cacheTitle = "${metadataResolver.getAlbumArtists(metadata)}|${album ?: "unknown"}|$title"

        if (artworkUri != null) {
            val parsedUri = artworkUri.toUri()
            if (parsedUri.scheme in setOf("content", "file", "android.resource")) {
                val decoded = runCatching {
                    context.contentResolver.openInputStream(parsedUri)?.use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                }.getOrNull()
                if (decoded != null) {
                    return RpcImage.BitmapImage(
                        context = context,
                        bitmap = decoded,
                        packageName = pkg,
                        title = cacheTitle,
                    ) to decoded
                }
            }
            return artworkUri.toRpcImage() to null
        }

        val embedded = metadataResolver.getCoverArt(metadata)
        if (embedded != null) {
            return RpcImage.BitmapImage(
                context = context,
                bitmap = embedded,
                packageName = pkg,
                title = cacheTitle,
            ) to embedded
        }

        return null to null
    }
}