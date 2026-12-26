package org.evensteven.phone.ui.settings

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CountryGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The country picker as a person uses it (#957). Screenshots land in the app's external files folder. */
class CountryPickerDialogTest {
    @get:Rule
    val rule = createComposeRule()

    private var saved: CountryChoice? = null

    @Before
    fun open() {
        rule.setContent {
            MaterialTheme {
                CountryPickerDialog(
                    initial = CountryChoice.fromStored(emptySet(), blockScamCodes = false, exceptions = emptySet()),
                    homeCountry = "CA",
                    onSave = { saved = it },
                    onDismiss = {},
                )
            }
        }
    }

    private fun click(tag: String) {
        if (tag !in FIXED) rule.onNodeWithTag("country_picker_list").performScrollToNode(hasTestTag(tag))
        rule.onNodeWithTag(tag).performClick()
    }

    private fun shot(name: String) {
        rule.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val dir = instrumentation.targetContext.getExternalFilesDir("screenshots")!!
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun untouchedPickerBlocksNothing() {
        shot("1-everywhere")
        click("country_picker_save")
        assertEquals(emptySet<String>(), saved!!.storedCountries)
        assertFalse(saved!!.blockScamCodes)
    }

    @Test
    fun presetThenOneMoreCountryIsSaved() {
        click("country_picker_preset_1")
        click("country_picker_open_caribbean")
        click("country_picker_JM")
        rule.onNodeWithTag("country_picker_JM").assertIsOn()
        shot("2-custom-caribbean-open")
        click("country_picker_save")
        assertEquals(setOf("CA", "US", "JM"), saved!!.storedCountries)
    }

    @Test
    fun clearAllCannotBeSavedAndAGroupTicksAllItsCountries() {
        click("country_picker_clear_all")
        rule.onNodeWithTag("country_picker_save").assertIsNotEnabled()
        click("country_picker_group_EUROPE")
        click("country_picker_save")
        assertEquals(CountryGroup.EUROPE.countries, saved!!.storedCountries)
        click("country_picker_select_all")
        click("country_picker_save")
        assertEquals(CallerCountry.all, saved!!.countries)
    }

    @Test
    fun searchFindsACountryAndUnticksIt() {
        rule.onNodeWithTag("country_picker_search").performTextInput("jamai")
        click("country_picker_JM")
        rule.onNodeWithTag("country_picker_JM").assertIsOff()
        shot("3-search")
        click("country_picker_save")
        assertEquals(CallerCountry.all - "JM", saved!!.storedCountries)
    }

    @Test
    fun clearAllDuringASearchLeavesHiddenCountriesTicked() {
        rule.onNodeWithTag("country_picker_search").performTextInput("jamai")
        click("country_picker_clear_all")
        rule.onNodeWithTag("country_picker_JM").assertIsOff()
        click("country_picker_save")
        assertEquals(CallerCountry.all - "JM", saved!!.storedCountries)
    }

    @Test
    fun scamCodesAreListedAndOneCanBeLeftOut() {
        click("country_picker_scam_switch")
        click("country_picker_scam_876")
        shot("4-scam-codes")
        click("country_picker_save")
        assertEquals(true, saved!!.blockScamCodes)
        assertEquals(setOf("876"), saved!!.scamCodeExceptions)
    }

    private companion object {
        val FIXED = setOf("country_picker_save", "country_picker_close")
    }
}

class CountryPickerRestoreTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun unsavedTicksSurviveRecreation() {
        var saved: CountryChoice? = null
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            MaterialTheme {
                CountryPickerDialog(
                    initial = CountryChoice.fromStored(emptySet(), blockScamCodes = false, exceptions = emptySet()),
                    homeCountry = "CA",
                    onSave = { saved = it },
                    onDismiss = {},
                )
            }
        }
        rule.onNodeWithTag("country_picker_preset_1").performClick()
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("country_picker_save").performClick()
        assertEquals(CANADA_AND_US, saved!!.countries)
    }
}
