package org.evensteven.phone.scamcallcheck

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.util.Log
import org.evensteven.phone.BuildConfig
import java.io.File

/**
 * ES-PEI23 OFFLINE TRANSPORT FIXTURE process-start binder (lab-only, proof
 * variant): at every app process start the lab build binds the fixture
 * transport BEFORE any lookup can run, closing the restart race where an
 * unbound process could fall through to the production REAL HTTP transport.
 *
 * - arm flag present and well-formed (keep=1) -> [OfflineScamTransport] re-armed
 *   from the persisted five values (restart-persistent live binding; counters
 *   reset honestly in-process);
 * - flag absent, corrupt, unreadable or malformed -> OFF-equivalent
 *   [ZeroOfflineTransport] fake-or-nothing default: zero GETs, unavailable
 *   fail-closed, NEVER real HTTP in the lab build, never default-armed synthetic
 *   verdicts (no unearned positive from flag defaults);
 * - any startup failure -> hard fail-closed: the fail-closed zero transport is
 *   bound FIRST (NEVER null -> NEVER the production REAL HTTP fallback) and the
 *   init exception is rethrown so the process start dies loudly (kill) instead
 *   of silently continuing unbound.
 *
 * Production default untouched: this provider compiles ONLY into the
 * smsRoleProof proof variant manifest (never default/release); it refuses
 * unless DEBUG && SMS_ROLE_PROOF, so release proof builds keep the REAL HTTP
 * default exactly as production.
 */
class ScamFixtureInitProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        try {
            if (!BuildConfig.DEBUG || !BuildConfig.SMS_ROLE_PROOF) {
                runCatching { Log.w(TAG, "fixture_scam init refused: not the lab proof build") }
                return false
            }
            val filesDir = runCatching { context?.filesDir }.getOrNull()
            val line = ScamFixtureBinder.bindAtStartup(filesDir)
            runCatching { Log.i(TAG, line) }
        } catch (t: Throwable) {
            // Hard fail-closed: [ScamFixtureBinder] has already bound the
            // fail-closed zero transport before throwing, so testTransport is
            // NEVER null here and the production REAL HTTP fallback can never
            // stand in the lab build. Rethrow: the process start dies loudly
            // (kill) rather than continuing unbound or silently half-bound.
            runCatching { Log.w(TAG, "fixture_scam init hard fail-closed: ${t::class.simpleName}: ${t.message}") }
            throw IllegalStateException("fixture_scam init failed closed", t)
        }
        return true
    }

    // ContentProvider plumbing, unused (init-only provider)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val TAG = "EvenStevenScamFixture"
    }
}
