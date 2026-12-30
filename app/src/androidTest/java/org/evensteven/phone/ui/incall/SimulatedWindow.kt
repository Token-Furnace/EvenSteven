package org.evensteven.phone.ui.incall

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize

/**
 * A window of [size] on any test device. The call screen reads the orientation
 * from the configuration, not from its box, so an upright device would draw a
 * wide box as a portrait screen without this.
 */
@Composable
internal fun SimulatedWindow(size: DpSize, density: Density, content: @Composable () -> Unit) {
    val configuration = Configuration(LocalConfiguration.current).apply {
        orientation = if (size.width > size.height) {
            Configuration.ORIENTATION_LANDSCAPE
        } else {
            Configuration.ORIENTATION_PORTRAIT
        }
        screenWidthDp = size.width.value.toInt()
        screenHeightDp = size.height.value.toInt()
    }
    CompositionLocalProvider(LocalConfiguration provides configuration, LocalDensity provides density, content = content)
}
