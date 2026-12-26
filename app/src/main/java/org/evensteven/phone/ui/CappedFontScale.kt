package org.evensteven.phone.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/** #966: largest font scale for text in fixed places (keys, number, call buttons). */
const val KEY_MAX_FONT_SCALE = 1.3f

/**
 * #966: text on keys and call buttons is already large and cannot wrap, so it
 * stops growing at [KEY_MAX_FONT_SCALE] instead of being cut off.
 */
@Composable
fun CappedFontScale(enabled: Boolean = true, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides if (enabled) {
            Density(density.density, minOf(density.fontScale, KEY_MAX_FONT_SCALE))
        } else {
            density
        },
        content = content
    )
}
