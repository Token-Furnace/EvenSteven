package org.evensteven.phone.ui.settings

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Rule
import org.junit.Test

/** #834 NPU gate screenshots: row, dialog and old-model row, light and dark. */
class NpuGateScreenshots {

    @get:Rule
    val composeRule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun shot(name: String) {
        composeRule.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val dir = instrumentation.targetContext.getExternalFilesDir("screenshots")!!
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun row(dark: Boolean) {
        composeRule.setContent {
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 48.dp)) {
                        CaptionsUnavailableSettings(pendingNearAudio = 0, onDeleteSavedNearAudio = {})
                    }
                }
            }
        }
    }

    @Test
    fun settingsRow_light() {
        row(false)
        shot("npu_settings_row_light")
    }

    @Test
    fun settingsRow_dark() {
        row(true)
        shot("npu_settings_row_dark")
    }

    @Test
    fun dialog_light() {
        row(false)
        composeRule.onNodeWithTag("settings_captions_unavailable_row").performClick()
        shot("npu_dialog_light")
    }

    @Test
    fun dialog_dark() {
        row(true)
        composeRule.onNodeWithTag("settings_captions_unavailable_row").performClick()
        shot("npu_dialog_dark")
    }

    @Test
    fun oldModelRow_light() {
        withOldModel {
            row(false)
            waitForOldModel()
            shot("npu_old_model_row_light")
        }
    }

    @Test
    fun oldModelRow_dark() {
        withOldModel {
            row(true)
            waitForOldModel()
            shot("npu_old_model_row_dark")
        }
    }

    private fun waitForOldModel() = composeRule.waitUntil(10_000) {
        composeRule.onAllNodesWithTag("settings_captions_old_model").fetchSemanticsNodes().isNotEmpty()
    }

    private fun withOldModel(block: () -> Unit) {
        val folder = File(
            context.filesDir,
            "models/moonshine/${org.evensteven.phone.service.moonshine.MoonshineModelManifest.MODEL_DIR_NAME}",
        )
        folder.mkdirs()
        File(folder, "model.bin").writeBytes(ByteArray(2_500_000))
        try {
            block()
        } finally {
            folder.deleteRecursively()
        }
    }
}
