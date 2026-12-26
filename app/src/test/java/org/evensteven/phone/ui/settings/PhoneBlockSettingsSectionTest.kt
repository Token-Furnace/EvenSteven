package org.evensteven.phone.ui.settings

import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneBlockSettingsSectionTest {

    @Test
    fun pasteMappingTrimsClipboardText() {
        assertEquals("abc123", phoneBlockTokenFromClipboard("  abc123  "))
        assertEquals("token", phoneBlockTokenFromClipboard("token\n"))
    }

    @Test
    fun pasteMappingHandlesMissingOrEmptyClipboard() {
        assertEquals("", phoneBlockTokenFromClipboard(null))
        assertEquals("", phoneBlockTokenFromClipboard(""))
        assertEquals("", phoneBlockTokenFromClipboard("   "))
    }

    @Test
    fun canCheckOnlyWhenTokenHasContent() {
        assertFalse(canCheckPhoneBlockToken(""))
        assertFalse(canCheckPhoneBlockToken("   "))
        assertTrue(canCheckPhoneBlockToken("abc"))
        assertTrue(canCheckPhoneBlockToken("  abc  "))
    }

    @Test
    fun clearResetDropsInputAndMarksCleared() {
        val cleared = clearedPhoneBlockUiState()
        assertEquals("", cleared.tokenInput)
        assertEquals(PhoneBlockCheckResult.CLEARED, cleared.checkResult)
    }

    @Test
    fun verifyResultMappingKeepsInputForOkAndInvalid() {
        val entered = PhoneBlockUiState(tokenInput = "secret-token", checkResult = null)

        val ok = phoneBlockStateAfterCheck(entered, PhoneBlockCheckResult.OK)
        assertEquals("secret-token", ok.tokenInput)
        assertEquals(PhoneBlockCheckResult.OK, ok.checkResult)

        val invalid = phoneBlockStateAfterCheck(entered, PhoneBlockCheckResult.INVALID)
        assertEquals("secret-token", invalid.tokenInput)
        assertEquals(PhoneBlockCheckResult.INVALID, invalid.checkResult)
    }

    @Test
    fun verifyResultMappingClearsInputWhenCleared() {
        val entered = PhoneBlockUiState(tokenInput = "secret-token", checkResult = PhoneBlockCheckResult.OK)

        val cleared = phoneBlockStateAfterCheck(entered, PhoneBlockCheckResult.CLEARED)
        assertEquals("", cleared.tokenInput)
        assertEquals(PhoneBlockCheckResult.CLEARED, cleared.checkResult)
    }

    @Test
    fun checkResultMessageMapsEachResult() {
        assertNull(phoneBlockCheckResultMessage(null))
        assertEquals(R.string.phoneblock_check_ok, phoneBlockCheckResultMessage(PhoneBlockCheckResult.OK))
        assertEquals(R.string.phoneblock_check_invalid, phoneBlockCheckResultMessage(PhoneBlockCheckResult.INVALID))
        assertEquals(R.string.phoneblock_check_cleared, phoneBlockCheckResultMessage(PhoneBlockCheckResult.CLEARED))
    }
}
