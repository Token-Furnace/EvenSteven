package org.evensteven.phone.scamcheck

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.ScamCallCheckVerdict
import org.evensteven.phone.model.UnifiedCallInfo
import java.net.URI

/**
 * ES-PEI23 ScamCallCheck surface glue: the single seam the lookup engine's
 * callId-bound result delivery calls into while a call rings, plus the pure
 * display rules the in-call chip and notifications share.
 *
 * receive() is the consumed contract: engine slice starts startLookup(callId,
 * digits) at its integration points and delivers the parsed verdict here while
 * the same callId is still INCOMING. Everything else in this object only
 * renders; it never starts a lookup, never transmits, and cannot bypass the
 * engine-side opt-in gate or prod master gate.
 */
object ScamCallCheckSurface {

    /** Provider risk.level value the chip acts on; anything else shows nothing. */
    const val RISK_SUSPICIOUS = "suspicious"

    /** Attribution host, exactly; lookalikes and downgrades stay plain text. */
    const val ATTRIBUTION_HOST = "scamcallcheck.com"

    /**
     * Pure canonical-link validation (Steve hostile cases). Returns the URL
     * only when it is https with host scamcallcheck.com exactly; http
     * downgrade, lookalike hosts, missing field -> null (plain text, not
     * tappable). User-initiated tap only; nothing auto-opens.
     */
    fun validatedCanonical(url: String?): String? {
        if (url == null) return null
        val uri = runCatching { URI.create(url.trim()) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() != "https") return null
        if (uri.host?.lowercase() != ATTRIBUTION_HOST) return null
        return uri.toString()
    }

    /** Chip shows only while that same call rings and risk.level is suspicious. */
    fun chipVisible(verdict: ScamCallCheckVerdict?, phase: CallPhase): Boolean =
        verdict != null && verdict.riskLevel == RISK_SUSPICIOUS && phase == CallPhase.INCOMING

    /** Count line shows only for a positive actual count; 0/absent omit it. */
    fun reportCountLineShown(reportCount: Int?): Boolean = reportCount != null && reportCount > 0

    /**
     * Pure callId-bound applicability: the verdict belongs only while that same
     * callId is still INCOMING. Wrong call, answered, ended or late -> false,
     * so answer clears, end clears and the next call starts clean.
     */
    fun verdictApplies(currentCallId: String?, phase: CallPhase, callId: String): Boolean =
        currentCallId == callId && phase == CallPhase.INCOMING

    /**
     * Single-line notification notice while a suspicious verdict rings, with
     * the scamcallcheck.com attribution visible wherever the result is shown.
     */
    fun notificationLine(context: Context, info: UnifiedCallInfo): String? =
        if (chipVisible(info.scamVerdict, info.phase)) {
            context.getString(R.string.scam_call_check_notification)
        } else {
            null
        }

    /**
     * Engine delivery seam: bound to callId, only while that same call rings.
     * Wrong call, answered, ended or late results are discarded here (the
     * engine's own stale/late discards stay in the engine slice).
     */
    fun receive(
        callId: String,
        riskLevel: String?,
        reportCount: Int?,
        canonicalUrl: String?,
        carry: org.evensteven.phone.model.ScamCallCheckCarry,
    ) {
        val verdict = ScamCallCheckVerdict(
            riskLevel = riskLevel,
            reportCount = reportCount,
            canonicalUrl = canonicalUrl
        )
        Handler(Looper.getMainLooper()).post {
            // ES-PEI23 ENGINE RACE FIX render-moment gate: the chip render moves
            // forward only while the gate still binds this call instance -
            // token-current AND call-active AND not-ended, checked atomically
            // at this render moment. A late response after the end renders
            // zero frames here (log category only).
            if (!org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.verifyCarry(callId, carry)) {
                try { android.util.Log.i("ScamCallCheck", "presentation_dropped_render_not_current_or_ended") } catch (t: Throwable) { }
                return@post
            }
            val coordinator = EvenStevenApp.instance.callCoordinator
            coordinator.cellularCallManager.applyScamVerdict(callId, verdict, carry)
            coordinator.applyScamCallCheckVerdict(callId, verdict, carry)
        }
    }
}
