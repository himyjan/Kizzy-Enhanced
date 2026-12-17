package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.domain.model.Game

private const val MIN_MATCH_TITLE_LENGTH = 3
private const val EXACT_MATCH_SCORE = 1000
private const val CONTAINS_IN_CATALOG_BONUS = 500
private const val CONTAINS_IN_NEEDLE_BONUS = 400
private const val ACTIVE_GAME_MAX_AGE_MS = 15L * 60L * 1000L
private val MULTI_WHITESPACE_REGEX = Regex("""\s+""")

/**
 * Supported console and PC container launchers that Console RPC can track automatically.
 */
enum class ConsolePlatform(val displayName: String) {
    /** ARM64 Linux container launcher for PC/Steam titles. */
    DROIDDECK("DroidDeck"),

    /** Yuzu-derived Nintendo Switch emulator family. */
    EDEN("Eden (Switch)"),
}

/**
 * Metadata for a resolved console launcher package.
 *
 * @property spoofed `true` when the package name collides with a benchmark or commercial game
 * and should only be treated as a launcher when spoofed-build detection is enabled.
 */
data class ConsoleAppInfo(
    val platform: ConsolePlatform,
    val packageName: String,
    val spoofed: Boolean,
)

/**
 * Registry of known DroidDeck and Eden/Ruzu launcher packages, including optional
 * package-spoofed builds that share identifiers with benchmarks or games.
 */
object ConsoleAppRegistry {

    // Launcher packages that do not collide with standalone games or benchmarks.
    private val standard: Map<String, ConsolePlatform> = mapOf(
        "com.droiddeck.launcher" to ConsolePlatform.DROIDDECK,
        "dev.eden.eden_emulator" to ConsolePlatform.EDEN,
        "dev.legacy.eden_emulator" to ConsolePlatform.EDEN,
        "dev.eden.eden_nightly" to ConsolePlatform.EDEN,
        "com.myeden.edenemulator" to ConsolePlatform.EDEN,
        "org.ruzu.ruzu_emu" to ConsolePlatform.EDEN,
    )

    // Opt-in packages used by launcher builds to bypass thermal limits or GPU driver blocks.
    private val spoofed: Map<String, ConsolePlatform> = mapOf(
        "com.tencent.ig" to ConsolePlatform.DROIDDECK,
        "com.antutu.benchmark.full" to ConsolePlatform.DROIDDECK,
        "com.ludashi.benchmark" to ConsolePlatform.DROIDDECK,
        "com.miHoYo.Yuanshen" to ConsolePlatform.EDEN,
    )

    /** All standard and spoofed launcher package names. */
    val allPackages: Set<String> by lazy { standard.keys + spoofed.keys }

    /**
     * Resolves [packageName] to a [ConsoleAppInfo], respecting [includeSpoofed].
     */
    fun resolve(packageName: String?, includeSpoofed: Boolean): ConsoleAppInfo? {
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        standard[pkg]?.let { return ConsoleAppInfo(platform = it, packageName = pkg, spoofed = false) }
        if (!includeSpoofed) return null
        spoofed[pkg]?.let { return ConsoleAppInfo(platform = it, packageName = pkg, spoofed = true) }
        return null
    }

    /**
     * Returns `true` if [packageName] is recognized under the given [includeSpoofed] setting.
     */
    fun isKnown(packageName: String?, includeSpoofed: Boolean): Boolean =
        resolve(packageName, includeSpoofed) != null
}

/**
 * In-memory catalog of console games used to match detected titles to cover art and metadata
 * without repeating network requests.
 */
object ConsoleGameCatalog {

    @Volatile
    private var games: List<Game> = emptyList()

    /**
     * Replaces the cached catalog with an immutable, de-duplicated snapshot of [newGames].
     *
     * Games are de-duplicated by title (case-insensitive), keeping the first occurrence so
     * the same title never appears twice in the Console RPC game list even when the remote
     * catalog or an imported file lists it under multiple platforms.
     */
    fun update(newGames: List<Game>) {
        games = newGames.distinctBy { it.game_title.lowercase() }.toList()
    }

    /**
     * Returns the current catalog snapshot.
     */
    fun games(): List<Game> = games

    /**
     * Returns the number of entries in the current catalog snapshot.
     */
    fun size(): Int = games.size

