package com.carlink.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

/**
 * Relay Outback Dark palette — tuned for zero-glare night driving on the 768x820 portrait display.
 */
private val DarkColorScheme =
    darkColorScheme(
        primary = Color(0xFF38BDF8), // Crisp automotive sky-cyan
        onPrimary = Color(0xFF06202E),
        primaryContainer = Color(0xFF0C3B52),
        onPrimaryContainer = Color(0xFFBAE6FD),
        secondary = Color(0xFF94A3B8), // Cool slate secondary
        onSecondary = Color(0xFF0F172A),
        secondaryContainer = Color(0xFF1E293B),
        onSecondaryContainer = Color(0xFFE2E8F0),
        tertiary = Color(0xFFFBBF24), // Warm amber warning/highlight
        onTertiary = Color(0xFF2D1C00),
        tertiaryContainer = Color(0xFF452C00),
        onTertiaryContainer = Color(0xFFFEF3C7),
        error = Color(0xFFEF4444),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFF7F1D1D),
        onErrorContainer = Color(0xFFFEE2E2),
        background = Color(0xFF080B10),
        onBackground = Color(0xFFF1F5F9),
        surface = Color(0xFF0A0E14), // Deep obsidian night slate
        onSurface = Color(0xFFF1F5F9),
        surfaceContainerLowest = Color(0xFF05070B),
        surfaceContainerLow = Color(0xFF0B0F16),
        surfaceContainer = Color(0xFF131A24), // Sculpted dark slate card
        surfaceContainerHigh = Color(0xFF1B2432), // Elevated pill / tile
        surfaceContainerHighest = Color(0xFF243042),
        surfaceVariant = Color(0xFF1A2331),
        onSurfaceVariant = Color(0xFF94A3B8),
        outline = Color(0xFF475569),
        outlineVariant = Color(0xFF222F40),
        scrim = Color(0xCC000000),
        inverseSurface = Color(0xFFE2E8F0),
        inverseOnSurface = Color(0xFF0F172A),
        inversePrimary = Color(0xFF0284C7),
    )

@Composable
fun CarlinkTheme(
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme =
        if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            dynamicDarkColorScheme(androidx.compose.ui.platform.LocalContext.current)
        } else {
            DarkColorScheme
        }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = CarlinkTypography,
        content = content,
    )
}

val CarlinkTypography =
    Typography(
        displayLarge = Typography().displayLarge.copy(fontWeight = FontWeight.Bold),
        headlineMedium = Typography().headlineMedium.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = Typography().titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = Typography().titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = Typography().labelLarge.copy(fontWeight = FontWeight.Medium),
    )

object AutomotiveDimens {
    val ButtonMinHeight = 64.dp
    val ButtonPaddingHorizontal = 20.dp
    val ButtonPaddingVertical = 16.dp
    val IconSize = 26.dp
}
