package org.evensteven.phone.sms.eligibility

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for the provider side of [MmsLive], which has no host-JVM
 * harness (precedent: [MmsLiveBoundedReadAndTempCleanupTest]). The decisions
 * themselves are behaviour-tested in [MmsRulesTest].
 */
class MmsLiveWiringTest {
    private fun source(relative: String): String = listOf(File("src/$relative"), File("app/src/$relative"))
        .first { it.exists() }.readText()

    private val live = source("smsRoleProof/java/org/evensteven/phone/sms/eligibility/MmsLive.kt")
    private val support = source("smsRoleProof/java/org/evensteven/phone/sms/ProofCarrierSmsHistorySupport.kt")
    private val tab = source("main/java/org/evensteven/phone/ui/messages/MessagesTab.kt")
    private val fetched = live.substringAfter("\"org.evensteven.phone.MMS_FETCHED\" ->")
    private val store = live.substringAfter("private fun store(").substringBefore("fun rows(")

    @Test
    fun everyAlertPassesTheSavedSendersRule() {
        val alert = live.substringAfter("private fun alert(").substringBefore("private fun notifyDownloadFailed(")
        assertTrue(alert.contains("decideInboundAlert(smsAlertModeFor(c)"))
        assertTrue(alert.indexOf("decideInboundAlert(") < alert.indexOf("postCarrierAlert("))
        assertEquals("no alert may go around the rule", 1, "postCarrierAlert\\(".toRegex().findAll(live).count())
    }

    @Test
    fun aRepeatedDownloadIsCheckedAndStoredUnderOneLock() {
        val locked = fetched.substringAfter("synchronized(rowLock) {").substringBefore("val tid =")
        assertTrue(locked.contains("MmsRules.isRepeat(") && locked.contains("store("))
        assertTrue(fetched.contains("if (!repeated || waiting != null) alert("))
    }

    @Test
    fun aHalfWrittenMessageIsMarkedHiddenAndRemoved() {
        assertTrue("complete mark comes after the parts", store.lastIndexOf("put(\"ct_l\", loc)") > store.indexOf("parts.forEachIndexed"))
        assertTrue("a failed store removes its row", store.substringAfter("getOrElse").contains(".delete("))
        assertTrue(live.substringAfter("fun rows(").contains("NOT LIKE '\${MmsRules.INCOMPLETE}%'"))
        assertTrue(fetched.contains("MmsRules.INCOMPLETE + loc"))
    }

    @Test
    fun aMessageWithoutSenderIsKept() {
        assertFalse(live.contains("category=no_sender"))
        assertTrue(fetched.contains("r.from ?: MmsRules.UNKNOWN_SENDER"))
        assertTrue(live.substringAfter("fun arrived(").contains("n.from ?: MmsRules.UNKNOWN_SENDER"))
    }

    @Test
    fun lostResultsAreSettledAsNotConfirmedAndNeverResent() {
        val settle = live.substringAfter("fun settleAbandoned(").substringBefore("private fun shrink(")
        assertTrue(settle.contains("MmsRules.abandoned(") && settle.contains("respSt = -1"))
        assertFalse(settle.contains("transmit(") || settle.contains("resend("))
        assertTrue(support.substringAfter("private fun loadHistory(").contains("MmsLive.settleAbandoned("))
    }

    @Test
    fun retryOfAFailedPictureReachesTheStoredRow() {
        val retry = tab.substringAfter("onRetryMessage = retry@").substringBefore("takeFailed(")
        assertTrue(retry.contains("retryPictureSend(context, item.id)"))
        assertTrue(live.substringAfter("fun resend(").substringBefore("fun settleAbandoned(").contains("MmsRules.mayResend("))
    }

    @Test
    fun groupTextLeavesAsOneMmsBeforeAnySmsRow() {
        val send = support.substringAfter("override fun send(").substringBefore("override fun takeFailed(")
        val group = send.indexOf("MmsLive.send(")
        assertTrue(group in 0 until send.indexOf("insertProviderRow("))
        assertTrue(send.contains("people.size > 1"))
    }
}
