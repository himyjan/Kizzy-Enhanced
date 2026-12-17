/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ColorInputParser.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import com.himyjan.kizzy.preference.WideColor
import java.util.Locale

/**
 * Result of parsing a pasted color string into a lossless [WideColor].
 *
 * @property color the parsed color with its explicit color space preserved, ready to be
 *   rendered in-gamut. Persist [wide] instead of packing this with [toArgb].
 * @property formatLabel short human-readable format name (e.g. "sRGB Hex", "CMYK → sRGB").
 * @property note optional status hint (e.g. "Unlisted Pantone code: using fallback sRGB preview").
 * @property wide the lossless color (space + float channels) for persistence.
 * @property colorSpaceLabel human-readable color space of [color] (shown in the picker).
 * @property outOfGamutForSrgb true when the value would be clipped by 8-bit sRGB storage.
 */
data class ParsedColorResult(
    val color: Color,
    val formatLabel: String,
    val note: String? = null,
    val wide: WideColor = WideColor.from(color),
    val colorSpaceLabel: String = wide.colorSpaceLabel,
    val outOfGamutForSrgb: Boolean = wide.isOutOfSrgbGamut,
)

/**
 * Curated sRGB approximations for common Pantone spot colors. The official Pantone
 * Matching System tables are proprietary/licensed, so we ship a small curated preset
 * table and fall back to a deterministic sRGB preview for any unlisted PMS code.
 */
private val KNOWN_PANTONE_RGB: Map<String, Long> = mapOf(
    "185 C" to 0xFFE4002B,
    "186 C" to 0xFFC8102E,
    "286 C" to 0xFF0033A0,
    "2945 C" to 0xFF005587,
    "300 C" to 0xFF005EB8,
    "348 C" to 0xFF00843D,
    "354 C" to 0xFF00B140,
    "116 C" to 0xFFFFCD00,
    "1235 C" to 0xFFFFB81C,
    "021 C" to 0xFFFE5000,
    "2587 C" to 0xFF5F259F,
    "2728 C" to 0xFF0057B8,
    "485 C" to 0xFFDA291C,
    "7548 C" to 0xFFFFB81C,
    "BLACK 6 C" to 0xFF101820,
    "COOL GRAY 11 C" to 0xFF53565A,
    "WHITE" to 0xFFFFFFFF,
    "BLACK" to 0xFF000000,
)

/**
 * Parses a pasted color string into an sRGB [Color].
 *
 * Accepted formats:
 * - sRGB hex: `#6750A4`, `#FF6750A4` (6 or 8 hex digits; 8-digit is #AARRGGBB)
 * - sRGB function: `rgb(103, 80, 164)`, `rgba(103, 80, 164, 0.5)`, `rgb(40%, 31%, 64%)`
 * - CMYK: `cmyk(37%, 51%, 0%, 36%)` or `37, 51, 0, 36` (0..100% or 0.0..1.0)
 * - Pantone: `PANTONE 185 C`, `PMS 286 C`, `185 C`, `185 U`
 * - CSS wide gamut: `color(display-p3 0.96 0.24 0.18)`, `color(srgb ...)`,
 *   `color(--extended-srgb 1.25 0.4 0.1)`, `color(bt2020-hlg ...)`
 *
 * Returns null for empty or unparsable input; never throws on malformed text.
 */
fun parseColorInput(rawInput: String): ParsedColorResult? {
    val text = rawInput.trim()
    if (text.isEmpty()) return null

    parseHexSrgb(text)?.let { return it }
    parseRgbFunction(text)?.let { return it }
    parseCssWideColor(text)?.let { return it }
    parseCmyk(text)?.let { return it }
    parsePantone(text)?.let { return it }

    return null
}

/**
 * CSS `color(...)` in an explicit space. Parsing stays lossless: the float channels and
 * the space are kept in [WideColor] so a P3/Extended-sRGB/HLG value is never clipped into
 * 8-bit sRGB before it reaches the preview. A clamping note is surfaced when the value
 * cannot round-trip through the Int fallback.
 */
private fun parseCssWideColor(input: String): ParsedColorResult? {
    if (!input.lowercase(Locale.ROOT).startsWith("color(")) return null
    val wide = WideColor.parse(input) ?: return null
    val note = if (wide.isOutOfSrgbGamut) {
        "Outside 8-bit sRGB — kept losslessly in ${wide.colorSpaceLabel}"
    } else {
        null
    }
    return ParsedColorResult(
        color = wide.toComposeColor(),
        formatLabel = "CSS ${wide.colorSpaceLabel}",
        note = note,
        wide = wide,
        colorSpaceLabel = wide.colorSpaceLabel,
        outOfGamutForSrgb = wide.isOutOfSrgbGamut,
    )
}

/** #RRGGBB or #AARRGGBB → sRGB. */
private fun parseHexSrgb(input: String): ParsedColorResult? {
    val cleaned = input.removePrefix("#").trim()
    if (!cleaned.matches(Regex("^[0-9a-fA-F]{6}([0-9a-fA-F]{2})?$"))) return null

    val argbLong = if (cleaned.length == 6) {
        0xFF000000L or cleaned.toLong(16)
    } else {
        // #RRGGBBAA → #AARRGGBB
        val rr = cleaned.substring(0, 2)
        val gg = cleaned.substring(2, 4)
        val bb = cleaned.substring(4, 6)
        val aa = cleaned.substring(6, 8)
        ("$aa$rr$gg$bb").toLong(16)
    }

    val a = ((argbLong shr 24) and 0xFF) / 255f
    val r = ((argbLong shr 16) and 0xFF) / 255f
    val g = ((argbLong shr 8) and 0xFF) / 255f
    val b = (argbLong and 0xFF) / 255f

    return ParsedColorResult(
        color = Color(red = r, green = g, blue = b, alpha = a, colorSpace = ColorSpaces.Srgb),
        formatLabel = "sRGB Hex",
    )
}