    /**
     * Finds the best catalog match for a detected game [title], preferring exact matches and
     * otherwise the longest substring overlap in either direction.
     */
    fun match(title: String?): Game? {
        val needle = title?.trim()?.lowercase() ?: return null
        if (needle.length < MIN_MATCH_TITLE_LENGTH) return null

        // Capture a local reference so concurrent updates see a consistent snapshot.
        val snapshot = games
        return snapshot
            .mapNotNull { game ->
                val haystack = game.game_title.trim().lowercase()
                if (haystack.length < MIN_MATCH_TITLE_LENGTH) return@mapNotNull null

                val score = when {
                    haystack == needle -> EXACT_MATCH_SCORE
                    haystack.contains(needle) -> CONTAINS_IN_CATALOG_BONUS + needle.length
                    needle.contains(haystack) -> CONTAINS_IN_NEEDLE_BONUS + haystack.length
                    else -> 0
                }
                if (score > 0) game to score else null
            }
            .maxByOrNull { (_, score) -> score }
            ?.first
    }
}

/**
 * Most recent game title observed for a launcher package and when it was updated.
 */
data class ActiveGame(
    val packageName: String,
    val title: String,
    val updatedAt: Long,
)

/**
 * Tracks the latest active game title reported by console launcher notifications in memory,
 * expiring stale entries after [ACTIVE_GAME_MAX_AGE_MS].
 */
object ActiveGameTracker {

    private val lock = Any()

    @Volatile
    private var entry: ActiveGame? = null

    /**
     * Updates the tracked game for [packageName] when [title] is non-blank. Blank updates are
     * ignored so generic launcher status updates do not clobber an active game title.
     */
    fun update(packageName: String, title: String?, nowMs: Long = System.currentTimeMillis()) {
        val cleanPackage = packageName.trim()
        if (cleanPackage.isEmpty()) return
        val cleanedTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: return
        synchronized(lock) {
            entry = ActiveGame(
                packageName = cleanPackage,
                title = cleanedTitle,
                updatedAt = nowMs,
            )
        }
    }

    /**
     * Clears the tracked game if it belongs to [packageName].
     */
    fun clearIfPackage(packageName: String) = synchronized(lock) {
        if (entry?.packageName == packageName) {
            entry = null
        }
    }

    /**
     * Clears any tracked active game entry.
     */
    fun clear() = synchronized(lock) {
        entry = null
    }

    /**
     * Returns the package name of the tracked game if it has not expired at [nowMs].
     */
    fun currentPackage(nowMs: Long = System.currentTimeMillis()): String? {
        val current = entry ?: return null
        if (nowMs - current.updatedAt > ACTIVE_GAME_MAX_AGE_MS) return null
        return current.packageName
    }

    /**
     * Returns the tracked game title for [packageName] if present and fresh at [nowMs].
     */
    fun titleFor(packageName: String, nowMs: Long = System.currentTimeMillis()): String? {
        val current = entry ?: return null
        if (current.packageName != packageName) return null
        if (nowMs - current.updatedAt > ACTIVE_GAME_MAX_AGE_MS) return null
        return current.title
    }
}

/**
 * Extracts a plausible game title from launcher notification fields while filtering out
 * generic launcher labels, prefixes, suffixes, and version strings.
 */
object ConsoleNotificationParser {

    private val genericLabels: Set<String> = setOf(
        "droiddeck", "droid deck", "droiddeck launcher",
        "eden", "eden emulator", "eden (switch)", "ruzu", "ruzu emu",
        "in game", "now playing", "playing", "running", "game running",
        "tap to return to the game", "tap to return",
    )

    private val prefixes: List<String> = listOf(
        "now playing:", "now playing", "playing:", "playing",
        "running:", "running",
    )

    private val suffixes: List<String> = listOf(
        " is running", " is playing", " - running",
    )

    /**
     * Evaluates notification text fields in priority order and returns the first cleaned game
     * title, or `null` if none represent a concrete game.
     */
    fun pickTitle(
        title: String?,
        text: String?,
        bigText: String?,
        subText: String?,
    ): String? {
        for (candidate in listOf(title, bigText, text, subText)) {
            clean(candidate)?.let { return it }
        }
        return null
    }

    private fun clean(raw: String?): String? {
        var value = raw?.trim()?.replace(MULTI_WHITESPACE_REGEX, " ") ?: return null
        if (value.isEmpty()) return null

        val lower = value.lowercase()
        if (lower in genericLabels) return null

        for (prefix in prefixes) {
            if (lower.startsWith(prefix)) {
                value = value.substring(prefix.length)
                    .trimStart(':', ' ', '-', '–', '—')
                    .trim()
                break
            }
        }

        val postPrefixLower = value.lowercase()
        for (suffix in suffixes) {
            if (postPrefixLower.endsWith(suffix)) {
                value = value.dropLast(suffix.length).trim()
                break
            }
        }

        val normalizedLower = value.lowercase()
        if (value.length < 2 || normalizedLower in genericLabels) return null
        // Reject pure numeric/version strings (e.g., "1.0", "2026") that are not game titles.
        if (value.all { it.isDigit() || it == '.' }) return null
        return value
    }
}