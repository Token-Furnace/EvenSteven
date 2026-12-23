package org.evensteven.phone.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.eventlog.EncryptedStoreKeyManager
import org.evensteven.phone.eventlog.KeyLoad
import org.evensteven.phone.eventlog.StoreKeySpec

/**
 * The user's own side on phones too slow to caption it live (#834): saved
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
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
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
        onQueued = { if (!runner.isRunning) schedule() },
    )

    internal val runner: NearWriteUpRunner by lazy {
        NearWriteUpRunner(
            files = files,
            queue = queue,
            engine = { engine() },
            inCall = ::inAnyCall,
            hot = ::hot,
        )
    }

    /** Ringing counts. The mode also covers mobile calls and calls of other apps. */
    fun inAnyCall(): Boolean = inCall() || audioManager.mode != AudioManager.MODE_NORMAL

    val isWritingUp: Boolean get() = runner.isRunning

    /** Open one only for [org.evensteven.phone.model.NearCaptions.SAVE_FOR_LATER]. Not on the main thread. */
    val store: NearAudioStore get() = files

    /** App start: delete what an app kill left behind and go on with what waits. */
    fun start() {
        callLog.onCallRowsDeleted = { files.sweep() }
        thread(name = "near-audio-sweep") {
            files.sweep()
            val waiting = queue.pending().orEmpty()
            if (waiting.isNotEmpty() && jobs.getPendingJob(JOB_ID) == null) schedule()
        }
    }

    /** The user turned saving off or deleted the saved audio: also ends what is being recorded now. */
    fun deleteAll() {
        thread(name = "near-audio-delete") {
            files.deleteAll()
            queue.pending().orEmpty().filterNot { files.exists(it.audioId) }.forEach { queue.forget(it.callId) }
        }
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

    private var heatCheckedMs = 0L
    private var wasHot = false

    /** Asked for every bit of audio, so the system is asked only every other second. */
    private fun hot(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val now = SystemClock.elapsedRealtime()
        if (heatCheckedMs == 0L || now - heatCheckedMs >= HEAT_CHECK_MS) {
            heatCheckedMs = now
            wasHot = powerManager.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        }
        return wasHot
    }

    internal companion object {
        const val JOB_ID = 834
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

/** Runs [NearWriteUpRunner] in the background; Android starts it again after an app kill or a reboot. */
class NearWriteUpJobService : JobService() {
    private var stop = AtomicBoolean()

    override fun onStartJob(params: JobParameters): Boolean {
        val stopped = AtomicBoolean()
        stop = stopped
        val runner = (application as EvenStevenApp).nearWriteUps.runner
        thread(name = "near-write-up", priority = Thread.MIN_PRIORITY) {
            val finished = runner.run { stopped.get() }
            if (!stopped.get()) jobFinished(params, !finished)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stop.set(true)
        return true
    }
}
