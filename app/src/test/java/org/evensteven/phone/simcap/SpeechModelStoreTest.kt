package org.evensteven.phone.simcap

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.MessageDigest

class SpeechModelStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun spec(data: ByteArray) = SpeechModelStore.Spec("m.bin", "https://example.invalid/m.bin",
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }, data.size.toLong())

    @Test fun goodDownloadIsInstalledAtomically() {
        val d = ByteArray(200_000) { (it * 7).toByte() }
        val st = SpeechModelStore(tmp.newFolder(), spec(d)); var last = 0L
        assertFalse(st.isInstalled())
        st.install(ByteArrayInputStream(d)) { last = it }
        assertTrue(st.isInstalled()); assertEquals(d.size.toLong(), last)
        assertFalse(java.io.File(st.file.parentFile, "m.bin.part").exists())
    }

    @Test fun corruptDownloadLeavesNothing() {
        val d = ByteArray(1000) { 1 }
        val st = SpeechModelStore(tmp.newFolder(), spec(d))
        try { st.install(ByteArrayInputStream(ByteArray(1000) { 2 })); fail() } catch (_: IOException) {}
        assertFalse(st.isInstalled()); assertEquals(0, st.file.parentFile.listFiles()!!.size)
    }

    @Test fun pinnedSpecIsTinyEn() {
        assertEquals(64, SpeechModelStore.TINY_EN.sha256.length); assertEquals(77_704_715L, SpeechModelStore.TINY_EN.sizeBytes)
    }
}
