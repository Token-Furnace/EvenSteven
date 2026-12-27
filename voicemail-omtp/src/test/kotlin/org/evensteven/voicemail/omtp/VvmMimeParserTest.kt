package org.evensteven.voicemail.omtp

import java.util.Base64
import org.evensteven.voicemail.testkit.KnownBug
import org.evensteven.voicemail.testkit.KnownBugRule
import org.evensteven.voicemail.testkit.ScriptedMailbox.Companion.voiceMail
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class VvmMimeParserTest {
    @get:Rule val knownBugs = KnownBugRule()
    private val audio = byteArrayOf(0, 1, 2, 13, 10, -1, -128, 127)
    private fun parse(text: String) = VvmMimeParser.parse(text.toByteArray(Charsets.ISO_8859_1))
    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    @Test
    fun theAudioPartOfAMultipartMessageIsDecoded() {
        val mail = VvmMimeParser.parse(voiceMail(seconds = "12", audio = audio))
        assertEquals("audio/amr", mail.audioMimeType())
        assertArrayEquals(audio, mail.audioBytes())
        assertEquals(12, mail.durationSeconds())
        assertTrue(mail.hasAudioAttachment())
        assertTrue(mail.codecSupported())
    }

    @Test
    fun bareLineFeedsAreReadToo() {
        val mail = parse(
            "From: a\nContent-Type: multipart/voice-message; boundary=z\n\n--z\n" +
                "Content-Type: audio/amr\nContent-Transfer-Encoding: base64\n\n${b64(audio)}\n--z--\n",
        )
        assertArrayEquals(audio, mail.audioBytes())
    }

    @Test
    fun base64FoldedOverManyLinesIsJoined() {
        val long = ByteArray(1000) { it.toByte() }
        val folded = b64(long).chunked(76).joinToString("\r\n")
        val mail = parse("Content-Type: audio/amr\r\nContent-Transfer-Encoding: BASE64\r\n\r\n$folded\r\n")
        assertArrayEquals(long, mail.audioBytes())
    }

    @Test
    fun foldedHeadersAreJoined() {
        val mail = parse(
            "Content-Type: multipart/mixed;\r\n boundary=\"q\"\r\n\r\n--q\r\nContent-Type: audio/wav\r\n\r\n${b64(audio)}\r\n--q--",
        )
        assertEquals("audio/wav", mail.audioMimeType())
    }

    @Test
    fun aPartDurationWinsOverTheMessageDuration() {
        val mail = parse(
            "Content-Duration: 5\r\nContent-Type: multipart/mixed; boundary=q\r\n\r\n--q\r\n" +
                "Content-Type: audio/amr\r\nContent-Duration: 9\r\n\r\n${b64(audio)}\r\n--q--",
        )
        assertEquals(9, mail.durationSeconds())
    }

    @Test
    fun aWrongDurationBecomesZero() {
        for (bad in listOf("", "-4", "abc", "99999999999999")) {
            assertEquals(bad, 0, VvmMimeParser.parse(voiceMail(seconds = bad)).durationSeconds())
        }
    }

    @Test
    fun anUnknownAudioTypeIsMarkedUnsupported() {
        val mail = VvmMimeParser.parse(voiceMail(type = "audio/qcelp"))
        assertFalse(mail.codecSupported())
        assertTrue(mail.hasAudioAttachment())
    }

    @Test
    fun aMessageWithoutAudioHasNone() {
        val mail = parse("From: a\r\nContent-Type: text/plain\r\n\r\nfax or notice")
        assertFalse(mail.hasAudioAttachment())
        assertEquals(0, mail.audioBytes().size)
        val parts = parse("Content-Type: multipart/mixed; boundary=q\r\n\r\n--q\r\nContent-Type: text/plain\r\n\r\nx\r\n--q--")
        assertFalse(parts.hasAudioAttachment())
    }

    private fun restricted(from: String) =
        parse("From: $from\r\nContent-Type: text/plain\r\n\r\nx").isRestrictedCli()

    @Test
    fun hiddenCallersAreMarked() {
        assertFalse(restricted("+15555550123@vvm.example.net"))
        assertFalse(restricted("5555550123"))
        assertTrue(restricted("Unknown@vvm.example.net"))
        assertTrue(parse("Content-Type: text/plain\r\n\r\nx").isRestrictedCli())
    }

    @Test
    @KnownBug("a number in angle brackets is reported as a hidden caller (field not used by the app yet)")
    fun aNumberInAngleBracketsIsNotHidden() {
        assertFalse(restricted("<5555550123@vvm.example.net>"))
    }

    @Test
    fun brokenMessagesAreRefusedWithOneKindOfError() {
        for (bad in listOf(
            "",
            "no header end at all",
            "Content-Type: multipart/mixed\r\n\r\nx",
            "Content-Type: audio/amr\r\nContent-Transfer-Encoding: base64\r\n\r\n!!!not base64!!!",
        )) {
            assertThrows(bad, IllegalArgumentException::class.java) { parse(bad) }
        }
    }

    @Test
    fun aCutOffMultipartGivesNoAudioRatherThanHalfAMessage() {
        val whole = voiceMail().toString(Charsets.ISO_8859_1)
        val cut = whole.substring(0, whole.lastIndexOf("--b--") - 6)
        assertEquals(0, parse(cut).audioBytes().size)
    }

    @Test
    fun theCallerIsNotPrinted() {
        assertFalse("5555550123" in VvmMimeParser.parse(voiceMail()).toString())
    }

    private fun part(type: String, body: String, extra: String = "") =
        "--q\r\nContent-Type: $type\r\n${extra}Content-Transfer-Encoding: base64\r\n\r\n$body\r\n"

    private fun mixed(vararg parts: String) =
        parse("Content-Type: multipart/mixed; boundary=q\r\n\r\n${parts.joinToString("")}--q--\r\n")

    // The three below are forms other open-source clients handle; Telus has not been seen to send them.

    @Test
    @KnownBug("the first audio part wins even when it is empty")
    fun anEmptyAudioPartDoesNotHideTheRealOne() {
        assertArrayEquals(audio, mixed(part("audio/amr", ""), part("audio/amr", b64(audio))).audioBytes())
    }

    @Test
    @KnownBug("audio inside a nested multipart is not found")
    fun audioInANestedMultipartIsFound() {
        val inner = "--z\r\nContent-Type: audio/amr\r\nContent-Transfer-Encoding: base64\r\n\r\n${b64(audio)}\r\n--z--"
        val mail = mixed("--q\r\nContent-Type: multipart/alternative; boundary=z\r\n\r\n$inner\r\n")
        assertArrayEquals(audio, mail.audioBytes())
    }

    @Test
    @KnownBug("an .amr attachment labelled application/octet-stream is ignored")
    fun anAmrFileWithAGenericTypeIsTaken() {
        val mail = mixed(
            part("application/octet-stream", b64(audio), "Content-Disposition: attachment; filename=a.amr\r\n"),
        )
        assertArrayEquals(audio, mail.audioBytes())
    }
}
