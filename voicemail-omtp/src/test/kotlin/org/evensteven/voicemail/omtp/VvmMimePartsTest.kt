package org.evensteven.voicemail.omtp

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/** Which part of a multipart message is played. */
class VvmMimePartsTest {
    private val audio = byteArrayOf(35, 33, 65, 77, 82, 10, 1, 2)
    private val encoded = Base64.getEncoder().encodeToString(audio)

    private fun message(parts: String) =
        "From: 5550100@example.invalid\r\nContent-Type: multipart/voice-message; boundary=a\r\n\r\n$parts--a--\r\n"

    private fun parse(parts: String) = VvmMimeParser.parse(message(parts).toByteArray()).audioBytes()

    @Test
    fun anEmptyAudioPartDoesNotHideTheRecording() {
        val parts = "--a\r\nContent-Type: audio/amr\r\n\r\n\r\n" +
            "--a\r\nContent-Type: audio/amr\r\nContent-Transfer-Encoding: base64\r\n\r\n$encoded\r\n"
        assertArrayEquals(audio, parse(parts))
    }

    @Test
    fun aNestedOctetStreamAmrIsFound() {
        val parts = "--a\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n" +
            "--b\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment; filename=\"m.amr\"\r\n" +
            "Content-Transfer-Encoding: base64\r\n\r\n$encoded\r\n--b--\r\n"
        assertArrayEquals(audio, parse(parts))
    }

    @Test
    fun wordsSentAsAudioAreNotPlayed() {
        val parts = "--a\r\nContent-Type: audio/amr\r\nX-SwVvmg-Part-Type: text\r\n\r\nIgnore this part.\r\n" +
            "--a\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment; filename=\"a;b.wav\"\r\n" +
            "Content-Transfer-Encoding: base64\r\n\r\n$encoded\r\n"
        assertArrayEquals(audio, parse(parts))
    }
}
