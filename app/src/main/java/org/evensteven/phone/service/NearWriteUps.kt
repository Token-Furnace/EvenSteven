package org.evensteven.phone.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.eventlog.EncryptedStoreKeyManager
import org.evensteven.phone.eventlog.KeyLoad
import org.evensteven.phone.eventlog.StoreKeySpec
import org.evensteven.phone.model.WriteUpWait

/**
 * The saved side on phones too slow to caption both sides live (#834): saved
 * encrypted during the call, written up afterwards by [NearWriteUpJobService].
 * The state per call is [UnifiedCallLogRepository.nearWriteUps].
 */
class NearWriteUps(
    context: Context,
    private val callLog: UnifiedCallLogRepository,
    private val inCall: () -> Boolean,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val heat = PhoneHeat(appContext)
    private val jobs = appContext.getSystemService(JobScheduler::class.java)
    private val queue = callLog.nearWriteUpQueue

    // Never backed up; Android deletes it and the Keystore key on uninstall.
    private val dir = File(appContext.noBackupFilesDir, "nearaudio")

    /** Set by the build that has a caption model. Without one every attempt fails and the audio is given up. */
    @Volatile
    var engine: () -> NearWriteUpEngine? = { null }

    private val files = NearAudioFiles(
        dir = dir,
        key = KeystoreNearAudioKey(appContext, dir),
        queue = queue,
        onQueued = {
            if (!runner.isRunning) schedule()
            scheduleExpiryIfNone()
        },
    )

    internal val runner: NearWriteUpRunner by lazy {
        NearWriteUpRunner(
            files = files,
            queue = queue,
            engine = { engine() },
            inCall = ::inAnyCall,
            hot = ::hot,
            batteryLow = ::batteryLow,
        )
    }

    /** Ringing counts. The mode also covers mobile calls and calls of other apps. */
    fun inAnyCall(): Boolean = inCall() || audioManager.mode != AudioManager.MODE_NORMAL

    /**
     * Why a pending write-up is waiting (#834): in a call first, then too
     * hot, then battery low - the order the runner checks them in. Cheap:
     * the heat and battery readings are cached for a few seconds.
     */
    fun waitReason(): WriteUpWait = waitReason(inAnyCall(), hot(), batteryLow())

    val isWritingUp: Boolean get() = runner.isRunning

    /** Open one only for [org.evensteven.phone.model.SideCaptions.SAVE_FOR_LATER]. Not on the main thread. */
    val store: NearAudioStore get() = files

    /** App start: delete what an app kill left behind, expire what is too old, and go on with what waits. */
    fun start() {
        callLog.onCallRowsDeleted = { files.sweep() }
        thread(name = "near-audio-sweep") {
            files.sweep()
            // Even when no write-up job runs (hot, low, in a call): old audio goes now.
            runner.expireOld()
            val waiting = queue.pending().orEmpty()
            if (waiting.isNotEmpty() && jobs.getPendingJob(JOB_ID) == null) schedule()
            if (waiting.isNotEmpty()) scheduleExpiryIfNone()
        }
    }

    /** The user turned saving off or deleted the saved audio: also ends what is being recorded now. */
    fun deleteAll() {
        thread(name = "near-audio-delete") {
            files.deleteAll()
            queue.pending().orEmpty().filterNot { files.exists(it.audioId) }.forEach { queue.forget(it.callId) }
        }
    }

    /** Deletes the saved audio of one call and ends its write-up. Off the main thread. */
    fun cancel(callId: Long) {
        thread(name = "near-audio-cancel") { runner.cancel(callId) }
    }

    private fun schedule() {
        val job = JobInfo.Builder(JOB_ID, ComponentName(appContext, NearWriteUpJobService::class.java))
            .setMinimumLatency(START_DELAY_MS)
            .setBackoffCriteria(RETRY_MS, JobInfo.BACKOFF_POLICY_LINEAR)
            .setRequiresBatteryNotLow(true)
            .setPersisted(true)
            .build()
        // Refused (too many jobs): the next app start asks again.
        runCatching { jobs.schedule(job) }
    }

    /** Schedules the expiry job when none is pending and audio is waiting. Not on the main thread. */
    internal fun scheduleExpiryIfNone() {
        if (runCatching { jobs.getPendingJob(EXPIRY_JOB_ID) }.getOrNull() != null) return
        scheduleExpiry()
    }

    /**
     * The expiry job (#834): no battery or coolness constraint, due when the
     * oldest waiting audio turns too old. Reschedule while entries remain.
     */
    internal fun scheduleExpiry() {
        val pending = queue.pending()
        if (pending?.isEmpty() == true) return
        // History not readable right now: audio may still wait, so ask again soon.
        val latency = pending?.minOf { it.createdMs }
            ?.let { NearWriteUpRunner.expiryLatencyMs(it, System.currentTimeMillis()) } ?: RETRY_MS
        val job = JobInfo.Builder(EXPIRY_JOB_ID, ComponentName(appContext, NearWriteUpJobService::class.java))
            .setMinimumLatency(latency)
            .setBackoffCriteria(RETRY_MS, JobInfo.BACKOFF_POLICY_LINEAR)
            .setPersisted(true)
            .build()
        runCatching { jobs.schedule(job) }
    }

    /** Expiry job entry point: expire, then ask again while anything still waits. */
    internal fun expireAndReschedule() {
        runner.expireOld()
        scheduleExpiry()
    }

    private var heatCheckedMs = 0L
    private var wasHot = false

    /** Asked for every bit of audio, so the system is asked only every other second. */
    private fun hot(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (heatCheckedMs == 0L || now - heatCheckedMs >= HEAT_CHECK_MS) {
            heatCheckedMs = now
            wasHot = heat.hot()
        }
        return wasHot
    }

    private var batteryCheckedMs = 0L
    private var wasBatteryLow = false

    /** Cached like [hot]: asked for every bit of audio and by waiting screens. */
    private fun batteryLow(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (batteryCheckedMs == 0L || now - batteryCheckedMs >= HEAT_CHECK_MS) {
            batteryCheckedMs = now
            wasBatteryLow = heat.batteryLow()
        }
        return wasBatteryLow
    }

    internal companion object {
        /** [waitReason] as a pure order: in a call, then hot, then battery low. */
        fun waitReason(inCall: Boolean, hot: Boolean, batteryLow: Boolean): WriteUpWait = when {
            inCall -> WriteUpWait.IN_CALL
            hot -> WriteUpWait.HOT
            batteryLow -> WriteUpWait.BATTERY_LOW
            else -> WriteUpWait.NONE
        }

        const val JOB_ID = 834
        const val EXPIRY_JOB_ID = 835
        const val START_DELAY_MS = 5_000L
        const val RETRY_MS = 60_000L
        const val HEAT_CHECK_MS = 2_000L
    }
}

