package org.evensteven.phone.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #840 follow-up: capture/dispatch failure causes must stay diagnosable without
 * wire-schema changes (INTERNAL code kept, message distinct per cause). The
 * mapper seam ([captureUnavailableMessage] / [unavailableMessage]) is pure JVM;
 * [RemoteControlRegistry.captureSeen] itself needs the Android/Compose runtime
 * (WindowInspector + EvenStevenApp + live semantics trees), so it is pinned on
 * the source below instead of executed host-side.
 */
class RemoteControlCaptureFailureTest {

    // ---- seen() capture-failure messages ----

    @Test
    fun noHostOrRootCauseKeepsStableWording() {
        assertEquals(
            "no host registered or semantics root unavailable",
            captureUnavailableMessage(CaptureOutcome.Unavailable.NoHostOrRoot),
        )
    }

    @Test
    fun captureTimeoutCauseIsDistinctFromNoHost() {
        val timeout = captureUnavailableMessage(CaptureOutcome.Unavailable.TimedOut)
        assertEquals("main-thread capture timed out", timeout)
        assertNotEquals(
            captureUnavailableMessage(CaptureOutcome.Unavailable.NoHostOrRoot),
            timeout,
        )
    }

    @Test
    fun captureExceptionCauseCarriesClassSimpleNameOnly() {
        val msg = captureUnavailableMessage(CaptureOutcome.Unavailable.Threw("IllegalStateException"))
        assertEquals("capture failed: IllegalStateException", msg)
        assertTrue(msg.contains("IllegalStateException"))
        // class simple name only: no stack frames, no message content, no paths
        assertFalse(msg.contains("at "))
        assertFalse(msg.contains("\n"))
        assertFalse(msg.contains("/"))
    }

    @Test
    fun seenFailureMessagesAreDistinctPerCause() {
        val messages = setOf(
            captureUnavailableMessage(CaptureOutcome.Unavailable.NoHostOrRoot),
            captureUnavailableMessage(CaptureOutcome.Unavailable.TimedOut),
            captureUnavailableMessage(CaptureOutcome.Unavailable.Threw("RuntimeException")),
        )
        assertEquals(3, messages.size)
    }

    // ---- act() unavailable-dispatch messages ----

    @Test
    fun actNoHostCauseKeepsStableWording() {
        assertEquals(
            "no host registered or semantics root unavailable",
            unavailableMessage(RemoteControlExecution.Unavailable(UnavailableReason.NO_HOST_OR_ROOT)),
        )
    }

    @Test
    fun actTimeoutCauseIsDistinct() {
        assertEquals(
            "main-thread dispatch timed out",
            unavailableMessage(RemoteControlExecution.Unavailable(UnavailableReason.CAPTURE_TIMEOUT)),
        )
    }

    @Test
    fun actCaptureExceptionCauseCarriesClassSimpleNameOnly() {
        val msg =
            unavailableMessage(
                RemoteControlExecution.Unavailable(UnavailableReason.CAPTURE_EXCEPTION, "IllegalStateException")
            )
        assertEquals("capture failed: IllegalStateException", msg)
        assertFalse(msg.contains("\n"))
    }

    @Test
    fun actDispatchExceptionCauseCarriesClassSimpleNameOnly() {
        assertEquals(
            "dispatch failed: IllegalStateException",
            unavailableMessage(
                RemoteControlExecution.Unavailable(UnavailableReason.DISPATCH_EXCEPTION, "IllegalStateException")
            ),
        )
        assertEquals(
            "dispatch failed: unknown",
            unavailableMessage(RemoteControlExecution.Unavailable(UnavailableReason.DISPATCH_EXCEPTION)),
        )
    }

    @Test
    fun actNoKeyViewCauseIsDistinct() {
        assertEquals(
            "no key view for key dispatch",
            unavailableMessage(RemoteControlExecution.Unavailable(UnavailableReason.NO_KEY_VIEW)),
        )
    }

    @Test
    fun actUnavailableMessagesAreDistinctPerReason() {
        val messages = UnavailableReason.values().map { reason ->
            unavailableMessage(RemoteControlExecution.Unavailable(reason, "IllegalStateException"))
        }.toSet()
        assertEquals(UnavailableReason.values().size, messages.size)
    }

    // ---- captureSeen overlay-harvest resilience pinned on source ----
    // Host-side execution needs WindowInspector/EvenStevenApp/Compose runtime;
    // the guard itself is pinned the same way RemoteControlAppServerTest pins wiring.

    private fun registrySource(): String = listOf(
        File("src/remoteControlFull/java/org/evensteven/phone/remote/RemoteControlRegistry.kt"),
        File("app/src/remoteControlFull/java/org/evensteven/phone/remote/RemoteControlRegistry.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun captureSeenOverlayHarvestDegradesInsteadOfFailingCapture() {
        val captureBody = registrySource()
            .substringAfter("fun captureSeen()")
            .substringBefore("fun execute(")
        assertTrue(
            "overlay harvest must be runCatching-guarded with empty fallback",
            captureBody.contains("runCatching { current.overlayWindows()") &&
                captureBody.contains("getOrDefault(emptyList())"),
        )
    }

    @Test
    fun actPathOverlayHarvestStaysUnguardedFailClosed() {
        val executeBody = registrySource()
            .substringAfter("fun execute(request")
            .substringBefore("private fun dispatchPlanned")
        assertTrue(
            "act dispatch must keep refusing on overlay harvest failure",
            executeBody.contains("val overlays = current.overlayWindows()"),
        )
        assertFalse(
            "act-path overlay harvest must not degrade to empty",
            executeBody.substringAfter("val overlays = current.overlayWindows()")
                .take(40).contains("runCatching"),
        )
    }
}
