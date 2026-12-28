package com.fastlan.qingzhou.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Monochrome black/white controls on the sakura-pink surface; icon tiles keep their blush tint.
private val LightColors = lightColorScheme(
    primary = Color(0xFF1A1A1A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFEAEAEA),
    onPrimaryContainer = Color(0xFF1A1A1A),
    secondary = Color(0xFF3A3A3A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF1F1F1),
    onSecondaryContainer = Color(0xFF1A1A1A),
    tertiary = Color(0xFF4A4A4A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFECECEC),
    onTertiaryContainer = Color(0xFF1A1A1A),
    background = Color(0xFFFFF1F5),
    onBackground = Color(0xFF1A1A1A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A1A1A),
    surfaceVariant = Color(0xFFFBE9EF),
    onSurfaceVariant = Color(0xFF6B6B6B),
    surfaceTint = Color(0xFF1A1A1A),
    inverseSurface = Color(0xFF1A1A1A),
    inverseOnSurface = Color(0xFFF5F5F5),
    inversePrimary = Color(0xFFE0E0E0),
    outline = Color(0xFFA8A8A8),
    outlineVariant = Color(0xFFE8E8E8),
    scrim = Color(0xFF000000),
    error = Color(0xFF333333),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFEAEAEA),
    onErrorContainer = Color(0xFF1A1A1A)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFF5F5F5),
    onPrimary = Color(0xFF141414),
    primaryContainer = Color(0xFF2E2E2E),
    onPrimaryContainer = Color(0xFFF5F5F5),
    secondary = Color(0xFFCCCCCC),
    onSecondary = Color(0xFF141414),
    secondaryContainer = Color(0xFF2A2A2A),
    onSecondaryContainer = Color(0xFFF0F0F0),
    tertiary = Color(0xFFC2C2C2),
    onTertiary = Color(0xFF141414),
    tertiaryContainer = Color(0xFF303030),
    onTertiaryContainer = Color(0xFFF0F0F0),
    background = Color(0xFF22171C),
    onBackground = Color(0xFFF2E4E9),
    surface = Color(0xFF1B1B1B),
    onSurface = Color(0xFFF2F2F2),
    surfaceVariant = Color(0xFF2C2126),
    onSurfaceVariant = Color(0xFFB5B5B5),
    surfaceTint = Color(0xFFF5F5F5),
    inverseSurface = Color(0xFFF2F2F2),
    inverseOnSurface = Color(0xFF1A1A1A),
    inversePrimary = Color(0xFF1A1A1A),
    outline = Color(0xFF777777),
    outlineVariant = Color(0xFF3A3A3A),
    scrim = Color(0xFF000000),
    error = Color(0xFFE0E0E0),
    onError = Color(0xFF141414),
    errorContainer = Color(0xFF2E2E2E),
    onErrorContainer = Color(0xFFF0F0F0)
)

private val AppTypography = Typography(
    headlineLarge = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.4).sp
    ),
    headlineSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.2).sp
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.1).sp
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 23.sp
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 18.sp
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.5.sp,
        lineHeight = 17.sp,
        letterSpacing = 0.1.sp
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp
    )
)

/** Extra theme colors that are not part of Material's color roles. */
@Immutable
data class AppExtraColors(
    /** Sakura pink background used behind every file/device/status icon tile. */
    val iconContainer: Color,
    val iconContent: Color
)

private val LightExtraColors = AppExtraColors(
    iconContainer = Color(0xFFFFE1EC),
    iconContent = Color(0xFF8C3A58)
)

private val DarkExtraColors = AppExtraColors(
    iconContainer = Color(0xFF4A2835),
    iconContent = Color(0xFFF3BFD2)
)

val LocalAppExtraColors = staticCompositionLocalOf { LightExtraColors }

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp)
)

val LocalGlowStrength = staticCompositionLocalOf { 0f }

/** Component opacity follows the background slider, but never drops below 0.1 at 100%. */
fun cardAlphaForOpacity(opacity: Float): Float =
    (1f - 0.9f * opacity.coerceIn(0f, 1f)).coerceIn(0.1f, 1f)

