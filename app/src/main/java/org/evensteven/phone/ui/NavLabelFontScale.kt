package org.evensteven.phone.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/** #983 largest font scale at which four tab labels fit a 360 dp screen (merged main; branch #963 wrapper kept). */
internal const val NAV_LABEL_MAX_FONT_SCALE = 1.15f

internal fun navLabelFontScale(fontScale: Float): Float = fontScale.coerceAtMost(NAV_LABEL_MAX_FONT_SCALE)

/** Caps the text size inside the bottom bar; the rest of the screen keeps the user's scale. */
@Composable
internal fun NavLabelFontScale(content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, navLabelFontScale(density.fontScale)),
        content = content
    )
}