/** The store key of the saved audio: its own Keystore alias, same mechanism as the call history. */
internal class KeystoreNearAudioKey(context: Context, private val dir: File) : NearAudioKey {
    private val appContext = context.applicationContext

    @Synchronized
    override fun load(mayReplace: Boolean): ByteArray? = try {
        val keys = EncryptedStoreKeyManager(
            appContext,
            StoreKeySpec(
                alias = "evensteven_nearaudio_key_v1",
                prefsName = "nearaudio_key_store",
                wrappedKeyPref = "wrapped_key_v1",
                databaseFile = dir,
            ),
        )
        when (val load = keys.load()) {
            is KeyLoad.Ready -> load.passphrase
            is KeyLoad.Quarantined -> if (mayReplace) keys.reset() else null
        }
    } catch (_: Exception) {
        null
    }
}

/**
 * Runs [NearWriteUpRunner] in the background; Android starts it again after
 * an app kill or a reboot. The same service also serves the expiry job
 * ([NearWriteUps.EXPIRY_JOB_ID]), which needs neither battery nor coolness.
 */
class NearWriteUpJobService : JobService() {
    private var stop = AtomicBoolean()

    override fun onStartJob(params: JobParameters): Boolean {
        val stopped = AtomicBoolean()
        stop = stopped
        val nearWriteUps = (application as EvenStevenApp).nearWriteUps
        if (params.jobId == NearWriteUps.EXPIRY_JOB_ID) {
            thread(name = "near-expiry", priority = Thread.MIN_PRIORITY) {
                nearWriteUps.expireAndReschedule()
                if (!stopped.get()) jobFinished(params, false)
            }
            return true
        }
        val runner = nearWriteUps.runner
        thread(name = "near-write-up", priority = Thread.MIN_PRIORITY) {
            val finished = runner.run { stopped.get() }
            if (!stopped.get()) jobFinished(params, !finished)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stop.set(true)
        // The expiry job asks again by itself; the write-up job retries.
        return params.jobId != NearWriteUps.EXPIRY_JOB_ID
    }
}
