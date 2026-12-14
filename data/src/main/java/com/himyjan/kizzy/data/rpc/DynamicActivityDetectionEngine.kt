package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.data.remote.GamesApi
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L
private const val EMPTY_OR_ERROR_BACKOFF_MS = 5L * 60L * 1000L
private val WHITESPACE_REGEX = Regex("""\s+""")

/**
 * Represents a matched game or AI assistant application for automatic RPC detection.
 */
data class DetectedActivityApp(
    val displayName: String,
    val packageName: String,
    val iconUrl: String? = null,
    val applicationId: String? = null,
)

/**
 * Wire DTO returned by the remote game preset endpoint.
 */
@Serializable
data class GamePresetDto(
    val label: String = "",
    val title: String = "",
    val link: String = "",
)

/**
 * Normalized game preset entry used for title lookup and icon resolution.
 */
data class GamePresetEntry(
    val label: String,
    val title: String,
    val iconUrl: String?,
)

/**
 * Abstraction for loading remote or test game preset entries.
 */
fun interface GamePresetProvider {
    suspend fun fetchGamePresets(): List<GamePresetEntry>
}

/**
 * Fetches game presets from the configured HTTP endpoint using Ktor.
 */
@Singleton
class ApiGamePresetProvider @Inject constructor(
    private val httpClient: HttpClient,
    @GamesApi private val gamesApiUrl: String,
) : GamePresetProvider {

    private val ignoredTitles = setOf("updatecheck", "broadcastobj")

    override suspend fun fetchGamePresets(): List<GamePresetEntry> {
        if (gamesApiUrl.isBlank()) return emptyList()
        val response: List<GamePresetDto> = httpClient.get(gamesApiUrl).body()
        return response.mapNotNull { dto ->
            val title = dto.title.trim()
            val link = dto.link.trim()
            if (title.isEmpty() || title.lowercase() in ignoredTitles) return@mapNotNull null
            val validIconUrl = link.takeIf {
                it.startsWith("https://", ignoreCase = true) ||
                    it.startsWith("http://", ignoreCase = true)
            }
            GamePresetEntry(
                label = dto.label.trim(),
                title = title,
                iconUrl = validIconUrl,
            )
        }
    }
}

/**
 * Hilt binding module for [GamePresetProvider].
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class GamePresetProviderModule {

    @Binds
    @Singleton
    abstract fun bindGamePresetProvider(
        impl: ApiGamePresetProvider,
    ): GamePresetProvider
}

/**
 * Identifies active games against cached remote presets and matches known AI assistant apps.
 */
@Singleton
class DynamicActivityDetectionEngine @Inject constructor(
    private val gamePresetProvider: GamePresetProvider,
) {
    private val cacheMutex = Mutex()
    private var cachedGamesByNormalizedTitle: Map<String, GamePresetEntry> = emptyMap()
    private var lastFetchMs: Long = 0L
    private var lastFetchSucceeded: Boolean = false

    private val knownAiApps = mapOf(
        "com.openai.chatgpt" to "ChatGPT",
        "com.google.android.apps.bard" to "Gemini",
        "com.anthropic.claude" to "Claude",
        "com.microsoft.copilot" to "Microsoft Copilot",
        "ai.perplexity.app.android" to "Perplexity",
    )

    /**
     * Matches [appName] or [queryOrPackageName] against cached game presets.
     */
    suspend fun identifyGame(queryOrPackageName: String, appName: String? = null): DetectedActivityApp? {
        if (queryOrPackageName.isBlank() && appName.isNullOrBlank()) return null
        val presetsByTitle = getGamePresetsCached()

        val candidates = listOfNotNull(appName, queryOrPackageName)
            .map { normalizeTitle(it) }
            .filter { it.isNotEmpty() }

        for (candidate in candidates) {
            presetsByTitle[candidate]?.let { match ->
                return DetectedActivityApp(
                    displayName = match.title,
                    packageName = queryOrPackageName,
                    iconUrl = match.iconUrl,
                )
            }
        }
        return null
    }

    /**
     * Returns a [DetectedActivityApp] if [packageName] is a recognized AI assistant app.
     */
    fun identifyAiApp(packageName: String): DetectedActivityApp? =
        knownAiApps[packageName]?.let { displayName ->
            DetectedActivityApp(displayName = displayName, packageName = packageName)
        }

    /**
     * Refreshes cached game presets, optionally bypassing the TTL cache.
     */
    suspend fun refreshPresets(force: Boolean = true) {
        getGamePresetsCached(force = force)
    }

    private suspend fun getGamePresetsCached(force: Boolean = false): Map<String, GamePresetEntry> =
        cacheMutex.withLock {
            val now = System.currentTimeMillis()
            val ttlMs = if (lastFetchSucceeded && cachedGamesByNormalizedTitle.isNotEmpty()) {
                CACHE_TTL_MS
            } else {
                // Back off on empty or failed fetches so a 2s app-detection loop never hammers games.json.
                EMPTY_OR_ERROR_BACKOFF_MS
            }
            if (!force && lastFetchMs != 0L && (now - lastFetchMs) < ttlMs) {
                return@withLock cachedGamesByNormalizedTitle
            }

            val fetched = try {
                gamePresetProvider.fetchGamePresets()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            // Record lastFetchMs on every attempt so empty or failed responses obey EMPTY_OR_ERROR_BACKOFF_MS.
            lastFetchMs = now
            if (!fetched.isNullOrEmpty()) {
                val updated = LinkedHashMap<String, GamePresetEntry>()
                for (entry in fetched) {
                    val key = normalizeTitle(entry.title)
                    if (key.isNotEmpty()) {
                        updated.putIfAbsent(key, entry)
                    }
                }
                cachedGamesByNormalizedTitle = updated
                lastFetchSucceeded = true
            } else {
                lastFetchSucceeded = false
            }
            cachedGamesByNormalizedTitle
        }

    private fun normalizeTitle(raw: String): String =
        raw.trim().lowercase().replace(WHITESPACE_REGEX, " ")
}