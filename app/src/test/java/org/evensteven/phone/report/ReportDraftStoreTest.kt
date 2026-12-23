package org.evensteven.phone.report

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportDraftStoreTest {

    private fun tempDir(): File =
        File.createTempFile("drafts", "").apply { delete(); mkdirs() }

    @Test
    fun queueBoundedAtFiveDraftsOldestEvicted() {
        val dir = tempDir()
        try {
            val store = ReportDraftStore(dir)
            val base = System.currentTimeMillis() - 60000
            repeat(6) { i ->
                store.save(ReportDraft(id = "", createdAtMs = base + i * 1000L, description = "d$i"))
            }
            val drafts = store.list()
            assertEquals(5, drafts.size)
            assertFalse(drafts.any { it.description == "d0" })
            assertTrue(drafts.any { it.description == "d5" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun expiredDraftsDroppedAfterSevenDays() {
        val dir = tempDir()
        try {
            val store = ReportDraftStore(dir)
            val fresh = store.save(ReportDraft(id = "", createdAtMs = System.currentTimeMillis(), description = "fresh"))
            store.save(ReportDraft(id = "", createdAtMs = System.currentTimeMillis() - 8L * 24 * 3600 * 1000, description = "stale"))
            val drafts = store.list()
            assertEquals(1, drafts.size)
            assertEquals("fresh", drafts.first().description)
            assertTrue(store.get(fresh.id)?.description == "fresh")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deleteRemovesDraft() {
        val dir = tempDir()
        try {
            val store = ReportDraftStore(dir)
            val saved = store.save(ReportDraft(id = "", createdAtMs = System.currentTimeMillis()))
            assertTrue(store.delete(saved.id))
            assertNull(store.get(saved.id))
            assertEquals(0, store.list().size)
        } finally {
            dir.deleteRecursively()
        }
    }

}
