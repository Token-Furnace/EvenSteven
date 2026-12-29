package org.evensteven.phone.voicemail

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/** Playback with silent sound files only. */
@RunWith(AndroidJUnit4::class)
class VoicemailPlayerTest {
    private val rig = VoicemailRig()
    private val compose = createEmptyComposeRule()
    @get:Rule val rules: TestRule = RuleChain.outerRule(rig).around(compose)

    private fun silentWav(millis: Int = 300): ByteArray {
        val data = 8_000 * 2 * millis / 1000
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(data)
        return ByteArrayOutputStream().apply {
            write(header.array())
            write(ByteArray(data))
        }.toByteArray()
    }

    private fun play(bytes: ByteArray?): Boolean? {
        val file = File(rig.context.cacheDir, "play-test.wav")
        file.delete()
        bytes?.let { file.writeBytes(it) }
        val done = CountDownLatch(1)
        val result = AtomicReference<Boolean>()
        val player = VoicemailPlayer(rig.context)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            player.play("a", file) { ok ->
                result.set(ok)
                done.countDown()
            }
        }
        done.await(20, TimeUnit.SECONDS)
        InstrumentationRegistry.getInstrumentation().runOnMainSync { player.stop() }
        file.delete()
        return result.get()
    }

    @Test
    fun aGoodFilePlaysToTheEnd() {
        // Android 15 gives the sound only to the app on screen.
        ActivityScenario.launch(VoicemailActivity::class.java).use { assertEquals(true, play(silentWav())) }
    }

    @Test
    fun aMissingFileFails() = assertEquals(false, play(null))

    @Test
    fun aDamagedFileFails() = assertEquals(false, play("not a sound file".toByteArray()))

    @Test
    fun stoppingBeforeAnythingPlaysIsHarmless() {
        val player = VoicemailPlayer(rig.context)
        player.stop()
        player.stop()
    }

    @Test
    fun listeningToTheEndMarksTheMessageHeard() {
        val name = rig.voicemail.store.writeAudio(1, "wav", silentWav())
        rig.ready()
        rig.voicemail.store.update {
            it.copy(messages = listOf(SavedVoicemail(1, "5555550123", 1, 1, heard = false, heardNotSent = false, audioFile = name)))
        }
        ActivityScenario.launch(VoicemailActivity::class.java).use {
            compose.onNodeWithTag("vvm_message").performClick()
            compose.onNodeWithTag("vvm_play").performClick()
            compose.waitUntil(20_000) { rig.state.messages.singleOrNull()?.heard != false }
            assertTrue(rig.state.messages.all { it.heard })
            rig.drain()
        }
    }
}
