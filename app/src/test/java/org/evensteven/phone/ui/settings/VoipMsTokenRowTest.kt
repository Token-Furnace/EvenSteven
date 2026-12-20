package org.evensteven.phone.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM pins for the voip.ms 3CX token row logic (#738 D1).
 * No Compose/Android/Robolectric infra — only the extracted state helpers.
 */
class VoipMsTokenRowTest {

    @Test
    fun saveRefusedWhenBlankOrWhitespace() {
        assertFalse(canSaveVoipMsToken(""))
        assertFalse(canSaveVoipMsToken("   "))
        assertFalse(canSaveVoipMsToken("\t"))
    }

    @Test
    fun saveAllowedWhenTokenHasContent() {
        assertTrue(canSaveVoipMsToken("tok_PLACEHOLDER_never_send"))
        assertTrue(canSaveVoipMsToken("  tok  "))
    }

    @Test
    fun tokenStateSetOnlyWhenStored() {
        assertFalse(voipMsTokenIsSet(null))
        assertTrue(voipMsTokenIsSet("tok_PLACEHOLDER_never_send"))
    }
}
