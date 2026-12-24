package org.evensteven.phone.scamcallcheck

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.evensteven.phone.BuildConfig
import java.io.File

/**
 * ES-PEI23 OFFLINE TRANSPORT FIXTURE receiver (lab-only, proof variant).
 *
 * Arms/clears/reads back the offline synthetic transport for consent-on
 * verdict-path lab legs ONLY: explicit broadcasts behind the signature
 * permission [PERMISSION] so no other app intent can arm/clear/read the
 * fixture; proof-variant manifest (app/src/smsRoleProof merges into the
 * smsRoleProof build only, never the default/release manifest); the receiver
 * re-checks BuildConfig.DEBUG and refuses anything else - a release build logs
 * and ignores. Control stays with authorized Hands (same lab signer).
 *
 * CLEAR never restores REAL HTTP in the lab build: it binds the fake-or-nothing
 * [ZeroOfflineTransport] (zero GETs, unavailable fail-closed) so the lab build
 * can never fall through to the production transport in any disarm or restart
 * race; [ScamFixtureInitProvider] rebinds at every process start the same way
 * (well-formed flag -> OfflineScamTransport re-arm restart-persistent; flag
 * absent / corrupt / malformed -> OFF-equivalent zero transport, never
 * default-armed synthetic verdicts). Production default untouched: outside the proof variant
 * testTransport stays null and the REAL HTTP default stands.
 *
 * Arm:        adb shell am broadcast -a org.evensteven.phone.scamcallcheck.LAB_ARM_SCAM_TRANSPORT \
 *               -n <pkg>/org.evensteven.phone.scamcallcheck.OfflineScamTransportReceiver \
 *               --es mode verdict --el delay_ms 0 --ei code 200 --es risk suspicious --ei report_count 3 --ei keep 1
 * Clear:      ... LAB_CLEAR_SCAM_TRANSPORT ...
 * Read back:  ... LAB_GET_SCAM_TRANSPORT ... -> logcat tag EvenStevenScamFixture line(s) +
 *             filesDir/scam_transport_fixture.txt (run-as readable in debug builds).
 *
 * Modes: verdict (suspicious verdict, default), clean (risk clean), unavailable
 * (non-200, fail-open no verdict), malformed (200 unparseable body, fail-closed
 * discard), wrongdigits (200 other-number body, fail-closed discard).
 * delay_ms delays the synthetic GET on the fixture executor (delayed-lookup
 * verdict case); keep=1 persists the arm flag so a kill relaunch re-arms
 * restart-persistent (live binding after restart); egress isolation
 * restart-persistence itself is the guest firewall's (iptables md5 unchanged,
 * kill relaunch still offline) - proven outside this process.
 */
class OfflineScamTransportReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) {
            runCatching { Log.w(TAG, "fixture_scam ignored: release build") }
            return
        }
        if (!BuildConfig.SMS_ROLE_PROOF) {
            runCatching { Log.w(TAG, "fixture_scam ignored: not the proof variant") }
            return
        }
        val action = intent.action ?: return
        when (action) {
            ACTION_ARM -> arm(context, intent)
            ACTION_CLEAR -> clear(context)
            ACTION_GET -> readback(context)
            else -> runCatching { Log.w(TAG, "fixture_scam ignored: unknown action=$action") }
        }
    }

    private fun arm(context: Context, intent: Intent) {
        val mode = intent.getStringExtra(EXTRA_MODE)?.trim()?.lowercase().orEmpty()
        if (mode.isEmpty()) {
            runCatching { Log.w(TAG, "fixture_scam arm ignored: missing mode") }
            return
        }
        val delayMs = intent.getLongExtra(EXTRA_DELAY_MS, 0L).coerceIn(0L, 10_000L)
        val code = intent.getIntExtra(EXTRA_CODE, 200)
        val risk = intent.getStringExtra(EXTRA_RISK)?.trim()?.lowercase().orEmpty()
            .takeIf { it.isNotEmpty() } ?: "suspicious"
        val reportCount = intent.getIntExtra(EXTRA_REPORT_COUNT, 3).coerceIn(0, 1000)
        val keep = intent.getIntExtra(EXTRA_KEEP, 0) == 1
        val transport = OfflineScamTransport(mode, delayMs, code, risk, reportCount)
        // Test-harness seam only: rebind the cached engine so the next lookup
        // binds the fake BEFORE init; production unarmed path never runs this.
        ScamCallCheckLookups.resetEngineForTest()
        ScamCallCheckLookups.testTransport = transport
        val persistOk = if (keep) {
            writeFlagHonest(context, mode, delayMs, code, risk, reportCount)
        } else {
            deleteFlagHonest(context)
        }
        if (persistOk) {
            runCatching { Log.i(TAG, transport.stateLine(armed = true, "arm keep=$keep")) }
            readbackFile(context, transport.stateLine(armed = true, "arm keep=$keep"))
        } else {
            // Flag write/delete failure handled honestly: FAILURE surfaced,
            // never success-on-failure. keep=1 without a written flag means
            // restart is NOT persistent; keep=0 with an undeleted flag means a
            // restart could re-arm - retry ARM/CLEAR until the error clears.
            runCatching { Log.w(TAG, "fixture_scam arm FAILED flag persist error keep=$keep restart_state_unsafe retry") }
            readbackFile(context, "fixture_scam arm FAILURE flag persist error keep=$keep restart_state_unsafe retry")
        }
    }

    private fun clear(context: Context) {
        ScamCallCheckLookups.resetEngineForTest()
        // NEVER restore REAL HTTP in the lab build: fake-or-nothing zero transport
        // bound FIRST so the disarm window is fail-closed even if deletion fails.
        ScamCallCheckLookups.testTransport = ZeroOfflineTransport()
        val deleted = deleteFlagHonest(context)
        if (deleted) {
            runCatching { Log.i(TAG, "fixture_scam cleared armed=false fake_or_nothing=true never_real_http=true") }
            readbackFile(context, "fixture_scam cleared armed=false fake_or_nothing=true never_real_http=true")
        } else {
            // Deletion failure handled honestly: FAILURE surfaced, never
            // success-on-failure. The fixture stays fail-closed (zero transport
            // bound above); the arm flag still present means a process restart
            // could re-arm, so Hands must retry CLEAR - the error line says so.
            runCatching { Log.w(TAG, "fixture_scam clear FAILED flag deletion error fixture stays zero fail-closed retry CLEAR restart_rearm_possible=true") }
            readbackFile(context, "fixture_scam clear FAILURE flag deletion error fixture zero fail-closed retry CLEAR restart_rearm_possible=true")
        }
    }

    private fun readback(context: Context) {
        val transport = ScamCallCheckLookups.testTransport
        val line = when (transport) {
            is OfflineScamTransport -> transport.stateLine(armed = true, "readback in_process")
            is ZeroOfflineTransport -> transport.stateLine() + " readback in_process zero_transport"
            else -> "fixture_scam armed=false unbound_fallback zero_transport_bound=false never_real_http=unknown"
        }
        val flag = flagFile(context)
        val flagNote = if (flag.exists()) " arm_flag_present_restart_rearm_pending=true" else " arm_flag_present=false"
        runCatching { Log.i(TAG, line + flagNote) }
        readbackFile(context, line + flagNote)
    }

    private fun readbackFile(context: Context, line: String) {
        runCatching {
            context.filesDir.resolve(READBACK_FILE).writeText(line + "\n")
        }
    }

    private fun flagFile(context: Context): File = File(context.filesDir, ARM_FLAG_FILE)

    private fun writeFlagHonest(context: Context, mode: String, delayMs: Long, code: Int, risk: String, reportCount: Int): Boolean {
        val f = flagFile(context)
        return runCatching {
            f.writeText(
                """{"mode":"$mode","delay_ms":$delayMs,"code":$code,"risk":"$risk","report_count":$reportCount}"""
            )
            f.exists() && f.readText().isNotBlank()
        }.getOrElse { false }
    }

    private fun deleteFlagHonest(context: Context): Boolean {
        val f = flagFile(context)
        if (!f.exists()) return true
        return runCatching { f.delete() }.getOrElse { false } && !f.exists()
    }

    companion object {
        const val ACTION_ARM = "org.evensteven.phone.scamcallcheck.LAB_ARM_SCAM_TRANSPORT"
        const val ACTION_CLEAR = "org.evensteven.phone.scamcallcheck.LAB_CLEAR_SCAM_TRANSPORT"
        const val ACTION_GET = "org.evensteven.phone.scamcallcheck.LAB_GET_SCAM_TRANSPORT"
        const val EXTRA_MODE = "mode"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val EXTRA_CODE = "code"
        const val EXTRA_RISK = "risk"
        const val EXTRA_REPORT_COUNT = "report_count"
        const val EXTRA_KEEP = "keep"
        const val PERMISSION = "org.evensteven.phone.scamcallcheck.LAB_FIXTURE_CONTROL"
        private const val READBACK_FILE = "scam_transport_fixture.txt"
        private const val ARM_FLAG_FILE = "scam_transport_arm_flag.json"
        private const val TAG = "EvenStevenScamFixture"
    }
}
