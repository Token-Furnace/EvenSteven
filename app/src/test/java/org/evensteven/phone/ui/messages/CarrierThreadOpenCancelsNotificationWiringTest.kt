package org.evensteven.phone.ui.messages

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1159 source-wiring pin for the carrier branch of
 * MainActivity.onActiveThreadChanged: opening/returning to a carrier
 * conversation marks it read and cancels its notification (the exact
 * tag/id postCarrierAlert filed it under).
 *
 * Complements OpenConversationNoticeWiringTest (LifecycleStartEffect and
 * the SIP branch's markRead+cancel). Together with
 * CarrierSmsArrivalSuppressionWiringTest they cover:
 *      1) arrival-while-visible: no notify + read
 *      2) open-cancels-notification
 *      3) behind-lock-screen: notify + unread (#1155 lifecycle, pinned by
 *         OpenConversationNoticeWiringTest)
 */
class CarrierThreadOpenCancelsNotificationWiringTest {

    private fun source(name: String) = listOf(
        File("src/main/java/org/evensteven/phone/$name"),
        File("app/src/main/java/org/evensteven/phone/$name"),
    ).first { it.exists() }.readText()

    @Test
    fun openingCarrierThreadMarksReadAndCancelsItsNotification() {
        val shown = source("ui/MainActivity.kt")
            .substringAfter("onActiveThreadChanged = { openKey ->")
            .substringBefore("onDismiss =")

        // Carrier branch: mark read (existing) + cancel the carrier notification.
        val carrierStart = shown.indexOf("isCarrier")
        assertTrue("carrier branch must exist", carrierStart >= 0)
        val carrierBranch = shown.substring(carrierStart, shown.indexOf("} else if", carrierStart))

        assertTrue(
            "carrier branch marks thread read",
            carrierBranch.contains("CarrierSmsHistoryHolder.markRead")
        )
        assertTrue(
            "carrier branch cancels the carrier notification (same tag/id as postCarrierAlert)",
            carrierBranch.contains("cancel(openKey, openKey.hashCode())")
        )
    }

    @Test
    fun sipBranchStillMarksReadAndCancelsNotification() {
        // Guard against regressing the existing SIP behavior while adding carrier cancel.
        val shown = source("ui/MainActivity.kt")
            .substringAfter("onActiveThreadChanged = { openKey ->")
            .substringBefore("onDismiss =")
        assertTrue(shown.contains("voipMessageRepository.markThreadRead(openKey)"))
        assertTrue(shown.contains("cancelIncomingMessageNotification(app, openKey)"))
    }
}
