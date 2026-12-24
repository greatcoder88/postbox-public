package app.clearsms.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import app.clearsms.domain.model.ThemeMode

/**
 * Curated fallback palette (teal primary / indigo secondary) used when
 * Material You dynamic color is unavailable (pre-Android 12) or disabled.
 */
private val LightScheme =
    lightColorScheme(
        primary = Color(0xFF006B60),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFB8F3E8),
        onPrimaryContainer = Color(0xFF00201C),
        secondary = Color(0xFF3E52A8),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFDDE1FF),
        onSecondaryContainer = Color(0xFF001158),
        tertiary = Color(0xFF2E6B3A),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFBFF0C2),
        onTertiaryContainer = Color(0xFF002209),
        background = Color(0xFFF6FAF9),
        onBackground = Color(0xFF141C1A),
        surface = Color(0xFFF6FAF9),
        onSurface = Color(0xFF141C1A),
        surfaceVariant = Color(0xFFDAE6E2),
        onSurfaceVariant = Color(0xFF3E4A47),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF0F6F4),
        surfaceContainer = Color(0xFFE9F1EE),
        surfaceContainerHigh = Color(0xFFE2ECE8),
        surfaceContainerHighest = Color(0xFFDBE6E2),
        outline = Color(0xFF6B7773),
        outlineVariant = Color(0xFFC3D0CC),
    )

private val DarkScheme =
    darkColorScheme(
        primary = Color(0xFF2DD4BF),
        onPrimary = Color(0xFF003731),
        primaryContainer = Color(0xFF005048),
        onPrimaryContainer = Color(0xFF9EF5E8),
        secondary = Color(0xFFB8C4FF),
        onSecondary = Color(0xFF0C2278),
        secondaryContainer = Color(0xFF263B92),
        onSecondaryContainer = Color(0xFFDDE1FF),
        tertiary = Color(0xFF8EDB98),
        onTertiary = Color(0xFF063911),
        tertiaryContainer = Color(0xFF1D5226),
        onTertiaryContainer = Color(0xFFBFF0C2),
        background = Color(0xFF0B100F),
        onBackground = Color(0xFFE3ECEA),
        surface = Color(0xFF0B100F),
        onSurface = Color(0xFFE3ECEA),
        surfaceVariant = Color(0xFF2A3633),
        onSurfaceVariant = Color(0xFFB7C6C2),
        surfaceContainerLowest = Color(0xFF070B0A),
        surfaceContainerLow = Color(0xFF121917),
        surfaceContainer = Color(0xFF17201E),
        surfaceContainerHigh = Color(0xFF1E2926),
        surfaceContainerHighest = Color(0xFF263330),
        outline = Color(0xFF7B8B86),
        outlineVariant = Color(0xFF2E3B37),
    )

/** App theme: Material You dynamic color on Android 12+, teal/indigo fallback otherwise. */
@Composable
fun ClearSmsTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val darkTheme =
        when (themeMode) {
            ThemeMode.SYSTEM -> isSystemInDarkTheme()
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
    val colorScheme =
        when {
            dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                val context = LocalContext.current
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            }

            darkTheme -> {
                DarkScheme
            }

            else -> {
                LightScheme
            }
        }
    val semanticAmountColors = if (darkTheme) SemanticAmountColors.Dark else SemanticAmountColors.Light
    CompositionLocalProvider(LocalSemanticAmountColors provides semanticAmountColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = ClearSmsTypography,
            shapes = ClearSmsShapes,
            content = content,
        )
    }
}
