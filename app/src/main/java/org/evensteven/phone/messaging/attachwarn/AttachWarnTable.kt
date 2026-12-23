package org.evensteven.phone.messaging.attachwarn

import org.evensteven.phone.ui.components.providerResultsSlug
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.regex.Pattern

/**
 * PROVIDER-REJECT slice D: pre-send attachment tiers (#757 ADDENDUM + TIER CORRECTION).
 *
 * The measured-results table ships in the app as data (single source
 * docs/provider-results/provider-results.json, byte-identical app copy
 * app/src/main/assets/provider_results.json): adding a row never needs code.
 * Rows are the flat E1 schema: one row per provider + route + attachment type
 * (+ size window), publish=true only. The tier is never typed by hand (spec
 * L50): it is computed from each row's counts by the same rule the generator
 * enforces — FAILS = 0 delivered, >= 5 attempts, span >= 2 days (L47), or
 * FAILS by evidence when recorded refusals are cited — so a row moves tier
 * when the numbers move.
 */
enum class AttachTier {
    WORKS, UNRELIABLE, FAILS, INCONCLUSIVE
}

/** Refusal markers shared by the tier rules: a recorded refusal carries one of these. */
private val REFUSAL_MARKERS = listOf("488", "refused", "not acceptable")

fun rowRecordsRefusal(row: AttachRow): Boolean {
    val texts = row.statusesSeen + row.exactWords
    return texts.any { t -> REFUSAL_MARKERS.any { m -> t.contains(m, ignoreCase = true) } }
}

/**
 * The verdict is computed from the row's counts (spec L50), never typed by hand:
 * FAILS = 0 arrivals in >= 5 attempts on >= 2 different days (L47); FAILS by
 * evidence when recorded refusals are cited (L57/L58); mixed UNRELIABLE (L48);
 * every send arrived WORKS (L49); anything else INCONCLUSIVE.
 */
fun computeTier(row: AttachRow): AttachTier {
    val attempts = row.attempts
    val arrived = row.arrived
    if (arrived == 0) {
        val days = daysBetween(row.firstDate, row.lastTested)
        if (attempts >= 5 && days >= 2) return AttachTier.FAILS
        if (!row.evidenceRef.isNullOrBlank() && rowRecordsRefusal(row)) return AttachTier.FAILS
        return AttachTier.INCONCLUSIVE
    }
    if (arrived == attempts) return AttachTier.WORKS
    if (arrived in 1 until attempts) return AttachTier.UNRELIABLE
    return AttachTier.INCONCLUSIVE
}

private fun daysBetween(first: String?, last: String?): Int {
    if (first == null || last == null) return 0
    val a = runCatching { java.time.LocalDate.parse(first) }.getOrNull() ?: return 0
    val b = runCatching { java.time.LocalDate.parse(last) }.getOrNull() ?: return 0
    return (java.time.temporal.ChronoUnit.DAYS.between(a, b) + 1).toInt()
}

/** Stale window shared with the generated results page (STALE_DAYS=90). */
private const val STALE_DAYS = 90

data class AttachRow(
    val id: String,
    val provider: String,
    val route: String,
    val attachmentType: String,
    val sizeMinBytes: Long? = null,
    val sizeMaxBytes: Long? = null,
    val tier: AttachTier,
    val attempts: Int,
    val arrived: Int,
    val firstDate: String? = null,
    val lastTested: String? = null,
    val statusesSeen: List<String> = emptyList(),
    val providerMessageIds: List<String> = emptyList(),
    val resultsPageAnchor: String? = null,
    val triggerWhen: String? = null,
    val fallbackNote: String? = null,
    val plainText: String? = null,
    val supportMessageTemplate: String? = null,
    val exactWords: List<String> = emptyList(),
    val optOutSupported: Boolean = false,
    val evidenceRef: String? = null
)

data class AttachResultsTable(
    val rows: List<AttachRow> = emptyList(),
    val staleDays: Int = STALE_DAYS
) {
    fun resultsUrl(providerId: String, anchor: String?): String {
        val base = "https://github.com/Token-Furnace/EvenSteven/blob/main/docs/provider-results"
        return base + "/" + providerResultsSlug(providerId) + ".md" + (anchor?.let { "#$it" } ?: "")
    }

    fun rowsOf(providerId: String, routeId: String): List<AttachRow> =
        rows.filter { it.provider.equals(providerId, ignoreCase = true) && routeMatches(it.route, routeId) }
}

/** A route id matches when it is one of the route text's words ("token" -> "voip.ms token route (3CX webhook)"). */
fun routeMatches(routeText: String, routeId: String): Boolean {
    val words = routeText.lowercase(Locale.ROOT).split(ROUTE_WORD_SPLIT).filter { it.isNotEmpty() }.toSet()
    return routeId.lowercase(Locale.ROOT) in words
}

private val ROUTE_WORD_SPLIT = Regex("[^a-z0-9]+")

/** Size window match: a row without bounds matches any size; bounds are inclusive. */
fun rowMatchesSize(row: AttachRow, sizeBytes: Long): Boolean =
    (row.sizeMinBytes == null || sizeBytes >= row.sizeMinBytes) &&
        (row.sizeMaxBytes == null || sizeBytes <= row.sizeMaxBytes)

private val severity = mapOf(
    AttachTier.FAILS to 3, AttachTier.UNRELIABLE to 2, AttachTier.WORKS to 1, AttachTier.INCONCLUSIVE to 0
)

