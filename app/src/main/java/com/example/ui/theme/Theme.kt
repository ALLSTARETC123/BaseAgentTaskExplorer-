package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val BaseAgentColorScheme = darkColorScheme(
    primary = BaseBlue,
    onPrimary = PureWhite,
    primaryContainer = BaseBlueMuted,
    onPrimaryContainer = BaseBlueGlow,
    secondary = SettlementEmerald,
    onSecondary = VoidBlack,
    secondaryContainer = EmeraldDim,
    onSecondaryContainer = EmeraldBright,
    tertiary = CautionAmber,
    onTertiary = VoidBlack,
    tertiaryContainer = AmberDim,
    onTertiaryContainer = AmberBright,
    error = AlertCrimson,
    onError = PureWhite,
    errorContainer = CrimsonDim,
    onErrorContainer = CrimsonBright,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = SlateSurface,
    onSurface = TextPrimary,
    surfaceVariant = SlateContainer,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = VoidBlack,
    surfaceContainerLow = ObsidianBg,
    surfaceContainer = SlateSurface,
    surfaceContainerHigh = SlateContainer,
    surfaceContainerHighest = SlateElevated,
    outline = HairlineBorder,
    outlineVariant = HairlineSubtle
)

val BaseAgentShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun BaseAgentTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = BaseAgentColorScheme,
        typography = BaseAgentTypography,
        shapes = BaseAgentShapes,
        content = content
    )
}
