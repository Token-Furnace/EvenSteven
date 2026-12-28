package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1509/#1545 consent gate on every carrier read path: before any provider
 * query and again after the read, so role or consent lost mid-read discards
 * the result (quick conversations, full conversations, thread messages,
 * blocked folder). The gate itself keeps provider query count zero before
 * agreement: every read returns before its first contentResolver.query.
 */
class CarrierReadConsentGateTest {

    private fun source(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/sms/$relative"),
        File("app/src/main/java/org/evensteven/phone/sms/$relative"),
    ).first { it.exists() }.readText()

    private val support = source("ProofCarrierSmsHistorySupport.kt")

    @Test
    fun quickConversationsGatesConsentBeforeAndAfterTheRead() {
        val quick = support.substringAfter("override fun quickConversations(")
        val beforeQuery = quick.substringBefore("quickHistory(context)")
        assertTrue(beforeQuery.contains("!textsAgreed(context)"))
        val afterRead = quick.substringAfter("quickHistory(context).first").substringBefore("mmsStubConversations")
        assertTrue(afterRead.contains("!textsAgreed(context)"))
    }

    @Test
    fun quickHistoryGatesConsentBeforeItsProviderQuery() {
        val quick = support.substringAfter("private fun quickHistory(")
        val gate = quick.substringBefore("Telephony.Sms.CONTENT_URI")
        assertTrue(gate.contains("!textsAgreed(context)"))
        val queryIndex = quick.indexOf("contentResolver.query(")
        val gateIndex = quick.indexOf("textsAgreed(context)")
        assertTrue("gate before query", gateIndex in 0 until queryIndex)
    }

    @Test
    fun conversationsGatesConsentAfterTheRead() {
        val conv = support.substringAfter("override fun conversations(")
        val afterRead = conv.substringAfter("loadHistory(context).first").substringBefore("mmsStubConversations")
        assertTrue(afterRead.contains("!textsAgreed(context)"))
    }

    @Test
    fun messagesDiscardStaleRowsAfterRoleOrConsentLoss() {
        val msg = support.substringAfter("override fun messages(")
        val branch = msg.substringAfter("loadHistory(context).second[threadKey].orEmpty()")
        assertTrue(branch.contains("!textsAgreed(context)"))
    }

    @Test
    fun blockedMessagesRecheckAfterTheRead() {
        val blocked = support.substringAfter("override fun blockedMessages(")
        val post = blocked.substringAfter("loadBlockedCarrierMessages(context)")
        assertTrue(post.contains("!textsAgreed(context)"))
        assertTrue(post.indexOf("textsAgreed(context)") < post.indexOf("keepLatestBlockedRows(rows)"))
    }
}
