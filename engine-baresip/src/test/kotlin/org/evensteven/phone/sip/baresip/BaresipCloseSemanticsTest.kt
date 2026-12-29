package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.SipEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Close/shutdown semantics of [BaresipSipEngine]: close()/shutdown()
 * teardown, post-close refusal and late-event invalidation. Extracted
 * verbatim from the app-module BaresipSipEngineTest close section so the
 * coverage runs without the Linphone SDK (issue #21 slice: engine-baresip).
 */
class BaresipCloseSemanticsTest {

    private lateinit var port: FakeBaresipPort
    private lateinit var listener: RecordingVoipListener
    private lateinit var engine: BaresipSipEngine

    @Before
    fun setUp() {
        port = FakeBaresipPort()
        listener = RecordingVoipListener()
        engine = BaresipSipEngine(port, listener)
    }

    private fun account(
        id: String = "acc-1",
        transport: SipTransport = SipTransport.TLS,
        media: SipMediaEncryption = SipMediaEncryption.SRTP,
        mandatory: Boolean = true,
        enabled: Boolean = true,
        username: String = "alice",
        domain: String = "example.com",
    ) = SipAccount(
        id = id,
        displayName = "Alice",
        username = username,
        password = "secret",
        domain = domain,
        port = 5061,
        transport = transport,
        mediaEncryption = media,
        mediaEncryptionMandatory = mandatory,
        enabled = enabled,
    )

    private fun startCall(mandatory: Boolean = true): String {
        engine.syncAccounts(listOf(account(mandatory = mandatory)))
        val key = engine.makeCall("acc-1", "sip:bob@example.com")
        assertNotNull("call was not started", key)
        return key!!
    }

    private val scheduled = mutableListOf<Runnable>()

    private fun engineWhilePreviousShutsDown(): BaresipSipEngine {
        port.initResult = BaresipNativePort.Result.Error(
            BaresipNativePort.ERROR_SHUTDOWN_IN_PROGRESS, "busy",
        )
        return BaresipSipEngine(port, listener, delayedScheduler = { task, _ -> scheduled += task })
    }

    @Test
    fun startDuringPreviousShutdownRetriesTheSameAccounts() {
        engine = engineWhilePreviousShutsDown()
        engine.syncAccounts(listOf(account()))
        assertEquals(RegistrationState.REGISTERING, listener.registrations.last().state)
        assertTrue(port.added.isEmpty())
        scheduled.removeAt(0).run() // still busy: tries again
        port.initResult = BaresipNativePort.Result.Ok()
        scheduled.removeAt(0).run()
        assertEquals(listOf("acc-1"), port.added.map { it.id })
    }

    @Test
    fun queuedStartRetryIsDroppedByNewerSyncAndByClose() {
        engine = engineWhilePreviousShutsDown()
        engine.syncAccounts(listOf(account()))
        val stale = scheduled.removeAt(0)
        engine.syncAccounts(listOf(account("acc-2", username = "bob")))
        val current = scheduled.removeAt(0)
        port.initResult = BaresipNativePort.Result.Ok()
        stale.run()
        assertTrue(port.added.isEmpty())
        engine.close()
        current.run()
        assertTrue(port.added.isEmpty())
    }

    @Test
    fun queuedStartRetryIsDroppedByRemoveAll() {
        engine = engineWhilePreviousShutsDown()
        engine.syncAccounts(listOf(account()))
        engine.removeAll()
        port.initResult = BaresipNativePort.Result.Ok()
        scheduled.removeAt(0).run()
        assertTrue(port.added.isEmpty())
    }

    @Test
    fun closeContinuesAfterNativeReleaseFailures() {
        val native = object : BaresipNativePort by port {
            override fun hangup(callId: String, epoch: Long): BaresipNativePort.Result {
                if (callId == "call-1") error("private native detail")
                return port.hangup(callId, epoch)
            }

            override fun removeAccount(accountId: String): BaresipNativePort.Result {
                if (accountId == "acc-1") error("private native detail")
                return port.removeAccount(accountId)
            }
        }
        engine = BaresipSipEngine(native, listener)
        engine.syncAccounts(listOf(account(), account("acc-2", username = "bob")))
        val first = requireNotNull(engine.makeCall("acc-1", "sip:bob@example.com"))
        port.nextCallId = "call-2"
        val second = requireNotNull(engine.makeCall("acc-2", "sip:alice@example.com"))
        engine.close()
        engine.close()
        assertFalse(engine.hasCall(first))
        assertFalse(engine.hasCall(second))
        assertEquals(listOf(second), port.hungUp)
        assertEquals(listOf("acc-2"), port.removed)
        assertEquals(1, port.shutdownCount)
        assertTrue(listener.logs.any { "hangup" in it })
        assertTrue(listener.logs.any { "removeAccount" in it })
        assertFalse(listener.logs.any { "private native detail" in it })
    }

    @Test
    fun removeAllDeliversSynchronousCallEndExactlyOnce() {
        val native = object : BaresipNativePort by port {
            override fun hangup(callId: String, epoch: Long): BaresipNativePort.Result {
                port.emitCallEnded(callId, port.epochOf(callId), "normal")
                return port.hangup(callId, epoch)
            }
        }
        engine = BaresipSipEngine(native, listener)
        val key = startCall()
        engine.removeAll()
        port.emitCallEnded(key, port.epochOf(key), "late")
        assertEquals(listOf("$key:normal"), listener.ended)
        assertFalse(engine.hasCall(key))
    }

    @Test
    fun rejectedHangupIsReportedWithoutLeakingTheNativeMessage() {
        val native = object : BaresipNativePort by port {
            override fun hangup(callId: String, epoch: Long) =
                BaresipNativePort.Result.Error(500, "private native detail")
        }
        engine = BaresipSipEngine(native, listener)
        val key = startCall()
        engine.removeAll()
        engine.close()
        assertFalse(engine.hasCall(key))
        assertEquals(listOf("acc-1"), port.removed)
        assertEquals(1, listener.logs.count { "hangup" in it })
        assertFalse(listener.logs.any { "private native detail" in it })
        assertEquals(1, port.shutdownCount)
    }

    @Test
    fun failedListenerDetachStillShutsDownAndIgnoresLateEvents() {
        val native = object : BaresipNativePort by port {
            var attached = false
            override fun setEventListener(listener: (BaresipNativePort.Event) -> Unit) {
                check(!attached)
                attached = true
                port.setEventListener(listener)
            }
        }
        engine = BaresipSipEngine(native, listener)
        val key = startCall()
        engine.close()
        port.emitIncomingCall("late", port.epochOf("late"), "acc-1", "+1", "Late")
        assertFalse(engine.hasCall("late"))
        assertEquals(listOf(key), port.hungUp)
        assertEquals(1, port.shutdownCount)
    }

    @Test
    fun removeAllAndCloseAreCleanTeardown() {
        val key = startCall()
        port.emitCallConnected(key, port.epochOf(key), "opus")
        engine.removeAll()
        assertTrue(key in port.hungUp)
        assertTrue("acc-1" in port.removed)
        assertFalse(engine.hasCall(key))
        engine.syncAccounts(listOf(account()))
        engine.close()
        assertEquals(1, port.shutdownCount)
    }

    // ------------------------------------------ issue #46 shutdown()

    @Test
    fun shutdownViaInterfaceEqualsCloseSemanticsDoubleShutdown() {
        val key = startCall()
        val sipEngine: SipEngine = engine
        assertTrue(sipEngine.shutdown())
        assertTrue("repeat shutdown stays true (idempotent)", sipEngine.shutdown())
        assertEquals(1, port.shutdownCount)
        assertFalse(engine.hasCall(key))
        assertEquals(
            1,
            listener.logs.count { it == "evensteven: engine shutdown engine=baresip category=terminal" },
        )
    }

    @Test
    fun shutdownViaInterfaceBeforeInitReturnsTrueWithoutPortShutdown() {
        val sipEngine: SipEngine = engine
        assertTrue(sipEngine.shutdown())
        assertTrue(sipEngine.shutdown())
        // Never initialized: close-before-init skips port.shutdown().
        assertEquals(0, port.shutdownCount)
        assertEquals(0, port.initCount)
    }

    @Test
    fun shutdownReturnsFalseWhenPortShutdownThrowsAndFalseOnRepeat() {
        startCall()
        port.shutdownException = RuntimeException("boom")
        val sipEngine: SipEngine = engine

        val first = sipEngine.shutdown()

        assertFalse("completing shutdown must report failure when port.shutdown() throws", first)
        // Engine is not closed; repeat shutdown must retry teardown.
        assertEquals(1, port.shutdownCount)

        // Repeat shutdown while exception persists: must retry and still fail.
        val second = sipEngine.shutdown()
        assertFalse("repeat shutdown while exception persists must still report failure", second)
        // Retry re-runs teardown: shutdownCount should increase.
        assertEquals(2, port.shutdownCount)

        // Third repeat while exception still persists: still false.
        val third = sipEngine.shutdown()
        assertFalse("third repeat while exception still persists must still report failure", third)
        assertEquals(3, port.shutdownCount)
    }

    // #46 fix A: after a failed shutdown the engine is NOT marked closed, so it
    // remains usable (not held as an unusable current engine). Retry close is still
    // possible: repeat shutdown re-runs teardown and returns true only if that
    // attempt closes.
    @Test
    fun failedShutdownLeavesEngineUsableAndRetrySucceedsAfterClearingException() {
        startCall()
        port.shutdownException = RuntimeException("boom")
        val sipEngine: SipEngine = engine

        // Completing shutdown reports failure.
        assertFalse("completing shutdown must report failure when port.shutdown() throws", sipEngine.shutdown())
        assertEquals(1, port.shutdownCount)

        // Engine is NOT marked closed on failure: port-direct ops still work (not
        // refused by the closed guard).
        assertFalse("engine must remain usable after failed shutdown", engine.getAudioCodecs().isEmpty())

        // Clear the fake port's shutdown exception so the retry can succeed.
        port.shutdownException = null

        // Retry shutdown re-runs teardown and succeeds because exception is cleared.
        assertTrue("repeat shutdown after clearing exception must succeed", sipEngine.shutdown())
        // Teardown ran again on the retry.
        assertEquals(2, port.shutdownCount)
        // Engine is now closed; port-direct ops are refused.
        assertTrue("engine must be closed after successful retry", engine.getAudioCodecs().isEmpty())

        // Terminal log was emitted once by the successful retry.
        assertEquals(
            1,
            listener.logs.count { it == "evensteven: engine shutdown engine=baresip category=terminal" },
        )

        // Repeat shutdown is now idempotent (engine is closed).
        assertTrue("repeat shutdown on closed engine must be idempotent true", sipEngine.shutdown())
        assertEquals(2, port.shutdownCount) // no re-teardown
    }

    @Test
    fun repeatShutdownWhileExceptionPersistsReturnsFalseNotTrue() {
        startCall()
        port.shutdownException = RuntimeException("boom")
        val sipEngine: SipEngine = engine

        // First shutdown reports failure.
        val first = sipEngine.shutdown()
        assertFalse("first shutdown must report failure when port.shutdown() throws", first)
        assertEquals(1, port.shutdownCount)

        // Repeat shutdown while exception persists must return false (not true),
        // and closed must still be false.
        val second = sipEngine.shutdown()
        assertFalse("repeat shutdown while exception persists must return false, not true", second)
        // Engine still usable (closed=false).
        assertFalse("engine must still be usable (closed=false) after failed repeat", engine.getAudioCodecs().isEmpty())
        // Retry re-runs teardown.
        assertEquals(2, port.shutdownCount)

        // Another repeat while exception still persists: still false.
        val third = sipEngine.shutdown()
        assertFalse("third repeat while exception persists must still return false", third)
        assertEquals(3, port.shutdownCount)
    }

    @Test
    fun postClosePortDirectOpsRefusedAndPortUntouched() {
        startCall()
        engine.close()

        val audioCodecsBefore = port.audioCodecsCount
        val applyPrefsBefore = port.applyCodecPreferencesCount
        val preferencesBefore = port.preferences
        val videoWindowsBefore = port.videoWindowsCount
        val switchCameraBefore = port.switchCameraCount
        val canSwitchCameraBefore = port.canSwitchCameraCount
        val availableRoutesBefore = port.availableRoutesCount
        val currentRouteBefore = port.currentRouteCount
        val mutedBefore = port.muted.toList()

        assertTrue(engine.getAudioCodecs().isEmpty())
        engine.applyAudioCodecPreferences(
            listOf(AudioCodecPreference(key = "OPUS/48000/2", enabled = false))
        )
        engine.setVideoWindows(null, null)
        assertFalse(engine.switchCamera())
        assertFalse("post-close canSwitchCamera must refuse without touching port", engine.canSwitchCamera())
        assertNull("post-close currentRoute(null) must refuse without touching port", engine.currentRoute(null))
        // SipEngine.setMute returns Unit: refusal is a no-op (port untouched).
        engine.setMute(true)
        assertTrue(engine.availableRoutes().isEmpty())

        assertEquals(audioCodecsBefore, port.audioCodecsCount)
        assertEquals(applyPrefsBefore, port.applyCodecPreferencesCount)
        assertEquals(preferencesBefore, port.preferences)
        assertEquals(videoWindowsBefore, port.videoWindowsCount)
        assertEquals(switchCameraBefore, port.switchCameraCount)
        assertEquals(canSwitchCameraBefore, port.canSwitchCameraCount)
        assertEquals(availableRoutesBefore, port.availableRoutesCount)
        assertEquals(currentRouteBefore, port.currentRouteCount)
        assertEquals(mutedBefore, port.muted.toList())
        // Type-matched refusals include one category-only log each.
        assertEquals(1, listener.logs.count { "getAudioCodecs refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "applyAudioCodecPreferences refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "setVideoWindows refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "switchCamera refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "canSwitchCamera refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "currentRoute refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "setMute refused: engine closed" in it })
        assertEquals(1, listener.logs.count { "availableRoutes refused: engine closed" in it })
    }

    @Test
    fun portDirectOpsStillWorkBeforeClose() {
        startCall()
        assertEquals(2, engine.getAudioCodecs().size)
        engine.applyAudioCodecPreferences(
            listOf(AudioCodecPreference(key = "OPUS/48000/2", enabled = true))
        )
        engine.setVideoWindows(null, null)
        assertTrue(engine.switchCamera())
        engine.setMute(true)
        assertEquals(setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER), engine.availableRoutes())
        assertEquals(1, port.audioCodecsCount)
        assertEquals(1, port.applyCodecPreferencesCount)
        assertEquals(1, port.videoWindowsCount)
        assertEquals(1, port.switchCameraCount)
        assertEquals(listOf(true), port.muted)
        assertTrue(port.availableRoutesCount >= 1)
    }

    @Test
    fun portReattachedToNewEngineIgnoresOldAttempt() {
        engine.syncAccounts(listOf(account()))
        val old = port.attempts.getValue("acc-1")
        engine.close()
        engine = BaresipSipEngine(port, listener)
        engine.syncAccounts(listOf(account()))
        port.emit(BaresipNativePort.Event.Registration("acc-1", old, RegistrationState.REGISTERED))
        assertEquals(RegistrationState.REGISTERING, listener.registrations.last().state)
    }

    @Test
    fun closeInvalidatesQueuedEvent() {
        val p = FakeBaresipPort()
        val l = RecordingVoipListener()
        val queued = mutableListOf<Runnable>()
        val e = BaresipSipEngine(p, l, eventPoster = { queued += it })
        // Optional account as above, so only close/epoch suppression (not
        // the S4 gate) can keep the queued connect from the listener.
        e.syncAccounts(listOf(account(mandatory = false)))
        val key = e.makeCall("acc-1", "sip:bob@example.com")!!
        p.emitCallConnected(key, p.epochOf(key), "opus")
        assertEquals(1, queued.size)
        assertTrue(l.connected.isEmpty())
        e.close()
        while (queued.isNotEmpty()) {
            val delivery = queued[0]
            queued.removeAt(0)
            delivery.run()
        }
        assertTrue(l.connected.isEmpty())
        assertFalse(e.hasCall(key))
        assertEquals(1, p.shutdownCount)
    }

    @Test
    fun delayedTerminalEventAfterCloseDoesNotResurrectOrAffectReplacement() {
        val p = FakeBaresipPort()
        val l = RecordingVoipListener()
        val e = BaresipSipEngine(p, l) // direct poster: deliveries happen when emitted
        e.syncAccounts(listOf(account()))

        val key = e.makeCall("acc-1", "sip:bob@example.com")
        assertEquals("call-1", key)
        assertTrue(e.hasCall("call-1"))

        // Delay the terminal event (held by the fake, not delivered).
        p.queue(BaresipNativePort.Event.CallEnded("call-1", p.epochOf("call-1"), "remote hangup"))
        assertTrue(p.queuedEvents.size == 1)
        assertTrue(e.hasCall("call-1"))
        assertTrue(l.ended.isEmpty())

        // Close the engine (detaches listener, invalidates epoch).
        e.close()
        assertFalse(e.hasCall("call-1"))
        val endedAfterClose = l.ended.toList()
        val logsAfterClose = l.logs.toList()

        // A replacement engine takes over the port; its state must be independent.
        val l2 = RecordingVoipListener()
        val e2 = BaresipSipEngine(p, l2)
        e2.syncAccounts(listOf(account()))
        p.nextCallId = "call-2"
        val replacementKey = e2.makeCall("acc-1", "sip:carol@example.com")
        assertEquals("call-2", replacementKey)
        assertTrue(e2.hasCall("call-2"))

        // Flush the delayed terminal event now (after close + replacement active).
        p.flushQueued()

        // The stale delayed end must not resurrect the closed engine's call, must
        // not change the closed engine's observed end/log record, and must not
        // end or alter the replacement engine's unrelated live call.
        assertFalse(e.hasCall("call-1"))
        assertEquals(endedAfterClose, l.ended)
        assertEquals(logsAfterClose, l.logs)
        assertTrue(e2.hasCall("call-2"))
        assertTrue(l2.ended.none { it.startsWith("call-2:") })
        assertTrue(l2.ended.isEmpty())
    }
}
