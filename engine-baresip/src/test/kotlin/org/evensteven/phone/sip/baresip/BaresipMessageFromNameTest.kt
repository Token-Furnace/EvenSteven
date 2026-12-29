package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.SipTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Issue #516: MESSAGE From display name on the baresip engine.
 *
 * Scope, honestly: the engine has exactly one callerIdName sink - the native
 * account display name, fed through `sanitizeCallerIdName` (15-char cap,
 * printable ASCII, no quote/backslash) at BaresipSipEngine.kt:2181.
 * [BaresipSipEngine.sendSipMessage] carries no per-message display name: the
 * port contract is `sendMessage(accountId, target, body)`. The tests pin the
 * account field value, that the MESSAGE call passes no name, and the refusal
 * mapping. They cannot observe the native From header: that construction
 * lives in the baresip/JNI layer, and the pinned build refuses MESSAGE
 * entirely (`NativeBaresipPort.sendMessage` = `Unsupported(SIP_MESSAGE)`).
 * The fake port's Ok result below is an engine-level double, not a claim
 * that production can send today.
 */
class BaresipMessageFromNameTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(port, listener)
    }

    private fun account(callerIdName: String = "") = SipAccount(
        id = "acc-1",
        displayName = "Line label (not the From name)",
        callerIdName = callerIdName,
        username = "alice",
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
    )

    private fun sync(name: String) {
        engine.syncAccounts(listOf(account(callerIdName = name)))
    }

    private fun lastNativeAccount() = (port.added + port.updated).last()

    @Test
    fun accountDisplayNameCarriesCallerIdNameNotTheLineLabel() {
        sync("Bugs Bunny")
        val native = port.added.single()
        assertEquals("Bugs Bunny", native.displayName)
        // The line label never leaks into the From display name.
        assertFalse(native.displayName.contains("Line label"))
    }

    @Test
    fun emptyCallerIdNameMeansNoDisplayName() {
        sync("")
        assertEquals("", port.added.single().displayName)
    }

    @Test
    fun callerIdNameIsCappedAt15() {
        sync("Bugs Bunny 123456789012")
        val name = port.added.single().displayName
        assertEquals("Bugs Bunny 1234", name)
        assertEquals(15, name.length)
    }

    @Test
    fun callerIdNameSanitizerEdgesAtTheFromBoundary() {
        // Every value that can reach the native From name goes through the
        // same sanitizer: no CR/LF, no unicode, no quote/backslash, 15 max,
        // no trailing space after a cut.
        val cases = linkedMapOf(
            "Bu\r\ngs" to "Bugs",
            "a\r\nB: spam" to "aB: spam",
            "١٢٣" to "",
            "１２３" to "",
            "\"" to "",
            "\\" to "",
            "12345678901234 56789" to "12345678901234",
            "🐰Bugs Bunny 123456" to "Bugs Bunny 1234",
            "Bu“gs”" to "Bugs",
        )
        for ((raw, expected) in cases) {
            sync(raw)
            val label = raw.replace("\r", "\\r").replace("\n", "\\n")
            assertEquals("input=$label", expected, lastNativeAccount().displayName)
        }
    }

    @Test
    fun accountDisplayNameFollowsCallerIdNameChange() {
        sync("Alice")
        sync("Bob")
        assertEquals("Bob", port.updated.last().displayName)
    }

    @Test
    fun contactParamsNeverCarryCallerIdName() {
        // The RFC 8599 Contact params provider is engine-external; whatever it
        // returns is forwarded verbatim and the callerIdName adds nothing.
        val provider = "pn-provider=test;pn-prid=abc"
        engine = BaresipSipEngine(port, listener, pushContactParamsProvider = { provider })
        sync("Bugs Bunny")
        val native = port.added.single()
        assertEquals(provider, native.contactParams)
        assertFalse(native.contactParams.contains("Bugs"))
    }

    @Test
    fun dispatchedPortTimeoutRemainsUnknown() {
        sync("Alice")
        val id = requireNotNull(engine.sendSipMessage("acc-1", "bob", "hello"))
        port.emitMessageState(id, VoipMessageStatus.UNKNOWN)
        assertEquals(listOf("$id:UNKNOWN:"), listener.messageStates.toList())
    }

    @Test
    fun fakeOkPassesNoPerMessageFromName() {
        sync("Bugs Bunny")
        assertEquals("msg-1", engine.sendSipMessage("acc-1", "bob", "hello"))
        // The whole message call: no display-name argument exists, and the
        // resolved target is a bare SIP URI (the name cannot ride in it).
        val sent = port.messages.single()
        assertEquals("acc-1", sent.first)
        assertEquals("sip:bob@example.com", sent.second)
        assertEquals("hello", sent.third)
        assertFalse(sent.second.contains("Bugs"))
    }

    @Test
    fun targetDisplayNameIsStrippedFromTheRequestUri() {
        sync("Bugs Bunny")
        assertEquals("msg-1", engine.sendSipMessage("acc-1", "\"Bob\" <sip:bob@example.com>", "hello"))
        // A pasted contact display name is not forwarded: bare URI only.
        assertEquals("sip:bob@example.com", port.messages.single().second)
    }

    @Test
    fun unsupportedMessagePortReturnsNullAndLogsCategory() {
        port.messageResult =
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.SIP_MESSAGE)
        sync("Bugs Bunny")
        assertNull(engine.sendSipMessage("acc-1", "bob", "hello"))
        assertTrue(listener.logs.any { "SIP messaging unsupported" in it })
        // The port was asked; the refusal produced no message id.
        assertTrue(port.messages.isNotEmpty())
    }

    @Test
    fun errorMessagePortReturnsNullAndLogsCode() {
        port.messageResult = BaresipNativePort.Result.Error(500, "fail")
        sync("Bugs Bunny")
        assertNull(engine.sendSipMessage("acc-1", "bob", "hello"))
        assertTrue(listener.logs.any { "SIP message failed: 500" in it })
    }

    @Test
    fun messagingCapabilityOffRefusesBeforeThePort() {
        port.caps = port.caps.copy(messaging = false)
        sync("Bugs Bunny")
        assertNull(engine.sendSipMessage("acc-1", "bob", "hello"))
        assertTrue(port.messages.isEmpty())
        assertTrue(listener.logs.any { "SIP messaging unsupported by this baresip build" in it })
    }

    @Test
    fun blankTargetOrBodyRefusesWithTheGuardLog() {
        sync("Bugs Bunny")
        assertNull(engine.sendSipMessage("acc-1", "  ", "hello"))
        assertNull(engine.sendSipMessage("acc-1", "bob", "  "))
        assertTrue(port.messages.isEmpty())
        // The blank guard itself, not a later target-resolution refusal.
        assertEquals(2, listener.logs.count { "needs a target and a body" in it })
    }
}