/** The row's own attachment mime when its triggerWhen names one ("audio/mpeg ..."), else null (family-only row). */
private val MIME_IN_TRIGGER = Pattern.compile("(audio|video|image|text|application)/[A-Za-z0-9.+-]+")

fun rowMime(row: AttachRow): String? {
    val t = row.triggerWhen ?: return null
    val m = MIME_IN_TRIGGER.matcher(t.lowercase(Locale.ROOT))
    return if (m.find()) m.group().lowercase(Locale.ROOT) else null
}

/**
 * Exact-mime lookup first (the row's own mime + size window), then the family
 * fallback: rows covering the canonical's family, unreliable-only (#757: amr/m4a/
 * ogg warning-covered, no own rows). Among matching rows the worst tier wins;
 * INCONCLUSIVE never warns.
 */
fun lookupRow(table: AttachResultsTable, providerId: String, routeId: String, canonical: String, sizeBytes: Long): AttachRow? {
    val rows = table.rowsOf(providerId, routeId)
    val fam = familyOf(canonical)
    val exactMimeRows = rows.filter { rowMime(it)?.equals(canonical, ignoreCase = true) == true }
    if (exactMimeRows.isNotEmpty()) {
        val exact = exactMimeRows.filter { rowMatchesSize(it, sizeBytes) }
        if (exact.isNotEmpty()) return exact.maxByOrNull { severity[it.tier] ?: 0 }
        return null // exact-mime rows exist but none fits the size window: no family fallback
    }
    val familyRows = rows.filter { it.attachmentType.equals(fam, ignoreCase = true) }
        .filter { it.tier == AttachTier.UNRELIABLE }
        .filter { rowMatchesSize(it, sizeBytes) }
    if (familyRows.isNotEmpty()) return familyRows.maxByOrNull { severity[it.tier] ?: 0 }
    return null
}

fun parseAttachTable(json: String): AttachResultsTable {
    val root = JSONObject(json)
    val rows = mutableListOf<AttachRow>()
    val rowArr = root.getJSONArray("rows")
    for (i in 0 until rowArr.length()) {
        val row = rowArr.getJSONObject(i)
        if (!row.optBoolean("publish", false)) continue // fixtures stay out of the shipped table
        val parsed = AttachRow(
                id = row.getString("id"),
                provider = row.getString("provider"),
                route = row.getString("route"),
                attachmentType = row.getString("attachmentType"),
                sizeMinBytes = if (row.has("sizeMinBytes")) row.getLong("sizeMinBytes") else null,
                sizeMaxBytes = if (row.has("sizeMaxBytes")) row.getLong("sizeMaxBytes") else null,
                tier = AttachTier.INCONCLUSIVE,
                attempts = row.getInt("attempts"),
                arrived = row.getInt("arrived"),
                firstDate = row.optString("firstDate").takeIf { it.isNotEmpty() },
                lastTested = row.optString("lastTested").takeIf { it.isNotEmpty() },
                statusesSeen = stringList(row.optJSONArray("statusesSeen")),
                providerMessageIds = markedMessageIds(row.optJSONArray("messageIds")),
                resultsPageAnchor = row.optString("resultsPageAnchor").takeIf { it.isNotEmpty() },
                triggerWhen = row.optString("triggerWhen").takeIf { it.isNotEmpty() },
                fallbackNote = row.optString("fallbackNote").takeIf { it.isNotEmpty() },
                plainText = row.optString("plainText").takeIf { it.isNotEmpty() },
                supportMessageTemplate = row.optString("supportMessageTemplate").takeIf { it.isNotEmpty() },
                exactWords = stringList(row.optJSONArray("exactWords")),
                optOutSupported = row.optBoolean("optOutSupported", false),
                evidenceRef = row.optString("evidenceRef").takeIf { it.isNotEmpty() }
            )
        rows.add(parsed.copy(tier = computeTier(parsed)))
    }
    return AttachResultsTable(rows = rows)
}

private fun stringList(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until arr.length()) out.add(arr.getString(i))
    return out
}

/** Only mayPublish-marked provider message ids ship (unmarked never leave the lab evidence). */
private fun markedMessageIds(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until arr.length()) {
        val e = arr.optJSONObject(i) ?: continue
        if (e.optBoolean("mayPublish", false)) e.optString("value").takeIf { it.isNotEmpty() }?.let { out.add(it) }
    }
    return out
}

/** Canonical spellings follow the port's ALLOWED_MIME table so rows match what voip.ms reads. */
fun canonicalType(detected: String): String {
    val t = detected.trim().lowercase(Locale.ROOT)
    return when {
        t in setOf("audio/mpeg", "audio/mp3", "audio/x-mpeg", "audio/mpg") -> "audio/mpeg"
        t in setOf("audio/wav", "audio/x-wav", "audio/wave") -> "audio/wav"
        t in setOf("audio/midi", "audio/x-midi", "audio/mid") -> "audio/midi"
        t in setOf("video/mp4") -> "video/mp4"
        t in setOf("audio/mp4", "audio/x-m4a", "audio/m4a") -> "audio/mp4"
        t in setOf("video/3gpp", "video/3gp", "audio/3gpp") -> "video/3gpp"
        t == "image/jpg" || t == "image/pjpeg" -> "image/jpeg"
        else -> t
    }
}

fun familyOf(canonical: String): String = canonical.substringBefore('/').lowercase(Locale.ROOT)