/** rgb(...) / rgba(...) → sRGB. Channels may be 0..255 or 0%..100%. */
private fun parseRgbFunction(input: String): ParsedColorResult? {
    val lower = input.lowercase(Locale.ROOT).trim()
    if (!lower.startsWith("rgb")) return null

    val inside = lower
        .removePrefix("rgba")
        .removePrefix("rgb")
        .trim()
        .removeSurrounding("(", ")")
    val parts = inside.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.size < 3) return null

    fun parseChannel(token: String): Float? {
        val isPercent = token.endsWith("%")
        val number = token.removeSuffix("%").toFloatOrNull() ?: return null
        return if (isPercent) {
            (number / 100f).coerceIn(0f, 1f)
        } else if (number <= 1f) {
            number.coerceIn(0f, 1f)
        } else {
            (number / 255f).coerceIn(0f, 1f)
        }
    }

    val r = parseChannel(parts[0]) ?: return null
    val g = parseChannel(parts[1]) ?: return null
    val b = parseChannel(parts[2]) ?: return null
    val alpha = if (parts.size >= 4) {
        parseChannel(parts[3]) ?: 1f
    } else {
        1f
    }

    return ParsedColorResult(
        color = Color(red = r, green = g, blue = b, alpha = alpha, colorSpace = ColorSpaces.Srgb),
        formatLabel = "sRGB",
    )
}

/** cmyk(...) or "C, M, Y, K" → sRGB. Values 0..100% or 0.0..1.0. */
private fun parseCmyk(input: String): ParsedColorResult? {
    val lower = input.lowercase(Locale.ROOT).trim()
    val hasCmykKeyword = lower.contains("cmyk")
    val cleaned = lower
        .removePrefix("cmyk")
        .trim()
        .removeSurrounding("(", ")")

    val tokens = cleaned.split(',', ';', ' ')
        .map { it.trim().removeSuffix("%") }
        .filter { it.isNotEmpty() }

    // Require 4 channels and either the cmyk keyword or commas so plain numbers
    // (e.g. a hex without #) are not accidentally misread as CMYK.
    if (tokens.size != 4) return null
    if (!hasCmykKeyword && !lower.contains(',')) return null

    val values = tokens.map { raw ->
        val n = raw.toFloatOrNull() ?: return null
        if (n > 1f) (n / 100f).coerceIn(0f, 1f) else n.coerceIn(0f, 1f)
    }

    val c = values[0]
    val m = values[1]
    val y = values[2]
    val k = values[3]

    // Standard CMYK → sRGB conversion.
    val r = (1f - c) * (1f - k)
    val g = (1f - m) * (1f - k)
    val b = (1f - y) * (1f - k)

    return ParsedColorResult(
        color = Color(
            red = r.coerceIn(0f, 1f),
            green = g.coerceIn(0f, 1f),
            blue = b.coerceIn(0f, 1f),
            alpha = 1f,
            colorSpace = ColorSpaces.Srgb,
        ),
        formatLabel = "CMYK → sRGB",
        note = "Converted to display sRGB approximation",
    )
}

/** PANTONE / PMS / "<num> [C|U]" → sRGB via curated table, else deterministic fallback. */
private fun parsePantone(input: String): ParsedColorResult? {
    val normalized = input
        .uppercase(Locale.ROOT)
        .replace(Regex("^PANTONE\\s+"), "")
        .replace(Regex("^PMS\\s+"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    KNOWN_PANTONE_RGB[normalized]?.let { argb ->
        val r = ((argb shr 16) and 0xFF) / 255f
        val g = ((argb shr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        return ParsedColorResult(
            color = Color(red = r, green = g, blue = b, alpha = 1f, colorSpace = ColorSpaces.Srgb),
            formatLabel = "Pantone ($normalized)",
            note = "Mapped from built-in spot table to sRGB",
        )
    }

    // Deterministic fallback for unlisted Pantone codes so pasting still yields a
    // valid preview color instead of an error.
    if (normalized.matches(Regex("^[A-Z0-9-]+(\\s+[CUXMP])?$"))) {
        val hash = normalized.fold(0) { acc, ch -> (acc * 31 + ch.code) and 0xFFFFFF }
        val r = (((hash shr 16) and 0xFF) / 255f).coerceIn(0.15f, 0.9f)
        val g = (((hash shr 8) and 0xFF) / 255f).coerceIn(0.15f, 0.9f)
        val b = ((hash and 0xFF) / 255f).coerceIn(0.15f, 0.9f)
        return ParsedColorResult(
            color = Color(red = r, green = g, blue = b, alpha = 1f, colorSpace = ColorSpaces.Srgb),
            formatLabel = "Pantone ($normalized)",
            note = "Unlisted Pantone code: using fallback sRGB preview",
        )
    }

    return null
}
