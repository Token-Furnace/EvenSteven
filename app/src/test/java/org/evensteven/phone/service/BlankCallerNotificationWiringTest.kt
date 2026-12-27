package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1376: a caller with neither a display name nor a number must be
 * shown with the existing unknown-caller text (history_unknown) everywhere
 * a call notification names the caller: the CallStyle Person for the
 * incoming and running call notifications, and the notification content
 * titles, including the NotificationCompat fallback notifications.
 *
 * JVM source pins (precedent: RecordingWiringTest, SipLineLabelSnapshotWiringTest):
 * the notification builders need an Android runtime, so the wiring is
 * pinned by exact source-presence assertions on SipForegroundService.kt.
 */
class BlankCallerNotificationWiringTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/service/SipForegroundService.kt"),
        File("app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt")
    ).first { it.exists() }.readText()

    private fun section(start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing section start: $start", from >= 0)
        val to = source.indexOf(end, from)
        assertTrue("missing section end: $end after $start", to > from)
        return source.substring(from, to)
    }

    private fun countIn(haystack: String, needle: String): Int = haystack.split(needle).size - 1

    // #1489: the title is the saved name, else the number; with neither, the
    // unknown-caller text (res/values/strings.xml history_unknown).
    private val nameOrNumber = "call.remoteName.ifBlank { call.remoteNumber }"
    private val callerDisplay = "callerTitle"
    private val callerTitleAssign = "val callerTitle = peer.title ?: context.getString(R.string.history_unknown)"
    private val personSetName = ".setName($callerDisplay)"
    private val contentTitleCall = ".setContentTitle($callerDisplay)"
    private val displayNameAssign = "val displayName = $callerDisplay"

    @Test
    fun bothCallStylePersonSitesFallBackToUnknownWhenCallerIsBlank() {
        val incomingPerson = section(
            "val caller = Person.Builder()",
            "Notification.CallStyle.forIncomingCall(caller"
        )
        val ongoingPerson = section(
            "if (service != null)",
            "Notification.CallStyle.forOngoingCall(caller"
        )
        assertTrue(
            "incoming CallStyle Person setName must fall back to history_unknown when name and number are blank",
            incomingPerson.contains(personSetName)
        )
        assertTrue(
            "ongoing CallStyle Person setName must fall back to history_unknown when name and number are blank",
            ongoingPerson.contains(personSetName)
        )
        assertEquals("exactly the two CallStyle Person sites use the fallback", 2, countIn(source, personSetName))
    }

    @Test
    fun allCallerNamingContentTitlesFallBackToUnknownWhenCallerIsBlank() {
        val incomingNotif = section(
            "val notif = Notification.Builder(context, channelId)",
            "if (runCatching { nm.notify(CALL_NOTIFICATION_ID, notif) }"
        )
        val incomingFallback = section(
            "val fallback = NotificationCompat.Builder(context, channelId)",
            "runCatching { nm.notify(CALL_NOTIFICATION_ID, fallback) }"
        )
        val ongoingFallback = section(
            "val fallback = NotificationCompat.Builder(context, CHANNEL_ONGOING_CALL)",
            "runCatching { nm.notify(CALL_NOTIFICATION_ID, fallback) }"
        )
        assertEquals(
            "incoming main notification title must fall back to history_unknown",
            1, countIn(incomingNotif, contentTitleCall)
        )
        assertEquals(
            "incoming NotificationCompat fallback title must fall back to history_unknown",
            1, countIn(incomingFallback, contentTitleCall)
        )
        assertEquals(
            "ongoing NotificationCompat fallback title must fall back to history_unknown",
            1, countIn(ongoingFallback, contentTitleCall)
        )
        assertEquals("exactly three caller-naming content titles use the fallback", 3, countIn(source, contentTitleCall))
    }

    @Test
    fun ongoingDisplayNameFallsBackToUnknownWhenCallerIsBlank() {
        val ongoing = section(
            "fun showOngoingCallNotification(",
            "fun showMissedCallNotification("
        )
        assertTrue(
            "ongoing displayName must fall back to history_unknown when name and number are blank",
            ongoing.contains(displayNameAssign)
        )
        assertEquals(
            "the ongoing displayName must use the fallback",
            1, countIn(ongoing, displayNameAssign)
        )
    }

    @Test
    fun noBareCallerNameOrNumberRemains() {
        assertEquals("incoming and running notices resolve the title", 2, countIn(source, callerTitleAssign))
        assertEquals(
            "the CallStyle Person setName sites must not keep the bare name/number expression",
            0, countIn(source, ".setName($nameOrNumber)")
        )
        assertEquals(
            "the caller-naming content titles must not keep the bare name/number expression",
            0, countIn(source, ".setContentTitle($nameOrNumber)")
        )
    }
}
