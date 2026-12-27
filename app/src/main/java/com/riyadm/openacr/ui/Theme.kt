package com.riyadm.openacr.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.riyadm.openacr.Graph
import com.riyadm.openacr.R

/** Colours with a fixed meaning: you, them, and "recording". They are the two halves and the dot of the logo. */
@Immutable
data class Voices(val you: Color, val them: Color, val record: Color, val good: Color, val warn: Color, val dark: Boolean)

val LocalVoices = staticCompositionLocalOf { Voices(Color(0xFF5B57D6), Color(0xFF0E9E83), Color(0xFFE5484D), Color(0xFF0E9E83), Color(0xFFB26A00), false) }
val voices: Voices @Composable get() = LocalVoices.current

private val Light = lightColorScheme(
    primary = Color(0xFF1B1D25), onPrimary = Color(0xFFFBFAF7), primaryContainer = Color(0xFFE5E3F6), onPrimaryContainer = Color(0xFF1F1C57),
    secondary = Color(0xFF55575F), onSecondary = Color.White, secondaryContainer = Color(0xFFE5E3F6), onSecondaryContainer = Color(0xFF29266B),
    tertiary = Color(0xFF0B7F69), onTertiary = Color.White, tertiaryContainer = Color(0xFFCBF1E6), onTertiaryContainer = Color(0xFF00382D),
    background = Color(0xFFFBFAF7), onBackground = Color(0xFF1B1D25), surface = Color(0xFFFBFAF7), onSurface = Color(0xFF1B1D25), surfaceVariant = Color(0xFFEDEBE5), onSurfaceVariant = Color(0xFF5E6069),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF6F4EF), surfaceContainer = Color(0xFFF2F0EA), surfaceContainerHigh = Color(0xFFEDEBE4), surfaceContainerHighest = Color(0xFFE7E5DD),
    outline = Color(0xFF8A8C95), outlineVariant = Color(0xFFDDDAD2), error = Color(0xFFC5303A), onError = Color.White, errorContainer = Color(0xFFFFE1E0), onErrorContainer = Color(0xFF5F0A12),
    inverseSurface = Color(0xFF26282F), inverseOnSurface = Color(0xFFF6F4EF), inversePrimary = Color(0xFFBDBBFF), surfaceTint = Color(0xFF1B1D25),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFF2F0EA), onPrimary = Color(0xFF1B1D25), primaryContainer = Color(0xFF34335C), onPrimaryContainer = Color(0xFFE3E1FF),
    secondary = Color(0xFFC3C5CE), onSecondary = Color(0xFF2B2D35), secondaryContainer = Color(0xFF34335C), onSecondaryContainer = Color(0xFFE3E1FF),
    tertiary = Color(0xFF5FE0C2), onTertiary = Color(0xFF00382D), tertiaryContainer = Color(0xFF0B4A3E), onTertiaryContainer = Color(0xFFBDF5E6),
    background = Color(0xFF101116), onBackground = Color(0xFFECEAE4), surface = Color(0xFF101116), onSurface = Color(0xFFECEAE4), surfaceVariant = Color(0xFF282A32), onSurfaceVariant = Color(0xFFABADB8),
    surfaceContainerLowest = Color(0xFF0B0C10), surfaceContainerLow = Color(0xFF16181E), surfaceContainer = Color(0xFF1A1C23), surfaceContainerHigh = Color(0xFF22242C), surfaceContainerHighest = Color(0xFF2B2D36),
    outline = Color(0xFF7E808B), outlineVariant = Color(0xFF31333C), error = Color(0xFFFF9A97), onError = Color(0xFF5F0A12), errorContainer = Color(0xFF5B1A20), onErrorContainer = Color(0xFFFFDAD8),
    inverseSurface = Color(0xFFECEAE4), inverseOnSurface = Color(0xFF26282F), inversePrimary = Color(0xFF4B48B8), surfaceTint = Color(0xFFF2F0EA),
)

private fun ColorScheme.black() = copy(background = Color.Black, surface = Color.Black, surfaceContainerLowest = Color.Black, surfaceContainerLow = Color(0xFF0C0D10), surfaceContainer = Color(0xFF111217), surfaceContainerHigh = Color(0xFF191A20))

@OptIn(ExperimentalTextApi::class)
private val Manrope = FontFamily(listOf(400, 500, 600, 700, 800).map { w -> Font(R.font.manrope, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w))) })

private val Type = Typography().run {
    fun TextStyle.m(w: Int, tight: Double = 0.0) = copy(fontFamily = Manrope, fontWeight = FontWeight(w), letterSpacing = tight.em)
    Typography(
        displayLarge = displayLarge.m(700, -0.03), displayMedium = displayMedium.m(700, -0.03), displaySmall = displaySmall.m(700, -0.025),
        headlineLarge = headlineLarge.m(700, -0.025), headlineMedium = headlineMedium.m(700, -0.02), headlineSmall = headlineSmall.m(700, -0.015),
        titleLarge = titleLarge.m(700, -0.01), titleMedium = titleMedium.m(600).copy(fontSize = 16.sp), titleSmall = titleSmall.m(600),
        bodyLarge = bodyLarge.m(500), bodyMedium = bodyMedium.m(500), bodySmall = bodySmall.m(500),
        labelLarge = labelLarge.m(600), labelMedium = labelMedium.m(600), labelSmall = labelSmall.m(600),
    )
}

/** Digits of equal width, so running times do not jitter. */
val TextStyle.mono get() = copy(fontFeatureSettings = "tnum")

@Composable
fun OpenAcrTheme(content: @Composable () -> Unit) {
    val mode by Graph.prefs.theme.flow.collectAsStateWithLifecycle()
    val dynamic by Graph.prefs.dynamicColor.flow.collectAsStateWithLifecycle()
    val dark = when (mode) { "light" -> false; "dark", "black" -> true; else -> isSystemInDarkTheme() }
    val ctx = LocalContext.current
    val base = if (dynamic && Build.VERSION.SDK_INT >= 31) (if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)) else if (dark) Dark else Light
    val v = if (dark) Voices(Color(0xFFA7A4FF), Color(0xFF46DDBC), Color(0xFFFF6464), Color(0xFF46DDBC), Color(0xFFFFB95C), true) else Voices(Color(0xFF5B57D6), Color(0xFF0E9E83), Color(0xFFE5484D), Color(0xFF0B7F69), Color(0xFF9A5B00), false)
    CompositionLocalProvider(LocalVoices provides v) {
        MaterialTheme(if (mode == "black") base.black() else base, shapes = Shapes(RoundedCornerShape(8.dp), RoundedCornerShape(12.dp), RoundedCornerShape(18.dp), RoundedCornerShape(24.dp), RoundedCornerShape(32.dp)), typography = Type) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, content = content)
        }
    }
}
