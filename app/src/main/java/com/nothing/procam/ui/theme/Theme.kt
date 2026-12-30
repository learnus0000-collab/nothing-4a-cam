package com.nothing.procam.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object NothingPalette {
    val Black = Color(0xFF000000)
    val Surface = Color(0xFF101012)
    val SurfaceElevated = Color(0xFF1A1A1E)
    val PillBg = Color(0xB8111114)
    val Hairline = Color(0xFF2D2D32)
    val White = Color(0xFFFFFFFF)
    val TextSecondary = Color(0xFFA0A0A8)
    val NothingRed = Color(0xFFD71920)
    val FocusLocked = Color(0xFF34C759)
    val FocusScanning = Color(0xFFFFB020)
    val FocusWarning = Color(0xFFFFD60A)
    val AccentCyan = Color(0xFF5AC8FA)
}

private val NothingColorScheme = darkColorScheme(
    primary = NothingPalette.NothingRed,
    onPrimary = NothingPalette.White,
    secondary = NothingPalette.White,
    onSecondary = NothingPalette.Black,
    background = NothingPalette.Black,
    onBackground = NothingPalette.White,
    surface = NothingPalette.Surface,
    onSurface = NothingPalette.White,
    surfaceVariant = NothingPalette.SurfaceElevated,
    onSurfaceVariant = NothingPalette.TextSecondary,
    outline = NothingPalette.Hairline
)

@Composable
fun NothingProCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NothingColorScheme,
        content = content
    )
}
