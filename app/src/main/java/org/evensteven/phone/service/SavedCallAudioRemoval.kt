package org.evensteven.phone.service

import android.app.job.JobScheduler
import android.content.Context
import java.io.File
import java.security.KeyStore
import kotlin.concurrent.thread
import org.evensteven.phone.data.UnifiedCallLogRepository

/**
 * #1280: saved call audio goes away completely. EvenSteven no longer records
 * the user's own side of a call for a later write-up; audio an older version
 * saved is deleted when this version first starts.
 *
 * Started from [org.evensteven.phone.EvenStevenApp] at every app start, on its
 * own thread: it never blocks the start and never throws into it. It asks
 * nothing about battery, heat or a running call.
 *
 * The steps run in order and each one is independent: a failure in one never
 * stops the others, and what is left is tried again at the next start. When
 * nothing is left it costs almost nothing and loads no key - this code never
 * creates or replaces the old key.
 */
class SavedCallAudioRemoval private constructor() {

    companion object {
        /** #834: the old write-up job; cancelled, never scheduled again. */
        private const val OLD_JOB_ID = 834

        /** #834: the Keystore alias of the saved audio's store key. */
        private const val OLD_KEY_ALIAS = "evensteven_nearaudio_key_v1"

        /** #834: the preferences file holding the wrapped store key. */
        private const val OLD_KEY_PREFS = "nearaudio_key_store"

        /** #834: the folder of the saved audio files, under [noBackupFilesDir]. */
        private const val OLD_AUDIO_DIR = "nearaudio"

        /** Starts the removal on its own thread; returns at once. Never throws. */
        fun start(context: Context, callLog: UnifiedCallLogRepository) {
            thread(name = "saved-call-audio-removal", isDaemon = true) {
                runCatching { remove(context.applicationContext, callLog) }
            }
        }

        private fun remove(context: Context, callLog: UnifiedCallLogRepository) {
            cancelOldJob(context)
            deleteSavedAudio(context)
            giveUpWaitingCalls(callLog)
            deleteOldKey(context)
        }

        private fun cancelOldJob(context: Context) {
            runCatching {
                val jobs = context.getSystemService(JobScheduler::class.java) ?: return@runCatching
                jobs.cancel(OLD_JOB_ID)
            }
        }

        private fun deleteSavedAudio(context: Context) {
            runCatching {
                File(context.noBackupFilesDir, OLD_AUDIO_DIR).deleteRecursively()
            }
        }

        private fun giveUpWaitingCalls(callLog: UnifiedCallLogRepository) {
            val entries = runCatching { callLog.nearWriteUpQueue.pending() }.getOrNull() ?: return
            entries.forEach { entry ->
                runCatching { callLog.nearWriteUpQueue.giveUp(entry.callId) }
            }
        }

        private fun deleteOldKey(context: Context) {
            runCatching {
                val keystore = KeyStore.getInstance("AndroidKeyStore")
                keystore.load(null)
                keystore.deleteEntry(OLD_KEY_ALIAS)
            }
            runCatching {
                val dir = File(context.applicationInfo.dataDir, "shared_prefs")
                val files = dir.listFiles()?.filter { it.name.startsWith(OLD_KEY_PREFS) }.orEmpty()
                files.forEach { it.delete() }
            }
        }
    }
}
