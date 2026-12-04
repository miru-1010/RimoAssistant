package com.kylon.assistant.presentation.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

val RimoBackground = Color(0xFFF5EFE6)
val RimoCard = Color(0xFFEBE0D0)
val RimoAccent = Color(0xFFB08968)
val RimoText = Color(0xFF3E3226)
val RimoSuccess = Color(0xFF7A8F6A)
val RimoWarning = Color(0xFFC97B5A)
val RimoOnAccent = Color(0xFFFFF8F0)

val RimoCorner = 20.dp

private val RimoColorScheme = lightColorScheme(
    primary = RimoAccent,
    onPrimary = RimoOnAccent,
    primaryContainer = RimoCard,
    onPrimaryContainer = RimoText,
    secondary = RimoSuccess,
    onSecondary = RimoOnAccent,
    tertiary = RimoWarning,
    onTertiary = RimoOnAccent,
    background = RimoBackground,
    onBackground = RimoText,
    surface = RimoBackground,
    onSurface = RimoText,
    surfaceVariant = RimoCard,
    onSurfaceVariant = RimoText,
    outline = RimoAccent,
    error = RimoWarning,
    onError = RimoOnAccent
)

private val RimoShapes = Shapes(
    extraSmall = RoundedCornerShape(RimoCorner),
    small = RoundedCornerShape(RimoCorner),
    medium = RoundedCornerShape(RimoCorner),
    large = RoundedCornerShape(RimoCorner),
    extraLarge = RoundedCornerShape(RimoCorner)
)

@Composable
fun RimoTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = RimoColorScheme,
        shapes = RimoShapes,
        typography = Typography(),
        content = content
    )
}