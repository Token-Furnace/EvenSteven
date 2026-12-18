package org.evensteven.phone.data

import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SimRevalidationTest {
    private val line = SimLineDescriptor(CallLineId.Sim("com.example", "Cellular", "42", 0), 0, "Personal")
    private val selected = BoundSimLine(line, "carrier/Cellular:42", 17)

    @Test fun removedOrAmbiguousAccountCannotDial() {
        assertNull(selected.revalidate { emptyList() })
        assertNull(selected.revalidate { listOf(selected, selected) })
        assertNull(selected.revalidate { listOf(selected.copy(handle = "other/Cellular:42")) })
    }

    @Test fun sameHandleCannotMoveToAnotherSubscription() {
        assertNull(selected.revalidate { listOf(selected.copy(subscriptionId = 24)) })
        assertNull(selected.revalidate { listOf(selected.copy(subscriptionId = null)) })
    }

    @Test fun slotAndDisplayNameCanChangeWithoutChangingTheLine() {
        val moved = selected.copy(descriptor = line.copy(slotIndex = 1, customName = "Home"))
        var reads = 0
        assertEquals(selected.handle, selected.revalidate { reads++; listOf(moved) })
        assertEquals(1, reads)
    }

    @Test fun legacyHandleStillRequiresFreshMatch() {
        val legacy = selected.copy(subscriptionId = null)
        assertEquals(legacy.handle, legacy.revalidate { listOf(legacy) })
        assertNull(legacy.revalidate { emptyList() })
    }
}
