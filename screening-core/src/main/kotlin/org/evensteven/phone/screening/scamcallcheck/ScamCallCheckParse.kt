package org.evensteven.phone.screening.scamcallcheck

import org.json.JSONException
import org.json.JSONObject

/**
 * Parse ONLY (ES-PEI23 ENGINE spec line 14): risk.level, community.reportCount,
 * links.canonical. Comments and ALL other/untrusted links and fields are
 * ignored - structurally, by walking only the named fields, so hostile text
 * inside community.reports[].comment can never surface anywhere.
 */
data class ScamCallCheckLookup(
    /** risk.level == "suspicious" is the only acted-on level. */
    val riskSuspicious: Boolean,
    /** community.reportCount; absent/unparsable -> 0 (count line omitted by UI). */
    val reportCount: Int,
    /** Canonical link derived from the VERIFIED digits via the fixed template; never the provider response's links.canonical. UI validates before any tap. */
    val canonicalLink: String,
    /** Attribution carried through to wherever the result is shown. */
    val attributionLabel: String = "ScamCallCheck",
    val attributionDomain: String = "scamcallcheck.com",
    /** ES-PEI23 stale-display carry: lifetime capture token of the call instance this result belongs to. */
    val lifetimeToken: Long = 0L,
    /** ES-PEI23 stale-display carry: engine lookup generation this result belongs to. */
    val lookupGeneration: Long = -1L,
    /** ES-PEI23 stale-display carry: resolved line key at lookup start. */
    val resolvedLineKey: String? = null,
    /** ES-PEI23 stale-display carry: caller identity class at lookup start (no name). */
    val callerIdentityClass: String? = null,
    /** ES-PEI23 stale-display carry: consent line whose consent must still hold. */
    val consentLine: String? = null,
    /** ES-PEI23 stale-display carry: consent resolution generation at lookup start. */
    val consentGeneration: Long = -1L,
    /** ES-PEI23 REVOCATION-FOLD re-apply: the canonical digits this result was looked up under. */
    val requestedDigits: String? = null,
)

sealed class ScamCallCheckParseOutcome {
    data class Parsed(val lookup: ScamCallCheckLookup) : ScamCallCheckParseOutcome()
    object Malformed : ScamCallCheckParseOutcome()
}

object ScamCallCheckParse {

    /**
     * Parse ONLY (ES-PEI23 ENGINE spec line 14) with response-number
     * verification: [requestedDigits] must match the response's own
     * phoneNumber.digits or phoneNumber.e164 (canonical compare, '+' dropped)
     * - a HTTP 200 for another number is discarded fail-closed, no warning,
     * log category only. The canonical link is derived from the VERIFIED
     * number via the fixed template, never trusted from the response.
     */
    fun parse(body: String?, requestedDigits: String): ScamCallCheckParseOutcome {
        if (body.isNullOrBlank() || nestedTooDeep(body)) return ScamCallCheckParseOutcome.Malformed
        val root: JSONObject = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return ScamCallCheckParseOutcome.Malformed
        } catch (e: StackOverflowError) {
            // Backstop: org.json also reads text that is not strict JSON, which
            // [nestedTooDeep] may count differently.
            return ScamCallCheckParseOutcome.Malformed
        }
        val phone = root.optJSONObject("phoneNumber")
        val responseDigits = phone?.optString("digits").orEmpty()
        val responseE164 = phone?.optString("e164").orEmpty().removePrefix("+")
        // canonical compare: the response's own digits/e164 must agree with each
        // other (a digits/e164 contradiction is a wrong caller label) and with
        // the requested digits; mismatch discards fail-closed.
        val selfConsistent = responseDigits.isBlank() || responseE164.isBlank() || responseDigits == responseE164
        val verified = selfConsistent && (responseDigits == requestedDigits || responseE164 == requestedDigits)
        if (!verified) return ScamCallCheckParseOutcome.Malformed
        val riskSuspicious = root.optJSONObject("risk")?.opt("level") == "suspicious"
        val reportCount = reportCountOf(root.optJSONObject("community"))
        return ScamCallCheckParseOutcome.Parsed(
            ScamCallCheckLookup(
                riskSuspicious = riskSuspicious,
                reportCount = reportCount,
                canonicalLink = CANONICAL_TEMPLATE + requestedDigits,
                requestedDigits = requestedDigits,
            )
        )
    }

    /**
     * True when objects and arrays are nested deeper than any real answer
     * (which uses about 4 levels). org.json reads them recursively, so a deeply
     * nested answer could overflow the stack while a call rings.
     * RFC 8259 section 9: "An implementation may set limits on the maximum
     * depth of nesting." Brackets inside strings do not count.
     */
    private fun nestedTooDeep(body: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in body) {
            when {
                escaped -> escaped = false
                inString -> if (c == '\\') escaped = true else if (c == '"') inString = false
                c == '"' -> inString = true
                c == '{' || c == '[' -> if (++depth > MAX_DEPTH) return true
                c == '}' || c == ']' -> depth--
            }
        }
        return false
    }

    private const val MAX_DEPTH = 32

    /** Number pages per https://scamcallcheck.com/llms.txt, never the API or a supplied redirect. */
    private const val CANONICAL_TEMPLATE = "https://scamcallcheck.com/number/"

    fun isNumberPage(url: String): Boolean {
        if (!url.startsWith(CANONICAL_TEMPLATE)) return false
        val digits = url.removePrefix(CANONICAL_TEMPLATE)
        return digits.length in 8..15 && digits.all { it in '0'..'9' }
    }

    private fun reportCountOf(community: JSONObject?): Int {
        if (community == null) return 0
        val raw = runCatching { community.opt("reportCount") }.getOrNull() ?: return 0
        val value = when (raw) {
            is Int -> raw
            is Long -> raw.toInt()
            is Double -> raw.toInt()
            else -> return 0
        }
        return if (value >= 0) value else 0
    }
}
