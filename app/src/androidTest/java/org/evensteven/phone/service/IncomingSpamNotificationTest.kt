package org.evensteven.phone.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.ScamCallCheckVerdict
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Disposable emulator only. No Telecom call, network lookup or action intent is sent. */
class IncomingSpamNotificationTest {
    @Test fun lateWarningsEditTheExistingNotice() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("syntheticNotices") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as EvenStevenApp
        val manager = app.getSystemService(NotificationManager::class.java)!!
        val sim = app.callCoordinator.cellularCallManager
        check(!app.callCoordinator.hasLiveCallLegs())
        check(manager.activeNotifications.none { it.id == 1002 || it.id == 2001 })
        sim.ensureNotificationChannels()
        // A test without any SIP account may not have started the service.
        manager.createNotificationChannel(
            NotificationChannel("evensteven_sip_incoming_v2", "Calls", NotificationManager.IMPORTANCE_HIGH)
                .apply { setSound(null, null); enableVibration(false) }
        )
        for (transport in listOf(CallTransportType.SIP, CallTransportType.CELLULAR)) {
            val sip = transport == CallTransportType.SIP
            val id = if (sip) 1002 else 2001
            val call = UnifiedCallInfo(
                callId = "fixture-$id", transportType = transport, lineId = null,
                lineLabel = "Example", remoteName = "", remoteNumber = "+12025550143",
                phase = CallPhase.INCOMING, isIncoming = true
            )
            fun read(prefix: String): android.service.notification.StatusBarNotification {
                val until = SystemClock.elapsedRealtime() + 5000
                do {
                    val posted = manager.activeNotifications.singleOrNull { it.id == id }
                    val body = posted?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)
                    if (posted != null && body != null && body.startsWith(prefix)) return posted
                    SystemClock.sleep(50)
                } while (SystemClock.elapsedRealtime() < until)
                error("Missing expected notification body for $transport")
            }
            fun update(info: UnifiedCallInfo) {
                if (sip) SipForegroundService.refreshCallNotification(app, info)
                else sim.postCellularNotification(info, updateWarning = true)
            }
            try {
                if (sip) SipForegroundService.showIncomingCallNotification(app, call)
                else sim.postCellularNotification(call)
                val first = read("")
                val original = first.notification
                assertFalse(original.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("Possible spam"))
                val channel = manager.getNotificationChannel(original.channelId)
                assertNull(channel.sound)
                assertFalse(channel.shouldVibrate())
                val suspicious = call.copy(scamVerdict = ScamCallCheckVerdict("suspicious", 27))
                update(suspicious)
                val late = read("Possible spam · Powered by ScamCallCheck")
                assertEquals(first.key, late.key)
                assertEquals(original.channelId, late.notification.channelId)
                assertTrue(late.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
                assertFalse(late.notification.publicVersion.extras.toString().contains("ScamCallCheck"))
                update(suspicious.copy(spamListName = "Example"))
                val listed = read("Possible spam: on the list Example")
                assertFalse(listed.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("ScamCallCheck"))
            } finally {
                manager.cancel(id)
            }
        }
    }
}
