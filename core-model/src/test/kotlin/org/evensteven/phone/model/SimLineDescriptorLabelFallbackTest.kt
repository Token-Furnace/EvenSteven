package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** #1299 review note 5: the textSimLines label fallback — blank system label names SIM <slot+1>. */
class SimLineDescriptorLabelFallbackTest {

    @Test
    fun blankSystemLabelFallsBackToSimSlotName() {
        val line = SimLineDescriptor(
            id = CallLineId.Sim(packageName = "p", componentClassName = "c", handleId = "1", userId = 0),
            slotIndex = 2,
            systemLabel = "",
        )
        assertEquals("SIM 3", line.effectiveLabel)
    }

    @Test
    fun negativeSlotBlankLabelNamesSim() {
        val line = SimLineDescriptor(
            id = CallLineId.Sim(packageName = "p", componentClassName = "c", handleId = "1", userId = 0),
            slotIndex = -1,
            systemLabel = "  ",
        )
        assertEquals("SIM", line.effectiveLabel)
    }

    @Test
    fun carrierLabelWins() {
        val line = SimLineDescriptor(
            id = CallLineId.Sim(packageName = "p", componentClassName = "c", handleId = "1", userId = 0),
            slotIndex = 0,
            systemLabel = "My SIM",
        )
        assertEquals("My SIM", line.effectiveLabel)
    }
}
