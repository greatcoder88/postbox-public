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
        primary = Color(0xFF1D4ED8),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFF0F2D6B),
        onPrimaryContainer = Color(0xFFFFFFFF),
        secondary = Color(0xFF2563EB),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFE0ECFF),
        onSecondaryContainer = Color(0xFF0F2D6B),
        tertiary = Color(0xFF059669),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFD1FAE5),
        onTertiaryContainer = Color(0xFF064E3B),
        background = Color(0xFFF3F6FC),
        onBackground = Color(0xFF0F172A),
        surface = Color(0xFFF3F6FC),
        onSurface = Color(0xFF0F172A),
        surfaceVariant = Color(0xFFE6EDF8),
        onSurfaceVariant = Color(0xFF475569),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFFFFFFF),
        surfaceContainer = Color(0xFFFFFFFF),
        surfaceContainerHigh = Color(0xFFEAF0FA),
        surfaceContainerHighest = Color(0xFFDFE8F6),
        outline = Color(0xFF94A3B8),
        outlineVariant = Color(0xFFD8E2F0),
    )

private val DarkScheme =
    darkColorScheme(
        primary = Color(0xFF3B82F6),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFF173A8A),
        onPrimaryContainer = Color(0xFFEFF6FF),
        secondary = Color(0xFF60A5FA),
        onSecondary = Color(0xFF0B1E4A),
        secondaryContainer = Color(0xFF1E325C),
        onSecondaryContainer = Color(0xFFDBEAFE),
        tertiary = Color(0xFF34D399),
        onTertiary = Color(0xFF022C22),
        tertiaryContainer = Color(0xFF064E3B),
        onTertiaryContainer = Color(0xFFD1FAE5),
        background = Color(0xFF0B1120),
        onBackground = Color(0xFFF8FAFC),
        surface = Color(0xFF0B1120),
        onSurface = Color(0xFFF8FAFC),
        surfaceVariant = Color(0xFF1A2540),
        onSurfaceVariant = Color(0xFF94A3B8),
        surfaceContainerLowest = Color(0xFF070C18),
        surfaceContainerLow = Color(0xFF10182B),
        surfaceContainer = Color(0xFF131D33),
        surfaceContainerHigh = Color(0xFF1A2642),
        surfaceContainerHighest = Color(0xFF223154),
        outline = Color(0xFF475569),
        outlineVariant = Color(0xFF233252),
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
