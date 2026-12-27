package org.evensteven.phone.sip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.linphone.core.Call
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Deterministic replay of the #1385 settle bound at the exact pre-repair head. */
class SettleTimingReplayTest {
    private val engine by lazy {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, LinphoneEngine::class.java) as LinphoneEngine
    }

    private fun call(stateAt: (Long) -> Call.State?): Call = Proxy.newProxyInstance(
        Call::class.java.classLoader,
        arrayOf(Call::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getState" -> stateAt(now.get())
            "toString" -> "SettleTimingReplayCall"
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        }
    } as Call

    private val now = AtomicLong()
    private val readCount = AtomicInteger()

    private fun runSettle(call: Call, onSleep: (Long) -> Unit = { tick -> now.addAndGet(tick) }): Boolean = engine.settleStreamsRunning(
        call,
        elapsedRealtime = { now.get() },
        sleep = onSleep, // explicit deterministic monotonic tick; no wall sleep
    )

    private fun expectLateSettleFails(thresholdMs: Long) {
        now.set(0)
        readCount.set(0)
        val observed = runSettle(call { t ->
            readCount.incrementAndGet()
            if (t >= thresholdMs) Call.State.StreamsRunning else Call.State.Updating
        }) { tick -> now.set(minOf(now.get() + tick, thresholdMs)) }
        println("SettleTimingReplayTest thresholdMs=$thresholdMs result=$observed elapsedMs=${now.get()} state=${if (now.get() < thresholdMs) "Updating" else "StreamsRunning"}")
        assertTrue(
            "post-re-INVITE call should settle at $thresholdMs ms; observed=$observed, " +
                "elapsed=${now.get()} ms, state=${if (now.get() < thresholdMs) "Updating" else "StreamsRunning"}",
            observed,
        )
        assertEquals("settle must report the exact transition epoch", thresholdMs, now.get())
    }

    @Test fun measured3108msReinviteSettleCompletesWithinRepairedBound() = expectLateSettleFails(3_108)
    @Test fun measured3090msReinviteSettleCompletesWithinRepairedBound() = expectLateSettleFails(3_090)
    @Test fun measured3106msReinviteSettleCompletesWithinRepairedBound() = expectLateSettleFails(3_106)

    @Test fun alreadyStreamsRunningExitsImmediately() {
        now.set(0)
        readCount.set(0)
        assertTrue(runSettle(call { readCount.incrementAndGet(); Call.State.StreamsRunning }))
        assertEquals(1, readCount.get())
        assertEquals(0L, now.get())
    }

    @Test fun terminalCancelAndMissingStateFailClosed() {
        now.set(0)
        assertFalse(runSettle(call { Call.State.End }))
        assertFalse(runSettle(call { Call.State.Released }))
        assertFalse(runSettle(call { null }))
    }

    @Test fun neverSettledFailsClosedAtBound() {
        now.set(0)
        assertFalse(runSettle(call { Call.State.Updating }))
        assertEquals(5_000L, now.get())
    }

    @Test fun oversleepLateStreamsRunningFailsClosedAtBound() {
        // Wake jitter oversleeps the last poll past the bound: the clock jumps
        // 4975 -> 5100 and the call reports StreamsRunning only at 5100, after
        // the 5 s deadline. State success must NOT return true past the bound;
        // fail closed false exactly at the boundary behaviour.
        now.set(0)
        val overslept = runSettle(
            call { t -> if (t >= 5_100L) Call.State.StreamsRunning else Call.State.Updating },
        ) { tick ->
            val next = now.get() + tick
            now.set(if (next >= 4_975L && now.get() < 4_975L) 5_100L else next)
        }
        assertFalse("late StreamsRunning past the bound must fail closed", overslept)
        assertEquals(5_100L, now.get())
    }
}
