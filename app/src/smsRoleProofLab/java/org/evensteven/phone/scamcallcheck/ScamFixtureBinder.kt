package org.evensteven.phone.scamcallcheck

import java.io.File

/**
 * ES-PEI23 OFFLINE TRANSPORT FIXTURE process-start binding core (lab-only,
 * proof variant; compiles ONLY into the smsRoleProof proof variant, never the
 * default/release/production builds).
 *
 * Hard fail-closed startup contract, in order:
 * 1. the fail-closed fake-or-nothing [ZeroOfflineTransport] is bound FIRST, so
 *    testTransport is NEVER null across this function - the production
 *    `testTransport ?: ScamCallCheckHttpTransport()` REAL HTTP fallback can
 *    never stand in the lab build, on any failure path;
 * 2. arm flag present AND strictly well-formed -> [OfflineScamTransport]
 *    re-armed from the persisted five values (restart-persistent live
 *    binding);
 * 3. flag absent / corrupt / unreadable / malformed -> OFF-equivalent: the zero
 *    transport stays bound, NO synthetic verdicts, NO default-armed
 *    [OfflineScamTransport] defaults (never an unearned positive from flag
 *    defaults);
 * 4. any startup failure (no filesDir, unreadable tree, unexpected throw) ->
 *    the zero transport stays bound and an IllegalStateException is thrown so
 *    the process start dies loudly (kill) instead of continuing unbound.
 *
 * Consent-on synthetic legs keep ZERO external egress by construction: the bound
 * transports open no socket and touch no network (invariant counters
 * external_attempts=0 in-process; guest firewall REJECT outside).
 */
internal object ScamFixtureBinder {

    const val ARM_FLAG_FILE = "scam_transport_arm_flag.json"

    private val KNOWN_MODES = setOf("verdict", "clean", "unavailable", "malformed", "wrongdigits")

    /** Returns the bound-transport state line; throws on startup failure AFTER fail-closed binding. */
    fun bindAtStartup(filesDir: File?): String {
        // 1. fail-closed default FIRST: NEVER null -> NEVER real-HTTP fallback.
        ScamCallCheckLookups.resetEngineForTest()
        val zero = ZeroOfflineTransport()
        ScamCallCheckLookups.testTransport = zero
        val dir = filesDir ?: throw IllegalStateException("fixture_scam init: no filesDir (hard fail-closed)")
        val flag = File(dir, ARM_FLAG_FILE)
        val present = try {
            flag.exists()
        } catch (t: Throwable) {
            throw IllegalStateException("fixture_scam init: arm flag unreadable (hard fail-closed)", t)
        }
        if (!present) {
            // OFF-equivalent default: zero GETs, unavailable fail-closed, never real HTTP.
            return zero.stateLine() + " arm_flag_absent=true off_equivalent=true never_default_armed=true no_synthetic_verdicts=true"
        }
        val five = readFlagStrict(flag)
        if (five == null) {
            // corrupt / unreadable / malformed flag: OFF-equivalent, no defaults, no verdicts.
            return zero.stateLine() + " arm_flag_corrupt=true off_equivalent=true never_default_armed=true no_synthetic_verdicts=true"
        }
        val transport = OfflineScamTransport(five.mode, five.delayMs, five.code, five.riskLevel, five.reportCount)
        ScamCallCheckLookups.testTransport = transport
        return transport.stateLine(armed = true, "init restart_rearm=true")
    }

    /**
     * Strict five-value flag parse: EVERY field must be present and parse, mode
     * must be a known fixture mode, ranges mirror the receiver's coerce bounds.
     * Any miss -> null (OFF-equivalent); NO defaults that could arm a synthetic
     * verdict (no unearned positive from a half-written flag).
     */
    private fun readFlagStrict(flag: File): Five? {
        val raw = try {
            flag.readText()
        } catch (t: Throwable) {
            return null
        }
        if (raw.isBlank()) return null
        val mode = Regex("\"mode\":\"([^\"]*)\"").find(raw)?.groupValues?.get(1) ?: return null
        if (mode !in KNOWN_MODES) return null
        val delayMs = Regex("\"delay_ms\":(-?\\d+)").find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        if (delayMs < 0L || delayMs > 10_000L) return null
        val code = Regex("\"code\":(-?\\d+)").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val riskLevel = Regex("\"risk\":\"([^\"]*)\"").find(raw)?.groupValues?.get(1) ?: return null
        if (riskLevel.isBlank()) return null
        val reportCount = Regex("\"report_count\":(-?\\d+)").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (reportCount < 0 || reportCount > 1000) return null
        return Five(mode, delayMs, code, riskLevel, reportCount)
    }

    private class Five(
        val mode: String,
        val delayMs: Long,
        val code: Int,
        val riskLevel: String,
        val reportCount: Int,
    )
}
