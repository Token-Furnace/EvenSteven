package org.evensteven.phone.lab

import android.content.BroadcastReceiver
import android.content.Context
import org.json.JSONObject
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsetAudioStage1Test {
    private val ms = 1_000_000L

    private fun tracker(permission: Boolean = true): HeadsetCallTracker =
        HeadsetAudioTracker().start("call-1", permission)

    @Test
    fun `request answer connected are measured from both real anchors`() {
        val call = tracker()
        call.request(100 * ms)
        call.answer(650 * ms)
        val event = call.onState(HeadsetAudioState.CONNECTED, 900 * ms)!!
        assertEquals(800.0, event.sinceRequestMs!!, 0.01)
        assertEquals(250.0, event.sinceAnswerMs!!, 0.01)
        val json = JSONObject(HeadsetAudioJson.event(event, "headset"))
        assertEquals(100.0, json.getDouble("route_request_ms"), 0.01)
        assertEquals(650.0, json.getDouble("call_answer_ms"), 0.01)
        assertEquals(900.0, json.getDouble("event_ms"), 0.01)
        assertEquals(800.0, json.getDouble("since_request_ms"), 0.01)
        assertEquals(250.0, json.getDouble("since_answer_ms"), 0.01)
    }

    @Test
    fun `an event before the call answer has unknown since answer`() {
        val call = tracker()
        call.request(100 * ms)
        call.answer(650 * ms)
        val event = call.onState(HeadsetAudioState.CONNECTING, 500 * ms)!!
        assertEquals(400.0, event.sinceRequestMs!!, 0.01)
        assertEquals(null, event.sinceAnswerMs)
        val json = JSONObject(HeadsetAudioJson.event(event, "headset"))
        assertTrue(json.isNull("since_answer_ms"))
    }

    @Test
    fun `missing anchors are unknown per event`() {
        val noRequest = tracker()
        noRequest.answer(650 * ms)
        val connected = noRequest.onState(HeadsetAudioState.CONNECTED, 900 * ms)!!
        assertEquals(null, connected.sinceRequestMs)
        assertEquals(250.0, connected.sinceAnswerMs!!, 0.01)

        val noAnswer = tracker()
        noAnswer.request(100 * ms)
        val afterRequest = noAnswer.onState(HeadsetAudioState.CONNECTED, 900 * ms)!!
        assertEquals(800.0, afterRequest.sinceRequestMs!!, 0.01)
        assertEquals(null, afterRequest.sinceAnswerMs)
    }

    @Test
    fun `duplicate connected then disconnect counts one loss and stays lost`() {
        val call = tracker()
        call.onState(HeadsetAudioState.CONNECTED, 1_000 * ms)
        val duplicate = call.onState(HeadsetAudioState.CONNECTED, 1_100 * ms)!!
        assertTrue(duplicate.duplicate)
        assertEquals(0, duplicate.lossCount)
        val dropping = call.onState(HeadsetAudioState.DISCONNECTING, 1_200 * ms)!!
        assertEquals(HeadsetAudioState.LOST, dropping.state)
        assertEquals(1, dropping.lossCount)
        val gone = call.onState(HeadsetAudioState.DISCONNECTED, 1_300 * ms)!!
        assertEquals(HeadsetAudioState.LOST, gone.state)
        assertEquals(1, gone.lossCount)
    }

    @Test
    fun `a disconnect never seen connected is not a loss`() {
        val call = tracker()
        val gone = call.onState(HeadsetAudioState.DISCONNECTED, 100 * ms)!!
        assertEquals(HeadsetAudioState.DISCONNECTED, gone.state)
        assertEquals(0, gone.lossCount)
        call.onState(HeadsetAudioState.CONNECTED, 200 * ms)
        val lost = call.onState(HeadsetAudioState.DISCONNECTING, 300 * ms)!!
        assertEquals(1, lost.lossCount)
    }

    @Test
    fun `overlapping calls keep independent counters`() {
        val tracker = HeadsetAudioTracker()
        val first = tracker.start("A")
        first.request(100 * ms); first.answer(650 * ms)
        tracker.onState("A", HeadsetAudioState.CONNECTED, 900 * ms)
        tracker.onState("A", HeadsetAudioState.DISCONNECTING, 1_000 * ms)
        val second = tracker.start("B")
        second.request(2_000 * ms); second.answer(2_500 * ms)
        tracker.onState("B", HeadsetAudioState.CONNECTED, 2_900 * ms)
        tracker.onState("A", HeadsetAudioState.CONNECTED, 3_000 * ms)
        val secondLoss = tracker.onState("A", HeadsetAudioState.DISCONNECTING, 3_100 * ms)!!
        assertEquals(2, secondLoss.lossCount)
        val secondSnapshot = tracker.snapshot("B")!!
        assertEquals(HeadsetAudioState.CONNECTED, secondSnapshot.state)
        assertEquals(0, secondSnapshot.lossCount)
    }

    @Test
    fun `missing permission is unknown and never a loss`() {
        val call = tracker(permission = false)
        val event = call.onState(HeadsetAudioState.CONNECTED, 900 * ms)
        assertNull(event)
        assertEquals(HeadsetAudioState.UNKNOWN, call.state)
        assertEquals("PERMISSION", call.reason)
        assertEquals(0, call.lossCount)
    }

    @Test
    fun `request without answer or state is a timeout unknown`() {
        val call = tracker()
        call.request(100 * ms)
        val expired = call.expire(11_000 * ms)
        assertNotNull(expired)
        assertEquals(HeadsetAudioState.UNKNOWN, expired!!.state)
        assertEquals("TIMEOUT", expired.reason)
        assertEquals(0, expired.lossCount)
    }

    @Test
    fun `json has both anchors and deltas and no identifier`() {
        val call = tracker()
        call.request(100 * ms)
        call.answer(650 * ms)
        val event = call.onState(HeadsetAudioState.CONNECTED, 900 * ms)!!
        val text = HeadsetAudioJson.event(event, "headset")
        val json = JSONObject(text)
        assertTrue(text.contains("route_request_ms"))
        assertTrue(text.contains("call_answer_ms"))
        assertTrue(text.contains("since_request_ms"))
        assertTrue(text.contains("since_answer_ms"))
        assertEquals(800.0, json.getDouble("since_request_ms"), 0.01)
        assertEquals(250.0, json.getDouble("since_answer_ms"), 0.01)
        assertTrue(!text.contains("AA:BB"))
        assertTrue(!text.contains("+1"))
        assertTrue(!text.contains("name"))
    }

    @Test
    fun `stack mapping is the real android-35 constants`() {
        // BluetoothHeadset audio states on ACTION_AUDIO_STATE_CHANGED EXTRA_STATE
        // (= BluetoothProfile.EXTRA_STATE): STATE_AUDIO_DISCONNECTED=10,
        // STATE_AUDIO_CONNECTING=11, STATE_AUDIO_CONNECTED=12.
        assertEquals(HeadsetAudioState.DISCONNECTED, HeadsetAudio.fromHeadsetState(10))
        assertEquals(HeadsetAudioState.CONNECTING, HeadsetAudio.fromHeadsetState(11))
        assertEquals(HeadsetAudioState.CONNECTED, HeadsetAudio.fromHeadsetState(12))
        // BluetoothProfile.STATE_* 0-3 are connection states, never audio states.
        assertEquals(HeadsetAudioState.UNKNOWN, HeadsetAudio.fromHeadsetState(0))
        assertEquals(HeadsetAudioState.UNKNOWN, HeadsetAudio.fromHeadsetState(1))
        assertEquals(HeadsetAudioState.UNKNOWN, HeadsetAudio.fromHeadsetState(2))
        assertEquals(HeadsetAudioState.UNKNOWN, HeadsetAudio.fromHeadsetState(3))
        assertEquals(HeadsetAudioState.UNKNOWN, HeadsetAudio.fromHeadsetState(99))
        assertEquals(HeadsetAudioState.UNKNOWN, HeadsetAudio.fromHeadsetState(-1))
        // AudioManager SCO states on ACTION_SCO_AUDIO_STATE_UPDATED
        // EXTRA_SCO_AUDIO_STATE: SCO_AUDIO_STATE_DISCONNECTED=0, CONNECTED=1,
        // CONNECTING=2, ERROR=-1.
        assertEquals(HeadsetAudioState.DISCONNECTED, HeadsetAudio.fromScoState(0))
        assertEquals(HeadsetAudioState.CONNECTED, HeadsetAudio.fromScoState(1))
        assertEquals(HeadsetAudioState.CONNECTING, HeadsetAudio.fromScoState(2))
        assertEquals(HeadsetAudioState.LOST, HeadsetAudio.fromScoState(-1))
        assertEquals(HeadsetAudioState.UNKNOWN, HeadsetAudio.fromScoState(3))
        assertEquals(HeadsetAudioState.UNKNOWN, HeadsetAudio.fromScoState(99))
    }

    @Test
    fun `sco connected and connecting are pinned end to end not swapped`() {
        val call = tracker()
        // SCO_AUDIO_STATE_CONNECTED=1 must label CONNECTED and CONNECTING=2 must
        // label CONNECTING; the old swap mislabels the timeline and its dup rule.
        val connected = call.onState(HeadsetAudio.fromScoState(1), 100 * ms)!!
        assertEquals(HeadsetAudioState.CONNECTED, connected.state)
        val duplicate = call.onState(HeadsetAudio.fromScoState(1), 200 * ms)!!
        assertTrue(duplicate.duplicate)
        val connecting = call.onState(HeadsetAudio.fromScoState(2), 300 * ms)!!
        assertEquals(HeadsetAudioState.CONNECTING, connecting.state)
        assertFalse(connecting.duplicate)
    }

    @Test
    fun `sco disconnect after connected is one loss stays lost through error`() {
        val call = tracker()
        call.onState(HeadsetAudio.fromScoState(1), 100 * ms)
        val lost = call.onState(HeadsetAudio.fromScoState(0), 200 * ms)!!
        assertEquals(HeadsetAudioState.LOST, lost.state)
        assertEquals(1, lost.lossCount)
        val error = call.onState(HeadsetAudio.fromScoState(-1), 300 * ms)!!
        assertEquals(HeadsetAudioState.LOST, error.state)
        assertEquals(1, error.lossCount)
        val again = call.onState(HeadsetAudio.fromScoState(0), 400 * ms)!!
        assertEquals(HeadsetAudioState.LOST, again.state)
        assertEquals(1, again.lossCount)
    }

    @Test
    fun `sco error after connected is one loss and stays lost`() {
        val call = tracker()
        call.onState(HeadsetAudio.fromScoState(1), 100 * ms)
        val lost = call.onState(HeadsetAudio.fromScoState(-1), 200 * ms)!!
        assertEquals(HeadsetAudioState.LOST, lost.state)
        assertEquals(1, lost.lossCount)
        val again = call.onState(HeadsetAudio.fromScoState(-1), 300 * ms)!!
        assertEquals(HeadsetAudioState.LOST, again.state)
        assertEquals(1, again.lossCount)
        val disconnected = call.onState(HeadsetAudio.fromScoState(0), 400 * ms)!!
        assertEquals(HeadsetAudioState.LOST, disconnected.state)
        assertEquals(1, disconnected.lossCount)
    }

    @Test
    fun `sco error while connecting never connected is not a loss`() {
        val call = tracker()
        call.onState(HeadsetAudio.fromScoState(2), 100 * ms)
        val failed = call.onState(HeadsetAudio.fromScoState(-1), 200 * ms)!!
        assertEquals(HeadsetAudioState.DISCONNECTED, failed.state)
        assertEquals(0, failed.lossCount)
    }

    @Test
    fun `headset audio states pin real values end to end`() {
        val call = tracker()
        val connecting = call.onState(HeadsetAudio.fromHeadsetState(11), 100 * ms)!!
        assertEquals(HeadsetAudioState.CONNECTING, connecting.state)
        val connected = call.onState(HeadsetAudio.fromHeadsetState(12), 200 * ms)!!
        assertEquals(HeadsetAudioState.CONNECTED, connected.state)
        assertFalse(connected.duplicate)
        val gone = call.onState(HeadsetAudio.fromHeadsetState(10), 300 * ms)!!
        assertEquals(HeadsetAudioState.LOST, gone.state)
        assertEquals(1, gone.lossCount)
    }

    private class FakeSource : HeadsetAudioObserver.CallStateSource {
        var signals: List<HeadsetAudioObserver.CallSignal> = emptyList()
        var requestNanos: Long? = null
        override fun snapshot() = signals
        override val routeRequestNanos: Long get() = requestNanos ?: 0L
    }

    private class FakeRegistrar : HeadsetAudioObserver.Registrar {
        var registered = 0
        var unregistered = 0
        override fun register(
            context: Context?,
            receiver: BroadcastReceiver,
            actions: List<String>,
        ): Boolean {
            registered++
            return true
        }

        override fun unregister(context: Context?, receiver: BroadcastReceiver) {
            unregistered++
        }
    }

    private fun signal(
        callId: String,
        phase: CallPhase,
        route: AudioRoute?,
        connectedMs: Long,
    ) = HeadsetAudioObserver.CallSignal(
        callId = callId,
        phase = phase,
        requestedRoute = route,
        actualRoute = route,
        connectedElapsedMs = connectedMs.takeIf { it != 0L },
        active = isHeadsetCallLive(phase),
    )

    @Test
    fun `automatic observer no lab command isolates second call and tears down`() {
        val source = FakeSource()
        val registrar = FakeRegistrar()
        val observer = HeadsetAudioObserver(
            source = source,
            registrar = registrar,
            now = { 0L },
            log = {},
            permissionGranted = { true },
        )
        // First call: active, answered, Bluetooth. The real request stamp is
        // initially unobserved, then becomes 100 ms; the answer is 650 ms.
        source.signals = listOf(signal("c1", CallPhase.ACTIVE, AudioRoute.BLUETOOTH, 650))
        source.requestNanos = null
        observer.tick()
        assertEquals(1, registrar.registered)
        source.requestNanos = 100 * ms
        observer.tick()
        val event = observer.onState(HeadsetAudioState.CONNECTED, 900 * ms)!!
        assertEquals(800.0, event.sinceRequestMs!!, 0.01)
        assertEquals(250.0, event.sinceAnswerMs!!, 0.01)

        // Second call, not Bluetooth-owned: it must not inherit c1 counters.
        source.signals = listOf(
            signal("c1", CallPhase.ACTIVE, AudioRoute.BLUETOOTH, 650),
            signal("c2", CallPhase.ACTIVE, AudioRoute.EARPIECE, 700),
        )
        observer.tick()
        val fedToC1 = observer.onState(HeadsetAudioState.CONNECTED, 950 * ms)!!
        assertEquals(850.0, fedToC1.sinceRequestMs!!, 0.01)
        val c2 = observer.trackerFor("c2")!!
        assertEquals(HeadsetAudioState.UNKNOWN, c2.state)
        assertEquals(0, c2.lossCount)

        // End c1: finalized/removed; c2 remains separate.
        source.signals = listOf(signal("c2", CallPhase.ACTIVE, AudioRoute.EARPIECE, 700))
        observer.tick()
        assertNull(observer.trackerFor("c1"))
        assertEquals(HeadsetAudioState.UNKNOWN, observer.trackerFor("c2")!!.state)

        // No active calls: the single receiver unregisters; stop does not double.
        source.signals = emptyList()
        observer.tick()
        assertEquals(1, registrar.unregistered)
        observer.stop()
        assertEquals(1, registrar.unregistered)
    }

    @Test
    fun `incoming and disconnecting phases remain live`() {
        assertTrue(isHeadsetCallLive(CallPhase.INCOMING))
        assertTrue(isHeadsetCallLive(CallPhase.DISCONNECTING))
        assertFalse(isHeadsetCallLive(CallPhase.ENDED))
    }

    @Test
    fun `incoming ringing stays tracked until call is actually removed`() {
        val source = FakeSource()
        val registrar = FakeRegistrar()
        val events = mutableListOf<String>()
        val observer = HeadsetAudioObserver(
            source = source,
            registrar = registrar,
            now = { 0L },
            log = { events += it },
            permissionGranted = { true },
        )
        source.signals = listOf(signal("ringing", CallPhase.INCOMING, AudioRoute.BLUETOOTH, 0))

        repeat(3) { observer.tick() }

        assertNotNull(observer.trackerFor("ringing"))
        assertTrue(events.none { it.contains("\"event\":\"call_ended\"") })

        source.signals = emptyList()
        observer.tick()
        assertNull(observer.trackerFor("ringing"))
        assertEquals(1, events.count { it.contains("\"event\":\"call_ended\"") })
        observer.tick()
        assertEquals(1, events.count { it.contains("\"event\":\"call_ended\"") })
    }

    @Test
    fun `observer permission missing is unknown not connected`() {
        val source = FakeSource()
        val registrar = FakeRegistrar()
        val observer = HeadsetAudioObserver(
            source = source,
            registrar = registrar,
            now = { 0L },
            log = {},
            permissionGranted = { false },
        )
        source.signals = listOf(signal("c1", CallPhase.ACTIVE, AudioRoute.BLUETOOTH, 650))
        source.requestNanos = 100 * ms
        observer.tick()
        assertNull(observer.onState(HeadsetAudioState.CONNECTED, 900 * ms))
        val c1 = observer.trackerFor("c1")!!
        assertEquals(HeadsetAudioState.UNKNOWN, c1.state)
        assertEquals("PERMISSION", c1.reason)
        assertEquals(0, c1.lossCount)
    }
}