package org.mlm.mages.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.mlm.mages.platform.getDynamicColorScheme
import org.mlm.mages.ui.animation.LocalReduceMotion
import org.mlm.mages.ui.util.LocalUse24HourTime

object AppColors {
    val Purple80 = Color(0xFFD0BCFF)
    val PurpleGrey80 = Color(0xFFCCC2DC)
    val Pink80 = Color(0xFFEFB8C8)
    val Purple40 = Color(0xFF6650a4)
    val PurpleGrey40 = Color(0xFF625b71)
    val Pink40 = Color(0xFF7D5260)
    val Verified = Color(0xFF4CAF50)
}

private val DarkColorScheme = darkColorScheme(
    primary = AppColors.Purple80,
    secondary = AppColors.PurpleGrey80,
    tertiary = AppColors.Pink80,

    surface = Color(0xFF1A1C1E),
    onSurface = Color(0xFFE2E2E6),
    surfaceVariant = Color(0xFF44474E),
    onSurfaceVariant = Color(0xFFC4C6D0),

    surfaceBright = Color(0xFF38393E),
    surfaceDim = Color(0xFF121318),
    surfaceContainerLowest = Color(0xFF0C0E13),
    surfaceContainerLow = Color(0xFF1A1C22),
    surfaceContainer = Color(0xFF1E2025),
    surfaceContainerHigh = Color(0xFF282A2F),
    surfaceContainerHighest = Color(0xFF33353A),

    background = Color(0xFF0F1114),
    onBackground = Color(0xFFE2E2E6),
    primaryContainer = Color(0xFF4F378B),
    onPrimaryContainer = Color(0xFFEADDFF),
    secondaryContainer = Color(0xFF36424C),
    onSecondaryContainer = Color(0xFFDCE7F1),
    tertiaryContainer = Color(0xFF633B48),
    onTertiaryContainer = Color(0xFFFFD8E4)
)

/**
 * Foregrounds for the true-black theme: pure white on black is the worst case
 * for AMOLED burn-in, and these still clear AAA contrast against black.
 */
private val OledForeground = Color(0xFFA9A9A9)
private val OledForegroundVariant = Color(0xFFA1A1A1)

private val LightColorScheme = lightColorScheme(
    primary = AppColors.Purple40,
    secondary = AppColors.PurpleGrey40,
    tertiary = AppColors.Pink40,

    surface = Color(0xFFFDF8FF),
    onSurface = Color(0xFF1C1B1F),
    surfaceVariant = Color(0xFFE7E0EB),
    onSurfaceVariant = Color(0xFF49454E),

    surfaceBright = Color(0xFFFDF8FF),
    surfaceDim = Color(0xFFDDD8E0),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F2FA),
    surfaceContainer = Color(0xFFF3EDF7),
    surfaceContainerHigh = Color(0xFFECE6F0),
    surfaceContainerHighest = Color(0xFFE6E0E9),

    background = Color(0xFFFAFAFC),
    onBackground = Color(0xFF1C1B1F),
    primaryContainer = Color(0xFFEADDFF),
    onPrimaryContainer = Color(0xFF21005D),
    secondaryContainer = Color(0xFFDDE6EE),
    onSecondaryContainer = Color(0xFF1B2732),
    tertiaryContainer = Color(0xFFFFD8E4),
    onTertiaryContainer = Color(0xFF31111D)
)

fun appTypography(fontFamily: FontFamily): Typography {
    val base = Typography(fontFamily = fontFamily)
    return base.copy(
        headlineLarge = base.headlineLarge.copy(fontWeight = FontWeight.Bold),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        bodyLarge = base.bodyLarge.copy(letterSpacing = 0.5.sp)
    )
}

val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun MainTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColors: Boolean = true,
    oledBlack: Boolean = false,
    oledGreyRamp: Boolean = false,
    dimOledForegrounds: Boolean = false,
    use24HourTime: Boolean = true,
    fontFamily: FontFamily = FontFamily.Default,
    reduceMotion: Boolean = false,
    content: @Composable () -> Unit
) {
    val baseScheme = getDynamicColorScheme(darkTheme, dynamicColors)
        ?: if (darkTheme) DarkColorScheme else LightColorScheme

    // OLED override (only in dark mode, can reuse in other apps too).
    // Two flavours: the grey ramp keeps a hint of depth between surfaces, while
    // the default collapses the whole ramp to true black and relies on
    // outline/outlineVariant to separate them.
    val colorScheme = if (darkTheme && oledBlack) {
        if (oledGreyRamp) {
            baseScheme.copy(
                onBackground = if (dimOledForegrounds) OledForeground else baseScheme.onBackground,
                onSurface = if (dimOledForegrounds) OledForeground else baseScheme.onSurface,
                onSurfaceVariant = if (dimOledForegrounds) OledForegroundVariant else baseScheme.onSurfaceVariant,
                background = Color.Black,
                surface = Color.Black,
                surfaceDim = Color.Black,
                surfaceBright = Color(0xFF1A1A1A),
                surfaceContainerLowest = Color.Black,
                surfaceContainerLow = Color(0xFF0A0A0A),
                surfaceContainer = Color(0xFF121212),
                surfaceContainerHigh = Color(0xFF1A1A1A),
                surfaceContainerHighest = Color(0xFF222222),
                surfaceVariant = Color(0xFF121212),
                outline = Color(0xFF2E2E2E),
                outlineVariant = Color(0xFF1A1A1A),
                scrim = Color.Black,
            )
        } else {
            baseScheme.copy(
                onBackground = if (dimOledForegrounds) OledForeground else baseScheme.onBackground,
                onSurface = if (dimOledForegrounds) OledForeground else baseScheme.onSurface,
                onSurfaceVariant = if (dimOledForegrounds) OledForegroundVariant else baseScheme.onSurfaceVariant,
                background = Color.Black,
                surface = Color.Black,
                surfaceDim = Color.Black,
                surfaceBright = Color.Black,
                surfaceContainerLowest = Color.Black,
                surfaceContainerLow = Color.Black,
                surfaceContainer = Color.Black,
                surfaceContainerHigh = Color.Black,
                surfaceContainerHighest = Color.Black,
                surfaceVariant = Color(0xFF0C0C0C),
                outline = Color(0xFF3A3A3A),
                outlineVariant = Color(0xFF242424),
                scrim = Color.Black,
            )
        }
    } else {
        baseScheme
    }

    MaterialExpressiveTheme(
        colorScheme = colorScheme,
        typography = remember(fontFamily) { appTypography(fontFamily) },
        shapes = AppShapes,
    ) {
        CompositionLocalProvider(
            LocalUse24HourTime provides use24HourTime,
            LocalReduceMotion provides reduceMotion,
        ) {
            content()
        }
    }
}
