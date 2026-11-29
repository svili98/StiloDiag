package app.stilodiag.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** One series per chart, so one hue. Red means a fault and nothing else; yellow is the user's own mark. */
class ChartColors(
    val surface: Color, val line: Color, val grid: Color, val ink: Color, val muted: Color,
    val fault: Color, val user: Color,
)

private val lightChart = ChartColors(
    Color(0xFFFCFCFB), Color(0xFF2A78D6), Color(0xFFE1E0D9), Color(0xFF0B0B0B), Color(0xFF52514E),
    Color(0xFFD03B3B), Color(0xFFEDA100)
)
private val darkChart = ChartColors(
    Color(0xFF1A1A19), Color(0xFF3987E5), Color(0xFF2C2C2A), Color(0xFFF0EFEC), Color(0xFFC3C2B7),
    Color(0xFFD03B3B), Color(0xFFC98500)
)

val LocalChartColors = staticCompositionLocalOf { lightChart }

private val light = lightColorScheme(
    primary = Color(0xFF256ABF), onPrimary = Color.White,
    secondaryContainer = Color(0xFFCDE2FB), onSecondaryContainer = Color(0xFF0D366B),
    background = Color(0xFFF9F9F7), surface = Color(0xFFF9F9F7), surfaceContainer = Color(0xFFF1F0EC),
    surfaceContainerHighest = Color(0xFFFCFCFB), surfaceContainerHigh = Color(0xFFFCFCFB), surfaceContainerLow = Color(0xFFFCFCFB),
    onBackground = Color(0xFF0B0B0B), onSurface = Color(0xFF0B0B0B), onSurfaceVariant = Color(0xFF52514E),
    error = Color(0xFFB92F2F), errorContainer = Color(0xFFFBE3E1), onErrorContainer = Color(0xFF5C1212), outlineVariant = Color(0xFFE1E0D9),
)
private val dark = darkColorScheme(
    primary = Color(0xFF6DA7EC), onPrimary = Color(0xFF0B1F3A),
    secondaryContainer = Color(0xFF184F95), onSecondaryContainer = Color(0xFFF0EFEC),
    background = Color(0xFF0D0D0D), surface = Color(0xFF0D0D0D), surfaceContainer = Color(0xFF161615),
    surfaceContainerHighest = Color(0xFF1A1A19), surfaceContainerHigh = Color(0xFF1A1A19), surfaceContainerLow = Color(0xFF1A1A19),
    onBackground = Color(0xFFF0EFEC), onSurface = Color(0xFFF0EFEC), onSurfaceVariant = Color(0xFFC3C2B7),
    error = Color(0xFFFF8A80), errorContainer = Color(0xFF4A1715), onErrorContainer = Color(0xFFFFDAD6), outlineVariant = Color(0xFF2C2C2A),
)

@Composable
fun VehicleTheme(content: @Composable () -> Unit) {
    val isDark = isSystemInDarkTheme()
    androidx.compose.runtime.CompositionLocalProvider(LocalChartColors provides if (isDark) darkChart else lightChart) {
        MaterialTheme(colorScheme = if (isDark) dark else light, content = content)
    }
}
