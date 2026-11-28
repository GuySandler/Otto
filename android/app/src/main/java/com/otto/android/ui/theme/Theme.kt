package com.otto.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * The one Otto palette — the Android twin of web/base.css tokens.
 * One dark theme, one accent, 1px muted borders, no Material defaults.
 */
object OttoColors {
    val BG = Color(0xFF0B0E13)
    val SURFACE = Color(0xFF121721)
    val SURFACE2 = Color(0xFF171D28)
    val LINE = Color(0xFF232B38)
    val TEXT = Color(0xFFE8ECF2)
    val DIM = Color(0xFF8B93A3)
    val ACCENT = Color(0xFFE8E35F)
    val WARN = Color(0xFFE5A54B)
    val ERROR = Color(0xFFE57373)
    val OK = Color(0xFF7BC96F)
}

private val OttoScheme = darkColorScheme(
    primary = OttoColors.ACCENT,
    onPrimary = Color(0xFF171405),
    primaryContainer = OttoColors.SURFACE2,
    onPrimaryContainer = OttoColors.ACCENT,
    secondary = OttoColors.DIM,
    onSecondary = OttoColors.BG,
    secondaryContainer = OttoColors.SURFACE2,
    onSecondaryContainer = OttoColors.TEXT,
    tertiary = OttoColors.OK,
    onTertiary = Color(0xFF0D1E0D),
    background = OttoColors.BG,
    onBackground = OttoColors.TEXT,
    surface = OttoColors.SURFACE,
    onSurface = OttoColors.TEXT,
    surfaceVariant = OttoColors.SURFACE2,
    onSurfaceVariant = OttoColors.DIM,
    surfaceDim = OttoColors.BG,
    surfaceContainer = OttoColors.SURFACE,
    surfaceContainerHigh = OttoColors.SURFACE2,
    surfaceContainerHighest = OttoColors.SURFACE2,
    outline = OttoColors.LINE,
    outlineVariant = OttoColors.LINE,
    error = OttoColors.ERROR,
    onError = Color(0xFF2A0D0D),
    errorContainer = OttoColors.ERROR.copy(alpha = 0.14f),
    onErrorContainer = OttoColors.ERROR,
)

/** One dark theme for the whole app; typography stays the platform default (system font). */
@Composable
fun OttoAppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = OttoScheme, content = content)
}
