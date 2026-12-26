package org.evensteven.phone.sip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Paths

/**
 * Source-pin for issue #58 residual: LinphoneEngine.sendDtmf and
 * LinphoneEngine.applyAudioCodecPreferences must refuse on a closed engine
 * before any native/SDK send, matching BaresipSipEngine's pattern and message
 * style ("evensteven: <method> refused: engine closed", no digit logged).
 *
 * A behavioral test is not possible here without the Android runtime:
 * closedFlag and listener are private and LinphoneEngine needs the linphone
 * Core SDK, so this test pins the source text instead. It asserts the guard
 * is present in both methods, in Baresip order (closed check first), and that
 * neither guard logs the digit.
 */
class LinphoneClosedGuardPinTest {

    private fun source(): String {
        // Unit-test working dir is the module dir on builders, repo root standalone:
        // walk upward until the engine source resolves.
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val fromRoot = File(dir, "engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
            if (fromRoot.isFile) return fromRoot.readText()
            val fromModule = File(dir, "src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
            if (fromModule.isFile) return fromModule.readText()
            dir = dir.parentFile
        }
        throw AssertionError("LinphoneEngine.kt not found walking up from " + File("").absolutePath)
    }

    @Test
    fun sendDtmf_refusesOnClosedEngineBeforeNativeSend() {
        val src = source()
        assertTrue("sendDtmf must exist", src.contains("override fun sendDtmf(key: String, digit: Char): Boolean"))
        // Closed guard first (Baresip order), exact message style, no digit logged.
        assertTrue("sendDtmf closed-guard missing",
            src.contains("""        if (closedFlag) {
            listener.onSipLog("evensteven: sendDtmf refused: engine closed")
            return false
        }"""))
        // Guard must precede the unknown-call branch so close wins.
        val guardIdx = src.indexOf("evensteven: sendDtmf refused: engine closed")
        val unknownIdx = src.indexOf("DTMF refused: unknown call")
        assertTrue("sendDtmf closed-guard must come before unknown-call check ($guardIdx < $unknownIdx)",
            guardIdx >= 0 && unknownIdx >= 0 && guardIdx < unknownIdx)
        // The closed-guard message must not log the digit.
        assertFalse("sendDtmf closed-guard must not log the digit",
            src.contains("evensteven: sendDtmf refused: engine closed digit"))
    }

    @Test
    fun applyAudioCodecPreferences_refusesOnClosedEngine() {
        val src = source()
        assertTrue("applyAudioCodecPreferences must exist",
            src.contains("override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>)"))
        // Closed guard first (Baresip order), exact message style, no digit logged.
        assertTrue("applyAudioCodecPreferences closed-guard missing",
            src.contains("""        if (closedFlag) {
            listener.onSipLog("evensteven: applyAudioCodecPreferences refused: engine closed")
            return
        }"""))
        // The closed-guard message must not log anything digit-like.
        assertFalse("applyAudioCodecPreferences closed-guard must not log a digit",
            src.contains("evensteven: applyAudioCodecPreferences refused: engine closed digit"))
    }

    @Test
    fun guardsUseClosedFlagNotBareClosed() {
        val src = source()
        // Linphone's terminal-close field is closedFlag (like every other Linphone guard),
        // not Baresip's bare `closed`.
        assertTrue("sendDtmf must guard on closedFlag",
            src.contains("""override fun sendDtmf(key: String, digit: Char): Boolean {
        if (closedFlag)"""))
        assertTrue("applyAudioCodecPreferences must guard on closedFlag",
            src.contains("""override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        if (closedFlag)"""))
    }
}
