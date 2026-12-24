package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R1 repair D source pins (repo precedent: TextsListWiringSourcePinTest) for
 * the Android-bound audit wiring: decision distinction at the prod write
 * sites, LINE attribution on every audit write, and the cold-converge
 * blocked path auditing exactly once per successful relocation.
 */
class SmsAuditRepairPinTest {

    private fun readSource(): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt"),
    ).first { it.exists() }.readText()

    private fun coldSource(): String = listOf(
        File("src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/ColdTextsPending.kt"),
        File("app/src/smsRoleProof/java/org/evensteven/phone/sms/eligibility/ColdTextsPending.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun warmBlockedBranchRecordsDistinctDecisionsLineAttributed() {
        val source = readSource()
        val blocked = source.substringAfter("when (val outcome = screened.outcome)")
            .substringBefore("else -> Unit // Allow")
        assertTrue("folder reject records BLOCKED", blocked.contains("SmsDecision.BLOCKED"))
        assertTrue("silent reject records SILENT_REJECT, distinct", blocked.contains("SmsDecision.SILENT_REJECT"))
        assertTrue("audit reason stays generic reason.name", blocked.contains("reason.name"))
        assertTrue("audit write is line-attributed", blocked.contains("line = carrierSmsAuditLine("))
    }

    @Test
    fun decisionMappingIsDistinctWithHonestAllowFallback() {
        val source = readSource()
        val mapping = source.substringAfter("internal fun screeningAuditDecision(")
            .substringBefore("internal fun screeningAuditReasonName(")
        assertTrue(mapping.contains("SmsDecision.BLOCKED"))
        assertTrue(mapping.contains("SmsDecision.SILENT_REJECT"))
        assertTrue("allow decisions record ALLOWED honestly", mapping.contains("SmsDecision.ALLOWED"))
    }

    @Test
    fun coldRelocateAuditsExactlyOncePerSuccessfulRelocation() {
        val source = readSource()
        val relocate = source.substringAfter("internal fun safeRelocateBlocked(")
            .substringBefore("\nprivate fun screenIncomingSms(")
        // exactly one audit emission helper, invoked once per success return
        assertEquals(1, Regex("fun auditRelocated\\(\\)").findAll(relocate).count())
        assertEquals(2, Regex("(?<!fun )auditRelocated\\(\\)").findAll(relocate).count())
        assertTrue(relocate.contains("line = carrierSmsAuditLine("))
        assertTrue(relocate.contains("decision = decision"))
    }

    @Test
    fun coldConvergePassesDecisionAndReasonToRelocation() {
        val cold = coldSource()
        val branch = cold.substringAfter("} else if (blocked) {")
            .substringBefore("clearMarkers(p.id, token)")
        assertTrue(branch.contains("safeRelocateBlocked("))
        assertTrue(branch.contains("screeningAuditDecision(result.outcome)"))
        assertTrue(branch.contains("screeningAuditReasonName(result.outcome)"))
    }

    @Test
    fun lineHelperNeverGuessesUnknownSubscription() {
        val source = readSource()
        val helper = source.substringAfter("internal fun carrierSmsAuditLine(")
            .substringBefore("\ninternal fun screeningAuditDecision(")
        assertTrue(helper.contains("carrierAccountId("))
        assertTrue("unknown subscription line is null, never guessed",
            helper.contains("return null"))
    }
}
