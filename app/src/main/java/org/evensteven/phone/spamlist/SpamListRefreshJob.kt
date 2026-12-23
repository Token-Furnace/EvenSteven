package org.evensteven.phone.spamlist

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.evensteven.phone.EvenStevenApp

/** Asks each publisher once a day whether the user's lists changed. */
class SpamListRefreshJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "spam-list-refresh") {
            // Android may have started the app for this job, before the copies were read.
            EvenStevenApp.instance.spamLists.load()
            EvenStevenApp.instance.spamLists.refreshAll()
            jobFinished(params, false)
        }
        return true
    }

    /** The running download finishes or fails by itself and never damages the kept copy. */
    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        private const val JOB_ID = 958

        /** Runs only while there is a list; without one the app contacts nobody. */
        fun schedule(context: Context, hasLists: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (!hasLists) return scheduler.cancel(JOB_ID)
            if (scheduler.getPendingJob(JOB_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, SpamListRefreshJob::class.java))
                    .setPeriodic(TimeUnit.DAYS.toMillis(1))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setRequiresBatteryNotLow(true)
                    .setPersisted(true)
                    .build()
            )
        }
    }
}
