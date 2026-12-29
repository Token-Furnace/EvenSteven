package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1449 wiring pins for the reflected-self-copy gate inside
 * [LinphoneEngine.handleIncomingSipMessage] (lines 822-886 at main): a
 * provider-reflected copy of our own outgoing text claims our own identity as
 * From and carries our outgoing body, before any peer reply exists. The gate
 * correlates direction and account (identity + account + own outgoing ledger),
 * never body or time alone, keeps real messages to oneself and ordinary peer
 * texts arriving, and lets the existing chatter and unknown-line suppressions
 * decide first (a distinct IMDN stays invisible as chatter).
 *
 * A liblinphone Core cannot be constructed in a host JVM unit test, so this
 * pins the wiring text (repo precedent: [LinphoneIncomingPlaceholderTest]);
 * the pure decision is table-tested in sip-api
 * ([SipSelfCopyPolicyTest]) and the on-phone lab send is the device proof.
 */
class LinphoneSelfCopyWiringTest {

    private val source: String =
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").also {
            assertTrue("LinphoneEngine.kt not found at ${it.absolutePath}", it.exists())
        }.readText()

    private fun handleIncomingWindow(): String {
        val start = source.indexOf("private fun handleIncomingSipMessage(")
        assertTrue("missing handleIncomingSipMessage declaration", start >= 0)
        val end = source.indexOf("listener.onSipMessageReceived(", start) +
            "listener.onSipMessageReceived(".length
        assertTrue("missing onSipMessageReceived forward", end > start)
        return source.substring(start, end)
    }

    private fun sendWindow(): String {
        val start = source.indexOf("override fun sendSipMessage(")
        assertTrue("missing sendSipMessage declaration", start >= 0)
        val end = source.indexOf("private fun handleIncomingSipMessage(", start)
        assertTrue("missing handleIncomingSipMessage end marker", end > start)
        return source.substring(start, end)
    }

    @Test
    fun reflectedSelfCopyIsCheckedBeforeAnyForward() {
        val window = handleIncomingWindow()
        val gate = window.indexOf("reflectedSelfCopy")
        assertTrue("missing self-copy gate call", gate >= 0)
        val forward = window.indexOf("listener.onSipMessageReceived(")
        assertTrue("gate must run before the incoming forward", gate < forward)
    }

    @Test
    fun gateCorrelatesIdentityAccountDirectionAndLedger() {
        val window = handleIncomingWindow()
        assertTrue(window.contains("SipSelfCopyPolicy.isReflectedSelfCopy("))
        assertTrue(window.contains("ledger = outgoingTextLedger.toList()"))
        assertTrue(window.contains("accountId = accountId"))
        assertTrue(window.contains("body = text"))
        assertTrue(window.contains("fromUser = fromUser"))
        assertTrue(window.contains("fromDomain = fromDomain"))
        assertTrue(window.contains("ownUser = ownIdentity?.username"))
        assertTrue(window.contains("ownDomain = ownIdentity?.domain"))
        assertTrue(window.contains("nowMs = SystemClock.elapsedRealtime()"))
    }

    @Test
    fun suppressedSelfCopyLogsOneCategoryLineAndStops() {
        val window = handleIncomingWindow()
        val at = window.indexOf("reflected self-copy suppressed")
        assertTrue("missing self-copy suppress log", at >= 0)
        assertTrue(
            "the suppress log must be followed by a return, never a silent fallthrough",
            window.substring(at).contains("return"),
        )
        assertTrue(window.contains("SipIncomingMessagePolicy.describe(contentType, partTypes, partSizes)"))
    }

    @Test
    fun chatterAndUnknownLineStillDecideBeforeTheSelfCopyGate() {
        val window = handleIncomingWindow()
        val chatter = window.indexOf("SipIncomingMessagePolicy.Kind.NOT_FOR_USER")
        val unknown = window.indexOf("SIP MESSAGE for unknown line suppressed")
        val gate = window.indexOf("reflectedSelfCopy")
        assertTrue("chatter suppression must stay before the self-copy gate", chatter >= 0 && chatter < gate)
        assertTrue("unknown-line suppression must stay before the self-copy gate", unknown >= 0 && unknown < gate)
    }

    @Test
    fun realSelfSendsAreLedgeredToSelfAndRefusalsForgetTheEntry() {
        val window = sendWindow()
        assertTrue(window.contains("SipSelfCopyPolicy.OutgoingRef("))
        assertTrue(window.contains("accountId, toSelf, cleanBody"))
        assertTrue(window.contains("outgoingLedgerRefs[trackedId] = pushed"))
        assertTrue(window.contains("OUTGOING_TEXT_LEDGER_CAP"))
        assertTrue(source.contains("ConcurrentLinkedDeque<SipSelfCopyPolicy.OutgoingRef>()"))
    }

    @Test
    fun aSendThatThrowsForgetsExactlyItsLedgerEntry() {
        val window = sendWindow()
        assertTrue("missing throw cleanup", window.contains("dropExactLedger(pushed)"))
        assertTrue("the throw must still propagate", window.contains("throw t"))
        assertTrue(
            "a refused send forgets exactly its own entry, not a twin's",
            window.contains("outgoingLedgerRefs.remove(trackedId)?.let(::dropExactLedger)"),
        )
    }
}
