package org.evensteven.phone.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/** Largest font scale at which the four bottom-bar labels still fit whole words (#963). */
internal const val NAV_LABEL_MAX_FONT_SCALE = 1.3f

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
