package org.evensteven.phone.service.captionmodel

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import org.evensteven.phone.service.captionmodel.CaptionModelDownloader.Body
import org.evensteven.phone.service.captionmodel.CaptionModelDownloader.Open
import org.evensteven.phone.service.captionmodel.CaptionModelDownloader.Outcome
import org.evensteven.phone.service.captionmodel.CaptionModelDownloader.Reason
import org.evensteven.phone.service.captionmodel.CaptionModelStager
import org.evensteven.phone.service.moonshine.MoonshineModelManifest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The one-time model download of release builds (#834), against a fake server: the
 * shared caption-model downloader/stager every pack uses. */
class CaptionModelDownloaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val files = linkedMapOf(
        "a.ort" to ByteArray(200_000) { (it % 251).toByte() },
        "b.json" to "{}".toByteArray(),
    )
    private val requests = mutableListOf<Pair<String, Long>>()
    private val dir: File by lazy { File(tmp.root, "models/en") }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    /** A server that honours "Range" (206) unless [ranges] is false (200, whole file). */
    private fun server(ranges: Boolean = true, content: Map<String, ByteArray> = files) =
        Open { name, offset ->
            requests += name to offset
            val all = content.getValue(name)
            if (ranges && offset > 0) {
                Body(ByteArrayInputStream(all.copyOfRange(offset.toInt(), all.size)), resumed = true)
            } else {
                Body(ByteArrayInputStream(all), resumed = false)
            }
        }

    private fun downloader(open: Open, free: Long = Long.MAX_VALUE) = CaptionModelDownloader(
        open = open,
        hashes = files.mapValues { sha(it.value) },
        sizes = files.mapValues { it.value.size.toLong() },
        freeBytes = { free },
    )

    private fun staged() = CaptionModelStager(files.mapValues { sha(it.value) }).isStaged(dir)

    private fun part(name: String) = File(dir, "$name.part")

    @Test
    fun `complete download is verified, staged and reports full progress`() {
        var last = 0L
        val outcome = downloader(server()).download(dir, onProgress = { last = it })

        assertEquals(Outcome.Ready, outcome)
        assertTrue(staged())
        assertEquals(files.values.sumOf { it.size.toLong() }, last)
        files.forEach { (name, bytes) -> assertArrayEquals(bytes, File(dir, name).readBytes()) }
        assertFalse(part("a.ort").exists())
    }

    @Test
    fun `a staged model makes no request`() {
        downloader(server()).download(dir)
        requests.clear()

        assertEquals(Outcome.Ready, downloader(server()).download(dir))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `a lost connection keeps the part and the next run asks for the rest`() {
        val broken = Open { name, offset ->
            requests += name to offset
            Body(BreaksAfter(files.getValue(name), 70_000), resumed = false)
        }
        assertEquals(Outcome.Failed(Reason.NETWORK), downloader(broken).download(dir))
        val kept = part("a.ort").length()
        assertTrue("kept $kept", kept in 1L until 200_000L)
        assertFalse(staged())

        requests.clear()
        assertEquals(Outcome.Ready, downloader(server()).download(dir))
        assertEquals("a.ort" to kept, requests.first())
        assertTrue(staged())
    }

    @Test
    fun `a server that ignores the range starts the file again`() {
        dir.mkdirs()
        part("a.ort").writeBytes(ByteArray(5_000) { 9 })

        assertEquals(Outcome.Ready, downloader(server(ranges = false)).download(dir))
        assertEquals("a.ort" to 5_000L, requests.first())
        assertArrayEquals(files.getValue("a.ort"), File(dir, "a.ort").readBytes())
    }

    @Test
    fun `a changed file on the server is refused and nothing of it stays`() {
        val changed = files + ("a.ort" to ByteArray(200_000) { 1 })

        assertEquals(
            Outcome.Failed(Reason.CORRUPT),
            downloader(server(content = changed)).download(dir),
        )
        assertFalse(File(dir, "a.ort").exists())
        assertFalse(part("a.ort").exists())
        assertFalse(staged())
    }

    @Test
    fun `a file longer than pinned is refused`() {
        val longer = files + ("a.ort" to files.getValue("a.ort") + ByteArray(10))

        assertEquals(
            Outcome.Failed(Reason.CORRUPT),
            downloader(server(content = longer)).download(dir),
        )
        assertFalse(part("a.ort").exists())
    }

    @Test
    fun `right size but wrong content on disk is dropped, then a retry repairs it`() {
        downloader(server()).download(dir)
        dir.listFiles()!!.filter { it.name !in files }.forEach { it.delete() }
        File(dir, "a.ort").writeBytes(ByteArray(200_000) { 1 })

        assertEquals(Outcome.Failed(Reason.CORRUPT), downloader(server()).download(dir))
        assertFalse(File(dir, "a.ort").exists())
        assertEquals(Outcome.Ready, downloader(server()).download(dir))
        assertTrue(staged())
    }

    @Test
    fun `too little free space fails before any request`() {
        assertEquals(
            Outcome.Failed(Reason.NO_SPACE),
            downloader(server(), free = 10_000L).download(dir),
        )
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `cancel keeps what arrived and stages nothing`() {
        var seen = 0L
        val outcome = downloader(server()).download(
            dir,
            isCancelled = { seen > 0 },
            onProgress = { seen = it },
        )

        assertEquals(Outcome.Cancelled, outcome)
        assertTrue(part("a.ort").length() > 0)
        assertFalse(staged())
    }

    @Test
    fun `a connection closed by cancel is a cancel, not a network failure`() {
        val broken = Open { name, _ -> Body(BreaksAfter(files.getValue(name), 0), resumed = false) }
        var asked = 0
        // Not cancelled when the read starts, cancelled when it fails.
        val outcome = downloader(broken).download(dir, isCancelled = { asked++ > 0 })
        assertEquals(Outcome.Cancelled, outcome)
    }

    @Test
    fun `an unreachable server is a network failure`() {
        val offline = Open { _, _ -> throw IOException("offline") }
        assertEquals(Outcome.Failed(Reason.NETWORK), downloader(offline).download(dir))
    }

    @Test
    fun `the pinned manifest names the same files everywhere and uses https`() {
        assertEquals(MoonshineModelManifest.FILES.toSet(), MoonshineModelManifest.SHA256.keys)
        assertEquals(MoonshineModelManifest.FILES.toSet(), MoonshineModelManifest.SIZES.keys)
        assertTrue(MoonshineModelManifest.BASE_URL.startsWith("https://"))
    }

    private class BreaksAfter(private val bytes: ByteArray, private val limit: Int) : InputStream() {
        private var at = 0

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at >= limit) throw IOException("connection reset")
            val n = minOf(len, limit - at)
            bytes.copyInto(b, off, at, at + n)
            at += n
            return n
        }
    }
}
