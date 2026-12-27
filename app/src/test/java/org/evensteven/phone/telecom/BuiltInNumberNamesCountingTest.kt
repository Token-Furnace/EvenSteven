package org.evensteven.phone.telecom

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.junit.Assert.assertEquals
import org.junit.Test

class BuiltInNumberNamesCountingTest {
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

    private class NullFrameworkContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getContentResolver(): ContentResolver = null!!
        override fun getResources(): Resources = null!!
        override fun getSystemService(name: String): Any? = null
    }
}
