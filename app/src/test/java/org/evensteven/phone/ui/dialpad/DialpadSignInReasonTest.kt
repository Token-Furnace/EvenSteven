package org.evensteven.phone.ui.dialpad

import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipSignInKind
import org.evensteven.phone.service.SipCallGuards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The reason under "<line> is offline" on the dialpad, and no made-up code anywhere near it. */
class DialpadSignInReasonTest {

    private val offline = LineAvailability(false, LineUnavailableCause.SIP_NOT_REGISTERED, "Work")
    private val statuses = mapOf(
        "a" to AccountStatus("a", RegistrationState.ERROR, "SIP 403 Forbidden", sipCode = 403, sipPhrase = "Forbidden"),
        "b" to AccountStatus("b", RegistrationState.ERROR, "SIP 503 io error", sipCode = 503, sipPhrase = "io error"),
    )

    private fun reason(
        account: String,
        map: Map<String, AccountStatus> = statuses,
        availability: LineAvailability? = offline,
    ) = dialpadSignInMessage(CallLineId.Sip(account), availability, map, hasInternet = true, internetDetail = null)

    private fun only(state: RegistrationState) = mapOf("a" to AccountStatus("a", state))

    @Test
    fun theReasonBelongsToTheSelectedLine() {
        assertEquals(SipSignInKind.REFUSED_WITH_REASON, reason("a")?.kind)
        assertEquals("Forbidden", reason("a")?.serverPhrase)
        assertEquals(SipSignInKind.NO_ANSWER, reason("b")?.kind)
        assertNull("no made-up code under it", reason("b")?.technicalDetail)
    }

    @Test
    fun nothingWithoutAKnownFailure() {
        assertNull(reason("a", emptyMap()))
        assertNull(reason("a", only(RegistrationState.UNREGISTERED)))
        assertNull(reason("a", only(RegistrationState.REGISTERING)))
    }

    @Test
    fun itVanishesWhenTheLineSignsIn() {
        assertNull(reason("a", only(RegistrationState.REGISTERED), availability = LineAvailability(true, null, "Work")))
        assertNull(reason("a", only(RegistrationState.REGISTERED)))
        assertNull(reason("a", availability = null))
    }

    @Test
    fun aTextFailureShowsNoCodeThatNoServerSent() {
        assertEquals("ERROR", SipCallGuards.rawAccountState(RegistrationState.ERROR, "SIP 503 io error"))
        assertEquals(
            "ERROR: SIP 503 Service Unavailable",
            SipCallGuards.rawAccountState(RegistrationState.ERROR, "SIP 503 Service Unavailable"),
        )
    }
}
