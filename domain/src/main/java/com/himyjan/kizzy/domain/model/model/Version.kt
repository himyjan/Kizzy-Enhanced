// https://github.com/Ashinch/ReadYou/blob/main/app/src/main/java/me/ash/reader/data/model/general/Version.kt

package com.himyjan.kizzy.domain.model

import com.himyjan.kizzy.domain.model.release.Release

/**
 * A simple two-part version representation used for update checks.
 */
class Version(numbers: List<String>) {

    private var major: Int = 0
    private var minor: Int = 0

    init {
        major = numbers.getOrNull(0)?.toIntOrNull() ?: 0
        minor = numbers.getOrNull(1)?.toIntOrNull() ?: 0
    }

    constructor() : this(listOf())
    constructor(string: String?) : this(string?.let(::normalizeVersionParts) ?: listOf())

    override fun toString() = "$major.$minor"

    operator fun compareTo(other: Version): Int = when {
        major > other.major -> 1
        major < other.major -> -1
        minor > other.minor -> 1
        minor < other.minor -> -1
        else -> 0
    }

    fun whetherNeedUpdate(current: Version): Boolean = this > current

    companion object {
        private val VERSION_REGEX = Regex("(\\d+)(?:\\.(\\d+))?")

        /**
         * Kizzy release tags may be:
         * - enhanced-156
         * - 6.2-enhanced-156
         * - v6.2-enhanced-156
         * - 6.2.0
         *
         * Update detection is based on the trailing enhanced build number when
         * present, otherwise on the first two numeric components.
         */
        fun normalizeVersionParts(raw: String): List<String> {
            val trimmed = raw.trim()
            val enhancedBuild = Regex("(?:^|[-_])enhanced[-_](\\d+)(?:\\D|$)", RegexOption.IGNORE_CASE)
                .find(trimmed)
                ?.groupValues
                ?.getOrNull(1)

            if (enhancedBuild != null) {
                return listOf("0", enhancedBuild)
            }

            val plainBuild = Regex("(?:^|[-_])(\\d+)$")
                .find(trimmed)
                ?.groupValues
                ?.getOrNull(1)

            if (plainBuild != null && !trimmed.contains('.')) {
                return listOf("0", plainBuild)
            }

            val match = VERSION_REGEX.find(trimmed) ?: return listOf("0", "0")
            return listOf(
                match.groupValues.getOrNull(1) ?: "0",
                match.groupValues.getOrNull(2) ?: "0",
            )
        }
    }
}

fun String?.toVersion(): Version =
    Version(this?.let(Version::normalizeVersionParts) ?: listOf("0", "0"))

fun Release.toVersion(): Version = tagName.toVersion()
