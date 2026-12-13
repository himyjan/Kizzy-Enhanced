/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * WideColor.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of himyjan
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.preference

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.toArgb

/**
 * Stable, serializable identifiers for the color spaces we can round-trip losslessly.
 *
 * We deliberately keep our own enum instead of persisting [androidx.compose.ui.graphics.colorspace.ColorSpace]
 * objects: the wire form must be platform independent and must not depend on ColorSpace
 * identity, whose instance set can change across Compose versions.
 */
enum class WideColorSpaceKey(val id: String, val label: String) {
    SRGB("srgb", "sRGB"),
    EXTENDED_SRGB("extended-srgb", "Extended sRGB"),
    DISPLAY_P3("display-p3", "Display P3"),
    BT2020_HLG("bt2020-hlg", "BT.2020 HLG");

    /** Compose color space used when rebuilding a live [Color] for rendering. */
    val composeColorSpace: androidx.compose.ui.graphics.colorspace.ColorSpace
        get() = when (this) {
            SRGB -> ColorSpaces.Srgb
            EXTENDED_SRGB -> ColorSpaces.ExtendedSrgb
            DISPLAY_P3 -> ColorSpaces.DisplayP3
            BT2020_HLG -> ColorSpaces.Bt2020Hlg
        }

    companion object {
        fun fromId(id: String): WideColorSpaceKey =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: SRGB
    }
}

/**
 * Lossless description of a single theme role color.
 *
 * The channel values are stored in [space] as floats (so Extended sRGB values > 1f and
 * P3/HLG values survive), while [toArgb] produces the clamped 8-bit sRGB fallback for
 * legacy Int consumers. This keeps the *display* color and the *persisted* Int in
 * separate layers: a wide-gamut pick is never clipped before it reaches the screen or
 * the picker, only when an Int-only API needs it.
 *
 * Serialization is CSS `color()` compatible for wide spaces and `#RRGGBB` for opaque
 * sRGB, so a value copied out of the picker can be pasted straight back in.
 */
data class WideColor(
    val space: WideColorSpaceKey = WideColorSpaceKey.SRGB,
    val red: Float,
    val green: Float,
    val blue: Float,
    val alpha: Float = 1f,
) {
    val colorSpaceLabel: String get() = space.label

    /** Live Compose color with its explicit color space preserved (no 8-bit packing). */
    fun toComposeColor(): Color = Color(
        red = red,
        green = green,
        blue = blue,
        alpha = alpha,
        colorSpace = space.composeColorSpace,
    )

    /** Clamped 8-bit sRGB ARGB fallback for legacy Int consumers. */
    fun toArgb(): Int = toComposeColor().toArgb()

    /**
     * True when the value cannot survive 8-bit sRGB storage untouched: either a channel
     * is outside 0..1 in its own space (Extended sRGB) or its sRGB conversion lands
     * outside 0..1 (P3 / BT.2020 HLG out of the sRGB gamut).
     */
    val isOutOfSrgbGamut: Boolean
        get() {
            if (red !in 0f..1f || green !in 0f..1f || blue !in 0f..1f) return true
            if (space == WideColorSpaceKey.SRGB) return false
            val srgb = toComposeColor().convert(ColorSpaces.Srgb)
            return srgb.red !in 0f..1f || srgb.green !in 0f..1f || srgb.blue !in 0f..1f
        }

    /** CSS-compatible string that [parse] can read back losslessly. */
    fun serialize(): String = if (space == WideColorSpaceKey.SRGB && alpha >= 1f) {
        val a = toArgb()
        val r = (a shr 16) and 0xFF
        val g = (a shr 8) and 0xFF
        val b = a and 0xFF
        "#%02X%02X%02X".format(r, g, b)
    } else {
        "color(${space.id} ${fmt(red)} ${fmt(green)} ${fmt(blue)} / ${fmt(alpha)})"
    }

    companion object {
        private fun fmt(value: Float): String {
            val rounded = (value * 10000f).toInt() / 10000f
            return if (rounded == rounded.toInt().toFloat()) rounded.toInt().toString() else rounded.toString()
        }

        /** From an opaque/translucent 8-bit sRGB ARGB int. */
        fun fromArgb(argb: Int): WideColor {
            val c = Color(argb)
            return WideColor(WideColorSpaceKey.SRGB, c.red, c.green, c.blue, c.alpha)
        }

        /** From a live Compose color; keeps the explicit color space when recognized. */
        fun from(color: Color): WideColor {
            val space = when (color.colorSpace) {
                ColorSpaces.DisplayP3 -> WideColorSpaceKey.DISPLAY_P3
                ColorSpaces.ExtendedSrgb -> WideColorSpaceKey.EXTENDED_SRGB
                ColorSpaces.Bt2020Hlg -> WideColorSpaceKey.BT2020_HLG
                else -> WideColorSpaceKey.SRGB
            }
            return WideColor(space, color.red, color.green, color.blue, color.alpha)
        }

        /** Parses either `#RRGGBB`/`#AARRGGBB` or a CSS `color(...)` string. */
        fun parse(text: String?): WideColor? {
            if (text.isNullOrBlank()) return null
            val raw = text.trim()
            if (raw.startsWith("#")) {
                val hex = raw.removePrefix("#")
                if (!hex.matches(Regex("^[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$"))) return null
                // Match the existing parser convention: 8 digits are RRGGBBAA.
                val argb = if (hex.length == 6) {
                    (0xFF000000L or hex.toLong(16)).toInt()
                } else {
                    val rr = hex.substring(0, 2)
                    val gg = hex.substring(2, 4)
                    val bb = hex.substring(4, 6)
                    val aa = hex.substring(6, 8)
                    ("$aa$rr$gg$bb").toLong(16).toInt()
                }
                return fromArgb(argb)
            }
            return parseCssColor(raw)
        }

        private fun parseCssColor(raw: String): WideColor? {
            val lower = raw.lowercase()
            if (!lower.startsWith("color(") || !lower.endsWith(")")) return null
            val inside = lower.removePrefix("color(").removeSuffix(")").trim()
            val spaceToken = inside.substringBefore(' ').trim()
            val rest = inside.substringAfter(' ').trim()
            val space = when (spaceToken.removePrefix("--")) {
                "srgb" -> WideColorSpaceKey.SRGB
                "extended-srgb" -> WideColorSpaceKey.EXTENDED_SRGB
                "display-p3" -> WideColorSpaceKey.DISPLAY_P3
                "bt2020-hlg", "rec2020-hlg" -> WideColorSpaceKey.BT2020_HLG
                else -> return null
            }

            val colorPart = rest.substringBefore('/').trim()
            val alphaPart = if ('/' in rest) rest.substringAfter('/').trim() else null
            val tokens = colorPart.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
            if (tokens.size != 3) return null

            fun channel(token: String): Float? {
                val isPercent = token.endsWith("%")
                val n = token.removeSuffix("%").toFloatOrNull() ?: return null
                return if (isPercent) n / 100f else n
            }

            val r = channel(tokens[0]) ?: return null
            val g = channel(tokens[1]) ?: return null
            val b = channel(tokens[2]) ?: return null
            val a = alphaPart?.let { channel(it) } ?: 1f
            return WideColor(space, r, g, b, a.coerceIn(0f, 1f))
        }
    }
}
