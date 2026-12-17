/*
 *  ******************************************************************
 *  *  * Copyright (C) 2026
 *  *  * FrostedGlassSpec.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 */
package com.himyjan.kizzy.ui.frosted

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The three dials that control every frosted-glass surface in the app.
 *
 * Keep this object immutable so changing a value always invalidates the
 * remember keys in [FrostedBackdrop] / [FrostedSurface] and recomposes cleanly.
 *
 * @property blurRadiusPx Pixel radius used by the API 37.2+ backdrop blur. Higher values
 * soften more background detail but cost more GPU sampling work.
 * @property surfaceAlpha Alpha of the translucent tint painted over the blurred backdrop.
 * Raise this first (not the blur radius) when text legibility is poor.
 * @property borderAlpha Alpha of the hairline rim that simulates the "caught light" glass edge.
 * @property cornerRadius Default corner radius applied by [FrostedSurface].
 * @property borderWidth Width of the glass rim. 1.dp is the visual sweet spot.
 * @property nativeBackdropEnabled Master switch for API 37.2+ native backdrop effects.
 * Disable globally on low-end devices without touching every call site.
 */
@Immutable
data class FrostedGlassSpec(
    val blurRadiusPx: Float = 28f,
    val surfaceAlpha: Float = 0.56f,
    val borderAlpha: Float = 0.16f,
    val cornerRadius: Dp = 24.dp,
    val borderWidth: Dp = 1.dp,
    val nativeBackdropEnabled: Boolean = true,
)

/**
 * A fully-resolved frosted spec for a concrete surface instance.
 *
 * Unlike [FrostedGlassSpec] (the global baseline), this value is role- and theme-aware:
 * every wrapper (dialog, banner, drawer, list item...) remembers one of these so a single
 * screen never has to hard-code the three dials.
 */
@Immutable
data class TunedFrostedSpec(
    val blurRadiusPx: Float,
    val surfaceAlpha: Float,
    val borderAlpha: Float,
    val cornerRadius: Dp,
    val borderWidth: Dp = 1.dp,
    val backdropEnabled: Boolean = true,
)

/**
 * Semantic role of a frosted surface. Each role has its own readability/performance
 * trade-off: banners stay smooth while content scrolls, modals prioritise contrast,
 * and large side panels keep a lower blur radius for slide animations.
 */
enum class FrostedRole {
    /** Pinned top bar / collapsible header / announcement banner. */
    TOP_BANNER,

    /** Floating popup, dropdown, or menu anchored to a trigger. */
    POPUP,

    /** Wide navigation drawer / side sheet that slides over the page. */
    SIDE_PANEL,

    /** Dialog or ModalBottomSheet — high-priority, must stay readable. */
    MODAL,

    /** Inset list card / row sitting on a frosted container. */
    LIST_ITEM,
}

/**
 * App-wide baseline. Override once at the root via
 * `CompositionLocalProvider(LocalFrostedGlassSpec provides mySpec) { ... }`
 * to retune every frosted surface without editing feature screens.
 */
val LocalFrostedGlassSpec = staticCompositionLocalOf { FrostedGlassSpec() }

/**
 * Master switch for frosted glass, default ON. Provided at the app root so a single
 * preference toggle can disable native backdrop blur on every surface without editing
 * call sites. When false, surfaces fall back to a nearly-opaque tint for full legibility.
 */
val LocalFrostedGlassEnabled = staticCompositionLocalOf { true }

/**
 * Resolves the three dials for [role] and the active theme brightness.
 *
 * The role deltas below are applied to the injected [FrostedGlassSpec] baseline so a
 * global override still propagates everywhere:
 *  - TOP_BANNER: slightly lower blur (scroll frames), softer border.
 *  - POPUP: slightly higher blur, stronger rim so small surfaces stand out.
 *  - SIDE_PANEL: lowest blur (large area + slide animation), higher alpha for nav text.
 *  - MODAL: highest blur + alpha to protect buttons/forms over busy media.
 *  - LIST_ITEM: minimal blur/alpha so rows don't turn into a solid slab.
 *
 * Dark themes get +0.04 alpha and +0.04 border to prevent dark surfaces turning into
 * muddy grey slabs over bright highlights.
 *
 * @param role Semantic surface role.
 * @param darkTheme Whether the active Material 3 theme is dark.
 * @param base Global baseline; defaults to [LocalFrostedGlassSpec].
 */
