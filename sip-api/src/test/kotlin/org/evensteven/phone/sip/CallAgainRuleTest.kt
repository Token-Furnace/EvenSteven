package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Test

/** Every row of the "Call again?" table in #833. */
class CallAgainRuleTest {

    private fun sip(status: Int?, q850: Int? = null) = CauseChain(
        telecomCode = 3,
        sipStatus = status,
        sipReasonProtocol = q850?.let { "Q.850" },
        sipReasonCause = q850,
        neverConnected = true,
    )

    private fun sim(telecom: Int = 1, ims: Int? = null, extra: Int? = null) =
        CauseChain(telecomCode = telecom, imsCode = ims, imsExtra = extra, neverConnected = true)

    private fun check(expected: Boolean, chain: CauseChain, video: Boolean = false) =
        assertEquals("$chain video=$video", expected, offersCallAgain(chain, video))

    @Test
    fun busyDeclinedAndGoneNumbersHaveNoButton() {
        for (code in listOf(486, 600, 603, 604, 410)) check(false, sip(code))
    }

    @Test
    fun aReceivedQ850CauseSettlesIt() {
        for (cause in listOf(17, 21, 1)) check(false, sip(480, cause))
        check(false, sip(404, 1))
    }

    @Test
    fun anAmbiguous404KeepsTheButton() {
        check(true, sip(404))
        check(true, sip(404, 2))
        check(true, sip(404, 3))
    }

    @Test
    fun everythingElseKeepsTheButton() {
        for (code in listOf(403, 408, 480, 500, 503)) check(true, sip(code))
        check(true, sip(503, 34))
        check(true, sip(null))
        check(true, CauseChain(provisionalOnly = true, neverConnected = true))
    }

    @Test
    fun aVideoCallNeverHasTheButton() {
        for (code in listOf(488, 480, 503, 404)) {
            check(false, sip(code), video = true)
            check(true, sip(code), video = false)
        }
    }

    @Test
    fun aSipReasonIsReadAsASipCode() {
        val chain = CauseChain(telecomCode = 3, sipReasonProtocol = "SIP", neverConnected = true)
        check(false, chain.copy(sipReasonCause = 486))
        check(true, chain.copy(sipReasonCause = 503))
    }

    @Test
    fun simCalls() {
        check(false, sim(telecom = 7))
        check(false, sim(ims = 338, extra = 486))
        check(false, sim(ims = 361, extra = 603))
        // Seen on the S25: unanswered calls came back as 403 and as 404, the dental call as 500.
        check(true, sim(ims = 332, extra = 403))
        check(true, sim(ims = 1515, extra = 404))
        check(true, sim(ims = 351, extra = 500))
        // Outside the CODE_SIP range the extra code means something else.
        check(true, sim(ims = 1000, extra = 486))
    }

    @Test
    fun androidsPreciseCauseCountsOnlyWhenItIsReal() {
        check(false, sim().copy(preciseCause = 17))
        check(true, sim().copy(preciseCause = 17, preciseCauseDefaulted = true))
        check(true, sim().copy(preciseCause = -1))
    }

    @Test
    fun aCallThatDidNotFailHasNoButton() {
        check(false, CauseChain(telecomCode = 2, neverConnected = true))
        check(false, CauseChain(telecomCode = 3))
        check(false, sip(503).copy(isIncoming = true))
    }
}
