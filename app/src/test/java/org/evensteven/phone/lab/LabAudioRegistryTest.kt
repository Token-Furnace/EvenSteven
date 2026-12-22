package org.evensteven.phone.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * #845: the adb-written per-account store. Debug gating, allowlist isolation
 * and the engine-driven active marker, without Android.
 */
class LabAudioRegistryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var source: File
    private val accounts = listOf(
        LabAccountRef("acc-1", "alice"),
        LabAccountRef("acc-2", "bob"),
    )

    @Before
    fun setUp() {
        LabAudioRegistry.clear(null, accounts)
        LabAudioRegistry.markInactive()
        filesDir = tmp.newFolder("files")
        source = File(filesDir, "lab-audio/source.wav").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(64))
        }
    }

    private fun configure(
        debug: Boolean = true,
        selector: String = "acc-1",
        record: String? = null,
    ) = LabAudioRegistry.configure(
        debugBuild = debug,
        filesDir = filesDir,
        accounts = accounts,
        accountSelector = selector,
        sourcePath = source.absolutePath,
        loop = true,
        recordPath = record,
    )

    @Test
    fun `release build cannot store a session`() {
        val result = configure(debug = false)
        assertEquals(
            LabAudioRejection.DEBUG_ONLY,
            (result as LabAudioCommandResult.Rejected).reason
        )
        assertNull(LabAudioRegistry.configFor("acc-1"))
    }

    @Test
    fun `configured account is the only one affected`() {
        configure(selector = "acc-1")
        assertNotNull(LabAudioRegistry.configFor("acc-1"))
        // Non-lab SIP account, and a SIM/cellular id, both miss the allowlist.
        assertNull(LabAudioRegistry.configFor("acc-2"))
        assertNull(LabAudioRegistry.configFor("cell_1234"))
    }

    @Test
    fun `clear removes one account or all`() {
        configure(selector = "acc-1")
        configure(selector = "acc-2")
        LabAudioRegistry.clear("acc-1", accounts)
        assertNull(LabAudioRegistry.configFor("acc-1"))
        assertNotNull(LabAudioRegistry.configFor("acc-2"))
        LabAudioRegistry.clear(null, accounts)
        assertNull(LabAudioRegistry.configFor("acc-2"))
    }

    @Test
    fun `armed state covers a configured session and an active lab call only`() {
        assertNull("nothing armed before configure", LabAudioRegistry.configFor("acc-1"))
        assertFalse(LabAudioRegistry.isArmedFor("acc-1"))
        configure(selector = "acc-1")
        assertTrue(LabAudioRegistry.isArmedFor("acc-1"))
        assertFalse(LabAudioRegistry.isArmedFor("acc-2"))
        LabAudioRegistry.clear("acc-1", accounts)
        assertFalse(LabAudioRegistry.isArmedFor("acc-1"))
        // An in-flight lab call keeps the account armed even if the adb
        // session was cleared underneath it.
        LabAudioRegistry.markActive(
            LabAudioConfig("acc-1", "/files/lab-audio/source.wav", loop = true, recordPath = null)
        )
        assertTrue(LabAudioRegistry.isArmedFor("acc-1"))
        LabAudioRegistry.markInactive()
        assertFalse(LabAudioRegistry.isArmedFor("acc-1"))
    }

    @Test
    fun `active marker follows only the engine confirmation`() {
        configure(record = File(filesDir, "lab-audio/downlink.wav").absolutePath)
        assertNull("configuration alone must not show the badge", LabAudioRegistry.active.value)
        val config = LabAudioRegistry.configFor("acc-1")!!
        LabAudioRegistry.markActive(config)
        assertEquals(
            LabAudioRegistry.Active("acc-1", "source.wav", recording = true),
            LabAudioRegistry.active.value
        )
        LabAudioRegistry.markInactive()
        assertNull(LabAudioRegistry.active.value)
    }
}
