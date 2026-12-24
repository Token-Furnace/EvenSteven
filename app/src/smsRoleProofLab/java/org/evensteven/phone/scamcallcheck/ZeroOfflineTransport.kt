package org.evensteven.phone.scamcallcheck

import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckTransport
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * ES-PEI23 OFFLINE TRANSPORT FIXTURE zero-transport fallback (lab-only, proof
 * variant): the lab build NEVER falls through to the production REAL HTTP
 * transport. With no fixture flag armed the bound transport is this
 * fake-or-nothing zero transport: zero GETs leave, every lookup reports
 * unavailable fail-closed (ring normal, no suppression, consent effectively
 * off) - never REAL HTTP, never a network attempt, in any restart race or
 * disarm window.
 *
 * Production default untouched: this class compiles ONLY into the smsRoleProof
 * proof variant; default/release builds keep testTransport null and the REAL
 * HTTP default (zero fixture code path in production - grep proof).
 */
class ZeroOfflineTransport : ScamCallCheckTransport {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "scc-fixture-zero").apply { isDaemon = true }
    }

    val boundResolutions = AtomicInteger(0)
    val zeroGets = AtomicInteger(0)

    override fun get(digits: String, onResponse: (Int, String?) -> Unit, recheck: () -> Boolean) {
        zeroGets.incrementAndGet()
        executor.execute {
            // Zero transmission by construction: unavailable fail-closed, exactly once.
            onResponse(-1, null)
        }
    }

    fun stateLine(): String =
        "fixture_scam zero_transport_bound=true zero_gets=${zeroGets.get()} external_attempts=0 never_real_http=true"
}
