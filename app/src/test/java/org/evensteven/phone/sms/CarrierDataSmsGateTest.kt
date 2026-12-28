package org.evensteven.phone.sms

import android.telephony.SubscriptionManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarrierDataSmsGateTest {
    private val sim = 7

    private fun accepted(subscriptions: List<Int> = listOf(sim), senders: List<String> = listOf("7723", "7723"),
                         ports: List<Int> = listOf(5499, 5499), pdus: Int = 2, decoded: Int = 2) =
        CarrierDataSmsGate.accepted(sim, subscriptions, senders, ports, pdus, decoded)

    @Test
    fun acceptsOneConsistentMultipartReplyForTheSavedSim() {
        assertTrue(accepted())
    }

    @Test
    fun refusesMissingOrMismatchedSubscriptionBeforeHandlingTheText() {
        assertFalse(accepted(subscriptions = emptyList()))
        assertFalse(accepted(subscriptions = listOf(8)))
        assertFalse(accepted(subscriptions = listOf(sim, 8)))
        assertFalse(CarrierDataSmsGate.accepted(SubscriptionManager.DEFAULT_SUBSCRIPTION_ID,
            listOf(sim), listOf("7723"), listOf(5499), 1, 1))
    }

    @Test
    fun refusesMixedSenderAndMismatchedMultipartParts() {
        assertFalse(accepted(senders = listOf("7723", "10086")))
        assertFalse(accepted(ports = listOf(5499, 5500)))
        assertFalse(accepted(pdus = 2, decoded = 1))
        assertFalse(accepted(senders = listOf("", "")))
    }
}
