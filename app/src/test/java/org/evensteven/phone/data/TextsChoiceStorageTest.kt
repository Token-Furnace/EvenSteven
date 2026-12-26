package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextsChoiceStorageTest {

    @Test
    fun `parseTextsValue accepts known names and rejects unknown null wrong type`() {
        assertEquals(TextsChoice.OFF, parseTextsValue("OFF"))
        assertEquals(TextsChoice.WARN, parseTextsValue("WARN"))
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, parseTextsValue("MOVE_TO_BLOCKED"))
        assertEquals(null, parseTextsValue("NOPE"))
        assertEquals(null, parseTextsValue(""))
        assertEquals(null, parseTextsValue(null))
        assertEquals(null, parseTextsValue(1))
        assertEquals(null, parseTextsValue(true))
    }

    @Test
    fun `chain precedence per-list over all-lines default`() {
        val values = mapOf<String, Any?>(
            TEXTS_ALL_DEFAULT_KEY to "WARN",
            textsChoiceKey("list-a") to "MOVE_TO_BLOCKED",
        )
        assertEquals(TextsChoice.MOVE_TO_BLOCKED, resolveTextsChoice(values, "list-a"))
        assertEquals(TextsChoice.WARN, resolveTextsChoice(values, "list-b"))
    }

    @Test
    fun `absent keys fall through to OFF default`() {
        assertEquals(TextsChoice.OFF, resolveTextsChoice(emptyMap(), "list-a"))
        assertEquals(TextsChoice.OFF, resolveTextsChoice(emptyMap(), null))
    }

    @Test
    fun `wrong type or unknown value is malformed fail closed OFF and stops chain`() {
        val wrongType = mapOf<String, Any?>(
            TEXTS_ALL_DEFAULT_KEY to "MOVE_TO_BLOCKED",
            textsChoiceKey("list-a") to 42, // wrong type
        )
        assertEquals(TextsChoice.OFF, resolveTextsChoice(wrongType, "list-a"))

        val unknown = mapOf<String, Any?>(
            TEXTS_ALL_DEFAULT_KEY to "WARN",
            textsChoiceKey("list-a") to "FUTURE_VALUE",
        )
        assertEquals(TextsChoice.OFF, resolveTextsChoice(unknown, "list-a"))

        val nullValue = mapOf<String, Any?>(
            TEXTS_ALL_DEFAULT_KEY to "WARN",
            textsChoiceKey("list-a") to null,
        )
        assertEquals(TextsChoice.OFF, resolveTextsChoice(nullValue, "list-a"))
    }

    @Test
    fun `malformed all-lines default fails closed OFF`() {
        assertEquals(TextsChoice.OFF, resolveTextsChoice(mapOf<String, Any?>(TEXTS_ALL_DEFAULT_KEY to 7), "list-a"))
        assertEquals(TextsChoice.OFF, resolveTextsChoice(mapOf<String, Any?>(TEXTS_ALL_DEFAULT_KEY to "BAD"), null))
    }

    @Test
    fun `reset-to-inherited removes per-list cell so default applies`() {
        val withCell = mapOf<String, Any?>(
            TEXTS_ALL_DEFAULT_KEY to "WARN",
            textsChoiceKey("list-a") to "MOVE_TO_BLOCKED",
        )
        val afterReset = withCell - textsChoiceKey("list-a")
        assertEquals(TextsChoice.WARN, resolveTextsChoice(afterReset, "list-a"))
        // all-lines default untouched
        assertEquals(TextsChoice.WARN, resolveTextsChoice(afterReset, "list-b"))
    }

    @Test
    fun `texts choice keys are identified for export restore`() {
        assertTrue(isTextsChoiceKey(TEXTS_ALL_DEFAULT_KEY))
        assertTrue(isTextsChoiceKey(textsChoiceKey("abc")))
        assertFalse(isTextsChoiceKey("sms_screening_enabled"))
        assertFalse(isTextsChoiceKey("sms_texts_sim_1_abc")) // per-SIM deferred, not a v1.2.0 key
    }

    @Test
    fun `export filters no texts keys and keeps them as typed prefs`() {
        // texts keys live in main prefs and are not device-only; exportPrefs uses typedPrefs which
        // keeps non-device-only keys. We verify the key classification is stable.
        assertFalse(isDeviceOnlyTextsKey(TEXTS_ALL_DEFAULT_KEY))
        assertFalse(isDeviceOnlyTextsKey(textsChoiceKey("list-a")))
    }

    @Test
    fun `remap texts keys after spam restore remaps list ids and drops unknown`() {
        val fileTexts = mapOf<String, Any?>(
            TEXTS_ALL_DEFAULT_KEY to "WARN",
            textsChoiceKey("old-1") to "MOVE_TO_BLOCKED",
            textsChoiceKey("old-2") to "WARN",
            textsChoiceKey("orphan") to "MOVE_TO_BLOCKED",
        )
        val restoredIds = mapOf("old-1" to "new-1", "old-2" to "new-2")
        val remapped = remapTextsChoiceKeys(fileTexts, restoredIds)
        assertEquals("WARN", remapped[TEXTS_ALL_DEFAULT_KEY])
        assertEquals("MOVE_TO_BLOCKED", remapped[textsChoiceKey("new-1")])
        assertEquals("WARN", remapped[textsChoiceKey("new-2")])
        assertFalse(remapped.containsKey(textsChoiceKey("orphan")))
        assertFalse(remapped.containsKey(textsChoiceKey("old-1")))
    }

    @Test
    fun `remap keeps explicit OFF fail closed for unmapped list entry`() {
        val fileTexts = mapOf<String, Any?>(textsChoiceKey("old-1") to "OFF")
        val remapped = remapTextsChoiceKeys(fileTexts, emptyMap())
        // unmapped OFF is dropped (no list to attach to); absence means default OFF anyway.
        assertFalse(remapped.containsKey(textsChoiceKey("old-1")))
    }

    @Test
    fun `remap malformed value becomes OFF not crash`() {
        val fileTexts = mapOf<String, Any?>(
            textsChoiceKey("old-1") to 99,
            textsChoiceKey("old-2") to "GARBAGE",
        )
        val restoredIds = mapOf("old-1" to "new-1", "old-2" to "new-2")
        val remapped = remapTextsChoiceKeys(fileTexts, restoredIds)
        assertEquals("OFF", remapped[textsChoiceKey("new-1")])
        assertEquals("OFF", remapped[textsChoiceKey("new-2")])
    }

    @Test
    fun `round trip map export import preserves values`() {
        val original = mapOf<String, Any?>(
            TEXTS_ALL_DEFAULT_KEY to "WARN",
            textsChoiceKey("list-1") to "MOVE_TO_BLOCKED",
            textsChoiceKey("list-2") to "OFF",
        )
        val exported = exportTextsChoiceMap(original)
        val imported = importTextsChoiceMap(exported)
        assertEquals(original, imported)
    }

    @Test
    fun `importTextsChoiceMap wrong type fails closed per key not crash`() {
        val file = mapOf<String, Any?>(
            TEXTS_ALL_DEFAULT_KEY to 123,
            textsChoiceKey("list-1") to "WARN",
            textsChoiceKey("list-2") to "BOGUS",
            "unrelated" to "keep-out",
        )
        val imported = importTextsChoiceMap(file)
        assertEquals("OFF", imported[TEXTS_ALL_DEFAULT_KEY])
        assertEquals("WARN", imported[textsChoiceKey("list-1")])
        assertEquals("OFF", imported[textsChoiceKey("list-2")])
        assertFalse(imported.containsKey("unrelated"))
    }

    @Test
    fun `default is OFF everywhere`() {
        assertEquals(TextsChoice.OFF, TextsChoice.default())
        assertEquals(TextsChoice.OFF, resolveTextsChoice(emptyMap(), null))
        assertEquals(TextsChoice.OFF, resolveTextsChoice(emptyMap(), "any"))
    }
}
