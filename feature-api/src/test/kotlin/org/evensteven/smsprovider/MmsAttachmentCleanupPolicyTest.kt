package org.evensteven.smsprovider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Tests for [MmsAttachmentCleanupPolicy] (issue #42 residual slice): the
 * pure temp-file cleanup/retention planner. No Android, no JVM-IO on
 * disk; every case is a deterministic plan over plain records.
 */
class MmsAttachmentCleanupPolicyTest {

    private val now = 10_000L

    private fun policy(
        maxCacheBytes: Long = 1_000,
        orphanTtlMs: Long = 500,
        failedRetryTtlMs: Long = 300,
        now: Long = this.now,
    ) = MmsAttachmentCleanupPolicy(maxCacheBytes, orphanTtlMs, failedRetryTtlMs, now)

    private fun staged(
        id: String,
        size: Long = 100,
        transferId: String? = null,
        stagedAt: Long = 1_000,
    ) = StagedAttachment(id, transferId, size, stagedAt)

    private fun snap(
        transferId: String,
        state: StagedTransferState,
        failedAt: Long? = null,
    ) = StagedTransferSnapshot(transferId, state, failedAt)

    // --- empty input ---------------------------------------------------

    @Test
    fun emptyInputYieldsEmptyPlan() {
        val plan = policy().plan(emptyList(), emptyList())

        assertEquals(emptyList<String>(), plan.deleteIds)
        assertEquals(emptyList<String>(), plan.keepIds)
        assertEquals(0, plan.deleteCount)
        assertEquals(0, plan.keepCount)
        assertEquals(0L, plan.reclaimedBytes)
    }

    // --- in-flight protection ------------------------------------------

    @Test
    fun inFlightTransfersAreProtected() {
        for (state in listOf(
            StagedTransferState.QUEUED,
            StagedTransferState.SENDING,
            StagedTransferState.DOWNLOADING,
        )) {
            val transferId = "t-$state"
            val plan = policy().plan(
                listOf(staged("a-$state", 100, transferId, stagedAt = now)),
                listOf(snap(transferId, state)),
            )

            assertEquals(emptyList<String>(), plan.deleteIds)
            assertEquals(listOf("a-$state"), plan.keepIds)
            assertEquals(0L, plan.reclaimedBytes)
        }
    }

    @Test
    fun inFlightFilesAreNeverEvictedByTheCacheCeiling() {
        val plan = policy(maxCacheBytes = 0).plan(
            listOf(
                staged("in-flight", size = 25, transferId = "t-inflight", stagedAt = now - 10),
                staged("orphan", size = 10, transferId = null, stagedAt = now - 50),
            ),
            listOf(snap("t-inflight", StagedTransferState.SENDING)),
        )

        assertEquals(listOf("orphan"), plan.deleteIds)
        assertEquals(listOf("in-flight"), plan.keepIds)
        assertEquals(10L, plan.reclaimedBytes)
    }

    // --- terminal immediate cleanup --------------------------------------

    @Test
    fun terminalStatesAreDeletedImmediately() {
        for (state in listOf(
            StagedTransferState.SENT_CLEANED,
            StagedTransferState.FAILED_TERMINAL,
            StagedTransferState.CANCELLED,
        )) {
            val transferId = "t-$state"
            val plan = policy().plan(
                listOf(staged("a-$state", 100, transferId, stagedAt = now)),
                listOf(snap(transferId, state)),
            )

            assertEquals(listOf("a-$state"), plan.deleteIds)
            assertEquals(emptyList<String>(), plan.keepIds)
            assertEquals(100L, plan.reclaimedBytes)
        }
    }

    @Test
    fun terminalDeletionDoesNotWaitForAge() {
        // Fresh terminal file (age 0) is still deleted at once.
        val plan = policy().plan(
            listOf(staged("fresh-terminal", 42, "t-fresh", stagedAt = now)),
            listOf(snap("t-fresh", StagedTransferState.SENT_CLEANED)),
        )

        assertEquals(listOf("fresh-terminal"), plan.deleteIds)
        assertEquals(42L, plan.reclaimedBytes)
    }

    // --- orphan TTL boundaries (exact == / > / <) --------------------------

    @Test
    fun orphanOlderThanTtlIsDeleted() {
        val plan = policy().plan(
            listOf(staged("old-orphan", 100, null, stagedAt = now - 501)),
            emptyList(),
        )

        assertEquals(listOf("old-orphan"), plan.deleteIds)
        assertEquals(100L, plan.reclaimedBytes)
    }

    @Test
    fun orphanExactlyAtTtlIsKept() {
        val plan = policy().plan(
            listOf(staged("edge-orphan", 100, null, stagedAt = now - 500)),
            emptyList(),
        )

        assertEquals(emptyList<String>(), plan.deleteIds)
        assertEquals(listOf("edge-orphan"), plan.keepIds)
    }

    @Test
    fun orphanYoungerThanTtlIsKept() {
        val plan = policy().plan(
            listOf(staged("young-orphan", 100, null, stagedAt = now - 499)),
            emptyList(),
        )

        assertEquals(emptyList<String>(), plan.deleteIds)
        assertEquals(listOf("young-orphan"), plan.keepIds)
    }

    @Test
    fun orphanWithoutMatchingTransferIsOrphan() {
        // transferId present but no snapshot: treated as a no-matching-transfer orphan.
        val plan = policy().plan(
            listOf(staged("ghost", 77, "t-missing", stagedAt = now - 10_000)),
            emptyList(),
        )

        assertEquals(listOf("ghost"), plan.deleteIds)
        assertEquals(77L, plan.reclaimedBytes)
    }

    // --- failed-retry TTL -----------------------------------------------

    @Test
    fun expiredFailedRetryIsDeleted() {
        val plan = policy().plan(
            listOf(staged("retry-expired", 100, "t-retry", stagedAt = now - 1_000)),
            listOf(snap("t-retry", StagedTransferState.FAILED_RETRY, failedAt = now - 301)),
        )

        assertEquals(listOf("retry-expired"), plan.deleteIds)
        assertEquals(100L, plan.reclaimedBytes)
    }

    @Test
    fun failedRetryExactlyAtTtlIsKept() {
        val plan = policy().plan(
            listOf(staged("retry-edge", 100, "t-retry", stagedAt = now - 1_000)),
            listOf(snap("t-retry", StagedTransferState.FAILED_RETRY, failedAt = now - 300)),
        )

        assertEquals(emptyList<String>(), plan.deleteIds)
        assertEquals(listOf("retry-edge"), plan.keepIds)
    }

    @Test
    fun failedRetryYoungerThanTtlIsKept() {
        val plan = policy().plan(
            listOf(staged("retry-young", 100, "t-retry", stagedAt = now - 1_000)),
            listOf(snap("t-retry", StagedTransferState.FAILED_RETRY, failedAt = now - 299)),
        )

        assertEquals(emptyList<String>(), plan.deleteIds)
        assertEquals(listOf("retry-young"), plan.keepIds)
    }

    @Test
    fun failedRetryRequiresAFailedTimestamp() {
        assertThrows(IllegalArgumentException::class.java) {
            StagedTransferSnapshot("t-retry", StagedTransferState.FAILED_RETRY, null)
        }
    }

    // --- cache ceiling (LRU eviction) ------------------------------------

    @Test
    fun withinBudgetDeletesNothing() {
        val plan = policy(maxCacheBytes = 1_000).plan(
            listOf(
                staged("old-orphan", 100, null, stagedAt = now - 400),
                staged("new-orphan", 100, null, stagedAt = now - 100),
            ),
            emptyList(),
        )

        assertEquals(emptyList<String>(), plan.deleteIds)
        assertEquals(listOf("old-orphan", "new-orphan"), plan.keepIds)
        assertEquals(0L, plan.reclaimedBytes)
    }

    @Test
    fun cacheCeilingEvictsOldestNonInFlightFirst() {
        val plan = policy(maxCacheBytes = 400).plan(
            listOf(
                staged("oldest-orphan", 300, null, stagedAt = now - 400),
                staged("in-flight", 10, "t-inflight", stagedAt = now - 10),
                staged("newest-orphan", 300, null, stagedAt = now - 100),
            ),
            listOf(snap("t-inflight", StagedTransferState.SENDING)),
        )

        // Kept initially: 300 + 10 + 300 = 610 > 400. Evict oldest first
        // (oldest-orphan, 300 bytes) -> 310 <= 400; stop.
        assertEquals(listOf("oldest-orphan"), plan.deleteIds)
        assertEquals(listOf("in-flight", "newest-orphan"), plan.keepIds)
        assertEquals(300L, plan.reclaimedBytes)
    }

    @Test
    fun cacheCeilingEvictionNeverDeletesInFlightFiles() {
        val plan = policy(maxCacheBytes = 0).plan(
            listOf(
                staged("in-flight-a", 20, "t-a", stagedAt = now - 20),
                staged("in-flight-b", 30, "t-b", stagedAt = now - 10),
            ),
            listOf(
                snap("t-a", StagedTransferState.SENDING),
                snap("t-b", StagedTransferState.DOWNLOADING),
            ),
        )

        assertEquals(emptyList<String>(), plan.deleteIds)
        assertEquals(listOf("in-flight-a", "in-flight-b"), plan.keepIds)
        assertEquals(0L, plan.reclaimedBytes)
    }

    @Test
    fun terminalAndEvictionsSumReclaimedBytes() {
        val plan = policy(maxCacheBytes = 50).plan(
            listOf(
                staged("terminal", 80, "t-terminal", stagedAt = now),
                staged("kept-fresh-orphan", 40, null, stagedAt = now - 100),
                staged("kept-old-orphan", 40, null, stagedAt = now - 200),
            ),
            listOf(snap("t-terminal", StagedTransferState.CANCELLED)),
        )

        // Phase A deletes the terminal file (80 bytes). Phase B: kept = 80
        // bytes > 50 -> evict oldest fresh orphan (40) -> 40 <= 50, stop.
        assertEquals(setOf("terminal", "kept-old-orphan"), plan.deleteIds.toSet())
        assertEquals(listOf("kept-fresh-orphan"), plan.keepIds)
        assertEquals(120L, plan.reclaimedBytes)
    }

    // --- input validation ------------------------------------------------

    @Test
    fun stagedAttachmentRejectsNegativeTimestampAndSize() {
        assertThrows(IllegalArgumentException::class.java) {
            StagedAttachment("a", null, 100, -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StagedAttachment("a", null, -1, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StagedAttachment("", null, 100, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StagedAttachment("a", " ", 100, 0)
        }
    }

    @Test
    fun policyConstructorRejectsNegativeArguments() {
        assertThrows(IllegalArgumentException::class.java) {
            policy(maxCacheBytes = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            policy(orphanTtlMs = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            policy(failedRetryTtlMs = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            policy(now = -1)
        }
    }

    @Test
    fun duplicateStagedIdsAreRejected() {
        val duplicate = staged("dup", 1, null, 0)

        assertThrows(IllegalArgumentException::class.java) {
            policy().plan(listOf(duplicate, duplicate), emptyList())
        }
    }

    @Test
    fun duplicateTransferIdsAreRejected() {
        val snapshot = snap("t-dup", StagedTransferState.QUEUED)

        assertThrows(IllegalArgumentException::class.java) {
            policy().plan(
                listOf(staged("a", 1, "t-dup", 0)),
                listOf(snapshot, snapshot),
            )
        }
    }

    // --- zero / future timestamps ----------------------------------------

    @Test
    fun zeroTimestampsAreValidAndKept() {
        val plan = policy(maxCacheBytes = 100, orphanTtlMs = 0, failedRetryTtlMs = 0, now = 0).plan(
            listOf(
                staged("zero-orphan", 10, null, stagedAt = 0),
                staged("zero-sending", 10, "t-zero", stagedAt = 0),
            ),
            listOf(snap("t-zero", StagedTransferState.SENDING)),
        )

        // age == 0 and 0 > 0 is false: both kept.
        assertEquals(emptyList<String>(), plan.deleteIds)
        assertEquals(listOf("zero-orphan", "zero-sending"), plan.keepIds)
        assertEquals(0L, plan.reclaimedBytes)
    }

    // --- PII redaction ----------------------------------------------------

    @Test
    fun toStringRedactsIdsTransferIdsAndAddresses() {
        val attachment = StagedAttachment(
            id = "a.jpg:/data/temp/a.jpg",
            transferId = "tel:+15551234567:mms:42",
            sizeBytes = 1_024,
            stagedAtMillis = now,
        )

        val snapshot = StagedTransferSnapshot(
            "tel:+15551234567:mms:42",
            StagedTransferState.FAILED_RETRY,
            now - 10,
        )

        val attachmentText = attachment.toString()
        val snapshotText = snapshot.toString()
        val plan = policy(maxCacheBytes = 5_000).plan(
            listOf(attachment),
            listOf(snapshot),
        )
        val planText = plan.toString()

        for (secret in listOf(
            "a.jpg",
            "/data/temp/a.jpg",
            "tel:+15551234567:mms:42",
            "+15551234567",
            "42",
        )) {
            assertFalse("attachment toString leaked $secret", attachmentText.contains(secret))
            assertFalse("snapshot toString leaked $secret", snapshotText.contains(secret))
            assertFalse("plan toString leaked $secret", planText.contains(secret))
        }

        // Only counts and byte sums are printed.
        assertEquals("CleanupPlan(deleteCount=0, keepCount=1, reclaimedBytes=0)", planText)
        assertEquals(
            "StagedAttachment(sizeBytes=1024, stagedAtMillis=10000, transferIdPresent=true)",
            attachmentText,
        )
        assertEquals(
            "StagedTransferSnapshot(state=FAILED_RETRY, failedAtMillisPresent=true)",
            snapshotText,
        )
    }

    @Test
    fun planToStringNeverPrintsAnyAttachmentId() {
        val attachment = StagedAttachment("recipient-address-secret", "t-1", 5, 0)

        val text = policy().plan(
            listOf(attachment),
            listOf(snap("t-1", StagedTransferState.SENDING)),
        ).toString()

        assertFalse(text.contains("recipient-address-secret"))
    }

    // --- exact content of the returned plan -------------------------------

    @Test
    fun planReturnsExactDeleteAndKeepIds() {
        val plan = policy(maxCacheBytes = 1_000).plan(
            listOf(
                staged("terminal-file", 100, "t-1", now),
                staged("fresh-orphan", 200, null, now - 10),
                staged("in-flight-file", 50, "t-2", now - 5),
            ),
            listOf(
                snap("t-1", StagedTransferState.SENT_CLEANED),
                snap("t-2", StagedTransferState.SENDING),
            ),
        )

        assertEquals(listOf("terminal-file"), plan.deleteIds)
        assertEquals(listOf("fresh-orphan", "in-flight-file"), plan.keepIds)
        assertEquals(100L, plan.reclaimedBytes)
    }

    @Test
    fun reclaimedBytesAreExactSumOfDeletedSizes() {
        val plan = policy(maxCacheBytes = 0).plan(
            listOf(
                staged("d1", 100, "t-1", now),
                staged("d2", 250, "t-2", now),
                staged("k1", 10, "t-3", now),
            ),
            listOf(
                snap("t-1", StagedTransferState.FAILED_TERMINAL),
                snap("t-2", StagedTransferState.CANCELLED),
                snap("t-3", StagedTransferState.SENDING),
            ),
        )

        assertEquals(setOf("d1", "d2"), plan.deleteIds.toSet())
        assertEquals(listOf("k1"), plan.keepIds)
        assertEquals(350L, plan.reclaimedBytes)
    }
}
