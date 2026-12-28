package org.evensteven.phone.i18n

import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.FavoriteContact
import org.evensteven.phone.model.UnifiedCallRecord
import java.text.Normalizer

/**
 * Pure Kotlin search helper (issue #32).
 *
 * Separates QUERY normalization/classification from stored IDENTITY/dial targets.
 * Never rewrites or normalizes the stored dial target.
 */
object TelephoneSearch {

    enum class QueryKind { TELEPHONE, LITERAL }

    data class ParsedQuery(
        val kind: QueryKind,
        val raw: String,
        val normalizedDigits: String,
    ) {
        val isTelephone: Boolean get() = kind == QueryKind.TELEPHONE
        val isT9Eligible: Boolean get() = isTelephone && normalizedDigits.length >= 2
    }

    /** Normalize decimal digits for telephone comparison (Unicode decimal digits). */
    fun normalizeDigits(text: String): String = DeviceContact.searchDigits(text, dialpadOnly = false)

    fun parseQuery(raw: String): ParsedQuery {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ParsedQuery(QueryKind.LITERAL, raw, "")
        val telephoneLike = trimmed.codePoints().allMatch { cp ->
            Character.isDigit(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp) ||
                (cp <= Char.MAX_VALUE.code && cp.toChar() in "+-().#*")
        }
        val digits = if (telephoneLike) normalizeDigits(trimmed) else ""
        val kind = if (telephoneLike && digits.isNotEmpty()) QueryKind.TELEPHONE else QueryKind.LITERAL
        return ParsedQuery(kind, raw, digits)
    }

    /** Precompute once per candidate for non-contact lists. */
    fun indexDigits(storedNumber: String): String =
        DeviceContact.numberIndex(storedNumber)

    fun matchesTelephoneDigits(storedNumber: String, query: ParsedQuery, precomputedDigits: String? = null): Boolean {
        if (!query.isTelephone || query.normalizedDigits.isEmpty()) return false
        val storedDigits = precomputedDigits ?: indexDigits(storedNumber)
        return storedDigits.isNotEmpty() && storedDigits.contains(query.normalizedDigits)
    }

    private val combiningDiacritics = Regex("\\p{InCombiningDiacriticalMarks}+")

    /** #971: 'emilie' finds 'Émilie'. For matching only, never for stored values. */
    private fun foldAccents(text: String): String =
        Normalizer.normalize(
            Normalizer.normalize(text, Normalizer.Form.NFD).replace(combiningDiacritics, ""),
            // Recompose what stays, or 'か' would be found inside 'が'.
            Normalizer.Form.NFC
        )

    fun literalContains(haystack: String, rawQuery: String): Boolean {
        val q = foldAccents(rawQuery.trim())
        if (q.isEmpty()) return false
        return foldAccents(haystack).contains(q, ignoreCase = true)
    }

    fun matchesContact(contact: DeviceContact, query: ParsedQuery): Boolean {
        return when (query.kind) {
            QueryKind.TELEPHONE -> matchesTelephoneDigits(contact.number, query, contact.digitsOnly)
            QueryKind.LITERAL -> literalContains(contact.name, query.raw) ||
                literalContains(contact.number, query.raw)
        }
    }

    fun matchesFavorite(favorite: FavoriteContact, query: ParsedQuery, digits: String? = null): Boolean {
        return when (query.kind) {
            QueryKind.TELEPHONE -> matchesTelephoneDigits(favorite.number, query, digits)
            QueryKind.LITERAL -> literalContains(favorite.name, query.raw) ||
                literalContains(favorite.number, query.raw)
        }
    }

    fun matchesRecent(record: UnifiedCallRecord, query: ParsedQuery, digits: String? = null): Boolean {
        return when (query.kind) {
            QueryKind.TELEPHONE -> matchesTelephoneDigits(record.remoteNumber, query, digits)
            QueryKind.LITERAL -> literalContains(record.remoteName, query.raw) ||
                literalContains(record.sentName.orEmpty(), query.raw) ||
                literalContains(record.remoteNumber, query.raw) ||
                literalContains(record.lineLabel, query.raw)
        }
    }

    /** T9 name match only for eligible numeric telephone queries. */
    fun matchesContactT9(contact: DeviceContact, query: ParsedQuery): Boolean =
        query.isT9Eligible && contact.t9Name.contains(query.normalizedDigits)
}