/** Subtle text/border glow starts strictly above 80% and ramps up to 100%. */
fun glowStrengthForOpacity(opacity: Float): Float =
    ((opacity - 0.8f) / 0.2f).coerceIn(0f, 1f)

private fun Color.withAlphaMultiplier(factor: Float): Color =
    if (factor >= 1f) this else copy(alpha = alpha * factor)

/** Fades every component container, fill and border while keeping foreground text readable. */
private fun androidx.compose.material3.ColorScheme.withCardAlpha(cardAlpha: Float) = copy(
    primary = primary.withAlphaMultiplier(cardAlpha),
    primaryContainer = primaryContainer.withAlphaMultiplier(cardAlpha),
    secondary = secondary.withAlphaMultiplier(cardAlpha),
    secondaryContainer = secondaryContainer.withAlphaMultiplier(cardAlpha),
    tertiary = tertiary.withAlphaMultiplier(cardAlpha),
    tertiaryContainer = tertiaryContainer.withAlphaMultiplier(cardAlpha),
    background = background.withAlphaMultiplier(cardAlpha),
    surface = surface.withAlphaMultiplier(cardAlpha),
    surfaceVariant = surfaceVariant.withAlphaMultiplier(cardAlpha),
    surfaceDim = surfaceDim.withAlphaMultiplier(cardAlpha),
    surfaceBright = surfaceBright.withAlphaMultiplier(cardAlpha),
    surfaceContainerLowest = surfaceContainerLowest.withAlphaMultiplier(cardAlpha),
    surfaceContainerLow = surfaceContainerLow.withAlphaMultiplier(cardAlpha),
    surfaceContainer = surfaceContainer.withAlphaMultiplier(cardAlpha),
    surfaceContainerHigh = surfaceContainerHigh.withAlphaMultiplier(cardAlpha),
    surfaceContainerHighest = surfaceContainerHighest.withAlphaMultiplier(cardAlpha),
    surfaceTint = surfaceTint.withAlphaMultiplier(cardAlpha),
    inverseSurface = inverseSurface.withAlphaMultiplier(cardAlpha),
    error = error.withAlphaMultiplier(cardAlpha),
    errorContainer = errorContainer.withAlphaMultiplier(cardAlpha),
    outline = outline.withAlphaMultiplier(cardAlpha),
    outlineVariant = outlineVariant.withAlphaMultiplier(cardAlpha),
    scrim = scrim.withAlphaMultiplier(cardAlpha)
)

private fun Typography.withGlow(glow: Float, darkTheme: Boolean): Typography {
    if (glow <= 0f) return this
    val shadow = Shadow(
        color = Color.White.copy(alpha = (if (darkTheme) 0.38f else 0.55f) * glow),
        blurRadius = 2f + 4f * glow
    )
    return copy(
        headlineLarge = headlineLarge.copy(shadow = shadow),
        headlineSmall = headlineSmall.copy(shadow = shadow),
        titleLarge = titleLarge.copy(shadow = shadow),
        titleMedium = titleMedium.copy(shadow = shadow),
        titleSmall = titleSmall.copy(shadow = shadow),
        bodyLarge = bodyLarge.copy(shadow = shadow),
        bodyMedium = bodyMedium.copy(shadow = shadow),
        bodySmall = bodySmall.copy(shadow = shadow),
        labelLarge = labelLarge.copy(shadow = shadow),
        labelMedium = labelMedium.copy(shadow = shadow),
        labelSmall = labelSmall.copy(shadow = shadow)
    )
}

@Composable
fun QingzhouTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    backgroundOpacity: Float = 0.35f,
    content: @Composable () -> Unit
) {
    val cardAlpha = cardAlphaForOpacity(backgroundOpacity)
    val glow = glowStrengthForOpacity(backgroundOpacity)
    val baseScheme = if (darkTheme) DarkColors else LightColors
    CompositionLocalProvider(
        LocalAppExtraColors provides if (darkTheme) DarkExtraColors else LightExtraColors,
        LocalGlowStrength provides glow
    ) {
        MaterialTheme(
            colorScheme = baseScheme.withCardAlpha(cardAlpha),
            typography = AppTypography.withGlow(glow, darkTheme),
            shapes = AppShapes,
            content = content
        )
    }
}
