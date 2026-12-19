package org.evensteven.phone.devfixture

import org.evensteven.phone.model.SipAccount
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * The small slice of the app's existing account store that the fixture import needs.
 * Implemented by a thin adapter over `SipAccountRepository`, so the debug path reuses the
 * one Keystore-encrypted store instead of introducing a second one.
 */
internal interface FixtureAccountStore {
    fun getAccounts(): List<SipAccount>

    /** False when the write was refused (issue #591 unreadable store). */
    fun saveAccount(account: SipAccount): Boolean

    /**
     * True when the store already holds an encrypted account blob that did not decrypt.
     * Writing in that state would replace possibly recoverable ciphertext with a fresh
     * blob, so the import fails closed instead of touching the store.
     */
    fun hasUndecryptableStore(): Boolean
}

/** Internal signal that a save was refused; caught inside [DebugSipFixtureImporter.run]. */
private class StoreSaveRefusedException : Exception()

/** Value-free result of one fixture run, reported to logcat. */
internal sealed interface FixtureRunResult {
    /** No staged file was present; nothing happened. */
    data object NoFixture : FixtureRunResult

    /** A valid fixture was consumed; [imported] lines added and [skippedExisting] were already present. */
    data class Imported(val imported: Int, val skippedExisting: Int) : FixtureRunResult

    /** The fixture was rejected; [reason] names a field path and never a fixture value. */
    data class Rejected(val reason: String) : FixtureRunResult

    /** The existing store could not be decrypted; the fixture was left in place for a retry. */
    data object SkippedUndecryptableStore : FixtureRunResult

    /** Anything unexpected; only the exception class is recorded. */
    data class Failed(val exceptionClass: String) : FixtureRunResult
}

/**
 * One-use, debug-only SIP account fixture ingestion.
 *
 * The staged file is read at most once and then deleted, whether the content was valid or
 * not, so a leftover file can never be silently re-imported later. The single exception is
 * [FixtureRunResult.SkippedUndecryptableStore], where the file is deliberately kept so the
 * operator can retry once the keystore recovers; nothing was written in that case.
 *
 * Existing accounts are only read, never modified or overwritten: lines whose identity is
 * already provisioned are skipped. All reporting is count- or reason-based, so no
 * credential reaches logcat.
 *
 * The class is plain Kotlin (no Android types), so the whole behaviour is covered by JVM
 * unit tests; the ContentProvider only supplies the file and the repository adapter.
 */
internal object DebugSipFixtureImporter {

    const val FIXTURE_FILE_NAME = "dev_sip_fixture.json"
    const val MAX_FIXTURE_BYTES = 256 * 1024

    /** Runs the fixture at [file] against [store]. Never throws. */
    fun run(file: File, store: FixtureAccountStore): FixtureRunResult {
        if (!file.exists()) return FixtureRunResult.NoFixture
        var consume = true
        return try {
            if (store.hasUndecryptableStore()) {
                consume = false
                FixtureRunResult.SkippedUndecryptableStore
            } else {
                ingest(file, store)
            }
        } catch (e: StoreSaveRefusedException) {
            // Issue #591: the store refused a write; keep the fixture for a
            // retry once the store is readable again, like the
            // undecryptable-store case above.
            consume = false
            FixtureRunResult.SkippedUndecryptableStore
        } catch (e: SipFixtureFormatException) {
            FixtureRunResult.Rejected(e.message.orEmpty())
        } catch (e: Exception) {
            FixtureRunResult.Failed(e.javaClass.simpleName)
        } finally {
            if (consume) {
                // One-use: the staged input is gone even when it was malformed or unreadable.
                runCatching { file.delete() }
            }
        }
    }

    private fun ingest(file: File, store: FixtureAccountStore): FixtureRunResult {
        val size = file.length()
        if (size < 1 || size > MAX_FIXTURE_BYTES.toLong()) {
            throw SipFixtureFormatException(
                "fixture must be between 1 byte and ${MAX_FIXTURE_BYTES / 1024} KiB in size"
            )
        }
        val bytes = ByteArray(size.toInt())
        DataInputStream(file.inputStream()).use { input ->
            input.readFully(bytes)
            if (input.read() != -1) throw SipFixtureFormatException("fixture changed while reading")
        }
        val text = StandardCharsets.UTF_8.newDecoder()
            .decode(ByteBuffer.wrap(bytes))
            .toString()
        val plan = SipFixtureImporter.plan(SipFixtureParser.parse(text), store.getAccounts())
        plan.accountsToImport.forEach { entry ->
            if (!store.saveAccount(entry.toSipAccount())) throw StoreSaveRefusedException()
        }
        return FixtureRunResult.Imported(plan.accountsToImport.size, plan.skippedExistingCount)
    }
}
