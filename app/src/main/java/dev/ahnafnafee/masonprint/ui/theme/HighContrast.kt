package dev.ahnafnafee.masonprint.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

internal fun contrastRatio(a: Color, b: Color): Float {
    val l1 = a.luminance()
    val l2 = b.luminance()
    return (maxOf(l1, l2) + 0.05f) / (minOf(l1, l2) + 0.05f)
}

private fun Color.contrastingInk(): Color =
    if (contrastRatio(this, Color.Black) >= contrastRatio(this, Color.White)) Color.Black else Color.White

private fun Color.withContrastAgainst(background: Color, target: Float = 7f): Color {
    if (contrastRatio(this, background) >= target) return this
    val ink = background.contrastingInk()
    var low = 0f
    var high = 1f
    repeat(12) {
        val fraction = (low + high) / 2f
        if (contrastRatio(lerp(this, ink, fraction), background) >= target) high = fraction else low = fraction
    }
    return lerp(this, ink, high)
}

internal fun ColorScheme.withHighContrast(dark: Boolean): ColorScheme {
    val ink = if (dark) Color.White else Color.Black
    val buttonInk = if (dark) Color.Black else Color.White
    return copy(
        onBackground = ink,
        onSurface = ink,
        onSurfaceVariant = ink,
        outline = outline.withContrastAgainst(surfaceContainerHighest, target = 4.5f),
        outlineVariant = outlineVariant.withContrastAgainst(surfaceContainerHighest, target = 3f),
        primary = primary.withContrastAgainst(buttonInk),
        onPrimary = buttonInk,
        onPrimaryContainer = primaryContainer.contrastingInk(),
        onPrimaryFixed = primaryFixed.contrastingInk(),
        onPrimaryFixedVariant = primaryFixedDim.contrastingInk(),
        secondary = secondary.withContrastAgainst(buttonInk),
        onSecondary = buttonInk,
        onSecondaryContainer = secondaryContainer.contrastingInk(),
        onSecondaryFixed = secondaryFixed.contrastingInk(),
        onSecondaryFixedVariant = secondaryFixedDim.contrastingInk(),
        tertiary = tertiary.withContrastAgainst(buttonInk),
        onTertiary = buttonInk,
        onTertiaryContainer = tertiaryContainer.contrastingInk(),
        onTertiaryFixed = tertiaryFixed.contrastingInk(),
        onTertiaryFixedVariant = tertiaryFixedDim.contrastingInk(),
        error = error.withContrastAgainst(buttonInk),
        onError = buttonInk,
        onErrorContainer = errorContainer.contrastingInk(),
        inverseOnSurface = inverseSurface.contrastingInk(),
        inversePrimary = inversePrimary.withContrastAgainst(inverseSurface),
    )
}

internal fun MasonColors.withHighContrast(): MasonColors = copy(
    onOkContainer = okContainer.contrastingInk(),
    onWarnContainer = warnContainer.contrastingInk(),
    onColourPrintContainer = colourPrintContainer.contrastingInk(),
)
