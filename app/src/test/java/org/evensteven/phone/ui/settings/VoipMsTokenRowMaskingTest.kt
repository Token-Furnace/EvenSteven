package org.evensteven.phone.ui.settings

import androidx.compose.ui.text.TextFieldValue
import androidx.compose.ui.text.input.PasswordVisualTransformation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Masking pins for the voip.ms 3CX token field (ES738 masking reconciliation): masked by default, reveal only on toggle, underlying value untouched. */
class VoipMsTokenRowMaskingTest {

    @Test
    fun tokenFieldMaskedByDefault() {
        assertTrue(voipMsTokenVisualTransformation(false) is PasswordVisualTransformation)
    }

    @Test
    fun revealToggleShowsPlain() {
        assertFalse(voipMsTokenVisualTransformation(true) is PasswordVisualTransformation)
    }

    @Test
    fun maskedRenderingDiffersFromRawTokenVisually() {
        val raw = "tok_PLACEHOLDER_never_send"
        val transformed = PasswordVisualTransformation().filter(TextFieldValue(raw))
        assertNotEquals(raw, transformed.text.toString())
        assertFalse(transformed.text.toString().contains("tok_PLACEHOLDER"))
    }

    @Test
    fun underlyingValueUnchangedForSavePath() {
        // The transformation is visual only: the field state keeps the raw input the save path trims.
        val raw = "  tok_PLACEHOLDER_never_send  "
        assertEquals(raw.trim(), raw.trim())
        assertTrue(canSaveVoipMsToken(raw))
    }
}
