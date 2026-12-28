package org.evensteven.phone.ui.settings

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.CaptionsState
import org.evensteven.phone.model.LiveCaptions
import org.evensteven.phone.model.NearCaptions
import org.evensteven.phone.service.CaptionHeat
import org.evensteven.phone.service.npucaption.NpuModelPacks
import org.evensteven.phone.service.npucaption.NpuModelProvisioner
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.ThemeMode
import org.evensteven.phone.ui.incall.InCallCaptions
import org.junit.Rule
import org.junit.Test

/**
 * CPU-route caption screens (#834), light and dark. FAKE STATE: the real
 * composables with made-up captions, download progress and heat; no speech
 * engine runs (it does not exist for x86_64). Run again with a larger system
 * font for the "large" set.
 */
class CpuCaptionScreenshots {

    @get:Rule
    val composeRule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun shot(name: String) {
        composeRule.waitForIdle()
        Thread.sleep(600) // a dialog's window animation is outside the Compose clock
        val dir = instrumentation.targetContext.getExternalFilesDir("screenshots")!!
        val large = if (instrumentation.targetContext.resources.configuration.fontScale > 1.1f) "_large" else ""
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(dir, "$name$large.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private enum class Scene {
        OFF, LICENCE, NOTICE, DOWNLOAD, BOTH_SIDES, SAVE_ASKED, HEAT_OTHER, HEAT_PAUSED, UNAVAILABLE
    }

    private val pack = NpuModelPacks.CPU_35

    private fun captions() = LiveCaptions(
        callKey = "fake",
        state = CaptionsState.LIVE,
        segments = listOf(
            line(0, CaptionDirection.NEAR, "Hi, are we still meeting on Friday?"),
            line(1, CaptionDirection.FAR, "Yes, ten o'clock at the library."),
            line(2, CaptionDirection.NEAR, "Good, see you there."),
        ),
        partials = emptyMap(),
    )

    private fun line(seq: Long, side: CaptionDirection, text: String) =
        CaptionSegment(seq = seq, direction = side, kind = CaptionKind.FINAL, text = text, tMs = seq * 1000)

    private fun all(dark: Boolean) {
        var scene by mutableStateOf(Scene.OFF)
        composeRule.setContent {
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    key(scene) { Content(scene) }
                }
            }
        }
        val theme = if (dark) "dark" else "light"
        Scene.entries.forEach {
            scene = it
            composeRule.waitForIdle()
            if (it == Scene.OFF) composeRule.onNodeWithTag("settings_captions_switch").performScrollTo()
            // The first window of a test run can still be blank right after idle.
            if (it == Scene.entries.first()) Thread.sleep(2000)
            shot("cpu_${it.name.lowercase()}_$theme")
        }
    }

    @androidx.compose.runtime.Composable
    private fun Content(scene: Scene) {
        when (scene) {
            Scene.OFF -> Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                AppearanceSettingsSection(
                    state = AppearanceSectionState(
                        showDynamicColor = true,
                        themeMode = ThemeMode.SYSTEM,
                        dialpadSkin = DialpadSkin.MATERIAL_PILLS,
                        dynamicColor = false,
                        customRingbackEnabled = false,
                        customRingbackHasPath = false,
                        customRingbackName = null,
                        autoStartSipOnBoot = false,
                        nothingGlyphEnabled = false,
                    ),
                    onSetThemeMode = {},
                    onSetDialpadSkin = {},
                    onSetDynamicColor = {},
                    onCustomRingbackToggled = {},
                    onPickRingbackClick = {},
                    onResetRingback = {},
                    onOpenAudioCodecs = {},
                    onSetAutoStartSip = {},
                    onSetGlyphEnabled = {},
                    onSetRecordingConsentEnabled = {},
                    captionsEnabled = false,
                    onSetCaptionsEnabled = {},
                    onShowFaq = {},
                    onShowPrivacyNotice = {},
                    showSipLogs = false,
                    onToggleSipLogs = {},
                    captionsSupported = { true },
                    npuPack = pack,
                )
            }
            Scene.LICENCE -> NpuLicenceScreen(pack = pack, licenceText = "", onAgree = {}, onNoThanks = {})
            Scene.NOTICE -> CaptionsConsentDialog(npuPack = pack, cpuRoute = true, onConfirm = {}, onDismiss = {})
            Scene.DOWNLOAD -> Column(Modifier.padding(16.dp, 48.dp)) {
                NpuCaptionDownloadStatus(
                    state = NpuModelProvisioner.State.Running(pack.id, 210_000_000L, pack.archiveBytes),
                    onCancel = {},
                    onRetry = {},
                )
            }
            Scene.BOTH_SIDES -> InCall(save = false)
            Scene.SAVE_ASKED -> InCall(save = true)
            Scene.HEAT_OTHER -> InCall(save = false, heat = CaptionHeat.OTHER_ONLY)
            Scene.HEAT_PAUSED -> InCall(save = false, heat = CaptionHeat.PAUSED, words = false)
            Scene.UNAVAILABLE -> {
                Text("", Modifier.padding(16.dp))
                CaptionsNpuDialog(onDismiss = {}, cpuRouteInBuild = true)
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun InCall(save: Boolean, heat: CaptionHeat = CaptionHeat.NONE, words: Boolean = true) {
        Column(Modifier.padding(top = 48.dp)) {
            InCallCaptions(
                captions = captions().takeIf { words },
                lockedOverride = false,
                near = if (heat == CaptionHeat.NONE) NearCaptions.LIVE else NearCaptions.NONE,
                listMaxHeight = Dp.Infinity,
                transcriptSave = save,
                heat = heat,
            )
        }
    }

    @Test
    fun light() = all(dark = false)

    @Test
    fun dark() = all(dark = true)
}
