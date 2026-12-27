package moe.reimu.catshare.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private val DarkColorScheme = darkColorScheme(
    primary = ColorTokens.primaryDark,
    onPrimary = ColorTokens.onPrimaryDark,
    primaryContainer = ColorTokens.primaryContainerDark,
    onPrimaryContainer = ColorTokens.onPrimaryContainerDark,
    secondary = ColorTokens.secondaryDark,
    onSecondary = ColorTokens.onSecondaryDark,
    secondaryContainer = ColorTokens.secondaryContainerDark,
    onSecondaryContainer = ColorTokens.onSecondaryContainerDark,
    tertiary = ColorTokens.tertiaryDark,
    onTertiary = ColorTokens.onTertiaryDark,
    tertiaryContainer = ColorTokens.tertiaryContainerDark,
    onTertiaryContainer = ColorTokens.onTertiaryContainerDark,
)

private val LightColorScheme = lightColorScheme(
    primary = ColorTokens.primaryLight,
    onPrimary = ColorTokens.onPrimaryLight,
    primaryContainer = ColorTokens.primaryContainerLight,
    onPrimaryContainer = ColorTokens.onPrimaryContainerLight,
    secondary = ColorTokens.secondaryLight,
    onSecondary = ColorTokens.onSecondaryLight,
    secondaryContainer = ColorTokens.secondaryContainerLight,
    onSecondaryContainer = ColorTokens.onSecondaryContainerLight,
    tertiary = ColorTokens.tertiaryLight,
    onTertiary = ColorTokens.onTertiaryLight,
    tertiaryContainer = ColorTokens.tertiaryContainerLight,
    onTertiaryContainer = ColorTokens.onTertiaryContainerLight,
)

/** Material 3 Expressive shape scale: large rounded containers, pill controls. */
private val ExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

@Composable
fun CatShareTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    // Material You dynamic color is available on Android 12+
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }

        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        shapes = ExpressiveShapes,
        typography = Typography,
        content = content
    )
}

private object ColorTokens {
    val primaryLight = BrandPrimary
    val onPrimaryLight = BrandOnPrimary
    val primaryContainerLight = BrandPrimaryContainer
    val onPrimaryContainerLight = BrandOnPrimaryContainer
    val secondaryLight = BrandSecondary
    val onSecondaryLight = BrandOnSecondary
    val secondaryContainerLight = BrandSecondaryContainer
    val onSecondaryContainerLight = BrandOnSecondaryContainer
    val tertiaryLight = BrandTertiary
    val onTertiaryLight = BrandOnTertiary
    val tertiaryContainerLight = BrandTertiaryContainer
    val onTertiaryContainerLight = BrandOnTertiaryContainer

    val primaryDark = androidx.compose.ui.graphics.Color(0xFFB8C3FF)
    val onPrimaryDark = androidx.compose.ui.graphics.Color(0xFF00228F)
    val primaryContainerDark = androidx.compose.ui.graphics.Color(0xFF1936C8)
    val onPrimaryContainerDark = androidx.compose.ui.graphics.Color(0xFFDDE1FF)
    val secondaryDark = androidx.compose.ui.graphics.Color(0xFFC3C5DD)
    val onSecondaryDark = androidx.compose.ui.graphics.Color(0xFF2C2F42)
    val secondaryContainerDark = androidx.compose.ui.graphics.Color(0xFF424559)
    val onSecondaryContainerDark = androidx.compose.ui.graphics.Color(0xFFDFE1F9)
    val tertiaryDark = androidx.compose.ui.graphics.Color(0xFFE5BADB)
    val onTertiaryDark = androidx.compose.ui.graphics.Color(0xFF44263D)
    val tertiaryContainerDark = androidx.compose.ui.graphics.Color(0xFF5D3C55)
    val onTertiaryContainerDark = androidx.compose.ui.graphics.Color(0xFFFFD7F1)
}
