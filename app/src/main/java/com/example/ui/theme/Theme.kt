package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val SmartClickerDarkColorScheme =
    darkColorScheme(
        primary = EmeraldBright,
        onPrimary = OnEmeraldBright,
        primaryContainer = EmeraldContainerDark,
        onPrimaryContainer = OnEmeraldContainerDark,
        secondary = CyanPulse,
        onSecondary = OnCyanPulse,
        secondaryContainer = CyanContainerDark,
        onSecondaryContainer = OnCyanContainerDark,
        tertiary = AmberAlert,
        onTertiary = OnAmberAlert,
        tertiaryContainer = AmberContainerDark,
        onTertiaryContainer = OnAmberContainerDark,
        error = CrimsonErrorDark,
        onError = OnCrimsonErrorDark,
        errorContainer = CrimsonContainerDark,
        onErrorContainer = OnCrimsonContainerDark,
        background = ObsidianBg,
        onBackground = SlateInkLight,
        surface = ObsidianSurface,
        onSurface = SlateInkLight,
        surfaceVariant = ObsidianSurfaceContainer,
        onSurfaceVariant = SlateMutedLight,
        surfaceContainerLowest = ObsidianBg,
        surfaceContainerLow = ObsidianSurfaceLow,
        surfaceContainer = ObsidianSurfaceContainer,
        surfaceContainerHigh = ObsidianSurfaceHigh,
        surfaceContainerHighest = ObsidianSurfaceHigh,
        outline = ObsidianOutline,
        outlineVariant = ObsidianOutlineVariant,
    )

private val SmartClickerLightColorScheme =
    lightColorScheme(
        primary = EmeraldDeep,
        onPrimary = OnEmeraldDeep,
        primaryContainer = EmeraldContainerLight,
        onPrimaryContainer = OnEmeraldContainerLight,
        secondary = CyanDeep,
        onSecondary = OnCyanDeep,
        secondaryContainer = CyanContainerLight,
        onSecondaryContainer = OnCyanContainerLight,
        tertiary = AmberDeep,
        onTertiary = OnAmberDeep,
        tertiaryContainer = AmberContainerLight,
        onTertiaryContainer = OnAmberContainerLight,
        error = CrimsonErrorLight,
        onError = OnCrimsonErrorLight,
        errorContainer = CrimsonContainerLight,
        onErrorContainer = OnCrimsonContainerLight,
        background = DaylightBg,
        onBackground = SlateInkDark,
        surface = DaylightSurface,
        onSurface = SlateInkDark,
        surfaceVariant = DaylightSurfaceContainer,
        onSurfaceVariant = SlateMutedDark,
        surfaceContainerLowest = DaylightSurface,
        surfaceContainerLow = DaylightSurfaceLow,
        surfaceContainer = DaylightSurfaceContainer,
        surfaceContainerHigh = DaylightSurfaceHigh,
        surfaceContainerHighest = DaylightSurfaceHigh,
        outline = DaylightOutline,
        outlineVariant = DaylightOutlineVariant,
    )

val SmartClickerShapes =
    Shapes(
        small = RoundedCornerShape(10.dp),
        medium = RoundedCornerShape(16.dp),
        large = RoundedCornerShape(22.dp),
        extraLarge = RoundedCornerShape(28.dp),
    )

@Composable
fun SmartClickerTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme =
        if (darkTheme) SmartClickerDarkColorScheme else SmartClickerLightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = SmartClickerTypography,
        shapes = SmartClickerShapes,
        content = content,
    )
}
