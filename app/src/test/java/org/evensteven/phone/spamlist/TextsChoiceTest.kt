package org.evensteven.phone.spamlist

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.TextsChoice

class TextsChoiceTest {
    @get:Rule val folder = TemporaryFolder()

    private val number = "+12025550143"
    private val offer = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/", countryCode = "1")
    private var asked: SubscribedSpamList? = null
    private var answer: () -> SpamListResponse = { ok("$number\n+12025550144\n") }
    private fun ok(text: String) = SpamListResponse(200, text.toByteArray(), "\"v1\"", null)

    private fun store(): SpamListStore {
        val s = SpamListStore(folder.root, { asked = it; answer() }, { 1_000L }).apply { load() }
        s.add(offer)
        s.refresh(s.lists.value.single().id)
        return s
    }

    private fun texts(values: Map<String, Any?>): Map<String, Any?> = values.toMutableMap()

    @Test fun precedenceSimOverridesPerListOverAllLineDefault() {
        val id = "list-1"
        var values = texts(mapOf("sms_texts_all_default" to "WARN"))
        assertEquals(TextsChoice.WARN, SettingsRepository.resolveTextsChoice(1, id, values))
        values = texts(mapOf("sms_texts_all_default" to "WARN", "sms_texts_choice_$id" to "MOVE_TO_BLOCKED"))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, SettingsRepository.resolveTextsChoice(1, id, values))
        values = texts(mapOf("sms_texts_all_default" to "WARN", "sms_texts_choice_$id" to "MOVE_TO_BLOCKED", "sms_texts_sim_1_list-1" to "OFF"))
        assertEquals(TextsChoice.OFF, SettingsRepository.resolveTextsChoice(1, id, values))
        values = texts(mapOf("sms_texts_all_default" to "WARN", "sms_texts_choice_$id" to "MOVE_TO_BLOCKED", "sms_texts_sim_1_list-1" to "WARN"))
        assertEquals(TextsChoice.WARN, SettingsRepository.resolveTextsChoice(1, id, values))
    }

    @Test fun absentKeysFallToAllLineDefaultThenOff() {
        var values = texts(emptyMap())
        assertEquals(TextsChoice.OFF, SettingsRepository.resolveTextsChoice(1, "any", values))
        assertEquals(TextsChoice.OFF, SettingsRepository.allLineDefaultFrom(values))
        assertNull(SettingsRepository.simOverrideFrom(values, 1, "any"))
        values = texts(mapOf("sms_texts_all_default" to "WARN"))
        assertEquals(TextsChoice.WARN, SettingsRepository.resolveTextsChoice(1, "any", values))
        assertEquals(TextsChoice.WARN, SettingsRepository.allLineDefaultFrom(values))
    }

    @Test fun unknownSubscriptionNeverMatches() {
        val values = texts(mapOf(
            "sms_texts_sim_7_l" to "MOVE_TO_BLOCKED",
            "sms_texts_choice_l" to "MOVE_TO_BLOCKED",
            "sms_texts_all_default" to "MOVE_TO_BLOCKED",
        ))
        assertNull(SettingsRepository.resolveTextsChoice(null, "l", values))
        assertNull(SettingsRepository.resolveTextsChoice(-1, "l", values))
        assertNull(SettingsRepository.resolveTextsChoice(Int.MAX_VALUE, "l", values))
    }

    @Test fun wrongTypeAndUnknownValuesFailOpenToOff() {
        val id = "list-2"
        val values = texts(mapOf(
            "sms_texts_choice_$id" to 1,
            "sms_texts_all_default" to true,
            "sms_texts_sim_3_list-2" to "maybe",
        ))
        assertEquals(TextsChoice.OFF, SettingsRepository.textsChoiceFrom(values, id))
        assertEquals(TextsChoice.OFF, SettingsRepository.allLineDefaultFrom(values))
        assertEquals(TextsChoice.OFF, SettingsRepository.resolveTextsChoice(3, id, values))
        assertEquals(TextsChoice.OFF, SettingsRepository.resolveTextsChoice(3, "other", values))
    }

    @Test fun invalidPresentKeyStopsChainInsteadOfFallingThrough() {
        val values = texts(mapOf(
            "sms_texts_sim_5_l9" to 7,
            "sms_texts_choice_l9" to 9,
            "sms_texts_all_default" to "WARN",
        ))
        assertEquals(TextsChoice.OFF, SettingsRepository.resolveTextsChoice(5, "l9", values))
    }

    @Test fun refreshNeverTouchesTheTextsSnapshot() {
        val s = store()
        val id = s.lists.value.single().id
        val values = texts(mapOf("sms_texts_choice_$id" to "WARN"))
        val before = values.toMap()
        s.refresh(id)
        s.refreshAll()
        assertEquals(before, values)
        assertEquals(TextsChoice.WARN, SettingsRepository.resolveTextsChoice(1, id, values))
        assertEquals(TextsChoice.WARN, SettingsRepository.textsChoiceFrom(values, id))
    }

    @Test fun migrationKeepsTextsOffByDefaultAndNoCallsKeys() {
        val values = texts(mapOf("block" to true))
        assertEquals(TextsChoice.OFF, SettingsRepository.resolveTextsChoice(1, "legacy-list", values))
        assertEquals(TextsChoice.OFF, SettingsRepository.allLineDefaultFrom(values))
        assertNull(SettingsRepository.simOverrideFrom(values, 1, "any"))
        assertTrue(values.keys.none { it.startsWith("calls_") })
    }

    @Test fun bothOffKeepsSubscription() {
        val s = store()
        val id = s.lists.value.single().id
        s.setBlock(id, false)
        assertEquals(1, s.lists.value.size)
        assertEquals(false, s.lists.value.single().block)
    }

    @Test fun textsControlsHonourTheMasterGateInSource() {
        val source = mainFile("java/org/evensteven/phone/ui/settings/SettingsSpamListsSection.kt")
        assertTrue(source.contains("enabled = textsGate"))
        assertTrue(source.contains("spam_list_texts_gate_off"))
        assertTrue(source.contains("smsScreeningEnabled"))
        assertTrue(source.contains("SmsRoleAction.ALREADY_HELD"))
        assertTrue(source.contains("spam_list_texts_choice"))
    }

    @Test fun textsHandlersNeverRemoveTheSubscription() {
        val source = mainFile("java/org/evensteven/phone/ui/settings/SettingsSpamListsSection.kt")
        val chipAt = source.indexOf("onSetTextsChoice(list.id, option)")
        assertTrue(chipAt >= 0)
        val window = source.substring(chipAt, chipAt + 200)
        assertTrue(!window.contains("onRemove"))
    }

    private fun mainFile(relative: String): String = listOf(
        File("src/main/$relative"),
        File("app/src/main/$relative"),
        File("../app/src/main/$relative")
    ).first { it.exists() }.readText()
}
