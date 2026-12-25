package org.evensteven.phone.remote

import org.evensteven.remotecontrol.HandledCommandKind
import org.evensteven.remotecontrol.HandledCommandRecord
import org.evensteven.remotecontrol.HandledCommandStoreUnavailableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * #854 fail-closed load seam for [RemoteControlHandledLedgerStore]: missing or truly
 * empty (0-byte) ledger files are legitimate boots that load empty; anything the strict
 * parser cannot prove intact throws [HandledCommandStoreUnavailableException] instead
 * of degrading to empty. Whitespace-only text is corrupt: the canonical empty ledger is
 * {"records":[]}, so only that exact intact document loads empty with zero records.
 */
class RemoteControlHandledLedgerStoreTest {

    private fun ledgerFile(dir: File): File = File(File(dir, "remote-control"), "handled-ledger.json")

    private fun storeWithLedger(content: String): RemoteControlHandledLedgerStore {
        val dir = Files.createTempDirectory("es-rc-ledger").toFile()
        val file = ledgerFile(dir)
        file.parentFile.mkdirs()
        file.writeText(content)
        return RemoteControlHandledLedgerStore(dir)
    }

    private fun expectUnavailable(content: String) {
        try {
            storeWithLedger(content).loadRecords()
            fail("corrupt ledger content must throw HandledCommandStoreUnavailableException: $content")
        } catch (_: HandledCommandStoreUnavailableException) {
            // fail-closed as designed; AssertionError from fail() propagates instead
        }
    }

    @Test
    fun missingAndTrulyEmptyFilesLoadEmptyAndProceed() {
        val dir = Files.createTempDirectory("es-rc-ledger-m").toFile()
        val store = RemoteControlHandledLedgerStore(dir)
        assertTrue("absent ledger loads empty (legitimate boot)", store.loadRecords().isEmpty())

        val file = ledgerFile(dir)
        file.parentFile.mkdirs()
        assertTrue(file.createNewFile())
        assertTrue("truly empty (0-byte) ledger loads empty (legitimate boot)", store.loadRecords().isEmpty())
    }

    @Test
    fun canonicalEmptyLedgerLoadsEmptyAndValidRecordsRoundtrip() {
        val store = storeWithLedger("{\"records\":[]}")
        assertTrue("canonical empty ledger is proven intact and loads empty", store.loadRecords().isEmpty())

        val dir = Files.createTempDirectory("es-rc-ledger-r").toFile()
        val store2 = RemoteControlHandledLedgerStore(dir)
        val rec = HandledCommandRecord(HandledCommandKind.NONCE, "key-1", "nonce-1", null, 12345L)
        store2.saveRecords(listOf(rec))
        val loaded = store2.loadRecords()
        assertEquals(1, loaded.size)
        assertEquals(rec, loaded.first())
    }

    @Test
    fun corruptLedgerTextThrowsUnavailableInsteadOfEmpty() {
        expectUnavailable("NOT-A-LEDGER {{{ garbage broken")
        expectUnavailable("{\"records\":[{\"kind\":\"nonce\",\"keyId\":\"k\",\"id\":\"n\",\"fi")
        expectUnavailable("   \n\t\n")
        expectUnavailable("{\"records\":[]} trailing")
        expectUnavailable("{\"records\":[{\"kind\":\"bogus\",\"keyId\":\"k\",\"id\":\"n\",\"fingerprintDigest\":null,\"expiresAtWallMs\":1}]}")
        expectUnavailable("{\"records\":[{\"kind\":\"nonce\",\"keyId\":\"k\",\"id\":\"n\",\"fingerprintDigest\":null,\"expiresAtWallMs\":\"x\"}]}")
        expectUnavailable("{\"wrong\":[]}")
    }
}