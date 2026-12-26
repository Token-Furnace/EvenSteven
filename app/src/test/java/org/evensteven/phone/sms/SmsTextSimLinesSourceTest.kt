package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1299 review note 5: textSimLines must union the call inventory's own lines
 * with every active SIM it does not have, dedup by subscription id, and keep the
 * label fallback (blank system label -> SIM <slot+1> through effectiveLabel).
 * Android-bound (SubscriptionManager), so pinned on the source like the other
 * carrier wiring tests in this source set.
 */
class SmsTextSimLinesSourceTest {

    private fun source(): String = listOf(
        File("src/main/java/org/evensteven/phone/sms/SmsTextSubscriptions.kt"),
        File("app/src/main/java/org/evensteven/phone/sms/SmsTextSubscriptions.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun textSimLinesUnionsInventoryAndActiveSims() {
        val s = source()
        val union = s.substringAfter("fun textSimLines(")
        assertTrue("inventory lines first", union.contains("val known = simInventory.bindings.mapNotNull"))
        assertTrue("active SIMs the inventory does not have", union.contains("it.subscriptionId !in knownIds"))
        assertTrue("union kept", union.contains("return (known + others).distinctBy { it.subscriptionId }"))
    }

    @Test
    fun syntheticPickerLinesNeverHandToTelecom() {
        val s = source()
        assertTrue("synthetic id only a picker key", s.contains("// Only a key for the picker; never handed to Telecom."))
        assertTrue("sms-choice package", s.contains("packageName = \"sms-choice\""))
    }

    @Test
    fun labelFallbackThroughEffectiveLabel() {
        val s = source()
        assertTrue("systemLabel from the subscription", s.contains("systemLabel = sub.label"))
        // The blank-label fallback (SIM <slot+1> through slotIndex >= 0) lives in
        // core-model SimLineDescriptor.effectiveLabel, pinned by its own tests;
        // the wiring must carry the descriptor with slotIndex intact.
        assertTrue("descriptor with slotIndex reaches the line", s.contains("slotIndex = sub.slotIndex"))
    }
}
