package org.evensteven.voicemail.omtp

import org.evensteven.voicemail.omtp.ActivationReply.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationReplyMatrixTest {
    private val login = mapOf("srv" to "vvm.example.net", "ipt" to "143", "u" to "me", "pw" to "secret")

    private fun refusal(st: String?, rc: String?, more: Map<String, String> = login): Reason? {
        val fields = buildMap {
            st?.let { put("st", it) }
            rc?.let { put("rc", it) }
            putAll(more)
        }
        return (activationReply(fields) as? ActivationReply.Refused)?.reason
    }

    /** GSMA TS.46 return codes 0 to 9, each with the reason the user is told. */
    @Test
    fun everyReturnCodeHasItsReason() {
        val expected = mapOf(
            "0" to null,
            "1" to Reason.CARRIER_ERROR,
            "2" to Reason.CARRIER_ERROR,
            "3" to Reason.MAILBOX_NOT_SET_UP,
            "4" to Reason.NOT_SUBSCRIBED,
            "5" to Reason.NOT_SUBSCRIBED,
            "6" to Reason.CLIENT_NOT_ACCEPTED,
            "7" to Reason.MAILBOX_NOT_SET_UP,
            "8" to Reason.INCOMPLETE_REPLY,
            "99" to Reason.INCOMPLETE_REPLY,
            "" to Reason.INCOMPLETE_REPLY,
            "ok" to Reason.INCOMPLETE_REPLY,
        )
        for ((code, reason) in expected) assertEquals("rc=$code", reason, refusal("R", code))
    }

    @Test
    fun everyProvisioningStatusHasItsReason() {
        val expected = mapOf(
            "N" to null,
            "R" to null,
            "P" to Reason.NOT_SUBSCRIBED,
            "U" to Reason.NOT_SUBSCRIBED,
            "B" to Reason.BLOCKED,
            "Z" to Reason.INCOMPLETE_REPLY,
            "r" to Reason.INCOMPLETE_REPLY,
            "" to Reason.INCOMPLETE_REPLY,
        )
        for ((status, reason) in expected) assertEquals("st=$status", reason, refusal(status, "0"))
    }

    @Test
    fun missingStatusOrCodeIsIncomplete() {
        assertEquals(Reason.INCOMPLETE_REPLY, refusal(null, "0"))
        assertEquals(Reason.INCOMPLETE_REPLY, refusal("R", null))
        assertEquals(Reason.INCOMPLETE_REPLY, (activationReply(emptyMap()) as ActivationReply.Refused).reason)
    }

    @Test
    fun aBadReturnCodeWinsOverABlockedStatus() {
        assertEquals(Reason.CLIENT_NOT_ACCEPTED, refusal("B", "6"))
    }

    @Test
    fun quotedStatusAndCodeAreAccepted() {
        assertEquals(null, refusal("\"R\"", "\"0\""))
    }

    @Test
    fun everyPartOfTheLoginIsNeeded() {
        for (key in login.keys) {
            assertEquals("without $key", Reason.INCOMPLETE_REPLY, refusal("R", "0", login - key))
            assertEquals("empty $key", Reason.INCOMPLETE_REPLY, refusal("R", "0", login + (key to "")))
        }
    }

    @Test
    fun theServerAddressFormsAreRead() {
        for ((srv, host) in listOf(
            "vvm.example.net" to "vvm.example.net",
            " vvm.example.net " to "vvm.example.net",
            "2:vvm.example.net" to "vvm.example.net",
            "1:192.0.2.7" to "192.0.2.7",
            "1:2001:db8::7" to "2001:db8::7",
        )) {
            val reply = activationReply(login + mapOf("st" to "R", "rc" to "0", "srv" to srv))
            assertEquals(srv, host, (reply as ActivationReply.Ready).host)
        }
        for (srv in listOf("1:", "2:", "2:   ", "   ")) {
            assertEquals("\"$srv\"", Reason.INCOMPLETE_REPLY, refusal("R", "0", login + ("srv" to srv)))
        }
    }

    @Test
    fun thePortMustBeInRange() {
        for (port in listOf("0", "-1", "65536", "99999999999", "14a", " 143")) {
            assertEquals("ipt=$port", Reason.INCOMPLETE_REPLY, refusal("R", "0", login + ("ipt" to port)))
        }
        for (port in listOf("1", "143", "993", "65535")) {
            assertEquals("ipt=$port", null, refusal("R", "0", login + ("ipt" to port)))
        }
    }

    @Test
    fun theLoginIsCarriedOverUnchanged() {
        val reply = activationReply(login + mapOf("st" to "N", "rc" to "0", "u" to "a+b@c", "pw" to " p=w ; "))
        assertEquals(ActivationReply.Ready("vvm.example.net", 143, "a+b@c", " p=w ; "), reply)
    }

    @Test
    fun neitherFormOfTheReplyPrintsTheLogin() {
        val fields = mapOf(
            "st" to "R", "rc" to "0", "srv" to "vvm.example.net", "ipt" to "143",
            "u" to "uniqueuser", "pw" to "uniquepass", "tui" to "5555550111", "dn" to "5555550122",
            "smtp_u" to "uniquesmtp", "smtp_pw" to "uniquesmtppw",
        )
        for (printed in listOf(activationReply(fields).toString(), StatusMessage(fields).toString())) {
            for (secret in listOf("uniqueuser", "uniquepass", "5555550111", "5555550122", "uniquesmtp")) {
                assertFalse("$secret in $printed", secret in printed)
            }
        }
        assertTrue("vvm.example.net" in activationReply(fields).toString())
    }

    @Test
    fun heardRulesInEveryCombination() {
        fun heard(flags: Set<String>, unheard: Boolean) = isHeard(flags, unheard)
        assertTrue(heard(setOf("\\Seen"), false))
        assertTrue(heard(setOf("\\SEEN"), true))
        assertTrue(heard(setOf("\\Seen", "\\UNHEARD"), true))
        assertFalse(heard(emptySet(), false))
        assertTrue(heard(emptySet(), true))
        assertFalse(heard(setOf("\\unheard"), true))
        assertFalse(heard(setOf("\\Flagged"), false))
    }
}
