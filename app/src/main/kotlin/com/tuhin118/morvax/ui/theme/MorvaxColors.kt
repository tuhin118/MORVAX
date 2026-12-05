package com.tuhin118.morvax.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

@Immutable
data class MorvaxColorPalette(
    val deepBackground: Color = Color(0xFF05070A),
    val pureBlack: Color = Color(0xFF000000),
    val surfaceDark: Color = Color(0xFF0A1410),
    val glassSurface: Color = Color(0xCC091611),
    val glassUserSurface: Color = Color(0xCC072419),
    val glassNestedSurface: Color = Color(0xD90E2019),
    val neonGreen: Color = Color(0xFF00FF88),
    val secondaryGreen: Color = Color(0xFF00C878),
    val dimGreen: Color = Color(0xFF063D2A),
    val accentCyan: Color = Color(0xFF33E6FF),
    val textPrimary: Color = Color(0xFFE8FFF3),
    val textSecondary: Color = Color(0xFF8FA99B),
    val borderSubtle: Color = Color(0x3800FF88),
    val borderDim: Color = Color(0x66063D2A),
    val errorRed: Color = Color(0xFFFF4D5A),
    val warningAmber: Color = Color(0xFFFFB020),
    val offlineMuted: Color = Color(0xFF6B8579)
)

val DefaultMorvaxColors = MorvaxColorPalette()
