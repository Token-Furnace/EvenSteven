package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1509/#1545 consent gate on every carrier read path, strict ordered
 * delimiters so substringAfter cannot fall through to a later function.
 */
class CarrierReadConsentGateTest {

    private fun source(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/sms/$relative"),
        File("app/src/main/java/org/evensteven/phone/sms/$relative"),
    ).first { it.exists() }.readText()

    private val support = source("ProofCarrierSmsHistorySupport.kt")

    private fun fn(start: String, end: String): String =
        support.substringAfter(start).substringBefore(end)

    @Test
    fun quickConversationsGatesConsentBeforeAndAfterTheRead() {
        val quick = fn("override fun quickConversations(", "\n    override fun conversations(")
        val beforeQuery = quick.substringBefore("quickHistory(")
        assertTrue(beforeQuery.contains("!textsAgreed(context)"))
        val afterRead = quick.substringAfter("quickHistory(").substringBefore("mmsStubConversations")
        assertTrue(afterRead.contains("!textsAgreed(context)"))
    }

    @Test
    fun quickHistoryGatesConsentBeforeItsProviderQuery() {
        val quick = fn("private fun quickHistory(", "\n    private fun loadHistory(")
        val gate = quick.substringBefore("Telephony.Sms.CONTENT_URI")
        assertTrue(gate.contains("!textsAgreed(context)"))
        val queryIndex = quick.indexOf("contentResolver.query(")
        val gateIndex = quick.indexOf("textsAgreed(context)")
        assertTrue("gate before query", gateIndex in 0 until queryIndex)
    }

    @Test
    fun conversationsGatesConsentAfterTheRead() {
        val conv = fn("override fun conversations(", "\n    override fun messages(")
        val afterRead = conv.substringAfter("loadHistory(context).first").substringBefore("mmsStubConversations")
        assertTrue(afterRead.contains("!textsAgreed(context)"))
    }

    @Test
    fun messagesDiscardStaleRowsAfterRoleOrConsentLoss() {
        val msg = fn("override fun messages(", "\n    override fun blockedMessages(")
        val branch = msg.substringAfter("loadHistory(context).second[threadKey].orEmpty()")
        assertTrue(branch.contains("!textsAgreed(context)"))
    }

    @Test
    fun blockedMessagesRecheckAfterTheRead() {
        val blocked = fn("override fun blockedMessages(", "\n    /**")
        val post = blocked.substringAfter("loadBlockedCarrierMessages(context)")
        assertTrue(post.contains("!textsAgreed(context)"))
        assertTrue(post.indexOf("textsAgreed(context)") < post.indexOf("keepLatestBlockedRows(rows)"))
    }
}
