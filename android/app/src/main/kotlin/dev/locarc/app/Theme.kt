package dev.locarc.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle

// The website's palette (src/styles.css) as Material 3 roles, so the phone and the website read as one product.
private val Light =
    lightColorScheme(
        primary = Color(0xFF0B7A75),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFD6EFED),
        onPrimaryContainer = Color(0xFF0A4A47),
        inversePrimary = Color(0xFF2BB3AA),
        secondary = Color(0xFF5A6573),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFD6EFED),
        onSecondaryContainer = Color(0xFF0A4A47),
        tertiary = Color(0xFFA86400),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFBE9CF),
        onTertiaryContainer = Color(0xFF4F2F00),
        background = Color(0xFFF3F5F7),
        onBackground = Color(0xFF11171D),
        surface = Color(0xFFF3F5F7),
        onSurface = Color(0xFF11171D),
        surfaceVariant = Color(0xFFEAEEF2),
        onSurfaceVariant = Color(0xFF5A6573),
        surfaceTint = Color(0xFF0B7A75),
        inverseSurface = Color(0xFF1C242B),
        inverseOnSurface = Color(0xFFE5EAEF),
        error = Color(0xFFC2362B),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFBE3E1),
        onErrorContainer = Color(0xFF7A1D16),
        outline = Color(0xFF7A8592),
        outlineVariant = Color(0xFFD6DCE3),
        surfaceBright = Color(0xFFFFFFFF),
        surfaceDim = Color(0xFFDDE3E9),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFEEF1F4),
        surfaceContainer = Color(0xFFEAEEF2),
        surfaceContainerHigh = Color(0xFFE3E8ED),
        surfaceContainerHighest = Color(0xFFDDE3E9),
    )

private val Dark =
    darkColorScheme(
        primary = Color(0xFF2BB3AA),
        onPrimary = Color(0xFF06201E),
        primaryContainer = Color(0xFF123735),
        onPrimaryContainer = Color(0xFFA8E6E0),
        inversePrimary = Color(0xFF0B7A75),
        secondary = Color(0xFF96A2AE),
        onSecondary = Color(0xFF0E1317),
        secondaryContainer = Color(0xFF123735),
        onSecondaryContainer = Color(0xFFA8E6E0),
        tertiary = Color(0xFFE0A030),
        onTertiary = Color(0xFF2A1A00),
        tertiaryContainer = Color(0xFF3D2A08),
        onTertiaryContainer = Color(0xFFFBE0B0),
        background = Color(0xFF0E1317),
        onBackground = Color(0xFFE5EAEF),
        surface = Color(0xFF0E1317),
        onSurface = Color(0xFFE5EAEF),
        surfaceVariant = Color(0xFF1C242B),
        onSurfaceVariant = Color(0xFF96A2AE),
        surfaceTint = Color(0xFF2BB3AA),
        inverseSurface = Color(0xFFE5EAEF),
        inverseOnSurface = Color(0xFF151B21),
        error = Color(0xFFEF5B4F),
        onError = Color(0xFF2D0705),
        errorContainer = Color(0xFF4D1712),
        onErrorContainer = Color(0xFFFFDAD5),
        outline = Color(0xFF6B7681),
        outlineVariant = Color(0xFF29323B),
        surfaceBright = Color(0xFF232C34),
        surfaceDim = Color(0xFF0E1317),
        surfaceContainerLowest = Color(0xFF0A0E11),
        surfaceContainerLow = Color(0xFF12181D),
        surfaceContainer = Color(0xFF151B21),
        surfaceContainerHigh = Color(0xFF1C242B),
        surfaceContainerHighest = Color(0xFF232C34),
    )

@Composable
fun LocarcTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}

/** A state's colour, as the website's Health chips use them. A state always carries its word too. */
enum class Tone { Ok, Warn, Crit, Off }

@Composable
fun Tone.color(): Color {
    val dark = isSystemInDarkTheme()
    return when (this) {
        Tone.Ok -> if (dark) Color(0xFF3FB871) else Color(0xFF1F8A4C)
        Tone.Warn -> if (dark) Color(0xFFE0A030) else Color(0xFFA86400)
        Tone.Crit -> MaterialTheme.colorScheme.error
        Tone.Off -> if (dark) Color(0xFF6B7681) else Color(0xFF8A94A1)
    }
}

/** Figures that line up down a column. */
val Tabular = TextStyle(fontFeatureSettings = "tnum")
