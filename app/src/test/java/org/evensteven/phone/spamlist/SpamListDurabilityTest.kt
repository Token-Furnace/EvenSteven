package org.evensteven.phone.spamlist

import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Durability of the spam-lists writes: temp synced before rename on one stream, old file whole on failure. */
class SpamListDurabilityTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun happyPathSyncesTheRealTempOnOneStreamAndLeavesNoTempBehind() {
        val target = File(folder.root, "x.txt")
        // Production default syncer: no substitution, the real channel.force(false) on the temp.
        SpamListStore(folder.root).replace(target, "hello\nworld\n日")
        assertArrayEquals("hello\nworld\n日".toByteArray(Charsets.UTF_8), target.readBytes())
        assertEquals("hello\nworld\n日", target.readText())
        assertTrue(folder.root.list()!!.none { it.endsWith(".new") })
        // An overwrite replaces exactly, again with the real syncer and no temp left behind.
        SpamListStore(folder.root).replace(target, "second\n")
        assertArrayEquals("second\n".toByteArray(Charsets.UTF_8), target.readBytes())
        assertTrue(folder.root.list()!!.none { it.endsWith(".new") })
    }

    @Test fun aVanishedTempBeforeRenameNeverPublishesEmpty() {
        val target = File(folder.root, "x.txt").apply { writeText("old-bytes") }
        val before = target.readBytes()
        val temp = File(folder.root, "x.txt.new")
        try {
            SpamListStore(folder.root, syncData = { temp.delete() }).replace(target, "new-bytes")
            fail("replace must throw when the temp vanished")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("lost before rename"))
        }
        assertArrayEquals(before, target.readBytes())
        assertEquals("old-bytes", target.readText())
    }

    @Test fun aSyncFailureKeepsTheTargetWholeBeforeAnyRename() {
        val target = File(folder.root, "x.txt").apply { writeText("old-bytes") }
        val before = target.readBytes()
        var synced = 0
        try {
            SpamListStore(folder.root, syncData = { synced++; throw IOException("disk on fire") })
                .replace(target, "new-bytes")
            fail("replace must throw")
        } catch (e: IOException) {
            assertEquals("disk on fire", e.message)
        }
        assertEquals(1, synced) // the sync ran before the rename could publish anything
        assertArrayEquals(before, target.readBytes())
        assertEquals("old-bytes", target.readText())
    }

    @Test fun aFailedSyncOnRefreshKeepsTheLastGoodCopyAndSaysSaveFailed() {
        val number = "+12025550143"
        val offer = SpamListOffer("Mine", "https://example.org/a.txt", "https://example.org/", countryCode = "1")
        var asked: SubscribedSpamList? = null
        var answer: () -> SpamListResponse = { SpamListResponse(200, "$number\n+12025550144\n".toByteArray(), "\"v1\"", null) }
        var syncCalls = 0
        val store = SpamListStore(folder.root, { asked = it; answer() }, { 1_000L }, syncData = { out ->
            syncCalls++
            if (syncCalls == 3) throw IOException("disk on fire") // install took two syncs, the refresh's snapshot write is third
            out.channel.force(false)
        }).apply { load() }
        val outcome = store.beginAdd(offer) as AddOutcome.Installed
        val id = outcome.list.id
        val snapshot = File(folder.root, "$id.txt")
        val before = snapshot.readBytes()
        assertTrue(store.find(number, null).isNotEmpty())

        answer = { SpamListResponse(200, "+12025550199\n".toByteArray(), "\"v2\"", null) }
        store.refresh(id)
        assertEquals(SpamListError.SAVE_FAILED, store.lists.value.single().error)
        assertArrayEquals(before, snapshot.readBytes())
        assertTrue(store.find(number, null).isNotEmpty())
        assertTrue(store.find("+12025550199", null).isEmpty())

        val reopened = SpamListStore(folder.root, { answer() }, { 1_000L }).apply { load() }
        assertEquals(SpamListError.SAVE_FAILED, reopened.lists.value.single().error)
        assertTrue(reopened.find(number, null).isNotEmpty())
        assertTrue(reopened.find("+12025550199", null).isEmpty())
        assertArrayEquals(before, snapshot.readBytes())
    }
}
