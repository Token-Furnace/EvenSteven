package org.evensteven.phone.voicemail

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import org.evensteven.phone.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicemailStatusTest {
    @Test
    fun theFirstNewTryComesSoonAndLaterOnesLessOften() {
        val seconds = (0..7).map { VoicemailSyncJob.retryDelayMs(it) / 1000 }
        assertEquals(listOf(30L, 30, 120, 600, 1800, 7200, 7200, 7200), seconds)
    }

    @Test
    fun eitherDisabledPackageCountsForTheCallingUser() {
        for (installed in listOf("com.samsung.vvm", "com.samsung.vvm.se")) {
            assertTrue(hasSamsungVoicemail { name, flags ->
                assertEquals(PackageManager.MATCH_DISABLED_COMPONENTS, flags)
                if (name != installed) throw SecurityException()
                ApplicationInfo.FLAG_INSTALLED
            })
        }
        assertFalse(hasSamsungVoicemail { _, _ -> ApplicationInfo.FLAG_SYSTEM })
        assertFalse(hasSamsungVoicemail { _, _ -> throw SecurityException() })
    }

    @Test
    fun samsungVoicemailStateIsThreeValued() {
        // A confirmed installation of either package wins over a refusal for the other.
        for (installed in listOf("com.samsung.vvm", "com.samsung.vvm.se")) {
            assertEquals(
                SamsungVoicemailState.INSTALLED,
                samsungVoicemailState { name, flags ->
                    assertEquals(PackageManager.MATCH_DISABLED_COMPONENTS, flags)
                    if (name != installed) throw SecurityException()
                    ApplicationInfo.FLAG_INSTALLED
                },
            )
        }
        // Neither package installed.
        assertEquals(SamsungVoicemailState.ABSENT, samsungVoicemailState { _, _ -> 0 })
        // Android refuses to say and nothing is confirmed installed.
        assertEquals(SamsungVoicemailState.UNKNOWN, samsungVoicemailState { _, _ -> throw SecurityException() })
    }

    @Test
    fun onlyLateRepliesWithSamsungPresentGetTheSamsungExplanation() {
        assertEquals(R.string.vvm_waiting, waitingText(late = false, samsungApp = true))
        assertEquals(R.string.vvm_no_reply, waitingText(late = true, samsungApp = false))
        assertEquals(R.string.vvm_no_reply_samsung, waitingText(late = true, samsungApp = true))
    }

    @Test
    fun onlyAFullKnownReadyMailboxWarns() {
        val full = VoicemailState(phase = VoicemailPhase.READY, mailboxUsed = 17, mailboxLimit = 17)
        assertTrue(full.mailboxFull)
        assertTrue(full.copy(mailboxUsed = 18).mailboxFull)
        assertFalse(full.copy(mailboxUsed = 16).mailboxFull)
        assertFalse(full.copy(mailboxLimit = 0).mailboxFull)
        assertFalse(full.copy(mailboxLimit = -1).mailboxFull)
        assertFalse(full.copy(phase = VoicemailPhase.OFF).mailboxFull)
        assertFalse(full.copy(phase = VoicemailPhase.WAITING_FOR_CARRIER).mailboxFull)
    }
}
