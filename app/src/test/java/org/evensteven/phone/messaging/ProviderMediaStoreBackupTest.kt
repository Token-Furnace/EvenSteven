package org.evensteven.phone.messaging

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Issue #987: the pictures part of a backup file. Fake pictures only; the store is a temp folder.
 */
class ProviderMediaStoreBackupTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun readyPicturesRoundTripThroughThePart() {
        val store = ProviderMediaStore(folder.root)
        store.addOutgoing("msg-987-out", "acc-987", listOf(ProviderMedia("image/jpeg", byteArrayOf(1, 2, 3))))
        store.addOutgoing("msg-987-out-2", "acc-987", listOf(ProviderMedia("image/png", byteArrayOf(9))))

        val part = store.exportPictures()
        assertTrue(store.picturesPartWellFormed(part))

        val restored = ProviderMediaStore(folder.newFolder("restored"))
        restored.restorePictures(part)
        assertArrayEquals(byteArrayOf(1, 2, 3), restored.outgoing("msg-987-out").single().bytes)
        assertArrayEquals(byteArrayOf(9), restored.outgoing("msg-987-out-2").single().bytes)
    }

    @Test
    fun notReadyPictureStaysNotReady() {
        val store = ProviderMediaStore(folder.root)
        store.add("msg-987-pending", "acc-987", listOf(ProviderMediaRef("1/0", "image/jpeg")), nowMs = 1_000)

        val part = store.exportPictures()
        val restored = ProviderMediaStore(folder.newFolder("restored"))
        restored.restorePictures(part)
        val items = restored.items("msg-987-pending")
        assertEquals(1, items.size)
        assertFalse(items.single().isReady)
        assertEquals("image/jpeg", items.single().contentType)
    }

    @Test
    fun indexAndAccountComeBack() {
        val store = ProviderMediaStore(folder.root)
        store.add("msg-987-acc", "acc-987", listOf(ProviderMediaRef("1/0", "image/jpeg")), nowMs = 1234)

        val part = store.exportPictures()
        val restored = ProviderMediaStore(folder.newFolder("restored"))
        restored.restorePictures(part)
        assertEquals(listOf("1/0"), restored.missing("acc-987", 5_000, nowMs = 2000).map { it.ref })
    }

    @Test
    fun garbagePartIsNotWellFormed() {
        val store = ProviderMediaStore(folder.root)
        assertFalse(store.picturesPartWellFormed(JSONObject().put("x", "not-an-object")))
        assertFalse(store.picturesPartWellFormed(JSONObject().put("x", JSONObject().put("files", JSONObject()))))
        assertFalse(store.picturesPartWellFormed(JSONObject().put("x", JSONObject()
            .put("index", "!!!not-base64!!!").put("files", JSONObject()))))
        assertTrue(store.picturesPartWellFormed(JSONObject()))
    }

    @Test
    fun craftedFolderAndFileNamesAreRefusedBeforeAnyWrite() {
        val store = ProviderMediaStore(folder.root)
        val outside = java.io.File(System.getProperty("java.io.tmpdir"), "sentinel-987-crafted.txt")
        outside.writeText("untouched")
        try {
            for (bad in listOf("../evil", "/abs", "a/b", "..", "", "evil\u0000dir", "ABCXYZ".padEnd(32, '0'))) {
                val part = JSONObject().put(bad, JSONObject()
                    .put("index", java.util.Base64.getEncoder().encodeToString("{}".toByteArray()))
                    .put("files", JSONObject()))
                assertFalse("folder $bad must be refused", store.picturesPartWellFormed(part))
                try {
                    store.restorePictures(part)
                    fail("restorePictures must refuse folder $bad")
                } catch (_: Exception) {
                }
            }
            val goodFolder = "a".repeat(31) + "f"
            val part = JSONObject().put(goodFolder, JSONObject()
                .put("index", java.util.Base64.getEncoder().encodeToString("{}".toByteArray()))
                .put("files", JSONObject().put("0.bin", java.util.Base64.getEncoder().encodeToString(byteArrayOf(1)))))
            assertTrue(store.picturesPartWellFormed(part))
            for (badFile in listOf("../prefs.xml", "/abs.bin", "a/b.bin", "..", "", ".bin", "x.bin", "0.bin.exe")) {
                val badPart = JSONObject().put(goodFolder, JSONObject()
                    .put("index", java.util.Base64.getEncoder().encodeToString("{}".toByteArray()))
                    .put("files", JSONObject().put(badFile, java.util.Base64.getEncoder().encodeToString(byteArrayOf(1)))))
                assertFalse("file $badFile must be refused", store.picturesPartWellFormed(badPart))
                try {
                    store.restorePictures(badPart)
                    fail("restorePictures must refuse file $badFile")
                } catch (_: Exception) {
                }
            }
        } finally {
            assertEquals("sentinel outside must stay untouched", "untouched", outside.readText())
            outside.delete()
        }
        assertEquals("nothing may be written outside or inside", 0, folder.root.listFiles().orEmpty().size)
    }
}