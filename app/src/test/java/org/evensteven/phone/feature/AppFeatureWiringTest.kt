package org.evensteven.phone.feature

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.feature.AvailabilityDetail
import org.evensteven.feature.FeatureAttempt
import org.evensteven.feature.FeatureEvent
import org.evensteven.feature.FeatureFailure
import org.evensteven.feature.OptionalFeature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Issue #13 app adapters: bundled probe truth, fail-closed stubs, serial executor. */
class AppFeatureWiringTest {

    @Test
    fun bundledAvailabilityMatchesBuildFlags() {
        val standard = BundledFeatureAvailabilitySource(
            fdroidWithoutAmr = false
        )
        val amr = standard.snapshot(OptionalFeature.AMR_CODEC)
        assertTrue(amr.artifactPresent)
        assertTrue(amr.artifactVerified)
        assertEquals(AvailabilityDetail.OK, amr.detail)
        // SMS proof modules link in every build: always bundled, no flavour switch.
        val sms = standard.snapshot(OptionalFeature.SMS_ROLE_PROOF)
        assertTrue(sms.artifactPresent)
        assertTrue(sms.artifactVerified)
        assertEquals(AvailabilityDetail.OK, sms.detail)

        val fdroid = BundledFeatureAvailabilitySource(
            fdroidWithoutAmr = true
        )
        assertEquals(
            AvailabilityDetail.NOT_BUNDLED,
            fdroid.snapshot(OptionalFeature.AMR_CODEC).detail
        )
        val smsFdroid = fdroid.snapshot(OptionalFeature.SMS_ROLE_PROOF)
        assertTrue(smsFdroid.artifactPresent)
        assertTrue(smsFdroid.artifactVerified)
    }

    @Test
    fun installerAlwaysFailsClosedWithoutDownloading() {
        val attempt = FeatureAttempt(OptionalFeature.AMR_CODEC, attemptEpoch = 3L)
        val events = mutableListOf<FeatureEvent>()
        BundledFeatureInstaller().install(attempt) { events += it }
        assertEquals(
            listOf(FeatureEvent.InstallErr(attempt, FeatureFailure.INSTALL_FAILED)),
            events
        )
    }

    @Test
    fun starterSucceedsOnlyForBundledFeatures() {
        val starter = BundledFeatureStarter(setOf(OptionalFeature.AMR_CODEC))
        val events = mutableListOf<FeatureEvent>()

        val bundledAttempt = FeatureAttempt(OptionalFeature.AMR_CODEC, attemptEpoch = 1L)
        starter.start(bundledAttempt) { events += it }
        assertEquals(listOf(FeatureEvent.StartOk(bundledAttempt)), events)

        events.clear()
        val absentAttempt = FeatureAttempt(OptionalFeature.SMS_ROLE_PROOF, attemptEpoch = 1L)
        starter.start(absentAttempt) { events += it }
        assertEquals(
            listOf(FeatureEvent.StartErr(absentAttempt, FeatureFailure.START_FAILED)),
            events
        )
    }

    @Test
    fun serialExecutorRunsInlineWhenReentrantAndReturnsValues() {
        val executor = SingleThreadSerialExecutor()
        val result = executor.call {
            val inner = executor.call { 40 + 2 }
            inner + 1
        }
        assertEquals(43, result)
    }

    @Test
    fun serialExecutorSerializesConcurrentCallers() {
        val executor = SingleThreadSerialExecutor()
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val failures = ConcurrentLinkedQueue<Throwable>()
        val threads = (1..8).map {
            Thread {
                repeat(25) {
                    try {
                        executor.call {
                            val now = inFlight.incrementAndGet()
                            maxInFlight.updateAndGet { prev -> maxOf(prev, now) }
                            Thread.sleep(1)
                            inFlight.decrementAndGet()
                        }
                    } catch (t: Throwable) {
                        failures += t
                    }
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue("executor failures: $failures", failures.isEmpty())
        assertEquals(1, maxInFlight.get())
    }

    @Test
    fun serialExecutorPropagatesTaskFailureAsRuntimeException() {
        val executor = SingleThreadSerialExecutor()
        try {
            executor.call<Unit> { throw IllegalStateException("boom") }
            fail("expected RuntimeException")
        } catch (expected: RuntimeException) {
            assertTrue(expected.cause is IllegalStateException)
        }
    }
}
