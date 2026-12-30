package org.evensteven.phone.telecom

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.evensteven.phone.data.callerLabelKey
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.UnifiedCallInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** #37: a label reaches the call notice while the contacts provider hangs, and never revives an ended call. */
class CallPeersFollowTest {
    private val number = "+15555550123"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val active = MutableStateFlow<UnifiedCallInfo?>(null)
    private val secondary = MutableStateFlow<UnifiedCallInfo?>(null)
    private val refreshes = AtomicInteger()
    private val lookupStarted = CountDownLatch(1)
    private val lookupMayEnd = CountDownLatch(1)
    private val lookupEnded = CountDownLatch(1)

    @After
    fun stop() {
        lookupMayEnd.countDown()
        scope.cancel()
        PersonalLabels.publish(emptyMap())
    }

    private fun ringing() = UnifiedCallInfo(
        callId = "call-1",
        transportType = CallTransportType.SIP,
        lineId = null,
        lineLabel = "Line",
        remoteNumber = number,
        remoteName = "",
        isIncoming = true,
        phase = CallPhase.INCOMING,
    )

    /** Starts a ringing call whose contact lookup hangs, like a slow provider: it ignores cancellation. */
    private fun ringWithLookupHeldOpen() {
        PersonalLabels.publish(emptyMap())
        active.value = ringing()
        CallPeers.follow(scope, active, secondary, nameFor = {
            lookupStarted.countDown()
            while (true) {
                try {
                    lookupMayEnd.await()
                    break
                } catch (_: InterruptedException) {
                }
            }
            lookupEnded.countDown()
            "Test Contact"
        }) { refreshes.incrementAndGet() }
        assertTrue(lookupStarted.await(5, TimeUnit.SECONDS))
    }

    private fun label(text: String) = PersonalLabels.publish(mapOf(callerLabelKey(number) to text))

    private fun awaitRefreshes(count: Int) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (refreshes.get() < count && System.nanoTime() < end) Thread.sleep(5)
        settle()
        assertEquals(count, refreshes.get())
    }

    /** Time for a wrong extra refresh to show itself. */
    private fun settle() = Thread.sleep(200)

    @Test
    fun labelRefreshesOnceWhileTheLookupIsStillOpen() {
        ringWithLookupHeldOpen()
        assertEquals(0, refreshes.get())
        label("Spam")
        awaitRefreshes(1)
        assertEquals("the lookup must still be open", 1L, lookupEnded.count)
        lookupMayEnd.countDown()
        awaitRefreshes(2)
    }

    @Test
    fun removedCallIsNotRefreshedByALateLookupOrALabel() = assertStaysAway(null)

    @Test
    fun endedCallIsNotRefreshedByALateLookupOrALabel() = assertStaysAway(ringing().copy(phase = CallPhase.ENDED))

    private fun assertStaysAway(ended: UnifiedCallInfo?) {
        ringWithLookupHeldOpen()
        label("Spam")
        awaitRefreshes(1)
        active.value = ended
        settle()
        lookupMayEnd.countDown()
        assertTrue(lookupEnded.await(5, TimeUnit.SECONDS))
        label("Other")
        settle()
        assertEquals(1, refreshes.get())
    }
}
