package org.evensteven.phone.service.moonshine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

/**
 * DESIGN-B 4 model provisioning at unit level: copy with SHA-256 verify,
 * atomic sentinel, re-stage on tamper, typed failure on hash mismatch or a
 * missing bundle. The Android asset opener is replaced by a map.
 */
class MoonshineModelStagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val bundled = mapOf(
        "adapter.ort" to ByteArray(64) { (it * 3).toByte() },
        "encoder.ort" to ByteArray(128) { (it * 5).toByte() },
        "streaming_config.json" to """{"arch":"medium-streaming"}""".toByteArray(),
    )
    private val hashes = bundled.mapValues { (_, bytes) -> sha256(bytes) }
    private val stager = MoonshineModelStager(expectedHashes = hashes)
    private val target: File get() = File(tmp.root, "models/moonshine/medium-streaming-en")

    private fun opener(bytes: Map<String, ByteArray> = bundled): (String) -> java.io.InputStream? =
        { name -> bytes[name]?.let { ByteArrayInputStream(it) } }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    @Test
    fun stagesEveryFileAndWritesSentinel() {
        val outcome = stager.stage(opener(), target)
        assertTrue(outcome is MoonshineModelStager.Outcome.Ready)
        val ready = outcome as MoonshineModelStager.Outcome.Ready
        assertEquals(bundled.keys, ready.copied.toSet())
        for ((name, bytes) in bundled) {
            assertEquals(name, bytes.toList(), File(target, name).readBytes().toList())
        }
        assertTrue("sentinel written", File(target, ".staged").isFile)
        assertTrue(stager.isStaged(target))
    }

    @Test
    fun secondStageSkipsAfterSentinel() {
        stager.stage(opener(), target)
        val again = stager.stage(opener(), target)
        val ready = again as MoonshineModelStager.Outcome.Ready
        assertTrue("nothing recopied", ready.copied.isEmpty())
        assertEquals(bundled.keys, ready.verified.toSet())
    }

    @Test
    fun hashMismatchFailsAndLeavesNoSentinel() {
        val bad = bundled + ("encoder.ort" to ByteArray(128) { 1 })
        val outcome = stager.stage(opener(bad), target)
        assertTrue(outcome is MoonshineModelStager.Outcome.Failed)
        assertEquals(
            "model file hash mismatch: encoder.ort",
            (outcome as MoonshineModelStager.Outcome.Failed).reason,
        )
        assertTrue("no sentinel on failure", !File(target, ".staged").exists())
        assertTrue("bad file never renamed into place", !File(target, "encoder.ort").exists())
    }

    @Test
    fun missingBundleFailsTyped() {
        val partial = bundled - "encoder.ort"
        val outcome = stager.stage(opener(partial), target)
        assertEquals(
            "model file not bundled: encoder.ort",
            (outcome as MoonshineModelStager.Outcome.Failed).reason,
        )
    }

    @Test
    fun tamperedFileIsRestaged() {
        stager.stage(opener(), target)
        File(target, "adapter.ort").writeBytes(ByteArray(10))
        val again = stager.stage(opener(), target)
        val ready = again as MoonshineModelStager.Outcome.Ready
        assertEquals(listOf("adapter.ort"), ready.copied)
    }

    @Test
    fun sentinelIsInvalidWhenAFileDisappears() {
        stager.stage(opener(), target)
        File(target, "encoder.ort").delete()
        assertTrue(!stager.isStaged(target))
    }
}
