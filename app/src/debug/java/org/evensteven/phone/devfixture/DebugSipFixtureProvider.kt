package org.evensteven.phone.devfixture

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.util.Log
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.messaging.MessageRelayConfig
import org.evensteven.phone.model.SipAccount
import org.json.JSONObject
import java.io.File

/**
 * Debug-only one-use SIP account fixture entry point.
 *
 * This provider exists only in the `debug` source set: `app/src/debug/AndroidManifest.xml`
 * declares it, so a release build never merges the component and never compiles this class.
 * It is not exported, has no intent filter and no permission, and exposes no URI methods —
 * the ContentProvider is used purely because its `onCreate` runs before
 * `EvenStevenApp.onCreate`, which lets staged accounts land in the existing
 * `SipAccountRepository` before SIP registration is wired up.
 *
 * The developer stages `files/dev_sip_fixture.json` with `adb shell run-as`, which only
 * works on a debuggable install. The file is consumed exactly once and removed. There is no
 * network path and no second credential store: the app's own repository is used.
 */
class DebugSipFixtureProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        try {
            importStagedFixture(
                ctx,
                SipAccountRepository(ctx),
                File(ctx.filesDir, DebugSipFixtureImporter.FIXTURE_FILE_NAME)
            )
        } catch (e: Exception) {
            // A debug helper must never take the app down at startup.
            Log.w(TAG, "Fixture import failed: ${e.javaClass.simpleName}")
        }
        importStagedRelay(ctx)
        return true
    }

    /**
     * Debug-only, one use: `files/dev_message_relay.json` gives the line with
     * that SIP username its message relay (issue #42). The token opens one test
     * number's messages; there is no field for a provider login.
     */
    private fun importStagedRelay(ctx: Context) {
        val file = File(ctx.filesDir, "dev_message_relay.json")
        if (!file.exists()) return
        try {
            val json = JSONObject(file.readText())
            val repository = SipAccountRepository(ctx)
            val account = repository.getAccounts().first { it.username == json.getString("username") }
            val relay = MessageRelayConfig(json.getString("url"), json.getString("token"), json.optString("cert"))
            require(relay.isUsable)
            repository.setMessageRelay(account.id, relay)
            Log.i(TAG, "Message relay set for one line")
        } catch (e: Exception) {
            Log.w(TAG, "Message relay rejected: ${e.javaClass.simpleName}")
        } finally {
            file.delete()
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        private const val TAG = "EvenStevenDevFixture"

        /**
         * Runs one fixture pass and reports a value-free outcome. Kept separate from
         * [onCreate] so it can be verified on-device and reasoned about in isolation.
         */
        fun importStagedFixture(context: Context, repository: SipAccountRepository, file: File) {
            val store = object : FixtureAccountStore {
                override fun getAccounts(): List<SipAccount> = repository.getAccounts()
                override fun saveAccount(account: SipAccount): Boolean =
                    repository.saveAccount(account)

                // Issue #591: the repository itself now tracks whether an
                // existing blob could not be decrypted/parsed at load, so
                // an absent file, a real empty store and a failure are no
                // longer conflated. Refused saves also fail closed in
                // DebugSipFixtureImporter.
                override fun hasUndecryptableStore(): Boolean = repository.isStoreUnreadable
            }
            when (val result = DebugSipFixtureImporter.run(file, store)) {
                FixtureRunResult.NoFixture -> Unit
                is FixtureRunResult.Imported -> Log.i(
                    TAG,
                    "Imported ${result.imported} line(s), skipped " +
                        "${result.skippedExisting} already provisioned line(s)"
                )
                is FixtureRunResult.Rejected -> Log.w(TAG, "Fixture rejected: ${result.reason}")
                FixtureRunResult.SkippedUndecryptableStore ->
                    Log.w(TAG, "Skipped: existing account store could not be decrypted; fixture kept")
                is FixtureRunResult.Failed -> Log.w(TAG, "Fixture import failed: ${result.exceptionClass}")
            }
        }
    }
}
