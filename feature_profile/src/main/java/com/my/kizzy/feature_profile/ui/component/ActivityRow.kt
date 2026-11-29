package com.my.kizzy.feature_profile.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.my.kizzy.domain.model.rpc.RpcConfig
import com.my.kizzy.feature_profile.R
import com.my.kizzy.ui.theme.DISCORD_GREEN
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay


private val MEDIA_ELAPSED_GREEN = DISCORD_GREEN
private const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000

private fun computeTimeline(cfg: RpcConfig?, nowMs: Long): Pair<Float, String> {
    val type = cfg?.type?.toIntOrNull()
    val isMedia = type == 2 || type == 3
    val start = cfg?.timestampsStart?.toLongOrNull()
    val stop = cfg?.timestampsStop?.toLongOrNull()

    if (cfg != null && isMedia && start != null && stop != null) {
        val difference = stop - start
        if (cfg.paused) {
            val position = (cfg.pausedPositionMs ?: 0L)
                .coerceIn(0L, difference.coerceAtLeast(0L))
            val progress = if (difference > 0L) {
                position.toFloat() / difference.toFloat()
            } else {
                0f
            }
            return progress to getFormatFromMs(position)
        }
        val elapsed = nowMs - start
        val progress = if (difference > 0L) {
            (elapsed.toFloat() / difference.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val text = if (elapsed >= 0L && elapsed < difference) {
            getFormatFromMs(elapsed)
        } else {
            getFormatFromMs(difference.coerceAtLeast(0))
        }
        return progress to text
    }

    val text = when {
        cfg?.paused == true && cfg.pausedPositionMs != null ->
            getFormatFromMs((cfg.pausedPositionMs ?: 0L).coerceAtLeast(0L))
        isMedia && start != null && nowMs - start in 0..SEVEN_DAYS_MS ->
            getFormatFromMs(nowMs - start)
        else -> "00:00"
    }
    return 0f to text
}

/**
 * Isolated timeline ticker that updates elapsed text and slider position every 2 seconds.
 * Runs in its own composable scope so only the timeline text/slider recomposes on tick —
 * images, buttons, and other static content in [ActivityRow] are never affected.
 */
@Composable
private fun TimelineTicker(
    rpcConfig: RpcConfig?,
    showTs: Boolean,
    isPlayingMedia: Boolean,
    onTimelineUpdate: (sliderPosition: Float, elapsedText: String) -> Unit,
) {
    val configRef = rememberUpdatedState(rpcConfig)

    var sliderPosition by remember { mutableFloatStateOf(0f) }
    var elapsedText by remember { mutableStateOf("00:00") }

    // Initialize on config change
    LaunchedEffect(rpcConfig) {
        val cfg = configRef.value
        val initial = computeTimeline(cfg, System.currentTimeMillis())
        sliderPosition = initial.first
        elapsedText = initial.second
        onTimelineUpdate(initial.first, initial.second)
    }

    // Tick every 2 seconds to advance elapsed time
    LaunchedEffect(Unit) {
        while (true) {
            delay(2000)
            val cfg = configRef.value
            if (!showTs || !isPlayingMedia || cfg == null) continue
            val next = computeTimeline(cfg, System.currentTimeMillis())
            sliderPosition = next.first
            elapsedText = next.second
            onTimelineUpdate(next.first, next.second)
        }
    }
}

@Composable
fun ActivityRow(
    rpcConfig: RpcConfig?,
    showTs: Boolean,
    special: String?,
) {
    val uriHandler = LocalUriHandler.current
    fun openLink(url: String?) {
        val trimmed = url?.trim()
        if (trimmed != null &&
            (trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true))
        ) {
            runCatching { uriHandler.openUri(trimmed) }.onFailure { }
        }
    }

    val isPlaying =
        rpcConfig?.type?.isNullOrEmpty() == true || rpcConfig?.type?.toIntOrNull()?.equals(0) == true
    val isPlayingMedia =
        rpcConfig?.type?.toIntOrNull()?.equals(2) == true || rpcConfig?.type?.toIntOrNull()
            ?.equals(3) == true

    // Timeline state — only touched by TimelineTicker ticks (every 2s) or on config change
    var sliderPosition by remember(rpcConfig) { mutableFloatStateOf(0f) }
    var elapsedText by remember(rpcConfig) { mutableStateOf("00:00") }

    TimelineTicker(
        rpcConfig = rpcConfig,
        showTs = showTs,
        isPlayingMedia = isPlayingMedia,
        onTimelineUpdate = { pos, text ->
            sliderPosition = pos
            elapsedText = text
        },
    )

    val activityPrefix = when (rpcConfig?.type?.toIntOrNull()) {
        2 -> stringResource(
            R.string.activity_listening_title,
            rpcConfig.name.orEmpty().ifEmpty { "music" }
        )
        3 -> stringResource(
            R.string.activity_watching_title,
            rpcConfig.name.orEmpty().ifEmpty { "video" }
        )
        5 -> stringResource(R.string.activity_competiting_title, rpcConfig.name.orEmpty())
        else -> rpcConfig?.name?.takeIf { it.isNotEmpty() }
            ?: stringResource(R.string.activity_playing_title)
    }

    val renderedDetails = if (isPlaying) {
        rpcConfig.details.takeIf { it.isNotEmpty() }
            ?: stringResource(id = R.string.user_profile)
    } else {
        rpcConfig?.details
    }
    val renderedState = rpcConfig?.state?.takeIf { it.isNotEmpty() }
    val renderedLargeText = rpcConfig?.largeText?.takeIf { it.isNotEmpty() }
    val cfg = rpcConfig
    val startMs = cfg?.timestampsStart?.toLongOrNull()
    val stopMs = cfg?.timestampsStop?.toLongOrNull()
    val hasTimeline = cfg != null && showTs && isPlayingMedia &&
            startMs != null && stopMs != null

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = activityPrefix,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Icon(
                    painter = painterResource(R.drawable.ic_more_horiz),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }

            Spacer(Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.Top) {
                Box(
                    Modifier
                        .size(88.dp)
                ) {
                    val rawLargeImg = cfg?.largeImg?.trim()?.takeIf { it.isNotEmpty() }
                    val strippedLargeImg = rawLargeImg?.removePrefix("mp:")
                    Box(
                        modifier = Modifier
                            .size(80.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .align(Alignment.TopStart)
                            .clickable { openLink(cfg?.largeUrl) },
                    ) {
                        AsyncImage(
                            model = resolveDiscordImageUrl(rawLargeImg, strippedLargeImg),
                            error = painterResource(id = R.drawable.editing_rpc_pencil),
                            placeholder = painterResource(R.drawable.editing_rpc_pencil),
                            contentDescription = null,
                            contentScale = ContentScale.FillHeight,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    // Placeholder when no large image
                    if (rawLargeImg == null) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp))
                                .align(Alignment.TopStart)
                                .clickable { openLink(cfg?.largeUrl) },
                        ) {}
                    }
                    val rawSmallImg = cfg?.smallImg?.trim()?.takeIf { it.isNotEmpty() }
                    if (rawSmallImg != null) {
                        val strippedSmallImg = rawSmallImg.removePrefix("mp:")
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clickable {
                                    cfg?.smallUrl?.takeIf { it.isNotEmpty() }?.let { openLink(it) }
                                }
                                .border(
                                    3.dp,
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    CircleShape,
                                )
                                .padding(2.dp)
                                .align(Alignment.BottomEnd),
                        ) {
                            AsyncImage(
                                model = resolveDiscordImageUrl(rawSmallImg, strippedSmallImg),
                                error = painterResource(id = R.drawable.ic_rpc_placeholder),
                                placeholder = painterResource(id = R.drawable.ic_rpc_placeholder),
                                contentDescription = null,
                                contentScale = ContentScale.FillHeight,
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape),
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 12.dp),
                ) {
                    Text(
                        text = renderedDetails.orEmpty(),
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { openLink(cfg?.detailsUrl) },
                    )

                    if (!renderedState.isNullOrEmpty()) {
                        Text(
                            text = renderedState,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable { openLink(cfg.stateUrl) },
                        )
                    }

                    if (!renderedLargeText.isNullOrEmpty()) {
                        Text(
                            text = renderedLargeText,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable { openLink(cfg.largeUrl) },
                        )
                    }

                    when {
                        showTs && isPlayingMedia && !hasTimeline -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 6.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_music_note),
                                contentDescription = null,
                                tint = MEDIA_ELAPSED_GREEN,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(2.dp))
                            Text(
                                text = elapsedText,
                                color = MEDIA_ELAPSED_GREEN,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        showTs && isPlaying -> Text(
                            text = stringResource(
                                id = cfg.timestampsStop.toLongOrNull()?.let {
                                    if (it > 0) R.string.time_left else R.string.time_elapsed
                                } ?: R.string.time_elapsed,
                                formatTime(
                                    cfg.timestampsStart.toLongOrNull(),
                                    cfg.timestampsStop.toLongOrNull()
                                )
                                    .takeIf { it.isNotEmpty() } ?: elapsedText
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }

            if (hasTimeline) {
                Spacer(Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = elapsedText,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(4.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(2.dp)),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(sliderPosition)
                                .height(4.dp)
                                .background(MaterialTheme.colorScheme.onSurface, RoundedCornerShape(2.dp))
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = getFormatFromMs(stopMs - startMs),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                    )
                }
            }

            if (cfg != null &&
                (cfg.button1.isNotEmpty() || cfg.button2.isNotEmpty())
            ) {
                Spacer(Modifier.height(12.dp))
                ProfileButton(label = cfg.button1, link = cfg.button1link)
                if (cfg.button1.isNotEmpty() && cfg.button2.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                }
                ProfileButton(label = cfg.button2, link = cfg.button2link)
            }
        }
    }
}

