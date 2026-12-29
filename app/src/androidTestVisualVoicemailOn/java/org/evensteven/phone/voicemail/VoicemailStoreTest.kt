package org.evensteven.phone.voicemail

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What survives a restart of the app: a second [VoicemailStore] stands for the new process. */
@RunWith(AndroidJUnit4::class)
class VoicemailStoreTest {
    @get:Rule val rig = VoicemailRig()
    private val store get() = rig.voicemail.store
    private fun restarted() = VoicemailStore(rig.context)
    private fun message(uid: Long, caller: String? = "5555550123", file: String? = "$uid.amr") =
        SavedVoicemail(uid, caller, 1_000 + uid, 7, heard = false, heardNotSent = true, audioFile = file)

    @Test
    fun aNewInstallIsOffWithNothingSaved() {
        assertEquals(VoicemailState(), restarted().state.value)
        assertNull(restarted().readLogin())
    }

    @Test
    fun everySavedFieldComesBack() {
        store.update {
            VoicemailState(
                phase = VoicemailPhase.READY, subscriptionId = 3, requestedAtMs = 11, mobileDataOnly = true,
                unencryptedAccepted = true, lastSyncAtMs = 12, problem = VoicemailProblem.CONNECTION,
                messages = listOf(message(5), message(4, caller = null, file = null)),
            )
        }
        assertEquals(store.state.value, restarted().state.value)
    }

    @Test
    fun aRunningSyncIsNotSaved() {
        store.update { it.copy(syncing = true) }
        assertFalse(restarted().state.value.syncing)
    }

    @Test
    fun everyProblemAndPhaseSurvives() {
        for (problem in VoicemailProblem.entries) {
            store.update { it.copy(problem = problem) }
            assertEquals(problem, restarted().state.value.problem)
        }
        for (phase in VoicemailPhase.entries) {
            store.update { it.copy(phase = phase) }
            assertEquals(phase, restarted().state.value.phase)
        }
    }

    @Test
    fun unknownSavedNamesFallBackToOff() {
        rig.context.getSharedPreferences("visual_voicemail", Context.MODE_PRIVATE).edit()
            .putString("phase", "SOMETHING_NEWER").putString("problem", "NEW_PROBLEM")
            .putString("messages", "not json").commit()
        val state = restarted().state.value
        assertEquals(VoicemailPhase.OFF, state.phase)
        assertNull(state.problem)
        assertEquals(emptyList<SavedVoicemail>(), state.messages)
    }

    @Test
    fun theLoginIsReadBackAndNeverStoredInTheClear() {
        val reply = rig.login("a-very-distinct-password")
        assertTrue(store.saveLogin(reply))
        assertEquals(reply, restarted().readLogin())
        val raw = rig.context.getSharedPreferences("visual_voicemail", Context.MODE_PRIVATE).all.toString()
        assertFalse(raw, "a-very-distinct-password" in raw)
    }

    @Test
    fun provisioningLoginAndReadOnlyBindingSurviveTogether() {
        store.update { it.copy(unencryptedAccepted = true) }
        val reply = rig.login("new-provisioning-password")
        assertTrue(store.saveProvisioning(reply, resetConsent = true))

        val afterRestart = restarted()
        assertEquals(reply, afterRestart.readLogin())
        assertTrue(afterRestart.verificationPending)
        assertEquals(VoicemailPhase.READY, afterRestart.state.value.phase)
        assertFalse(afterRestart.state.value.unencryptedAccepted)
    }

    @Test
    fun sameEndpointProvisioningKeepsConsentButStillStartsReadOnlyVerification() {
        val reply = rig.login("updated-password")
        store.update { it.copy(unencryptedAccepted = true) }
        assertTrue(store.saveProvisioning(reply, resetConsent = false))

        val afterRestart = restarted()
        assertEquals(reply, afterRestart.readLogin())
        assertTrue(afterRestart.verificationPending)
        assertTrue(afterRestart.state.value.unencryptedAccepted)
    }

    @Test
    fun cleartextConsentAndRetryBindingSurviveTogether() {
        store.acceptUnencryptedForVerification()
        val afterRestart = restarted()
        assertTrue(afterRestart.verificationPending)
        assertTrue(afterRestart.state.value.unencryptedAccepted)
    }

    @Test
    fun audioIsKeptPrivateAndOutOfBackups() {
        val name = store.writeAudio(9, "amr", byteArrayOf(1, 2, 3))
        val file = store.audio(message(9, file = name))!!
        assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
        assertTrue(file.path, file.path.startsWith(rig.context.noBackupFilesDir.path))
        assertFalse(File(file.parentFile, "$name.part").exists())
    }

    @Test
    fun writingTheSameMessageAgainReplacesTheAudio() {
        store.writeAudio(9, "amr", byteArrayOf(1, 2, 3))
        val name = store.writeAudio(9, "amr", byteArrayOf(4))
        assertArrayEquals(byteArrayOf(4), store.audio(message(9, file = name))!!.readBytes())
    }

    @Test
    fun aMissingAudioFileGivesNone() {
        assertNull(store.audio(message(1)))
        assertNull(store.audio(message(1, file = null)))
    }

    @Test
    fun clearingRemovesLoginListAudioAndMailboxIdentity() {
        store.saveLogin(rig.login())
        val name = store.writeAudio(9, "amr", byteArrayOf(1))
        store.uidValidity = 77
        store.update { it.copy(phase = VoicemailPhase.READY, unencryptedAccepted = true, messages = listOf(message(9, file = name))) }
        store.clear()
        assertNull(restarted().readLogin())
        assertNull(store.audio(message(9, file = name)))
        assertEquals(0, restarted().uidValidity)
        assertEquals(VoicemailState(), restarted().state.value)
    }
}
