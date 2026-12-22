package org.evensteven.phone.service.mlkit

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.evensteven.phone.sip.CaptionKey
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.PcmTapDirection
import org.evensteven.phone.sip.TranscriptionBackendId
import org.evensteven.phone.sip.TranscriptionListener
import org.evensteven.phone.sip.UnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.sin

/**
 * #834: real ML Kit runs on a device/emulator that has Speech Services by
 * Google. Never fails for a missing runtime: every case records the verbatim
 * `checkStatus` and self-skips (UNVERIFIED) when the environment cannot prove
 * the claim (DESIGN-D 5 - no radio changes, offline proof only on an isolated
 * target).
 */
@RunWith(AndroidJUnit4::class)
class MlKitSpeechServicesTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class RecordingSink : CaptionSink {
        val gaps = CopyOnWriteArrayList<String>()
        override fun onPartial(key: CaptionKey, text: String) = Unit
        override fun onFinal(key: CaptionKey, text: String) = Unit
        override fun onGap(key: CaptionKey, category: String) {
            gaps += category
        }
    }

    private class RecordingListener : TranscriptionListener {
        val unavailable = CopyOnWriteArrayList<UnavailableReason>()
        override fun onPartial(
            backend: TranscriptionBackendId,
            direction: PcmTapDirection,
            text: String,
        ) = Unit
        override fun onFinal(
            backend: TranscriptionBackendId,
            direction: PcmTapDirection,
            text: String,
        ) = Unit
        override fun onUnavailable(reason: UnavailableReason) {
            unavailable += reason
        }
    }

    private fun statusOf(mode: MlKitMode): MlKitFeatureStatus =
        MlKitStatusProbe(mode).checkBlocking()

    private fun core(
        mode: MlKitMode,
        status: MlKitFeatureStatus,
        sink: RecordingSink = RecordingSink(),
        listener: RecordingListener = RecordingListener(),
    ): MlKitTranscriberCore = MlKitTranscriberCore(
        mode = mode,
        sink = sink,
        listener = listener,
        generation = { 1L },
        pipeFactory = PfdLegPipeFactory,
        sessionFactory = MlKitRecognitionSessionFactory(
            mode,
            Locale.US,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ),
        statusCheck = { status },
        onMainThread = { false },
        flushTimeoutMs = 1_000,
    )

    @Test
    fun modeStatusIsRecordedAndAvailabilityDegradesHonestly() {
        for (mode in MlKitMode.entries) {
            val status = statusOf(mode)
            Log.i(
                TAG,
                "mode=${mode.label} checkStatus=$status requested=${mode.label} actual=unknown " +
                    "speechServices=${MlKitDeviceInfo(context).speechServicesVersion()} " +
                    "aicore=${MlKitDeviceInfo(context).aicoreVersion()}",
            )
            val listener = RecordingListener()
            val transcriber = core(mode, status, listener = listener)
            transcriber.start()
            try {
                val writer = transcriber.legWriter("instrumented", PcmTapDirection.NEAR)
                if (status == MlKitFeatureStatus.AVAILABLE) {
                    assertNotNull("AVAILABLE must yield a leg writer", writer)
                    writer!!.write(ShortArray(16_000), 0, 16_000)
                    writer.closeForCallEnd()
                } else {
                    assertNull("checkStatus=$status must not yield a leg writer", writer)
                    assertEquals(1, listener.unavailable.size)
                }
            } finally {
                transcriber.stop()
            }
        }
    }

    @Test
    fun twoRealSessionsSmokeWhenAvailable() {
        val status = statusOf(MlKitMode.BASIC)
        assumeTrue("Speech Services absent (checkStatus=$status): UNVERIFIED", status == MlKitFeatureStatus.AVAILABLE)
        val transcriber = core(MlKitMode.BASIC, status)
        transcriber.start()
        try {
            val near = transcriber.legWriter("instrumented", PcmTapDirection.NEAR)
            val far = transcriber.legWriter("instrumented", PcmTapDirection.FAR)
            assertNotNull(near)
            assertNotNull(far)
            near!!.write(ShortArray(16_000), 0, 16_000)
            far!!.write(ShortArray(16_000), 0, 16_000)
            near.closeForCallEnd()
            far.closeForCallEnd()
        } finally {
            transcriber.stop()
        }
    }

    /**
     * Offline proof (DESIGN-D 5 Stage 2): only on a target we may isolate.
     * Skips with a recorded reason when there is no Speech Services or the
     * network is on (no radio changes are ever made from here).
     */
    @Test
    fun offlineSyntheticPcmRunSelfSkipsWithoutIsolation() {
        val status = statusOf(MlKitMode.BASIC)
        assumeTrue("Speech Services absent (checkStatus=$status): UNVERIFIED", status == MlKitFeatureStatus.AVAILABLE)
        assumeTrue("network is ON: offline proof needs an isolated target (DESIGN-D 5)", !networkConnected())

        val sink = RecordingSink()
        val listener = RecordingListener()
        val transcriber = core(MlKitMode.BASIC, status, sink, listener)
        transcriber.start()
        try {
            val writer = transcriber.legWriter("instrumented", PcmTapDirection.NEAR)
            assertNotNull(writer)
            // 2 s of a synthetic 440 Hz tone at 16 kHz: proves the offline path
            // runs end-to-end without network errors. It is NOT speech, so no
            // transcript text is asserted (UNVERIFIED for recognition quality).
            writer!!.write(tone(frequencyHz = 440.0, durationMs = 2_000), 0, 32_000)
            writer.closeForCallEnd()
            assertTrue(
                "offline run reported unavailability: ${listener.unavailable}",
                listener.unavailable.isEmpty(),
            )
            assertTrue(
                "no network-flavoured error expected offline: ${sink.gaps}",
                sink.gaps.none { it.contains("Unable to resolve host") || it.contains("UNAVAILABLE") },
            )
        } finally {
            transcriber.stop()
        }
    }

    private fun networkConnected(): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return manager.activeNetwork != null
    }

    private fun tone(frequencyHz: Double, durationMs: Int): ShortArray {
        val samples = durationMs * 16
        return ShortArray(samples) { i ->
            (sin(2 * PI * frequencyHz * i / 16_000.0) * 8_000).toInt().toShort()
        }
    }

    private companion object {
        const val TAG = "MlKitAsrTest"
    }
}
