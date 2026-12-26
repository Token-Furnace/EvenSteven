package org.evensteven.phone.spamlist

import androidx.annotation.StringRes
import java.net.URI
import org.evensteven.phone.R

/**
 * A list the user can pick. Only its address is part of the app: the numbers
 * come from the publisher, after the user accepted the publisher's terms.
 */
internal data class SpamListOffer(
    val name: String,
    val url: String,
    val termsUrl: String,
    /** What the publisher calls its terms; null for an address the user typed. */
    val license: String? = null,
    @StringRes val covers: Int? = null,
    /** Canadian numbers counted on 2026-12-22, null when not counted. */
    val canadianNumbers: Int? = null,
    /** Country of numbers the publisher writes without a country code. */
    val countryCode: String? = null,
    /** ISO countries this list declares it covers; validation rejects outside rows. */
    val scopeCountries: Set<String> = emptySet(),
    /** Verified-updates-as-of date (epoch ms), shown on the provider card. */
    val verifiedUpdateMs: Long? = null,
    @StringRes val licenseSummary: Int? = null,
)

internal object SpamListCatalog {
    private const val RAW = "https://raw.githubusercontent.com"
    private const val GITHUB = "https://github.com"

    /**
     * Every download and terms address was opened on 2026-12-22. Stale or
     * unlicensed-upstream feeds (Teleph0ne Oct 8, Turkish Aug 11,
     * SpamCallerBlocklist mostly stale) are not suggested; subscriptions
     * already installed stay usable and are never deleted by this list.
     */
    val offers = listOf(
        SpamListOffer(
            "CallShield", "$RAW/SysAdminDoc/CallShield/HEAD/data/spam_numbers.txt",
            "$GITHUB/SysAdminDoc/CallShield/blob/HEAD/data/README.md#licence-and-attribution", "MIT",
            R.string.spam_list_covers_callshield, 157, "1",
            scopeCountries = setOf("US", "CA"),
            verifiedUpdateMs = java.time.Instant.parse("2026-12-19T00:00:00Z").toEpochMilli(),
            licenseSummary = R.string.spam_list_license_callshield,
        ),
        SpamListOffer(
            "Lista Hũ", "https://listahu.org/api/v1/lista/?added_from=2025-01-01",
            "https://creativecommons.org/licenses/by-nc-sa/4.0/", "CC BY-NC-SA 4.0",
            R.string.spam_list_covers_paraguay, null, "595",
            scopeCountries = setOf("PY"),
            verifiedUpdateMs = java.time.Instant.parse("2026-12-22T00:00:00Z").toEpochMilli(),
            licenseSummary = R.string.spam_list_license_listahu,
        ),
    )

    // Retired offers are deliberately not suggested. Keep only their reviewed
    // coverage here so old indexes and protected backups cannot lose validation scope.
    private val retiredOffers = mapOf(
        "$RAW/jhonsu01/OpenCallShield/main/spam_numbers.json" to SpamListOffer(
            "OpenCallShield", "$RAW/jhonsu01/OpenCallShield/main/spam_numbers.json",
            "$GITHUB/jhonsu01/OpenCallShield/blob/main/LICENSE", "MIT",
            countryCode = "57", scopeCountries = setOf("CO"),
        ),
        "$RAW/racuna/SpamChile/main/ChileSpam.csv" to SpamListOffer(
            "SpamChile", "$RAW/racuna/SpamChile/main/ChileSpam.csv",
            "$GITHUB/racuna/SpamChile/blob/main/LICENSE", "GPL-2.0",
            countryCode = "56", scopeCountries = setOf("CL"),
        ),
    )

    fun retiredScope(url: String): Set<String> = retiredOffers[url]?.scopeCountries.orEmpty()

    /**
     * Reads an address the user typed, or returns null when it is not a plain
     * https address. A GitHub page is turned into the file it shows.
     */
    fun fromAddress(typed: String, homeCountryCode: String?): SpamListOffer? {
        val uri = runCatching { URI(typed.trim()) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return null
        val parts = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        val isPage = host == "github.com" && parts.size > 4 && parts[2] in setOf("blob", "raw")
        val url = if (isPage) "$RAW/${(parts.take(2) + parts.drop(3)).joinToString("/")}" else uri.toString()
        val onGitHub = (isPage || host == "raw.githubusercontent.com") && parts.size > 2
        offers.firstOrNull { it.url == url }?.let { return it }
        retiredOffers[url]?.let { return it }
        return SpamListOffer(
            name = if (onGitHub) "${parts[0]}/${parts[1]}" else host,
            url = url,
            termsUrl = if (onGitHub) "$GITHUB/${parts[0]}/${parts[1]}" else "https://$host/",
            countryCode = homeCountryCode,
        )
    }
}