private fun resolveDiscordImageUrl(rawUrl: String?, strippedUrl: String?): String? {
    if (rawUrl.isNullOrEmpty() || strippedUrl.isNullOrEmpty()) return null
    val normalized = strippedUrl.removePrefix("/")
    return when {
        rawUrl.startsWith("mp:", ignoreCase = true) ||
                normalized.startsWith("attachments/", ignoreCase = true) ||
                normalized.startsWith("external/", ignoreCase = true) ->
            "https://media.discordapp.net/$normalized"
        else -> rawUrl
    }
}

private fun getFormatFromMs(ms: Long): String {
    var remainingMs = ms

    val daysDifference = TimeUnit.MILLISECONDS.toDays(remainingMs)
    remainingMs -= TimeUnit.DAYS.toMillis(daysDifference)
    val hoursDifference = TimeUnit.MILLISECONDS.toHours(remainingMs)
    remainingMs -= TimeUnit.HOURS.toMillis(hoursDifference)
    val minutesDifference = TimeUnit.MILLISECONDS.toMinutes(remainingMs)
    remainingMs -= TimeUnit.MINUTES.toMillis(minutesDifference)
    val secondsDifference = TimeUnit.MILLISECONDS.toSeconds(remainingMs)

    return (if (hoursDifference >= 1) String.format(Locale.US, "%02d:", hoursDifference) else "") +
            String.format(Locale.US, "%02d:%02d", minutesDifference, secondsDifference)
}

private fun formatTime(start: Long?, end: Long? = null): String {
    val startTime = end ?: start ?: return ""
    val endTime = System.currentTimeMillis()

    val difference = if (end != null) (startTime - endTime) else (endTime - startTime)
    if (difference < 0) return "00:00"

    return getFormatFromMs(difference)
}