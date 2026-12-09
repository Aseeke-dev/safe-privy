package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.model.RiskSeverity
import com.example.model.ThemeMode

@Immutable
data class SeverityPalette(
    val lowContainer: Color,
    val lowContent: Color,
    val moderateContainer: Color,
    val moderateContent: Color,
    val highContainer: Color,
    val highContent: Color
) {
    fun colorsFor(severity: RiskSeverity): Pair<Color, Color> = when (severity) {
        RiskSeverity.LOW -> lowContainer to lowContent
        RiskSeverity.MODERATE -> moderateContainer to moderateContent
        RiskSeverity.HIGH -> highContainer to highContent
    }
}

private val LightSeverityPalette = SeverityPalette(
    lowContainer = SeverityLowLightContainer,
    lowContent = SeverityLowLightContent,
    moderateContainer = SeverityModerateLightContainer,
    moderateContent = SeverityModerateLightContent,
    highContainer = SeverityHighLightContainer,
    highContent = SeverityHighLightContent
)

private val DarkSeverityPalette = SeverityPalette(
    lowContainer = SeverityLowDarkContainer,
    lowContent = SeverityLowDarkContent,
    moderateContainer = SeverityModerateDarkContainer,
    moderateContent = SeverityModerateDarkContent,
    highContainer = SeverityHighDarkContainer,
    highContent = SeverityHighDarkContent
)

val LocalSeverityPalette = staticCompositionLocalOf { LightSeverityPalette }

private val SafePrivyLightColorScheme = lightColorScheme(
    primary = TrustBlue700,
    onPrimary = PureWhite,
    primaryContainer = TrustBlue100,
    onPrimaryContainer = TrustBlue900,
    secondary = Slate800,
    onSecondary = PureWhite,
    secondaryContainer = Slate200,
    onSecondaryContainer = Slate950,
    tertiary = SeverityLowLightContent,
    onTertiary = PureWhite,
    tertiaryContainer = SeverityLowLightContainer,
    onTertiaryContainer = SeverityLowLightContent,
    background = Slate50,
    onBackground = Slate950,
    surface = Slate50,
    onSurface = Slate950,
    surfaceVariant = Slate100,
    onSurfaceVariant = Slate600,
    surfaceContainerLowest = PureWhite,
    surfaceContainerLow = PureWhite,
    surfaceContainer = Slate100,
    surfaceContainerHigh = Slate200,
    outline = Slate200,
    outlineVariant = Slate200,
    error = SeverityHighLightContent,
    onError = PureWhite,
    errorContainer = SeverityHighLightContainer,
    onErrorContainer = SeverityHighLightContent
)

private val SafePrivyDarkColorScheme = darkColorScheme(
    primary = TrustBlue400,
    onPrimary = Slate950,
    primaryContainer = TrustBlue900,
    onPrimaryContainer = TrustBlue100,
    secondary = Slate400,
    onSecondary = Slate950,
    secondaryContainer = Slate800,
    onSecondaryContainer = Slate100,
    tertiary = SeverityLowDarkContent,
    onTertiary = Slate950,
    tertiaryContainer = SeverityLowDarkContainer,
    onTertiaryContainer = SeverityLowDarkContent,
    background = Slate950,
    onBackground = Slate50,
    surface = Slate950,
    onSurface = Slate50,
    surfaceVariant = Slate900,
    onSurfaceVariant = Slate400,
    surfaceContainerLowest = Slate950,
    surfaceContainerLow = Slate900,
    surfaceContainer = Slate900,
    surfaceContainerHigh = Slate800,
    outline = Slate800,
    outlineVariant = Slate800,
    error = SeverityHighDarkContent,
    onError = Slate950,
    errorContainer = SeverityHighDarkContainer,
    onErrorContainer = SeverityHighDarkContent
)

val SafePrivyShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun SafePrivyTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val colorScheme = if (darkTheme) SafePrivyDarkColorScheme else SafePrivyLightColorScheme
    val severityPalette = if (darkTheme) DarkSeverityPalette else LightSeverityPalette

    CompositionLocalProvider(LocalSeverityPalette provides severityPalette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            shapes = SafePrivyShapes,
            content = content
        )
    }
}
