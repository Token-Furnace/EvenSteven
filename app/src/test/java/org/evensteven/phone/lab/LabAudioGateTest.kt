package org.evensteven.phone.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * #845 gating: debug-only, per-account allowlist, SIM-safe and confined to
 * the app files dir. Pure JVM, no Android.
 */
class LabAudioGateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var source: File
    private val accounts = listOf(
        LabAccountRef("acc-1", "alice"),
        LabAccountRef("acc-2", "bob"),
        // A username that is another account's id: the exact id must win.
        LabAccountRef("acc-9", "acc-2"),
        LabAccountRef("acc-3", "shared"),
        LabAccountRef("acc-4", "shared"),
    )

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files")
        source = File(filesDir, "lab-audio/source.wav").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(64) { it.toByte() })
        }
    }

    private fun validate(
        debug: Boolean = true,
        selector: String = "acc-1",
        src: String = source.absolutePath,
        loop: Boolean = true,
        record: String? = null,
    ) = LabAudioGate.validate(
        debugBuild = debug,
        filesDir = filesDir,
        accounts = accounts,
        accountSelector = selector,
        sourcePath = src,
        loop = loop,
        recordPath = record,
    )

    private fun rejection(result: LabAudioCommandResult): LabAudioRejection =
        (result as LabAudioCommandResult.Rejected).reason

    @Test
    fun `release build is rejected before anything else`() {
        assertEquals(
            LabAudioRejection.DEBUG_ONLY,
            rejection(validate(debug = false, selector = "nope", src = "/etc/passwd"))
        )
    }

    @Test
    fun `blank account selector is rejected`() {
        assertEquals(LabAudioRejection.ACCOUNT_BLANK, rejection(validate(selector = "  ")))
    }

    @Test
    fun `account not configured as a SIP account is rejected`() {
        assertEquals(LabAudioRejection.ACCOUNT_UNKNOWN, rejection(validate(selector = "nope")))
    }

    @Test
    fun `SIM call id can never select a lab account`() {
        // Cellular calls live in CellularCallManager with `cell_...` ids and
        // never reach a SIP engine; the selector gate refuses them anyway.
        assertEquals(LabAudioRejection.ACCOUNT_UNKNOWN, rejection(validate(selector = "cell_1234")))
    }

    @Test
    fun `ambiguous username is refused instead of picking one`() {
        assertEquals(LabAudioRejection.ACCOUNT_AMBIGUOUS, rejection(validate(selector = "shared")))
    }

    @Test
    fun `unique username resolves to its account id`() {
        val result = validate(selector = "alice") as LabAudioCommandResult.Accepted
        assertEquals("acc-1", result.config.accountId)
    }

    @Test
    fun `exact account id wins over a username match`() {
        val result = validate(selector = "acc-2") as LabAudioCommandResult.Accepted
        assertEquals("acc-2", result.config.accountId)
    }

    @Test
    fun `blank source is rejected`() {
        assertEquals(LabAudioRejection.SOURCE_BLANK, rejection(validate(src = "")))
    }

    @Test
    fun `dot dot traversal outside files dir is rejected`() {
        val outside = File(filesDir.parentFile, "outside.wav").apply { writeBytes(ByteArray(8)) }
        assertTrue(outside.isFile)
        assertEquals(
            LabAudioRejection.SOURCE_OUTSIDE_FILES_DIR,
            rejection(validate(src = File(filesDir, "../outside.wav").absolutePath))
        )
    }

    @Test
    fun `sibling directory with the same prefix is rejected`() {
        val sibling = File(filesDir.parentFile, "${filesDir.name}-evil").apply { mkdirs() }
        val evil = File(sibling, "source.wav").apply { writeBytes(ByteArray(8)) }
        assertEquals(
            LabAudioRejection.SOURCE_OUTSIDE_FILES_DIR,
            rejection(validate(src = evil.absolutePath))
        )
    }

    @Test
    fun `symlink escaping files dir is rejected`() {
        val outside = File(filesDir.parentFile, "outside-link-target.wav").apply { writeBytes(ByteArray(8)) }
        val link = File(filesDir, "link.wav")
        if (!createSymlink(link, outside)) return // host without symlink support: covered by traversal test
        assertEquals(
            LabAudioRejection.SOURCE_OUTSIDE_FILES_DIR,
            rejection(validate(src = link.absolutePath))
        )
    }

    private fun createSymlink(link: File, target: File): Boolean = runCatching {
        java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath())
        true
    }.getOrDefault(false)

    @Test
    fun `missing source file is rejected`() {
        assertEquals(
            LabAudioRejection.SOURCE_MISSING,
            rejection(validate(src = File(filesDir, "absent.wav").absolutePath))
        )
    }

    @Test
    fun `unsupported source format is rejected`() {
        val txt = File(filesDir, "notes.txt").apply { writeText("x") }
        assertEquals(
            LabAudioRejection.SOURCE_UNSUPPORTED_FORMAT,
            rejection(validate(src = txt.absolutePath))
        )
    }

    @Test
    fun `record path outside files dir is rejected`() {
        assertEquals(
            LabAudioRejection.RECORD_OUTSIDE_FILES_DIR,
            rejection(validate(record = File(filesDir, "../rec.wav").absolutePath))
        )
    }

    @Test
    fun `record path must be wav`() {
        assertEquals(
            LabAudioRejection.RECORD_UNSUPPORTED_FORMAT,
            rejection(validate(record = File(filesDir, "rec.pcm").absolutePath))
        )
    }

    @Test
    fun `record path equal to source is rejected`() {
        assertEquals(
            LabAudioRejection.RECORD_EQUALS_SOURCE,
            rejection(validate(record = source.absolutePath))
        )
    }

    @Test
    fun `accepted config carries canonical paths and loop flag`() {
        val record = File(filesDir, "lab-audio/downlink.wav")
        val result = validate(
            src = File(filesDir, "lab-audio/sub/../source.wav").absolutePath,
            loop = false,
            record = record.absolutePath,
        ) as LabAudioCommandResult.Accepted
        assertEquals("acc-1", result.config.accountId)
        assertEquals(source.canonicalPath, result.config.sourcePath)
        assertEquals(record.canonicalPath, result.config.recordPath)
        assertEquals(false, result.config.loop)
    }

    @Test
    fun `no record path means no recording`() {
        val result = validate() as LabAudioCommandResult.Accepted
        assertNull(result.config.recordPath)
    }

    // ------------------------------------------------ call eligibility (#845)

    @Test
    fun `outgoing call to the echo test may use lab audio`() {
        assertNull(LabAudioGate.callRefusal(incoming = false, targetUser = "600"))
        // The resolver's user part is what the engine passes: sip:600@pbx -> 600.
        assertNull(LabAudioGate.callRefusal(incoming = false, targetUser = " 600 "))
    }

    @Test
    fun `outgoing call to any other number is refused`() {
        for (user in listOf("601", "6000", "600;1", "+1600", "600@pbx", "", "  ")) {
            assertEquals(
                "user=$user",
                LabAudioCallRefusal.TARGET_NOT_ECHO,
                LabAudioGate.callRefusal(incoming = false, targetUser = user)
            )
        }
    }

    @Test
    fun `missing target is refused`() {
        assertEquals(
            LabAudioCallRefusal.TARGET_NOT_ECHO,
            LabAudioGate.callRefusal(incoming = false, targetUser = null)
        )
    }

    @Test
    fun `echo normalization accepts spaces and one leading plus`() {
        assertEquals("600", LabAudioGate.normalizeEchoTarget(" 600 "))
        assertEquals("600", LabAudioGate.normalizeEchoTarget("6 00"))
        assertEquals("600", LabAudioGate.normalizeEchoTarget("+600"))
        assertEquals("1600", LabAudioGate.normalizeEchoTarget("+1600"))
        assertNull(LabAudioGate.callRefusal(incoming = false, targetUser = "+600"))
        assertEquals(
            LabAudioCallRefusal.TARGET_NOT_ECHO,
            LabAudioGate.callRefusal(incoming = false, targetUser = "6 01")
        )
    }

    @Test
    fun `incoming call is refused even from the echo test`() {
        assertEquals(
            LabAudioCallRefusal.INCOMING,
            LabAudioGate.callRefusal(incoming = true, targetUser = "600")
        )
        assertEquals(
            LabAudioCallRefusal.INCOMING,
            LabAudioGate.callRefusal(incoming = true, targetUser = null)
        )
    }
}
