package com.jarvisvoice.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

/**
 * ثيم جارفيس 5.0 — داكن دائماً (التطبيق عربي أولاً وزجاجي داكن مثل الأورب).
 * اتجاه RTL يُفعَّل من MainActivity عبر LocalLayoutDirection.
 */
private val JarvisColorScheme = darkColorScheme(
    primary = JarvisColors.CyanRing,
    onPrimary = JarvisColors.MicDark,
    primaryContainer = JarvisColors.GlowNavy,
    onPrimaryContainer = JarvisColors.CyanWave,
    secondary = JarvisColors.CyanWave,
    onSecondary = JarvisColors.MicDark,
    background = JarvisColors.Background,
    onBackground = JarvisColors.TextPrimary,
    surface = JarvisColors.Surface,
    onSurface = JarvisColors.TextPrimary,
    surfaceVariant = JarvisColors.SurfaceHigh,
    onSurfaceVariant = JarvisColors.TextSecondary,
    outline = JarvisColors.Line,
    error = JarvisColors.ErrorRed,
    onError = JarvisColors.TextPrimary,
)

@Composable
fun JarvisTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = JarvisColorScheme,
        typography = JarvisTypography,
        content = content,
    )
}
