package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * ES-PEI23 OFFLINE TRANSPORT FIXTURE (lab-only, proof variant): synthetic
 * offline ScamCallCheck transport that serves the verdict path with ZERO
 * external egress.
 *
 * LAB-ONLY test harness convenience, compiled ONLY into the smsRoleProof
 * proof variant (app/src/smsRoleProof); never in the default, release or any
 * production build. Production default untouched: unarmed [ScamCallCheckLookups]
 * keeps testTransport null and the REAL HTTP transport stands.
 *
 * Production GET contract mirrored exactly (ScamCallCheckHttpTransport.kt):
 * hostile digits (not ^[0-9]{8,15}$) fail 400 before anything; the queue-cancel
 * recheck is re-evaluated immediately before the GET leaves and a false
 * recheck reports unavailable (-1, null) with zero transmission; onResponse is
 * called exactly once, from the fixture's own executor thread, never blocking
 * the caller (mirrors the production single-GET executor). Responses follow the
 * parse contract (phoneNumber.digits/e164 self-consistent and equal to the
 * requested digits, risk.level, community.reportCount) so ScamCallCheckParse
 * verifies them; wrong-number responses are fail-closed discarded by the
 * engine, never served as a verdict.
 *
 * In-process counters (readback via [OfflineScamTransportReceiver]): GET
 * attempts served offline, verdicts served, non-verdict responses, recheck-denied
 * zero-transmission calls, hostile rejections. The fixture opens NO socket and
 * touches NO network by construction: zero external egress is the fixture's own
 * invariant, counted in-process as externalAttempts=0 and evidenced
 * independently by guest firewall REJECT counters outside this process.
 */
class OfflineScamTransport(
    /** verdict|clean|unavailable|malformed|wrongdigits */
    private val mode: String = "verdict",
    private val delayMs: Long = 0L,
    private val code: Int = 200,
    private val riskLevel: String = "suspicious",
    private val reportCount: Int = 3,
) : ScamCallCheckTransport {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "scc-fixture").apply { isDaemon = true }
    }

    /** In-process counters, reset per arm (process restart resets them honestly). */
    val getAttempts = AtomicInteger(0)
    val verdictsServed = AtomicInteger(0)
    val nonVerdictServed = AtomicInteger(0)
    val recheckDenied = AtomicInteger(0)
    val hostileRejected = AtomicInteger(0)
    val externalAttempts = AtomicInteger(0)

    override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
        getAttempts.incrementAndGet()
        executor.execute {
            val response = try {
                fetch(digits, recheck)
            } catch (e: Exception) {
                -1 to null
            }
            onResponse(response.first, response.second)
        }
    }

    private fun fetch(digits: String, recheck: () -> Boolean): Pair<Int, String?> {
        // Hostile digits never reach anything: mirror production 400 before the recheck.
        if (!digits.matches(Regex("[0-9]{8,15}"))) {
            hostileRejected.incrementAndGet()
            return 400 to null
        }
        // Queue-cancel recheck immediately before the GET leaves: false => zero
        // transmission, unavailable (mirror production -1,null).
        if (!recheck()) {
            recheckDenied.incrementAndGet()
            return -1 to null
        }
        if (delayMs > 0L) Thread.sleep(delayMs.coerceIn(0L, 10_000L))
        // Zero external egress invariant: no socket, no URL, no network call
        // anywhere in this fixture - externalAttempts is NEVER incremented by
        // construction (the old reset-to-zero proved nothing and is gone);
        // independent isolation evidence stays outside: guest firewall REJECT
        // counters before/after each leg and ping/nc refused receipts, read
        // alongside these in-process counters.
        return when (mode) {
            "verdict" -> serve(digits, riskLevel)
            "clean" -> serve(digits, "clean")
            "unavailable" -> {
                nonVerdictServed.incrementAndGet()
                code to null
            }
            "malformed" -> {
                nonVerdictServed.incrementAndGet()
                200 to "{not-json"
            }
            "wrongdigits" -> {
                nonVerdictServed.incrementAndGet()
                200 to wrongDigitsBody(digits)
            }
            else -> serve(digits, riskLevel)
        }
    }

    private fun serve(digits: String, risk: String): Pair<Int, String?> {
        verdictsServed.incrementAndGet()
        return code to body(digits, risk, reportCount)
    }

    private fun body(digits: String, risk: String, count: Int): String =
        """{"phoneNumber":{"digits":"$digits","e164":"+$digits"},"risk":{"level":"$risk"},"community":{"reportCount":$count}}"""

    private fun wrongDigitsBody(digits: String): String =
        """{"phoneNumber":{"digits":"${digits.dropLast(1)}9","e164":"+${digits.dropLast(1)}9"},"risk":{"level":"suspicious"},"community":{"reportCount":3}}"""

    /** Category-only fixture state line for logcat/readback (no numbers, no digits). */
    fun stateLine(armed: Boolean, restartTag: String): String =
        "fixture_scam armed=$armed mode=$mode delay_ms=$delayMs risk=$riskLevel " +
            "attempts=${getAttempts.get()} verdicts=${verdictsServed.get()} nonverdict=${nonVerdictServed.get()} " +
            "recheck_denied=${recheckDenied.get()} hostile=${hostileRejected.get()} external_attempts=${externalAttempts.get()} $restartTag"
}
