package org.evensteven.phone.sms

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1509/#1545 consent gate pins with asserted index ranges: every split fails
 * (not falls through) when a marker moves, so renaming a function or removing
 * whitespace breaks the test instead of silently pinning the wrong segment.
 */
class CarrierReadConsentGateTest {

    private fun source(relative: String): String = listOf(
        File("src/main/java/org/evensteven/phone/sms/$relative"),
        File("app/src/main/java/org/evensteven/phone/sms/$relative"),
    ).first { it.exists() }.readText()

    private val support = source("ProofCarrierSmsHistorySupport.kt")

    private fun between(from: Int, start: String, end: String): String {
        val s = support.indexOf(start, from)
        assertTrue("missing start $start", s >= 0)
        val e = support.indexOf(end, s + start.length)
        assertTrue("missing end $end after $start", e > s)
        return support.substring(s + start.length, e)
    }

    private fun fn(start: String, end: String): String {
        val s = support.indexOf(start)
        assertTrue("missing function start $start", s >= 0)
        val e = support.indexOf(end, s + start.length)
        assertTrue("missing function end $end", e > s)
        return support.substring(s + start.length, e)
    }

    @Test
    fun quickConversationsGatesConsentBeforeAndAfterTheRead() {
        val quick = fn("override fun quickConversations(", "\n    override fun conversations(")
        val qs = quick.indexOf("quickHistory(")
        assertTrue("quick read call present", qs >= 0)
        assertTrue("context-first call formatting kept", quick.startsWith("quickHistory(\n", qs))
        val beforeQuery = quick.substring(0, qs)
        assertTrue(beforeQuery.contains("!textsAgreed(context)"))
        val ms = quick.indexOf("mmsStubConversations", qs)
        assertTrue("stubs after read", ms > qs)
        val afterRead = quick.substring(qs, ms)
        assertTrue(afterRead.contains("!textsAgreed(context)"))
    }

    @Test
    fun quickHistoryGatesConsentBeforeItsProviderQuery() {
        val quick = fn("private fun quickHistory(", "\n    private fun loadHistory(")
        val ts = quick.indexOf("Telephony.Sms.CONTENT_URI")
        assertTrue("projection present", ts >= 0)
        val gate = quick.substring(0, ts)
        assertTrue(gate.contains("!textsAgreed(context)"))
        val queryIndex = quick.indexOf("contentResolver.query(")
        assertTrue("query present", queryIndex >= 0)
        val gateIndex = quick.indexOf("textsAgreed(context)")
        assertTrue("gate before query", gateIndex in 0 until queryIndex)
    }

    @Test
    fun conversationsGatesConsentAfterTheRead() {
        val conv = fn("override fun conversations(", "\n    override fun messages(")
        val ls = conv.indexOf("loadHistory(context).first")
        assertTrue("full read present", ls >= 0)
        val ms = conv.indexOf("mmsStubConversations", ls)
        assertTrue("stubs after read", ms > ls)
        val afterRead = conv.substring(ls, ms)
        assertTrue(afterRead.contains("!textsAgreed(context)"))
    }

    @Test
    fun messagesDiscardStaleRowsAfterRoleOrConsentLoss() {
        val msg = fn("override fun messages(", "\n    override fun blockedMessages(")
        val os = msg.indexOf("loadHistory(context).second[threadKey].orEmpty()")
        assertTrue("thread read present", os >= 0)
        val branch = msg.substring(os)
        assertTrue(branch.contains("!textsAgreed(context)"))
    }

    @Test
    fun blockedMessagesRecheckAfterTheRead() {
        val blocked = fn("override fun blockedMessages(", "\n    /**")
        val ls = blocked.indexOf("loadBlockedCarrierMessages(context)")
        assertTrue("blocked read present", ls >= 0)
        val post = blocked.substring(ls)
        assertTrue(post.contains("!textsAgreed(context)"))
        val keep = post.indexOf("blockedHistory(rows, pictures)")
        assertTrue("keep after recheck", keep > post.indexOf("textsAgreed(context)"))
    }
}
