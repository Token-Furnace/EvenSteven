package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #41: rotating the compose screen, or losing the process, neither loses a text nor offers it twice. */
class ComposeRecreationTest {
    private val sends = ComposeSends()
    private fun step(saved: ComposeSaved?, sendAtOnce: Boolean = false, sends: ComposeSends = this.sends) =
        composeStep("from the link", sendAtOnce, saved, sends)

    @Test
    fun aFirstScreenEditsALinkAndSendsAnExplicitText() {
        assertEquals(ComposeStep.Edit("from the link"), step(null))
        assertEquals(ComposeStep.Send("from the link"), step(null, sendAtOnce = true))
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
        for (sendAtOnce in listOf(false, true)) {
            assertEquals("process died", ComposeStep.Interrupted("mine"), step(saved, sendAtOnce, ComposeSends()))
        }
        sends.begin("id")
        for (sendAtOnce in listOf(false, true)) assertEquals(ComposeStep.Sending("mine", "id"), step(saved, sendAtOnce))
        sends.end("id")
        for (sendAtOnce in listOf(false, true)) assertEquals(ComposeStep.Done, step(saved, sendAtOnce))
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

    /** The Activity needs a device; pin that it saves and restores through the rules above. */
    @Test
    fun theActivitySavesTheTextAndTheStartedSend() {
        fun read(path: String) = listOf(File(path), File("app/$path")).first { it.exists() }.readText()
        val source = read("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/SmsRoleEntries.kt")
        val save = source.substringAfter("override fun onSaveInstanceState(").substringBefore("override fun onDestroy(")
        assertTrue(save.contains("input?.let { ComposeSaved(it.text.toString(), null) }"))
        assertTrue(save.contains("putString(STATE_TEXT, now.text)") && save.contains("putString(STATE_SEND, now.sendId)"))
        val create = source.substringAfter("override fun onCreate(").substringBefore("override fun onSaveInstanceState(")
        assertTrue(create.contains("getString(STATE_TEXT)") && create.contains("getString(STATE_SEND)") && create.contains("composeStep("))
        val send = source.substringAfter("private fun send(recipient").substringBefore("private fun showSending(")
        assertTrue("marked before the worker starts", send.indexOf("saved = ComposeSaved(body, sendId)") in 0 until send.indexOf("Thread {"))
        // noHistory would end the screen, and the draft with it, whenever the user looks at another app.
        val entry = read("src/smsRoleProof/AndroidManifest.xml").substringAfter("ComposeEligibilityActivity").substringBefore("</activity>")
        assertFalse(entry.contains("noHistory"))
    }
}
