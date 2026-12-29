package org.evensteven.phone.voicemail

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle

/**
 * Asks the mailbox for new messages now and then, for phones whose carrier texts go elsewhere, and
 * soon again after a check that did not get through.
 */
class VoicemailSyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val voicemail = VisualVoicemail.get(this)
        if (params.jobId == RETRY_ID) voicemail.failedChecks = params.extras.getInt(FAILED_CHECKS)
        voicemail.refresh { jobFinished(params, false) }
        return true
    }

    override fun onStopJob(params: JobParameters) = false

    companion object {
        private const val ID = 0x766d
        private const val PERIOD_MS = 30 * 60 * 1000L
        private const val RETRY_ID = 0x766e
        private const val FAILED_CHECKS = "failedChecks"
        private val RETRY_AFTER_S = longArrayOf(30, 2 * 60, 10 * 60, 30 * 60, 2 * 60 * 60)

        /** The pause grows with every failure in a row, so a server that is down for a day costs little. */
        internal fun retryDelayMs(failedChecks: Int): Long =
            RETRY_AFTER_S[(failedChecks - 1).coerceIn(RETRY_AFTER_S.indices)] * 1000

        /** One more check after the pause, and not before the phone has a network. Survives the end of the app. */
        fun retry(context: Context, failedChecks: Int) {
            context.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(RETRY_ID, ComponentName(context, VoicemailSyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(retryDelayMs(failedChecks))
                    .setExtras(PersistableBundle().apply { putInt(FAILED_CHECKS, failedChecks) })
                    .build(),
            )
        }

        fun cancelRetry(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(RETRY_ID)

        /** Leaves a waiting job alone, so starting the app often does not push the next check back. */
        fun schedule(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            if (jobs.getPendingJob(ID) != null) return
            jobs.schedule(
                JobInfo.Builder(ID, ComponentName(context, VoicemailSyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true)
                    .build(),
            )
        }

        fun cancel(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(ID)
    }
}
