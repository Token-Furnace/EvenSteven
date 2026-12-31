package org.evensteven.phone.service

import android.os.Build
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsetNoticeAlertApiTest {
    @Test
    fun vibratorManagerIsSelectedOnlyOnApi31AndNewer() {
        assertFalse(usesVibratorManager(Build.VERSION_CODES.R))
        assertTrue(usesVibratorManager(Build.VERSION_CODES.S))
    }

    @Test
    fun toneIsNotReleasedBeforeItsRequestedDurationAndIsReleasedOnce() {
        val events = mutableListOf<String>()
        val tone = FakeTone(events)
        val scheduler = FakeScheduler()

        retainHeadsetAlertTone(tone, scheduler, durationMs = 300)

        assertEquals(listOf("start:300"), events) // Negative control: immediate release must fail here.
        assertEquals(300L, scheduler.delayMs)
        scheduler.advanceBy(299)
        assertEquals(listOf("start:300"), events)
        scheduler.advanceBy(1)
        assertEquals(listOf("start:300", "release"), events)
        scheduler.advanceBy(300)
        assertEquals(listOf("start:300", "release"), events)

        val source = File("src/main/java/org/evensteven/phone/service/HeadsetNoticeAlert.kt").readText()
        val productionPath = source.substringAfter("private fun playTone(context: Context) {")
            .substringBefore("private fun vibrateOnce(context: Context)")
        assertTrue(productionPath.contains("retainHeadsetAlertTone("))
    }

    private class FakeTone(private val events: MutableList<String>) : HeadsetAlertTone {
        override fun start(durationMs: Int): Boolean {
            events += "start:$durationMs"
            return true
        }

        override fun release() {
            events += "release"
        }
    }

    private class FakeScheduler : HeadsetAlertToneScheduler {
        var delayMs = -1L
        private var elapsedMs = 0L
        private var deadlineMs = -1L
        private var task: (() -> Unit)? = null

        override fun schedule(delayMs: Long, task: () -> Unit): Boolean {
            this.delayMs = delayMs
            deadlineMs = elapsedMs + delayMs
            this.task = task
            return true
        }

        fun advanceBy(ms: Long) {
            elapsedMs += ms
            if (elapsedMs >= deadlineMs) task?.also { task = null }?.invoke()
        }
    }
}
