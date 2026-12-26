package org.evensteven.phone.report

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.evensteven.phone.data.UnexpectedExitCategory
import org.evensteven.phone.data.UnexpectedExitRecord
import org.json.JSONObject

class ProcessExitReaderTest {

    private fun tempDir(): File =
        File.createTempFile("exitreader", "").apply { delete(); mkdirs() }

    private fun snapshot(reason: Int, ts: Long, pid: Int = 4242, status: Int = 0, importance: Int = 100) =
        ProcessExitReader.ExitSnapshot(reason, ts, status, importance, pid)

    private fun exitRecord(ts: Long, category: UnexpectedExitCategory = UnexpectedExitCategory.CRASH) =
        UnexpectedExitRecord(
            category = category,
            timestampMs = ts,
            status = 0,
            importance = 100,
            buildVersion = "1.1.9-dev",
            buildCode = 12,
            apiLevel = 35,
        )

    private fun jvmRecord(ts: Long) = CrashRecord(
        buildVersion = "1.1.9-dev",
        buildCode = 12,
        apiLevel = 35,
        errorClassSimpleName = "RuntimeException",
        errorClassPackage = "java.lang",
        frames = emptyList(),
        timestampMs = ts,
        crashLoopCounter = 1,
    )

    private fun pendingFile(dir: File): File = File(dir, "pending-crash.json")

    @Test
    fun dispatchRunsOnlyOnApi30Plus() {
        assertFalse(ProcessExitReader.shouldQuery(26))
        assertFalse(ProcessExitReader.shouldQuery(29))
        assertTrue(ProcessExitReader.shouldQuery(30))
        assertTrue(ProcessExitReader.shouldQuery(36))
    }

    @Test
    fun pidFilterDropsLiveSelfAndNonPositivePids() {
        assertFalse(ProcessExitReader.isDeathOfAnotherProcess(1234, 1234))
        assertFalse(ProcessExitReader.isDeathOfAnotherProcess(0, 1234))
        assertFalse(ProcessExitReader.isDeathOfAnotherProcess(-1, 1234))
        assertFalse(ProcessExitReader.isDeathOfAnotherProcess(0, 0))
        assertTrue(ProcessExitReader.isDeathOfAnotherProcess(1235, 1234))
        assertTrue(ProcessExitReader.isDeathOfAnotherProcess(1234, 0))
    }

