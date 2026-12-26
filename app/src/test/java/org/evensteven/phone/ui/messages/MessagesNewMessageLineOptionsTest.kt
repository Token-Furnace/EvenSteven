package org.evensteven.phone.ui.messages

import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #1143: the new-message window must show every choosable line without a
 * hidden gesture (the options row wraps onto further rows) and must not say
 * "SIP" only when a SIM line can be chosen. Pure decision tests plus source
 * pins; the pixel layout at 720 px / density 300 / font scale 2.0 stays
 * emulator-owed (no Robolectric in this repo, phones off limits).
 */
class MessagesNewMessageLineOptionsTest {

    // ------------------------------------------------------------ pure wording

    @Test
    fun sipOnlyWindowKeepsSipWording() {
        val wording = newMessageWindowWording(simLineChoosable = false)
        assertEquals(R.string.messages_new, wording.titleRes)
        assertEquals(R.string.messages_from_account, wording.fromAccountRes)
    }

    @Test
    fun simChoosableWindowUsesNeutralWording() {
        val wording = newMessageWindowWording(simLineChoosable = true)
        assertEquals(R.string.messages_new_any_line, wording.titleRes)
        assertEquals(R.string.messages_from_any_line, wording.fromAccountRes)
        assertNotEquals(R.string.messages_new, wording.titleRes)
        assertNotEquals(R.string.messages_from_account, wording.fromAccountRes)
    }

    @Test
    fun neutralWordingResourcesExistAndDifferFromSipOnes() {
        assertNotEquals(0, R.string.messages_new_any_line)
        assertNotEquals(0, R.string.messages_from_any_line)
        assertNotEquals(R.string.messages_new, R.string.messages_new_any_line)
        assertNotEquals(R.string.messages_from_account, R.string.messages_from_any_line)
    }

    @Test
    fun simLineChoosableDetectsCarrierOptionsOnly() {
        val sip = AccountOptionUi(id = "sip-1", label = "Office", registrationKind = RegistrationKind.REGISTERED)
        val sim = AccountOptionUi(id = "carrier:1", label = "SIM", registrationKind = RegistrationKind.REGISTERED)
        assertFalse(simLineChoosable(emptyList()))
        assertFalse(simLineChoosable(listOf(sip)))
        assertTrue(simLineChoosable(listOf(sip, sim)))
        assertTrue(simLineChoosable(listOf(sim)))
        assertFalse(
            simLineChoosable(
                listOf(AccountOptionUi(id = "carrierx:1", label = "x", registrationKind = RegistrationKind.REGISTERED))
            )
        )
    }

    // ------------------------------------------------------------ source pins

    private fun source(name: String): String = listOf("src", "app/src")
        .map { java.io.File("$it/main/java/org/evensteven/phone/ui/$name") }
        .first { it.exists() }.readText()

    @Test
    fun optionsRowWrapsWithFlowRowWithoutHiddenScroll() {
        val dialog = source("messages/MessagesNewMessageDialog.kt")
        val row = dialog.substringAfter("wording.fromAccountRes").substringBefore("accountOptions.forEach")
        assertTrue("options row must wrap (FlowRow)", row.contains("FlowRow("))
        assertFalse("options row must not scroll horizontally", row.contains(".horizontalScroll("))
        assertFalse("no horizontalScroll left in the dialog file", dialog.contains("horizontalScroll"))
        assertTrue("chips keep input order", dialog.contains("accountOptions.forEach { option ->"))
    }

    @Test
    fun windowTitleAndLabelAreConditionalOnTheWordingPair() {
        val dialog = source("messages/MessagesNewMessageDialog.kt")
        assertTrue(dialog.contains("title = { Text(stringResource(wording.titleRes)) }"))
        assertTrue(dialog.contains("text = stringResource(wording.fromAccountRes)"))
        assertTrue(dialog.contains("R.string.messages_new_any_line"))
        assertTrue(dialog.contains("R.string.messages_from_any_line"))
        assertTrue(dialog.contains("R.string.messages_new,"))
        assertTrue(dialog.contains("R.string.messages_from_account)"))
    }

    @Test
    fun wordingFlagCombinesOptionChipsWithTheRecoveryPicker() {
        val dialog = source("messages/MessagesNewMessageDialog.kt")
        assertTrue(
            dialog.contains(
                "simLineChoosable = simLineChoosable(accountOptions) || simRecoveryPickerOffered"
            )
        )
    }

    @Test
    fun wiringPassesTheRecoveryPickerFlag() {
        val tab = source("messages/MessagesTab.kt")
        assertTrue(tab.contains("simRecoveryPickerOffered = isSimLossBlocked"))
    }

    @Test
    fun lineOrderStaysSipFirstSimAfterAndSelectionBindingUnchanged() {
        val tab = source("messages/MessagesTab.kt")
        val options = tab.substringAfter("val senderOptions = remember(")
            .substringBefore("val senderId = composerSenderId(")
        assertTrue(options.contains("sipAccounts.toEnabledAccountOptions(sipStatuses) +"))
        assertTrue(options.contains("carrierOptions.filter { !it.id.startsWith(\"carrier:\") || it.id in availableSims }"))
        val dialog = source("messages/MessagesNewMessageDialog.kt")
        val chip = dialog.substringAfter("FilterChip(").substringBefore("label = {")
        assertTrue(chip.contains("NewMessageUiEvent.AccountSelected("))
        assertTrue(chip.contains("accountId = option.id"))
    }

    // ------------------------------------------------------------ locale words

    private val requiredLocaleFolders = listOf(
        "values", "values-ar", "values-be", "values-de", "values-es", "values-et",
        "values-fa", "values-fi", "values-iw", "values-ja", "values-lt", "values-lv",
        "values-ru", "values-ug", "values-uk", "values-zh-rCN", "values-zh-rHK",
        "values-zh-rSG", "values-zh-rTW"
    )

    @Test
    fun neutralWordingWordsPresentInAll19LocalesNeverBlankNoPercentArgs() {
        val resDir = locateResDir()
        assertTrue("Could not find app/src/main/res at ${resDir.absolutePath}", resDir.isDirectory)
        var foldersChecked = 0
        for (folder in requiredLocaleFolders) {
            val file = File(resDir, "$folder/strings.xml")
            assertTrue("Missing locale file: $folder/strings.xml", file.isFile)
            val strings = parseStringsXml(file)
            for (key in listOf("messages_new_any_line", "messages_from_any_line")) {
                val value = strings[key]
                assertTrue(
                    "$key missing or blank in $folder",
                    value != null && value.isNotBlank()
                )
                assertFalse(
                    "$key carries percent args in $folder: '$value'",
                    value!!.contains('%')
                )
            }
            foldersChecked++
        }
        assertEquals(19, foldersChecked)
    }

    private fun parseStringsXml(file: File): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        val doc = factory.newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>(nodes.length)
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i)
            val name = elem.attributes.getNamedItem("name").nodeValue
            assertFalse("Duplicate $name in $file", map.containsKey(name))
            map[name] = elem.textContent
        }
        return map
    }

    private fun locateResDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res")
        )
        return candidates.firstOrNull { it.isDirectory } ?: candidates.first()
    }
}
