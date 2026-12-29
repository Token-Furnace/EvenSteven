package org.evensteven.phone.voicemail

import java.io.Closeable
import java.io.File
import org.evensteven.phone.service.filetranscription.FileTranscript
import org.evensteven.phone.service.filetranscription.TimedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Every recording is turned into text once: not again on reopening, a new sync, a restart or a server move. */
class VoicemailTranscriptsTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir: File get() = folder.root
    private var listed = listOf<String>()
    private var engine: String? = "model-1"
    private var asked = 0
    private var answer: () -> FileTranscript = { FileTranscript.Text("hello there", listOf(TimedWord("hello", 1_100), TimedWord("there", 1_400))) }

    private fun app() = VoicemailTranscripts(
        TranscriptCache(dir), { listed }, { engine }, { from, to -> from.copyTo(to, overwrite = true) }, { asked++; answer() }, {},
        holdEngine = { steps += "load"; Closeable { steps += "release" } }, memoryLow = { memoryLow },
    )
    private val steps = mutableListOf<String>()
    private var memoryLow = false

    @Test
    fun theModelIsLoadedOnceForAllMessagesAndThenReleased() {
        repeat(4) { message("1-$it.amr", "a$it") }
        val made = answer
        answer = { steps += "text"; made() }
        val app = app()
        app.run()
        assertEquals(listOf("load", "text", "text", "text", "text", "release"), steps)
        steps.clear()
        app.run()
        assertEquals("nothing to do, nothing loaded", emptyList<String>(), steps)
    }

    @Test
    fun aCallReleasesTheModel() {
        repeat(3) { message("1-$it.amr", "a$it") }
        val made = answer
        answer = { if (asked == 2) FileTranscript.Failed(FileTranscript.Reason.BUSY) else made() }
        val app = app()
        app.run()
        assertEquals(2, asked)
        assertEquals(listOf("load", "release"), steps)
        val states = app.state.value.values.map { it.status }
        assertEquals("the refused message waits, it is not being made", 1, states.count { it == TranscriptStatus.WAITING })
        assertFalse(TranscriptStatus.MAKING in states)
        app.run()
        assertTrue("and gets its text later", app.state.value.values.all { it.status == TranscriptStatus.TEXT })
    }

    @Test
    fun anUnexpectedErrorEndsAsFailedAndTheOthersGetTheirText() {
        message("1-1.amr", "a")
        message("1-2.amr", "b")
        val made = answer
        answer = { if (asked <= VoicemailTranscripts.MAX_ATTEMPTS) throw IllegalStateException("codec") else made() }
        val app = app()
        app.run()
        assertEquals(TranscriptStatus.FAILED, app.state.value.getValue("1-1.amr").status)
        assertEquals(TranscriptStatus.TEXT, app.state.value.getValue("1-2.amr").status)
        assertEquals(listOf("load", "release"), steps)
        assertFalse("no working file is left", File(dir, "making.wav.part").exists())
    }

    @Test
    fun anEngineThatCannotBeHeldEndsAsFailed() {
        message("1-1.amr", "a")
        val app = VoicemailTranscripts(
            TranscriptCache(dir), { listed }, { engine }, { from, to -> from.copyTo(to, overwrite = true) }, { answer() }, {},
            holdEngine = { throw IllegalStateException("service") },
        )
        app.run()
        assertEquals(TranscriptStatus.FAILED, app.state.value.getValue("1-1.amr").status)
    }

    @Test
    fun turningVoicemailOffReleasesTheModel() {
        repeat(3) { message("1-$it.amr", "a$it") }
        val made = answer
        answer = { listed = emptyList(); made() }
        app().run()
        assertEquals(1, asked)
        assertEquals(listOf("load", "release"), steps)
    }

    @Test
    fun lowMemoryReleasesTheModelAndTheTextsStillCome() {
        repeat(3) { message("1-$it.amr", "a$it") }
        val made = answer
        answer = { memoryLow = true; made() }
        app().run()
        assertEquals(3, asked)
        assertEquals(listOf("load", "release"), steps)
    }

    private fun message(name: String, audio: String) {
        File(dir, name).writeText(audio)
        listed = listed + name
    }

    private fun texts() = dir.listFiles().orEmpty().filter { it.name.endsWith(".text") }

    @Test
    fun reopeningSyncingAndRestartingAskTheEngineOnce() {
        message("1-2.amr", "a")
        val app = app()
        repeat(3) { app.run() }
        assertEquals(1, asked)
        val restarted = app()
        restarted.run()
        assertEquals(1, asked)
        assertEquals("hello there", restarted.state.value.getValue("1-2.amr").text)
        assertEquals(400, restarted.state.value.getValue("1-2.amr").words[1].atMs)
    }

    @Test
    fun aMoveToAnotherServerFindsTheTextUnderTheNewNumber() {
        message("100-34.amr", "same recording")
        val app = app()
        app.run()
        // Downloaded again from the other server first, then the old copy is deleted.
        message("200-61.amr", "same recording")
        listed = listOf("200-61.amr")
        TranscriptCache(dir).delete("100-34.amr")
        app.run()
        assertEquals(1, asked)
        assertEquals(setOf("200-61.amr"), app.state.value.keys)
        assertEquals("hello there", app.state.value.getValue("200-61.amr").text)
    }

    @Test
    fun recordingsRenamedWhileANewTextIsMadeAreNotDoneAgain() {
        message("west-3.amr", "old recording")
        val app = app()
        app.run()
        message("east-45.amr", "new recording")
        val made = answer
        answer = {
            // The mailbox move finishes while the new message is being turned into text (seen on TELUS).
            File(dir, "west-3.amr").renameTo(File(dir, "east-10.amr"))
            listed = listOf("east-45.amr", "east-10.amr")
            made()
        }
        app.run()
        assertEquals(2, asked)
        assertEquals(setOf("east-45.amr", "east-10.amr"), app.state.value.keys)
    }

    @Test
    fun deletingAMessageDeletesItsText() {
        message("1-2.amr", "a")
        message("1-3.amr", "b")
        val app = app()
        app.run()
        assertEquals(2, texts().size)
        listed = listOf("1-3.amr")
        TranscriptCache(dir).delete("1-2.amr")
        app.run()
        assertEquals(1, texts().size)
        assertEquals(setOf("1-3.amr"), app.state.value.keys)
    }

    @Test
    fun aMessageDeletedWhileItsTextIsMadeLeavesNothing() {
        message("1-2.amr", "a")
        answer = {
            listed = emptyList()
            TranscriptCache(dir).delete("1-2.amr")
            FileTranscript.Text("late", emptyList())
        }
        val app = app()
        app.run()
        assertEquals(emptyList<File>(), dir.listFiles().orEmpty().toList())
        assertNull(app.state.value["1-2.amr"])
    }

    @Test
    fun anotherModelMakesTheTextAgainOnceAndAFailureKeepsTheOldOne() {
        message("1-2.amr", "a")
        app().run()
        engine = "model-2"
        answer = { FileTranscript.Failed(FileTranscript.Reason.ENGINE) }
        val app = app()
        repeat(2) { app.run() }
        assertEquals(2, asked)
        assertEquals("hello there", app.state.value.getValue("1-2.amr").text)
    }

    @Test
    fun aBrokenEngineIsAskedThreeTimesAndNoSpeechOnce() {
        message("1-2.amr", "a")
        answer = { FileTranscript.Failed(FileTranscript.Reason.ENGINE) }
        repeat(3) { app().run() }
        assertEquals(VoicemailTranscripts.MAX_ATTEMPTS, asked)
        message("1-3.amr", "b")
        answer = { FileTranscript.NoSpeech }
        repeat(2) { app().run() }
        assertEquals(VoicemailTranscripts.MAX_ATTEMPTS + 1, asked)
    }

    @Test
    fun withoutAnEngineNothingIsAskedAndNothingClaimsToBeInTheMaking() {
        message("1-2.amr", "a")
        engine = null
        val app = app()
        app.run()
        assertEquals(0, asked)
        assertFalse(app.state.value.values.any { it.status == TranscriptStatus.MAKING })
    }
}