    @Test
    fun watermarkRoundtripSeeded() {
        val dir = tempDir()
        try {
            assertTrue(ProcessExitReader.writeWatermark(dir, atMs = 1234L, seeded = true))
            val wm = ProcessExitReader.readWatermark(dir)
            assertEquals(1234L, wm.atMs)
            assertTrue(wm.seeded)
            assertTrue(ProcessExitReader.writeWatermark(dir, atMs = 99L, seeded = false))
            assertFalse(ProcessExitReader.readWatermark(dir).seeded)
            assertEquals(99L, ProcessExitReader.readWatermark(dir).atMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun validWatermarkRequiresSeededAndPositiveAtMs() {
        val dir = tempDir()
        try {
            ProcessExitReader.writeWatermark(dir, atMs = 5000L, seeded = true)
            assertEquals(5000L, ProcessExitReader.readValidWatermark(dir)?.atMs)
            assertNull(ProcessExitReader.readValidWatermark(File.createTempFile("validwm", "").apply { delete() }))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptWatermarkVariantsAreInvalidNeverZeroCursor() {
        val dir = tempDir()
        try {
            listOf(
                "" to "empty",
                "{" to "unparseable",
                "{}" to "missing keys",
                "{\"seeded\":true}" to "missing atMs",
                "{\"atMs\":0,\"seeded\":true}" to "zero cursor",
                "{\"atMs\":99,\"seeded\":false}" to "unseeded cursor",
                "{\"atMs\":\"x\",\"seeded\":true}" to "wrong type",
            ).forEach { (content, label) ->
                File(dir, "exit-watermark.json").writeText(content)
                assertNull("$label must be invalid", ProcessExitReader.readValidWatermark(dir))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun firstRunSeedsAndSuppressesPreinstallHistory() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            val old = now - 86_400_000L
            val out = ProcessExitReader.consumeSnapshots(
                dir,
                listOf(snapshot(4, old), snapshot(1, now - 1000)),
                myPid = 1,
                nowMs = now,
            )
            assertTrue(out.isEmpty())
            val wm = ProcessExitReader.readWatermark(dir)
            assertTrue(wm.seeded)
            assertTrue(wm.atMs >= now)
            assertFalse(pendingFile(dir).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptWatermarkReseedsAndSuppressesThisLaunch() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            File(dir, "exit-watermark.json").writeText("") // 0-byte failed seed
            val out = ProcessExitReader.consumeSnapshots(
                dir, listOf(snapshot(4, now - 5000)), myPid = 1, nowMs = now,
            )
            assertTrue(out.isEmpty())
            val wm = ProcessExitReader.readWatermark(dir)
            assertTrue(wm.seeded)
            assertTrue(wm.atMs >= now)
            assertFalse(pendingFile(dir).exists())
            assertFalse(File(dir, "exit-record.json").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptUnseededZeroAtMsReseeds() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            File(dir, "exit-watermark.json").writeText("{\"atMs\":0,\"seeded\":false}")
            assertTrue(ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, now - 1000)), myPid = 1, nowMs = now).isEmpty())
            assertTrue(ProcessExitReader.readWatermark(dir).seeded)
            assertTrue(ProcessExitReader.readWatermark(dir).atMs >= now)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun unseenExitPromptsAndPersistsNewestRecord() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            val older = now - 5000
            val newest = now - 1000
            val out = ProcessExitReader.consumeSnapshots(
                dir,
                listOf(
                    snapshot(10, now - 50_000), // USER_REQUESTED: never prompt, still consumed
                    snapshot(4, older),
                    snapshot(6, newest),
                ),
                myPid = 1,
                nowMs = now,
            )
            assertEquals(listOf(older, newest), out.map { it.timestampMs })
            assertTrue(out.all { org.evensteven.phone.data.UnexpectedExitMapping.promptWorthy(it) })
            val record = ProcessExitReader.readLastExit(dir)
            assertEquals(newest, record?.timestampMs)
            assertEquals(UnexpectedExitCategory.ANR, record?.category)
            assertTrue(pendingFile(dir).exists())
            assertTrue(CrashCapture.readPending(dir))
            assertEquals(newest, ProcessExitReader.readWatermark(dir).atMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveSelfSnapshotNeverPrompts() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            val out = ProcessExitReader.consumeSnapshots(
                dir,
                listOf(
                    snapshot(5, now - 1000, pid = 7), // our live pid
                    snapshot(5, now - 2000, pid = 0), // pid 0 not a death
                    snapshot(4, now - 3000, pid = 99),
                ),
                myPid = 7,
                nowMs = now,
            )
            assertEquals(listOf(now - 3000), out.map { it.timestampMs })
            assertEquals(now - 3000, ProcessExitReader.readLastExit(dir)?.timestampMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun exitRecordJsonKeysAreAllowlistOnly() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, now - 1000)), myPid = 1, nowMs = now)
            val json = JSONObject(File(dir, "exit-record.json").readText())
            assertEquals(
                setOf("category", "timestampMs", "status", "importance", "buildVersion", "buildCode", "apiLevel", "frames"),
                json.keys().asSequence().toSet(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun doublePromptGuardUsesJvmHistoryWindow() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            val exitTs = now - 1000
            CrashCapture.recordCrashTimestamp(dir, exitTs - 30_000) // JVM same death in window
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, exitTs)), myPid = 1, nowMs = now)
            assertFalse(CrashCapture.readPending(dir))
            assertEquals(exitTs, ProcessExitReader.readLastExit(dir)?.timestampMs)
            assertEquals(exitTs, ProcessExitReader.readWatermark(dir).atMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun guardSurvivesOverwrittenJvmRecord() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            val exitTs = now - 1000
            CrashCapture.recordCrashTimestamp(dir, exitTs) // matching JVM crash still in history
            CrashCapture.writeRecordFile(dir, jvmRecord(exitTs - 90_000)) // record overwritten by unrelated older crash
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, exitTs)), myPid = 1, nowMs = now)
            assertFalse(CrashCapture.readPending(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun differentDeathInsideWindowIsGuardedDocumented() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            val exitTs = now - 1000
            CrashCapture.recordCrashTimestamp(dir, exitTs - 30_000)
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, exitTs)), myPid = 1, nowMs = now)
            assertFalse(CrashCapture.readPending(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun newerJvmPendingDeathIsNotOverwritten() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            val exitTs = now - 9000 // older exit, JVM record newer outside the same-death window
            CrashCapture.writeRecordFile(dir, jvmRecord(exitTs + 70_000L))
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, exitTs)), myPid = 1, nowMs = now)
            assertFalse(CrashCapture.readPending(dir))
            assertEquals(exitTs, ProcessExitReader.readLastExit(dir)?.timestampMs)
            assertEquals(exitTs, ProcessExitReader.readWatermark(dir).atMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun exitOnlyLoopSuppressedAcrossLaunches() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            assertTrue(ProcessExitReader.recordExitTimestamps(dir, listOf(now - 2000, now - 1000)))
            val allowed = ProcessExitReader.exitPromptAllowed(
                dir, null, exitRecord(now), listOf(exitRecord(now)), listOf(now - 2000, now - 1000), now,
            )
            assertFalse(allowed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun exitLoopThirdDeathSuppressedAcrossLaunches() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            val base = now - 30_000
            ProcessExitReader.writeWatermark(dir, atMs = base - 10_000, seeded = true)
            // launch 1: one exit death prompts
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, base)), myPid = 1, nowMs = now)
            assertTrue(CrashCapture.readPending(dir))
            // launch 2: second death still under threshold
            CrashCapture.clearPending(dir)
            ProcessExitReader.writeWatermark(dir, atMs = base - 10_000, seeded = true)
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, base + 1000)), myPid = 1, nowMs = now)
            assertTrue(CrashCapture.readPending(dir))
            // launch 3: exit history holds the first two; third death hits >=3 -> suppressed
            CrashCapture.clearPending(dir)
            ProcessExitReader.writeWatermark(dir, atMs = base - 10_000, seeded = true)
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, base + 2000)), myPid = 1, nowMs = now)
            assertFalse(CrashCapture.readPending(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun twoJvmPlusOneExitSuppressed() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            CrashCapture.recordCrashTimestamp(dir, now - 60_000)
            CrashCapture.recordCrashTimestamp(dir, now - 30_000)
            val allowed = ProcessExitReader.exitPromptAllowed(dir, null, exitRecord(now), listOf(exitRecord(now)), emptyList(), now)
            assertFalse(allowed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun oldExitOutsideWindowNotCounted() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            val allowed = ProcessExitReader.exitPromptAllowed(
                dir, null, exitRecord(now), listOf(exitRecord(now)), listOf(now - 2 * 3600_000), now,
            )
            assertTrue(allowed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun exitHistoryPrunedToHourWindowAroundNewest() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            assertTrue(ProcessExitReader.recordExitTimestamps(dir, listOf(now - 2 * 3600_000, now - 1000)))
            assertEquals(listOf(now - 1000), ProcessExitReader.readExitHistory(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun suppressedNewestDoesNotResurrectOlderUnseen() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            val older = now - 5000
            val newest = now - 1000
            CrashCapture.recordCrashTimestamp(dir, newest - 30_000) // newest is same-death guarded
            ProcessExitReader.consumeSnapshots(
                dir, listOf(snapshot(4, older), snapshot(4, newest)), myPid = 1, nowMs = now,
            )
            assertFalse(CrashCapture.readPending(dir)) // oldest-only policy: no resurrection
            assertEquals(newest, ProcessExitReader.readLastExit(dir)?.timestampMs)
            assertEquals(newest, ProcessExitReader.readWatermark(dir).atMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedRecordWriteSkipsAdvanceAndPending() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            File(dir, "exit-record.json").mkdir()
            val out = ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, now - 1000)), myPid = 1, nowMs = now)
            assertEquals(listOf(now - 1000), out.map { it.timestampMs })
            assertEquals(now - 10_000, ProcessExitReader.readWatermark(dir).atMs)
            assertFalse(pendingFile(dir).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedPendingWriteSkipsAdvance() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            pendingFile(dir).mkdir()
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, now - 1000)), myPid = 1, nowMs = now)
            assertEquals(now - 10_000, ProcessExitReader.readWatermark(dir).atMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedPendingWriteThenRetryCountsDeathsOnce() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            val oldWm = now - 100_000
            ProcessExitReader.writeWatermark(dir, atMs = oldWm, seeded = true)
            val first = now - 30_000
            val second = now - 20_000
            val snapshots = listOf(snapshot(4, first), snapshot(4, second))
            // launch 1: pending write fails -> deaths stay unseen AND unrecorded
            pendingFile(dir).mkdir()
            ProcessExitReader.consumeSnapshots(dir, snapshots, myPid = 1, nowMs = now)
            assertEquals(oldWm, ProcessExitReader.readWatermark(dir).atMs)
            assertFalse(File(dir, "exit-history.json").exists())
            // launch 2: retry with pending writable -> counted ONCE, prompt allowed
            pendingFile(dir).delete()
            ProcessExitReader.consumeSnapshots(dir, snapshots, myPid = 1, nowMs = now)
            assertTrue(CrashCapture.readPending(dir))
            assertEquals(second, ProcessExitReader.readWatermark(dir).atMs)
            val history = ProcessExitReader.readExitHistory(dir)
            assertEquals(1, history.count { it == first })
            assertEquals(1, history.count { it == second })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun successfulPromptThenRelaunchNoRecount() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            val ts = now - 1000
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, ts)), myPid = 1, nowMs = now)
            assertTrue(CrashCapture.readPending(dir))
            assertEquals(ts, ProcessExitReader.readWatermark(dir).atMs)
            // relaunch re-sees the same exit: watermark already consumed it
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, ts)), myPid = 1, nowMs = now)
            val history = ProcessExitReader.readExitHistory(dir)
            assertEquals(1, history.count { it == ts })
            assertEquals(ts, ProcessExitReader.readWatermark(dir).atMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun suppressedDeathConsumedExactlyOnce() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            ProcessExitReader.writeWatermark(dir, atMs = now - 10_000, seeded = true)
            val ts = now - 1000
            CrashCapture.recordCrashTimestamp(dir, ts - 30_000) // same-death window guard
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, ts)), myPid = 1, nowMs = now)
            assertFalse(CrashCapture.readPending(dir))
            assertEquals(ts, ProcessExitReader.readWatermark(dir).atMs)
            val history = ProcessExitReader.readExitHistory(dir)
            assertEquals(1, history.count { it == ts })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedExitHistoryWriteSkipsAdvance() {
        val dir = tempDir()
        try {
            val now = System.currentTimeMillis()
            val oldWm = now - 10_000
            ProcessExitReader.writeWatermark(dir, atMs = oldWm, seeded = true)
            File(dir, "exit-history.json").mkdir()
            ProcessExitReader.consumeSnapshots(dir, listOf(snapshot(4, now - 1000)), myPid = 1, nowMs = now)
            assertEquals(oldWm, ProcessExitReader.readWatermark(dir).atMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun atomicWriteTempFileRenamed() {
        val dir = tempDir()
        try {
            val target = File(dir, "probe.json")
            assertTrue(ProcessExitReader.writeAtomic(target, "{\"a\":1}"))
            assertTrue(target.exists())
            assertFalse(File(dir, "probe.json.tmp").exists())
            assertEquals("{\"a\":1}", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
