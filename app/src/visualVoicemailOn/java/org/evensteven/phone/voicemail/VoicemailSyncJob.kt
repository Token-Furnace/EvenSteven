package org.evensteven.phone.voicemail

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/** Asks the mailbox for new messages now and then, for phones whose carrier texts go elsewhere. */
class VoicemailSyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        VisualVoicemail.get(this).refresh { jobFinished(params, false) }
        return true
    }

    override fun onStopJob(params: JobParameters) = false

    companion object {
        private const val ID = 0x766d
        private const val PERIOD_MS = 30 * 60 * 1000L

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
