package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #41: rotating the compose screen, or losing the process, neither loses a text nor offers it twice. */
class ComposeRecreationTest {
    private val sends = ComposeSends()
    private fun step(saved: ComposeSaved?, sends: ComposeSends = this.sends) =
        composeStep("from the link", saved, sends)

    @Test
    fun aFirstScreenOnlyPrefillsTheTextOfTheIntent() {
        assertEquals(ComposeStep.Edit("from the link"), step(null))
    }

    @Test
    fun editsSurviveIncludingAnEmptiedField() {
        assertEquals(ComposeStep.Edit("my own words"), step(ComposeSaved("my own words", null)))
        assertEquals(ComposeStep.Edit(""), step(ComposeSaved("", null)))
        assertEquals("after process death", ComposeStep.Edit("mine"), step(ComposeSaved("mine", null), sends = ComposeSends()))
    }

    @Test
    fun aStartedSendIsNeverOfferedOrStartedAgain() {
        val saved = ComposeSaved("mine", "id")
        assertEquals("process died", ComposeStep.Interrupted("mine"), step(saved, ComposeSends()))
        sends.begin("id")
        assertEquals(ComposeStep.Sending("mine", "id"), step(saved))
        sends.end("id")
        assertEquals(ComposeStep.Done, step(saved))
    }

    @Test
    fun theScreenThatIsThereWhenTheSendEndsIsToldOnce() {
        val told = mutableListOf<String>()
        sends.begin("id")
        sends.watch("id") { told += "old" }
        sends.unwatch("id")
        sends.watch("id") { told += "new" }
        sends.end("id")
        sends.end("id")
        assertEquals(listOf("new"), told)
        sends.watch("id") { told += "late" }
        assertEquals("ended between two screens", listOf("new", "late"), told)
    }

    /** #1106: a rebuilt screen keeps the picture as an attachment; a started send is never offered again. */
    @Test
    fun aPictureSurvivesRebuildOnlyAsAnAttachment() {
        assertEquals(
            ComposeStep.Edit("hi", "content://pic/1"),
            step(ComposeSaved("hi", null, "content://pic/1")),
        )
        assertEquals(
            ComposeStep.Edit("hi"),
            step(ComposeSaved("hi", null)),
        )
        sends.begin("id")
        assertEquals(
            ComposeStep.Sending("hi", "id", "content://pic/1"),
            step(ComposeSaved("hi", "id", "content://pic/1")),
        )
    }

    /** Review HIGH-1/2: a failure outlives the screen that started the send, but only its own watcher takes it. */
    @Test
    fun aRebuiltScreenStillGetsTheFailureAndOnlyItsOwnWatcher() {
        val told = mutableListOf<String>()
        sends.begin("id")
        val oldWatcher: () -> Unit = { told += "old" }
        sends.watch("id", oldWatcher)
        // Rotation: the new screen registers its watcher, then the old screen is destroyed.
        val newWatcher: () -> Unit = { told += (sends.takeFailure("id") ?: "finished") }
        sends.watch("id", newWatcher)
        sends.unwatch("id", oldWatcher)
        sends.fail("id", "not sent")
        sends.end("id")
        assertEquals(listOf("not sent"), told)
        assertEquals(null, sends.takeFailure("id"))
    }

    /** Any app can open the compose screen, so its only way to send is the Send button. */
    @Test
    fun onlyTheSendButtonSends() {
        val path = "src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt"
        val source = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        val activity = source.substringAfter("class ComposeEligibilityActivity").substringBefore("private fun entrySim(")
        val calls = activity.lines().filter { Regex("""(?<!fun )\b(send|sendFromEntry)\(""").containsMatchIn(it) }.map { it.trim() }
        assertEquals(
            listOf(
                ".setPositiveButton(R.string.messages_send) { _, _ -> send(recipient, field.text.toString(), pictureUri) }",
                "val category = sendFromEntry(app, recipient, body)",
            ),
            calls,
        )
        // Picking a picture only attaches it (#1106): the picker callback never sends.
        val pick = activity.substringAfter("override fun onActivityResult(").substringBefore("    /** Bounded thumbnail")
        assertFalse(pick.contains("send("))
        assertFalse(pick.contains("sendFromEntry("))
        assertFalse(pick.contains("sendPictureFromEntry("))
    }

    /** The Activity needs a device; pin that it saves and restores through the rules above. */
    @Test
    fun theActivitySavesTheTextAndTheStartedSend() {
        fun read(path: String) = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        val source = read("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt")
        val save = source.substringAfter("override fun onSaveInstanceState(").substringBefore("override fun onDestroy(")
        assertTrue(save.contains("input?.let { ComposeSaved(it.text.toString(), null, pictureUri) }"))
        assertTrue(save.contains("putString(STATE_TEXT, now.text)") && save.contains("putString(STATE_SEND, now.sendId)"))
        assertTrue(save.contains("putString(STATE_PICTURE, now.pictureUri)"))
        val create = source.substringAfter("override fun onCreate(").substringBefore("override fun onSaveInstanceState(")
        assertTrue(create.contains("getString(STATE_TEXT)") && create.contains("getString(STATE_SEND)") && create.contains("composeStep("))
        val send = source.substringAfter("private fun send(recipient").substringBefore("private fun showSending(")
        assertTrue("marked before the worker starts", send.indexOf("saved = ComposeSaved(body, sendId)") in 0 until send.indexOf("Thread {"))
        // noHistory would end the screen, and the draft with it, whenever the user looks at another app.
        val entry = read("src/smsRoleProof/AndroidManifest.xml").substringAfter("ComposeEligibilityActivity").substringBefore("</activity>")
        assertFalse(entry.contains("noHistory"))
    }
}
