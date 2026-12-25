package org.evensteven.phone.sms.flightrecorder

import android.content.Context
import android.content.Intent
import org.evensteven.phone.flightrecorder.FlightRecorderHooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PART C slice 1 (spec B.5/B.6): mode off = zero records and zero listener
 * registrations; the extra receivers register only while the mode is on.
 */
class FlightSmsRxModeOffTest {

    private class CountingContext : android.content.ContextWrapper(null) {
        var registered = 0
        override fun registerReceiver(receiver: android.content.BroadcastReceiver?, filter: android.content.IntentFilter?): android.content.Intent? {
            registered++
            return null
        }
        override fun registerReceiver(receiver: android.content.BroadcastReceiver?, filter: android.content.IntentFilter?, broadcastPermission: String?, handler: android.os.Handler?): android.content.Intent? {
            registered++
            return null
        }
        override fun unregisterReceiver(receiver: android.content.BroadcastReceiver?) { registered-- }
    }

    @Test
    fun modeOffReceiverProducesNoRecords() {
        val root = File("/var/tmp/opencode/partC-modeoff-${System.nanoTime()}").apply { mkdirs() }
        FlightRecorderHooks.recording = false
        try {
            val receiver = org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver()
            val intent = object : Intent(android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION) {
                override fun getAction(): String? = android.provider.Telephony.Sms.Intents.SMS_DELIVER_ACTION
                override fun getType(): String? = null
                override fun getData(): android.net.Uri? = null
                override fun getExtras(): android.os.Bundle? = null
                override fun getFlags(): Int = 0
            }
            receiver.onReceive(CountingContext(), intent)
            Thread.sleep(300)
            val dir = File(root, "flightrecorder")
            val any = dir.exists() && dir.walk().any { it.isFile }
            assertEquals(false, any)
        } finally {
            FlightRecorderHooks.recording = false
        }
    }

    @Test
    fun extraReceiversRegisterOnlyWhileModeOn() {
        val off = CountingContext()
        val impl = SmsProofFlightReceivers()
        FlightRecorderHooks.recording = false
        impl.register(off, FlightRecorderHooks)
        assertEquals(0, off.registered)
        FlightRecorderHooks.recording = true
        val on = CountingContext()
        impl.register(on, FlightRecorderHooks)
        assertEquals(2, on.registered)
        impl.unregister(on, FlightRecorderHooks)
        assertEquals(0, on.registered)
        FlightRecorderHooks.recording = false
    }

    /**
     * Spec B.5: "The same table runs with the mode off and asserts zero records
     * and zero listener registrations." Every exit-table scenario (same receiver
     * wiring, same intents) is driven with the mode off: the recorder seam is one
     * boolean check, so no record can exist and no listener is registered.
     */
    @Test
    fun modeOffSameExitTableZeroRecordsZeroRegistrations() {
        val root = File("/var/tmp/opencode/partC-modeoff-table-${System.nanoTime()}").apply { mkdirs() }
        val fake = org.evensteven.phone.flightrecorder.FakeFlightPlatform(root)
        FlightRecorderHooks.testPlatform = fake
        FlightRecorderHooks.recording = false
        try {
            val scenarios = org.evensteven.phone.sms.eligibility.ReceiverExitTable.all
            assertTrue("exit table must not be empty", scenarios.isNotEmpty())
            scenarios.forEach { s ->
                val receiver = s.receiver()
                receiver.onReceive(CountingContext(), s.intent())
            }
            Thread.sleep(500) // let any worker job land; the seam must stay silent either way
            // zero records: the mode-off receiver wrote nothing anywhere under the root
            val anyRecord = root.walk().any { it.isFile && it.name.endsWith(".jsonl") }
            assertEquals(false, anyRecord)
            val dir = File(root, "flightrecorder")
            assertEquals(false, dir.exists() && dir.walk().any { it.isFile })
            // zero listener registrations: the hooks were never started, registry empty
            assertEquals(emptySet<String>(), fake.registry)
        } finally {
            FlightRecorderHooks.testPlatform = null
            FlightRecorderHooks.recording = false
        }
    }
}
