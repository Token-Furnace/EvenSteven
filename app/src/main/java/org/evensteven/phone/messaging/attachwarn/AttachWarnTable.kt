package org.evensteven.phone.messaging.attachwarn

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * PROVIDER-REJECT slice D: pre-send attachment tiers (#757 ADDENDUM + TIER CORRECTION).
 *
 * The measured-results table ships in the app as data (single source
 * docs/provider-results/provider-results.json, byte-identical app copy
 * app/src/main/assets/provider_results.json; the slice-D duplicate asset file is deleted - parser rewrite to the flat E1 rows is owed): adding a row never
 * needs code. Rows are keyed per provider + route +
 * attachment type (+ size window); every row comes from recorded matrix cells only.
 * The tier is computed from the recorded cells by [tierOfCells] so the fails rule
 * (0 delivered, >= 5 attempts, span >= 2 days) lives in one place and is test-pinned.
 */
data class AttachCell(
    val arrived: Boolean,
    val date: String,
    val status: String? = null,
    val providerMessageId: String? = null
)

enum class AttachTier {
    WORKS, UNRELIABLE, FAILS, INCONCLUSIVE
}

data class AttachRow(
    val id: String,
    val family: String? = null,
    val type: String? = null,
    val label: String,
    val sizeMinBytes: Long? = null,
    val sizeMaxBytes: Long? = null,
    val optOutSupported: Boolean = false,
    val resultsAnchor: String? = null,
    val tested: String? = null,
    val statuses: List<String> = emptyList(),
    val providerMessageIds: List<String> = emptyList(),
    val cells: List<AttachCell> = emptyList()
) {
    val tier: AttachTier by lazy { tierOfCells(cells) }
    val delivered: Int get() = cells.count { it.arrived }
    val attempts: Int get() = cells.size
}

data class AttachRoute(val id: String, val rows: List<AttachRow>)
data class AttachProvider(val id: String, val resultsFile: String? = null, val routes: List<AttachRoute> = emptyList())
data class AttachResultsTable(
    val lastTested: String,
    val staleDays: Int,
    val appVersion: String,
    val carrierLabel: String,
    val resultsBaseUrl: String = "",
    val providers: List<AttachProvider>
) {
    fun resultsUrl(providerId: String, anchor: String?): String {
        val prov = providers.firstOrNull { it.id.equals(providerId, ignoreCase = true) }
        val file = prov?.resultsFile ?: return resultsBaseUrl
        return resultsBaseUrl.trimEnd('/') + "/" + file + (anchor?.let { "#$it" } ?: "")
    }

    fun rowsOf(providerId: String, routeId: String): List<AttachRow> =
        providers.firstOrNull { it.id.equals(providerId, ignoreCase = true) }
            ?.routes?.firstOrNull { it.id == routeId }?.rows ?: emptyList()
}

/** Fails rule (#757 TIER CORRECTION): 0 delivered, >= 5 attempts, span >= 2 days. */
fun tierOfCells(cells: List<AttachCell>): AttachTier {
    if (cells.isEmpty()) return AttachTier.INCONCLUSIVE
    val delivered = cells.count { it.arrived }
    val attempts = cells.size
    val dates = cells.mapNotNull { c -> runCatching { java.time.LocalDate.parse(c.date) }.getOrNull() }
    val spanDays = if (dates.size >= 2) {
        java.time.temporal.ChronoUnit.DAYS.between(dates.minOrNull(), dates.maxOrNull())
    } else 0L
    if (delivered == 0 && attempts >= 5 && spanDays >= 2) return AttachTier.FAILS
    if (delivered in 1 until attempts) return AttachTier.UNRELIABLE
    if (delivered == attempts) return AttachTier.WORKS
    return AttachTier.INCONCLUSIVE
}

fun parseAttachTable(json: String): AttachResultsTable {
    val root = JSONObject(json)
    val providers = mutableListOf<AttachProvider>()
    val provArr = root.getJSONArray("providers")
    for (pi in 0 until provArr.length()) {
        val prov = provArr.getJSONObject(pi)
        val routes = mutableListOf<AttachRoute>()
        val rtArr = prov.getJSONArray("routes")
        for (ri in 0 until rtArr.length()) {
            val rt = rtArr.getJSONObject(ri)
            val rows = mutableListOf<AttachRow>()
            val rowArr = rt.getJSONArray("rows")
            for (wi in 0 until rowArr.length()) {
                val row = rowArr.getJSONObject(wi)
                val cells = mutableListOf<AttachCell>()
                if (row.has("cells")) {
                    val cArr = row.getJSONArray("cells")
                    for (ci in 0 until cArr.length()) {
                        val c = cArr.getJSONObject(ci)
                        cells.add(
                            AttachCell(
                                arrived = c.optBoolean("arrived", false),
                                date = c.getString("date"),
                                status = c.optString("status", null).takeIf { it != null && it.isNotEmpty() },
                                providerMessageId = c.optString("providerMessageId", null).takeIf { it != null && it.isNotEmpty() }
                            )
                        )
                    }
                }
                rows.add(
                    AttachRow(
                        id = row.getString("id"),
                        family = row.optString("family", null).takeIf { it != null && it.isNotEmpty() },
                        type = row.optString("type", null).takeIf { it != null && it.isNotEmpty() },
                        label = row.getString("label"),
                        sizeMinBytes = if (row.has("sizeMinBytes")) row.getLong("sizeMinBytes") else null,
                        sizeMaxBytes = if (row.has("sizeMaxBytes")) row.getLong("sizeMaxBytes") else null,
                        optOutSupported = row.optBoolean("optOutSupported", false),
                        resultsAnchor = row.optString("resultsAnchor", null).takeIf { it != null && it.isNotEmpty() },
                        tested = row.optString("tested", null).takeIf { it != null && it.isNotEmpty() },
                        statuses = statusList(row.optJSONArray("statuses")),
                        providerMessageIds = statusList(row.optJSONArray("providerMessageIds")),
                        cells = cells
                    )
                )
            }
            routes.add(AttachRoute(id = rt.getString("id"), rows = rows))
        }
        providers.add(
            AttachProvider(
                id = prov.getString("id"),
                resultsFile = prov.optString("resultsFile", null).takeIf { it != null && it.isNotEmpty() },
                routes = routes
            )
        )
    }
    return AttachResultsTable(
        lastTested = root.getString("lastTested"),
        staleDays = root.getInt("staleDays"),
        appVersion = root.getString("appVersion"),
        carrierLabel = root.getString("carrierLabel"),
        resultsBaseUrl = root.optString("resultsBaseUrl", ""),
        providers = providers
    )
}

private fun statusList(arr: org.json.JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until arr.length()) out.add(arr.getString(i))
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

/** Size window match: a row without bounds matches any size; bounds are inclusive. */
fun rowMatchesSize(row: AttachRow, sizeBytes: Long): Boolean =
    (row.sizeMinBytes == null || sizeBytes >= row.sizeMinBytes) &&
        (row.sizeMaxBytes == null || sizeBytes <= row.sizeMaxBytes)

private val severity = mapOf(
    AttachTier.FAILS to 3, AttachTier.UNRELIABLE to 2, AttachTier.WORKS to 1, AttachTier.INCONCLUSIVE to 0
)

/**
 * Exact-type lookup first (type + size window), then the family fallback: audio rows cover
 * audio subtypes that have no own row (#757: amr/m4a/ogg warning-covered, no own rows).
 * Among matching rows the worst tier wins; INCONCLUSIVE never warns.
 */
fun lookupRow(table: AttachResultsTable, providerId: String, routeId: String, canonical: String, sizeBytes: Long): AttachRow? {
    val rows = table.rowsOf(providerId, routeId)
    val exactTypeRows = rows.filter { it.type != null && it.type.equals(canonical, ignoreCase = true) }
    if (exactTypeRows.isNotEmpty()) {
        val exact = exactTypeRows.filter { rowMatchesSize(it, sizeBytes) }
        if (exact.isNotEmpty()) return exact.maxByOrNull { severity[it.tier] ?: 0 }
        return null
    }
    val fam = familyOf(canonical)
    val familyRows = rows.filter { it.family != null && it.family.equals(fam, ignoreCase = true) }
        .filter { it.tier == AttachTier.UNRELIABLE }
    if (familyRows.isNotEmpty()) return familyRows.maxByOrNull { severity[it.tier] ?: 0 }
    return null
}
