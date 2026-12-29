package org.evensteven.voicemail.omtp

import org.evensteven.voicemail.omtp.ActivationReply.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationReplyTest {
    private val login = mapOf("srv" to "2:vvm.example.net", "ipt" to "143", "u" to "user-1", "pw" to "secret=1")

    private fun reply(st: String?, rc: String?, more: Map<String, String> = login) =
        activationReply(more + listOfNotNull(st?.let { "st" to it }, rc?.let { "rc" to it }))

    @Test
    fun onlyNewOrReadyWithReturnCodeZeroIsUsable() {
        for (st in listOf("N", "R", "P", "U", "B", "X", null)) {
            for (rc in listOf("0", "1", "2", "3", "4", "5", "6", "7", "9", null)) {
                val usable = reply(st, rc) is ActivationReply.Ready
                assertEquals("st=$st rc=$rc", rc == "0" && (st == "N" || st == "R"), usable)
            }
        }
    }

    @Test
    fun reasonsNameTheCause() {
        assertEquals(ActivationReply.Refused(Reason.CLIENT_NOT_ACCEPTED), reply("R", "6"))
        assertEquals(ActivationReply.Refused(Reason.NOT_SUBSCRIBED), reply("U", "0"))
        assertEquals(ActivationReply.Refused(Reason.BLOCKED), reply("B", "0"))
        assertEquals(ActivationReply.Refused(Reason.INCOMPLETE_REPLY), reply("R", "0", login - "pw"))
        assertEquals(ActivationReply.Refused(Reason.INCOMPLETE_REPLY), activationReply(emptyMap()))
    }

    @Test
    fun loginIsReadButNeverPrinted() {
        val ready = reply("R", "0") as ActivationReply.Ready
        assertEquals(ActivationReply.Ready("vvm.example.net", 143, "user-1", "secret=1"), ready)
        assertFalse(ready.toString().contains("user-1"))
        assertFalse(ready.toString().contains("secret"))
    }

    @Test
    fun telusRequestMatchesTheObservedForm() {
        // Official client: "Activate:pv=11;ct=;pt=5499;". Version 1.1 has no port or prefix in the
        // builder, so the carrier table keeps this exact text.
        assertEquals("Activate:pv=11;ct=", OmtpRequestBuilder("", "11", 5499, null).buildActivateRequest())
    }

    @Test
    fun heardNeedsSeenOrAMissingUnheardFlag() {
        assertTrue(isHeard(setOf("\\SEEN"), serverUsesUnheardFlag = false))
        assertFalse(isHeard(setOf("\\Flagged"), serverUsesUnheardFlag = false))
        assertTrue(isHeard(setOf("\\Flagged"), serverUsesUnheardFlag = true))
        assertFalse(isHeard(setOf("\\UNHEARD", "\\Flagged"), serverUsesUnheardFlag = true))
    }
}
