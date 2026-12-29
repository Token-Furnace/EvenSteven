package org.evensteven.phone.telecom

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.R
import org.evensteven.phone.data.builtInNumberNameKey
import org.junit.Assert.assertEquals
import org.junit.Test

class BuiltInNumberNamesCountingTest {
    @Test
    fun `mixed line emergency rows survive SIM and voicemail hits`() {
        val number = "555-0199"
        val sim = CallLineId.Sim("carrier", "PhoneService", "mapped", 0)
        val voicemailLine = CallLineId.Sim("carrier", "PhoneService", "voicemail", 0)
        val detector = AndroidEmergencyDetector(object : AndroidEmergencyDetector.PlatformEmergencyLookup {
            override fun isEmergencyNumber(number: String): Boolean? = true
            override fun emergencyNumbersOrNull(): Set<String>? = setOf(number)
        })
        val context = object : NullFrameworkContext() {
            override fun getResources(): Resources = object : Resources(null, null, null) {
                override fun getString(id: Int): String = when (id) {
                    R.string.history_emergency -> "Emergency"
                    R.string.history_voicemail -> "Voicemail"
                    else -> error("Unexpected string resource: $id")
                }
            }
        }
        val names = BuiltInNumberNames(context, emergencyDetectorOverride = detector)
        val lookup = names.LookupContext(
            mapOf(
                sim to BuiltInNumberNames.LineSnapshot(1, null, null, mapOf("5550199" to "Carrier service")),
                voicemailLine to BuiltInNumberNames.LineSnapshot(2, number, "Carrier voicemail", emptyMap()),
            ),
            setOf(number),
        )

        val resolved = lookup.resolveAll(
            sequenceOf(number to sim, number to voicemailLine, number to CallLineId.Sip("unmapped"), number to null),
        )

        assertEquals("Carrier service", resolved[builtInNumberNameKey(sim, number)])
        assertEquals("Carrier voicemail", resolved[builtInNumberNameKey(voicemailLine, number)])
        assertEquals("Emergency", resolved[builtInNumberNameKey(CallLineId.Sip("unmapped"), number)])
        assertEquals("Emergency", resolved[builtInNumberNameKey(null, number)])
    }

    @Test
    fun `snapshot batches platform list and repeated history numbers`() {
        var listReads = 0
        var subscriptionReads = 0
        val queried = mutableListOf<String>()
        val detector = AndroidEmergencyDetector(object : AndroidEmergencyDetector.PlatformEmergencyLookup {
            override fun isEmergencyNumber(number: String): Boolean? {
                queried += number
                return false
            }

            override fun emergencyNumbersOrNull(): Set<String>? {
                listReads++
                return setOf("112", "911")
            }
        })
        val names = BuiltInNumberNames(
            NullFrameworkContext(),
            emergencyDetectorOverride = detector,
            activeSubscriptionIdsOverride = { subscriptionReads++; emptyList() },
        )

        // Same 328-row shape as capped Recents: 20 distinct numbers, repeated across rows.
        val rows = (0 until 328).map { index -> "555${(index % 20).toString().padStart(4, '0')}" to null }
        names.snapshot().resolveAll(rows.asSequence())

        assertEquals("one emergency-list read per batch", 1, listReads)
        assertEquals("one active-subscription read per snapshot", 1, subscriptionReads)
        assertEquals("one platform query per distinct number", 20, queried.size)
        assertEquals(20, queried.toSet().size)

        // A new batch gets exactly one new platform/list + subscription snapshot read.
        names.snapshot().resolveAll(rows.asSequence())
        assertEquals(2, listReads)
        assertEquals(2, subscriptionReads)
        assertEquals(40, queried.size)
    }

    private open class NullFrameworkContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getContentResolver(): ContentResolver = null!!
        override fun getResources(): Resources = null!!
        override fun getSystemService(name: String): Any? = null
    }
}
