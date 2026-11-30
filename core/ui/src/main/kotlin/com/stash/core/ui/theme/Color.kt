package com.stash.core.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// ── Brand constants (shared by both themes) ────────────────────────────────
val StashPurple = Color(0xFF8B5CF6)
val StashPurpleLight = Color(0xFFA78BFA)
val StashPurpleDark = Color(0xFF7C3AED)
val StashCyan = Color(0xFF06B6D4)
val StashCyanLight = Color(0xFF22D3EE)
val StashCyanDark = Color(0xFF0891B2)
val StashSpotifyGreen = Color(0xFF1DB954)
val StashYouTubeRed = Color(0xFFFF0033)
// Last.fm brand red — the Sync-tab Last.fm source card's brand bar (issue #255).
val StashLastfmRed = Color(0xFFD51007)
val StashError = Color(0xFFEF4444)
val StashWarning = Color(0xFFF59E0B)
val StashSuccess = Color(0xFF10B981)

// ── Dark theme palette (Cards Rule 6: higher is lighter, neutral ramp) ─────
val StashBackground = Color(0xFF0A0A0D)
val StashSurface = Color(0xFF141419)
val StashElevatedSurface = Color(0xFF1E1E26)

// ── AMOLED (pure-black dark) ───────────────────────────────────────────────
// Backgrounds and surfaces go to true #000000 so OLED pixels switch off;
// only the raised-container tier keeps a dim lift for hierarchy.
val StashAmoledSurfaceHigh = Color(0xFF14141A)
val StashTextPrimary = Color(0xFFF4F4F6)
val StashTextSecondary = Color(0xFFA1A1AA)
val StashTextTertiary = Color(0xFF71717A)
val StashGlassBackground = Color(0x0AFFFFFF)
val StashGlassBackgroundHover = Color(0x14FFFFFF)
val StashGlassBorder = Color(0x12FFFFFF)
val StashGlassBorderBright = Color(0x26FFFFFF)

// ── Light theme palette (Cards: neutral grey canvas + pure white cards) ───
val StashBackgroundLight = Color(0xFFF5F5F7)      // quiet neutral grey canvas (bg-canvas)
val StashSurfaceLight = Color(0xFFFFFFFF)          // pure white cards (bg-surface)
val StashElevatedSurfaceLight = Color(0xFFFAFAFC)  // raised controls on cards (bg-raised)
val StashTextPrimaryLight = Color(0xFF111114)      // high-contrast neutral ink (text-fg)
val StashTextSecondaryLight = Color(0xFF52525B)    // muted neutral secondary (text-fg-muted)
val StashTextTertiaryLight = Color(0xFF71717A)     // subtle metadata/icons (text-fg-subtle)
val StashGlassBackgroundLight = Color(0xFFFFFFFF)  // crisp white card fill
val StashGlassBackgroundHoverLight = Color(0xFFF4F4F5)
val StashGlassBorderLight = Color(0x14000000)      // 8% neutral hairline divider
val StashGlassBorderBrightLight = Color(0x24000000)

@Immutable
data class StashExtendedColors(
    val spotifyGreen: Color = StashSpotifyGreen,
    val youtubeRed: Color = StashYouTubeRed,
    val lastfmRed: Color = StashLastfmRed,
    val cyan: Color = StashCyan,
    val cyanLight: Color = StashCyanLight,
    val cyanDark: Color = StashCyanDark,
    val purpleLight: Color = StashPurpleLight,
    val purpleDark: Color = StashPurpleDark,
    val elevatedSurface: Color = StashElevatedSurface,
    val glassBackground: Color = StashGlassBackground,
    val glassBackgroundHover: Color = StashGlassBackgroundHover,
    val glassBorder: Color = StashGlassBorder,
    val glassBorderBright: Color = StashGlassBorderBright,
    val textTertiary: Color = StashTextTertiary,
    val warning: Color = StashWarning,
    val success: Color = StashSuccess,
)

/** Dark-theme instance of extended colors (current default). */
val StashExtendedColorsDark = StashExtendedColors()

/** Light-theme instance of extended colors — cream/lavender palette. */
val StashExtendedColorsLight = StashExtendedColors(
    elevatedSurface = StashElevatedSurfaceLight,
    glassBackground = StashGlassBackgroundLight,
    glassBackgroundHover = StashGlassBackgroundHoverLight,
    glassBorder = StashGlassBorderLight,
    glassBorderBright = StashGlassBorderBrightLight,
    textTertiary = StashTextTertiaryLight,
    // Brand colors (spotify/youtube/cyan/purple variants) stay identical —
    // they're identity markers, not theme-dependent.
)

val LocalStashColors = staticCompositionLocalOf { StashExtendedColorsDark }
