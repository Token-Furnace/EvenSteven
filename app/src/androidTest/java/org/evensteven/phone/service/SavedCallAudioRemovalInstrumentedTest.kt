package org.evensteven.phone.service

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import javax.crypto.KeyGenerator
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.NearWriteUp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** #1280 on a device: old saved audio, key and waiting entries are gone after the first start. */
@RunWith(AndroidJUnit4::class)
class SavedCallAudioRemovalInstrumentedTest {

    private val app =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as EvenStevenApp
    private val log = app.callLogRepository
    private val name = "saved-audio-${System.nanoTime()}"
    private val audioDir = File(app.noBackupFilesDir, "nearaudio")
    private val prefsFile = File(File(app.applicationInfo.dataDir, "shared_prefs"), "nearaudio_key_store.xml")
    private val alias = "evensteven_nearaudio_key_v1"

    @After
    fun tearDown() {
        log.deleteCallRecords(log.callLogs.value.filter { it.remoteName == name })
        File(audioDir, "locked").setWritable(true)
        audioDir.deleteRecursively()
        prefsFile.delete()
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
    }

    private fun waitFor(what: String, seconds: Int = 30, condition: () -> Boolean) {
        repeat(seconds * 10) {
            if (condition()) return
            Thread.sleep(100)
        }
        throw AssertionError("timed out: $what")
    }

    private fun keystoreHasAlias(): Boolean = runCatching {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getEntry(alias, null) != null
    }.getOrDefault(true)

    private fun seedOldData(): Long {
        audioDir.mkdirs()
        File(audioDir, "old-call.bin").writeBytes(ByteArray(64))
        prefsFile.parentFile.mkdirs()
        prefsFile.writeText("wrapped_key_v1=AA")
        if (!keystoreHasAlias()) {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generator.generateKey()
        }
        log.addSipCallRecord(
            remoteNumber = "+15550100",
            remoteName = name,
            accountId = "a",
            accountLabel = "A",
            direction = CallDirection.INCOMING,
            timestampMs = System.currentTimeMillis(),
            durationSec = 3,
            transcriptFuture = CompletableFuture.completedFuture(ClosedTranscript()),
        )
        waitFor("call row") { log.callLogs.value.any { it.remoteName == name } }
        val id = log.callLogs.value.first { it.remoteName == name }.localDbId!!
        log.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO near_write_up (call_id, state, audio_id, created_ms) VALUES (?, 'PENDING', 'old-call', ?)",
            arrayOf(id, System.currentTimeMillis()),
        )
        assertTrue("waiting entry", log.nearWriteUpQueue.pending().orEmpty().any { it.callId == id })
        return id
    }

    @Test
    fun oldAudioKeyAndWaitingEntriesAreGoneAfterTheFirstStart() {
        val id = seedOldData()
        val scheduled = runCatching {
            val jobs = app.getSystemService(android.app.job.JobScheduler::class.java)!!
            val info = android.app.job.JobInfo.Builder(
                834,
                android.content.ComponentName(app, EvenStevenApp::class.java),
            ).setMinimumLatency(60_000L).build()
            jobs.schedule(info)
        }.getOrDefault(-1)
        SavedCallAudioRemoval.start(app, log)
        waitFor("audio folder") { !audioDir.exists() }
        waitFor("preferences file") { !prefsFile.exists() }
        waitFor("keystore alias") { !keystoreHasAlias() }
        waitFor("given up") { log.nearWriteUps.value[id] == NearWriteUp.FAILED }
        assertEquals(NearWriteUp.FAILED, log.transcriptForCall(id)?.meta?.nearWriteUp)
        assertNull("no call is still being written up", log.nearWriteUps.value.values.firstOrNull { it == NearWriteUp.PENDING })
        if (scheduled > 0) assertNull("old job cancelled", app.getSystemService(android.app.job.JobScheduler::class.java)?.getPendingJob(834))
    }

    @Test
    fun aStepThatCannotFinishLeavesTheOthersDoneAndIsTriedAgainAtTheNextStart() {
        val id = seedOldData()
        val locked = File(audioDir, "locked")
        locked.mkdirs()
        // Not deletable while its folder is read-only.
        File(locked, "part.bin").writeBytes(ByteArray(8))
        locked.setReadOnly()
        SavedCallAudioRemoval.start(app, log)
        Thread.sleep(1_000)
        assertTrue("the folder survived its failing step", audioDir.exists())
        waitFor("keystore alias gone anyway") { !keystoreHasAlias() }
        waitFor("preferences file gone anyway") { !prefsFile.exists() }
        waitFor("given up anyway") { log.nearWriteUps.value[id] == NearWriteUp.FAILED }
        locked.setWritable(true)
        SavedCallAudioRemoval.start(app, log)
        waitFor("audio folder retried at the next start") { !audioDir.exists() }
    }
}
