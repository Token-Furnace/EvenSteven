package org.evensteven.phone.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Once a day, drops SIM numbers the user dialled more than seven days ago from
 * the private `dialled_sim_numbers` preferences. Numbers dialled recently stay
 * so call screening can let them call back; nothing is sent anywhere.
 *
 * Mirrors [org.evensteven.phone.spamlist.SpamListRefreshJob]: a distinct,
 * persisted, daily job that runs with the app closed and survives reboot.
 */
class DialledSimNumbersTidyJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "dialled-sim-tidy") {
            DialledSimNumbers.tidy(applicationContext)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        internal const val JOB_ID = 1798
        internal val JOB_INTERVAL_MS: Long = TimeUnit.DAYS.toMillis(1)

        /** Schedules the daily tidy once; an existing pending job is left alone. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, DialledSimNumbersTidyJob::class.java))
                    .setPeriodic(JOB_INTERVAL_MS)
                    .setPersisted(true)
                    .build()
            )
        }
    }
}
