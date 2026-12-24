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
        primary = Color(0xFFE04F2F),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFFFE5DD),
        onPrimaryContainer = Color(0xFF3B0E04),
        secondary = Color(0xFF475569),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFE8ECF2),
        onSecondaryContainer = Color(0xFF1E293B),
        tertiary = Color(0xFF15803D),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFDCFCE7),
        onTertiaryContainer = Color(0xFF052E16),
        background = Color(0xFFF5F6F8),
        onBackground = Color(0xFF111318),
        surface = Color(0xFFF5F6F8),
        onSurface = Color(0xFF111318),
        surfaceVariant = Color(0xFFE7E9EE),
        onSurfaceVariant = Color(0xFF525866),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFFFFFFF),
        surfaceContainer = Color(0xFFF0F2F5),
        surfaceContainerHigh = Color(0xFFE7EAF0),
        surfaceContainerHighest = Color(0xFFDEE2EA),
        outline = Color(0xFF868E9C),
        outlineVariant = Color(0xFFDADEE6),
    )

private val DarkScheme =
    darkColorScheme(
        primary = Color(0xFFFF6B4A),
        onPrimary = Color(0xFF2B0A03),
        primaryContainer = Color(0xFF3A1E18),
        onPrimaryContainer = Color(0xFFFFB4A3),
        secondary = Color(0xFFA8B3C7),
        onSecondary = Color(0xFF161C26),
        secondaryContainer = Color(0xFF242A36),
        onSecondaryContainer = Color(0xFFDDE3EF),
        tertiary = Color(0xFF4ADE80),
        onTertiary = Color(0xFF052E16),
        tertiaryContainer = Color(0xFF123822),
        onTertiaryContainer = Color(0xFFBBF7D0),
        background = Color(0xFF0F1115),
        onBackground = Color(0xFFF1F3F7),
        surface = Color(0xFF0F1115),
        onSurface = Color(0xFFF1F3F7),
        surfaceVariant = Color(0xFF222731),
        onSurfaceVariant = Color(0xFF9AA3B2),
        surfaceContainerLowest = Color(0xFF0A0C0F),
        surfaceContainerLow = Color(0xFF151820),
        surfaceContainer = Color(0xFF181B22),
        surfaceContainerHigh = Color(0xFF1F232D),
        surfaceContainerHighest = Color(0xFF272C38),
        outline = Color(0xFF5E6676),
        outlineVariant = Color(0xFF2A2F3A),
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
