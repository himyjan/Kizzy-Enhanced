package com.himyjan.kizzy.data.get_current_data.media

import com.himyjan.kizzy.data.rpc.CommonRpc
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.data.utils.toMaxResolutionUrl
import jakarta.inject.Inject

/**
 * Use case that inspects active Android media sessions and resolves a [CommonRpc] payload
 * for the highest-priority app enabled specifically for Media RPC.
 *
 * Unlike [GetCurrentPlayingMediaAll], experimental/manual-only apps are excluded here so
 * standard Media RPC behavior remains predictable.
 *
 * External artwork URLs on [CommonRpc.largeImage] and [CommonRpc.smallImage] are automatically
 * normalized to their highest available resolution before reaching the Discord gateway layer.
 */

/**
 * Normalize the source URL into the form sent over the network.
 *
 * Step 1 - URL-decode: Google/YouTube thumbnails carry `%3D` (encoded `=`) in their
 * size token; decoding restores `=s48` so Google can read it. Malformed escapes fall
 * back to the input unchanged.
 * Step 2 - Size normalization: `=s48`, `=s72`, ... request small thumbnails from
 * Google's image CDN; `=s0` requests the original resolution. The size token and any
 * trailing flags (`-c`, `-k`, ...) are replaced with `=s0` so the full, uncropped
 * original is fetched.
 * Step 3 - Query stripping: Discord fetches the URL itself, so CDN-specific
 * processing parameters (Alibaba Cloud OSS `x-oss-process`) are dropped. They only
 * cause Discord to fetch a resized image instead of the full-resolution original.
 *
 * Discord CDN attachment URLs (`cdn.discordapp.com`, `media.discordapp.net`) are
 * an exception: their query parameters (`ex=...&is=...&hm=...`) are time-limited
 * access signatures, not processing params. They must be preserved so Discord's CDN
 * actually serves the image when Cloudflare or Discord's external-assets API fetches
 * it. These URLs are resolved to `mp:external/...` keys (not `mp:attachments/`) so
 * Discord's local IPC can render them in Rich Presence.
 */
class GetCurrentPlayingMedia @Inject constructor(
    private val payloadBuilder: MediaSessionPayloadBuilder,
) {

    /**
     * Resolves the active or most recent Media-RPC-enabled session into a [CommonRpc],
     * or returns an empty [CommonRpc] when no eligible session is available.
     *
     * @param instanceId Optional RPC instance identifier; blank values are normalized to `null`.
     * @return A [CommonRpc] instance with sanitized, full-resolution external image URLs.
     */
    suspend operator fun invoke(instanceId: String? = null): CommonRpc {
        // Normalize blank instance IDs so scoped preference keys never use a trailing blank segment.
        val normalizedInstanceId = instanceId?.trim()?.takeIf { it.isNotEmpty() }

        val resolvedRpc = payloadBuilder.resolveTopSession(
            instanceId = normalizedInstanceId,
            allowExperimentalApps = false,
        )?.commonRpc ?: return CommonRpc()

        // Normalize both artwork fields so callers receive clean, high-resolution URLs.
        return resolvedRpc.copy(
            largeImage = resolvedRpc.largeImage?.normalizeExternalUrl(),
            smallImage = resolvedRpc.smallImage?.normalizeExternalUrl(),
        )
    }

    companion object {
        /**
         * Applies URL normalization only to external URL-backed [RpcImage] instances,
         * leaving local bitmaps, app icons, and pre-resolved Discord asset keys intact.
         */
        private fun RpcImage.normalizeExternalUrl(): RpcImage = when (this) {
            is RpcImage.ExternalImage -> copy(image = image.toMaxResolutionUrl())
            else -> this
        }
    }
}
