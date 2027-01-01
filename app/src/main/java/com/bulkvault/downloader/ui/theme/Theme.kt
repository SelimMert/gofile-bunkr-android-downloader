package com.bulkvault.downloader.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDark = Color(0xFF0B1020)
val SurfaceDark = Color(0xFF131B31)
val SurfaceElevated = Color(0xFF1B2542)
val AccentCyan = Color(0xFF38BDF8)
val AccentIndigo = Color(0xFF818CF8)
val SuccessGreen = Color(0xFF34D399)
val WarningAmber = Color(0xFFFBBF24)
val ErrorCoral = Color(0xFFF87171)
val TextPrimary = Color(0xFFF8FAFC)
val TextMuted = Color(0xFF94A3B8)

private val BulkVaultColorScheme = darkColorScheme(
    primary = AccentCyan,
    onPrimary = Color(0xFF05131F),
    secondary = AccentIndigo,
    onSecondary = Color(0xFF0D1025),
    background = BgDark,
    onBackground = TextPrimary,
    surface = SurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = TextMuted,
    error = ErrorCoral,
    onError = Color(0xFF280606)
)

@Composable
fun BulkVaultTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = BulkVaultColorScheme,
        content = content
    )
}
