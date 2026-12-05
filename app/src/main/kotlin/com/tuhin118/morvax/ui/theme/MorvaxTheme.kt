package com.tuhin118.morvax.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import com.tuhin118.morvax.ui.motion.EffectiveMotionConfig

val LocalMorvaxColors = staticCompositionLocalOf { DefaultMorvaxColors }
val LocalMorvaxMotionConfig = staticCompositionLocalOf { EffectiveMotionConfig() }

private val MorvaxDarkColorScheme = darkColorScheme(
    primary = DefaultMorvaxColors.neonGreen,
    onPrimary = DefaultMorvaxColors.deepBackground,
    secondary = DefaultMorvaxColors.secondaryGreen,
    onSecondary = DefaultMorvaxColors.deepBackground,
    tertiary = DefaultMorvaxColors.accentCyan,
    background = DefaultMorvaxColors.deepBackground,
    onBackground = DefaultMorvaxColors.textPrimary,
    surface = DefaultMorvaxColors.surfaceDark,
    onSurface = DefaultMorvaxColors.textPrimary,
    surfaceVariant = DefaultMorvaxColors.dimGreen,
    onSurfaceVariant = DefaultMorvaxColors.textSecondary,
    outline = DefaultMorvaxColors.borderSubtle,
    error = DefaultMorvaxColors.errorRed,
    onError = DefaultMorvaxColors.textPrimary
)

@Composable
fun MorvaxTheme(
    motionConfig: EffectiveMotionConfig = EffectiveMotionConfig(),
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(
        LocalMorvaxColors provides DefaultMorvaxColors,
        LocalMorvaxMotionConfig provides motionConfig
    ) {
        MaterialTheme(
            colorScheme = MorvaxDarkColorScheme,
            typography = MorvaxTypography,
            content = content
        )
    }
}
