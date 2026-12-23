package org.evensteven.phone.sip

import java.io.File
import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #516: MESSAGE From display name on the Linphone engine.
 *
 * The From display name of an outgoing SIP MESSAGE is the display name of the
 * account identity address: registration sets it from
 * `sanitizeCallerIdName(callerIdName)` and [LinphoneEngine.sendSipMessage]
 * uses `linAccount.params.identityAddress` as the chat room local address, so
 * the message reuses the account identity with no per-message override.
 *
 * A liblinphone Core cannot be constructed in a host JVM unit test (the SDK is
 * native), so the wire header cannot be observed here. The pins are the pure
 * identity-URI helper (which takes no name input) and a source contract over
 * the SDK-bound wiring lines (repo precedent:
 * app/src/test/java/org/evensteven/phone/service/SipMessageSendFailureSurfaceTest.kt).
 * They prove Kotlin wiring text, not liblinphone's header rendering; the S20
 * device proof covers the real behavior. Registration-field callerIdName pins
 * live in [LinphoneRegistrationFieldsTest].
 */
class LinphoneMessageFromNameTest {

    private val source: String =
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").also {
            assertTrue("LinphoneEngine.kt not found at ${it.absolutePath}", it.exists())
        }.readText()

    private fun sendSipMessageWindow(): String {
        val start = source.indexOf("override fun sendSipMessage(")
        assertTrue("missing sendSipMessage declaration", start >= 0)
        val end = source.indexOf("private fun handleIncomingSipMessage(", start)
        assertTrue("missing sendSipMessage end marker", end > start)
        return source.substring(start, end)
    }

    private fun account(callerIdName: String = "") = SipAccount(
        displayName = "Line label (not the From name)",
        callerIdName = callerIdName,
        username = "alice",
        password = "secret",
        domain = "example.org",
    )

    @Test
    fun identityUriIsHostOnlyAndIgnoresCallerIdName() {
        // linphoneIdentityUri(user, spec) has no name parameter by design:
        // the display name is applied to the Address, never to the URI.
        val named = SignalingRoute.resolve(account(callerIdName = "Bugs Bunny"))
            as SignalingRoute.Spec
        val unnamed = SignalingRoute.resolve(account()) as SignalingRoute.Spec
        assertEquals("sip:alice@example.org", linphoneIdentityUri("alice", named))
        assertEquals(linphoneIdentityUri("alice", unnamed), linphoneIdentityUri("alice", named))
    }

    @Test
    fun identityDisplayNameIsSanitizedCallerIdName() {
        assertTrue(
            "registration must sanitize callerIdName before using it as the From name",
            source.contains("val callerIdName = sanitizeCallerIdName(acc.callerIdName)"),
        )
        assertTrue(
            "blank callerIdName must leave the identity without a display name",
            source.contains("if (callerIdName.isNotBlank()) {"),
        )
        assertTrue(
            "the identity display name must be exactly the sanitized callerIdName",
            source.contains("identity.setDisplayName(callerIdName)"),
        )
        // Exactly one place sets a display name: no second, divergent source
        // (e.g. a line-label fallback) in this file.
        assertEquals(1, Regex("setDisplayName\\(").findAll(source).count())
        // The identity (with its display name) is the account's identity address.
        assertTrue(source.contains("params.identityAddress = identity"))
    }

    @Test
    fun messagePathUsesTheAccountIdentityAddress() {
        val window = sendSipMessageWindow()
        assertTrue(
            "MESSAGE local address must be the account identity address",
            window.contains("val localAddr = linAccount.params.identityAddress"),
        )
        assertTrue(
            "the chat room must be built with the account identity as local address",
            window.contains("core.createChatRoom(params, localAddr, peerAddr)"),
        )
        assertTrue(
            "the searched chat room must use the same local address",
            window.contains("core.searchChatRoom(params, localAddr, peerAddr, emptyArray())"),
        )
    }

    @Test
    fun messagePathHasNoPerMessageFromOverride() {
        val window = sendSipMessageWindow()
        assertFalse("MESSAGE must not override the identity display name", window.contains("setDisplayName"))
        assertFalse("MESSAGE must not read callerIdName directly", window.contains("callerIdName"))
    }
}
