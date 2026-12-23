package org.evensteven.phone.ui.captions

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.SlowPhoneCaptions
import org.evensteven.phone.model.WriteUpFailure
import org.evensteven.phone.model.WriteUpInfo
import org.evensteven.phone.model.WriteUpWait
import org.junit.Rule
import org.junit.Test

/**
 * Pictures of the slow-phone choice for review (#834), light and dark, at phone
 * width and on a small screen. PNGs land in the app's external "screenshots"
 * folder. Not an assertion test.
 */
class CaptionsChoiceScreenshots {

    @get:Rule
    val composeRule = createComposeRule()

    private class Scene(val name: String, val dark: Boolean, val small: Boolean, val what: String)

    private var scene by mutableStateOf<Scene?>(null)

    @Test
    fun shootAll() {
        composeRule.setContent { scene?.let { Draw(it) } }
        val walks = mapOf(
            "1-sides" to emptyList(),
            "2-which-recording" to listOf("both"),
            "2-which-one-side" to listOf("one"),
            "3-record-other" to listOf("both", "me_live"),
        )
        for (dark in listOf(false, true)) for (small in listOf(false, true)) {
            val suffix = (if (dark) "dark" else "light") + (if (small) "-small" else "-phone")
            walks.forEach { (name, taps) ->
                scene = Scene("$name-$suffix", dark, small, "walk")
                composeRule.waitForIdle()
                taps.forEach { composeRule.onNodeWithTag("slow_walk_$it").performScrollTo().performClick() }
                shoot("$name-$suffix")
            }
            listOf("4-settings-row", "5-pending", "6-failed").forEach { name ->
                scene = Scene("$name-$suffix", dark, small, name)
                shoot("$name-$suffix")
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun Draw(scene: Scene) {
        MaterialTheme(colorScheme = if (scene.dark) darkColorScheme() else lightColorScheme()) {
            Surface(Modifier.fillMaxSize()) {
                Box(
                    (if (scene.small) Modifier.size(320.dp, 480.dp) else Modifier.fillMaxSize())
                        .padding(top = 48.dp),
                ) {
                    // A new walkthrough for every picture.
                    key(scene.name) {
                        when (scene.what) {
                            "walk" -> SlowPhoneWalkthrough(onChoose = {}, onDismiss = {}, dismissLabel = "Not now")
                            "4-settings-row" -> SlowPhoneCaptionsSettings(
                                captionsEnabled = true,
                                speed = CaptionSpeed.SLOW,
                                choice = SlowPhoneCaptions.THEIR_SIDE_LATER,
                                pending = listOf(CaptionDirection.FAR),
                                onChoose = {},
                                onDeleteSavedAudio = {},
                                onCheckAgain = {},
                                waitReason = { WriteUpWait.BATTERY_LOW },
                            )
                            "5-pending" -> WriteUpStatus(
                                WriteUpInfo(NearWriteUp.PENDING, CaptionDirection.FAR),
                                waitReason = { WriteUpWait.HOT },
                                onCancel = {},
                            )
                            else -> WriteUpStatus(
                                WriteUpInfo(NearWriteUp.FAILED, CaptionDirection.NEAR, WriteUpFailure.TOO_OLD),
                                waitReason = { WriteUpWait.NONE },
                                onCancel = {},
                            )
                        }
                    }
                }
            }
        }
    }

    private fun shoot(name: String) {
        composeRule.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val dir = instrumentation.targetContext.getExternalFilesDir("screenshots")!!
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