@Composable
fun rememberTunedFrostedSpec(
    role: FrostedRole,
    darkTheme: Boolean = isSystemInDarkTheme(),
    base: FrostedGlassSpec = LocalFrostedGlassSpec.current,
): TunedFrostedSpec {
    // Role-specific multipliers/offsets expressed relative to the global baseline.
    val roleBlur = when (role) {
        FrostedRole.TOP_BANNER -> 0.93f
        FrostedRole.POPUP -> 1.07f
        FrostedRole.SIDE_PANEL -> 0.86f
        FrostedRole.MODAL -> 1.14f
        FrostedRole.LIST_ITEM -> 0.70f
    }
    val roleAlpha = when (role) {
        FrostedRole.TOP_BANNER -> 0.02f
        FrostedRole.POPUP -> -0.02f
        FrostedRole.SIDE_PANEL -> 0.02f
        FrostedRole.MODAL -> 0.08f
        FrostedRole.LIST_ITEM -> -0.06f
    }
    val roleBorder = when (role) {
        FrostedRole.TOP_BANNER -> 0.00f
        FrostedRole.POPUP -> 0.06f
        FrostedRole.SIDE_PANEL -> 0.04f
        FrostedRole.MODAL -> 0.08f
        FrostedRole.LIST_ITEM -> -0.04f
    }
    val roleRadius = when (role) {
        FrostedRole.TOP_BANNER -> 20.dp
        FrostedRole.POPUP -> 20.dp
        FrostedRole.SIDE_PANEL -> 24.dp
        FrostedRole.MODAL -> 28.dp
        FrostedRole.LIST_ITEM -> 16.dp
    }

    val themeAlpha = if (darkTheme) 0.04f else 0f
    val themeBorder = if (darkTheme) 0.04f else 0f

    return TunedFrostedSpec(
        blurRadiusPx = base.blurRadiusPx * roleBlur,
        surfaceAlpha = (base.surfaceAlpha + roleAlpha + themeAlpha).coerceIn(0.15f, 0.82f),
        borderAlpha = (base.borderAlpha + roleBorder + themeBorder).coerceIn(0.05f, 0.4f),
        cornerRadius = roleRadius,
        borderWidth = base.borderWidth,
        backdropEnabled = base.nativeBackdropEnabled,
    )
}

/**
 * Converts a role- and theme-tuned preset into the canonical [FrostedGlassSpec] carried by
 * [LocalFrostedGlassSpec]. This lets a role preset be provided once at a subtree root and
 * consumed directly by every descendant surface without each screen duplicating the dials.
 */
fun frostedSpecForRole(
    role: FrostedRole,
    darkTheme: Boolean,
): FrostedGlassSpec {
    val tuned = rememberTunedSpecForRole(role, darkTheme)
    return FrostedGlassSpec(
        blurRadiusPx = tuned.blurRadiusPx,
        surfaceAlpha = tuned.surfaceAlpha,
        borderAlpha = tuned.borderAlpha,
        cornerRadius = tuned.cornerRadius,
        borderWidth = tuned.borderWidth,
        nativeBackdropEnabled = tuned.backdropEnabled,
    )
}

/** Pure (non-composable) role preset used by [frostedSpecForRole]. */
private fun rememberTunedSpecForRole(role: FrostedRole, darkTheme: Boolean): TunedFrostedSpec {
    val blur = when (role) {
        FrostedRole.TOP_BANNER -> 26f
        FrostedRole.POPUP -> 30f
        FrostedRole.SIDE_PANEL -> 24f
        FrostedRole.MODAL -> 32f
        FrostedRole.LIST_ITEM -> 20f
    }
    val alpha = when (role) {
        FrostedRole.TOP_BANNER -> if (darkTheme) 0.62f else 0.58f
        FrostedRole.POPUP -> if (darkTheme) 0.60f else 0.54f
        FrostedRole.SIDE_PANEL -> if (darkTheme) 0.64f else 0.58f
        FrostedRole.MODAL -> if (darkTheme) 0.68f else 0.64f
        FrostedRole.LIST_ITEM -> if (darkTheme) 0.60f else 0.54f
    }
    val border = when (role) {
        FrostedRole.TOP_BANNER -> if (darkTheme) 0.18f else 0.12f
        FrostedRole.POPUP -> if (darkTheme) 0.22f else 0.16f
        FrostedRole.SIDE_PANEL -> if (darkTheme) 0.20f else 0.14f
        FrostedRole.MODAL -> if (darkTheme) 0.24f else 0.18f
        FrostedRole.LIST_ITEM -> if (darkTheme) 0.20f else 0.14f
    }
    val radius = when (role) {
        FrostedRole.TOP_BANNER -> 20.dp
        FrostedRole.POPUP -> 20.dp
        FrostedRole.SIDE_PANEL -> 24.dp
        FrostedRole.MODAL -> 28.dp
        FrostedRole.LIST_ITEM -> 16.dp
    }
    return TunedFrostedSpec(blur, alpha, border, radius)
}

/**
 * Convenience accessor for the preset of a [role] under the current light/dark theme.
 * Read-only and stable, so it is safe to call from any composable or lambda.
 */
@Composable
@ReadOnlyComposable
fun frostedSpec(
    role: FrostedRole,
    darkTheme: Boolean = isSystemInDarkTheme(),
): FrostedGlassSpec = frostedSpecForRole(role = role, darkTheme = darkTheme)
