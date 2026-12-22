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
)

internal object SpamListCatalog {
    private const val RAW = "https://raw.githubusercontent.com"
    private const val GITHUB = "https://github.com"

    /** Every download and terms address was opened on 2026-12-22. */
    val offers = listOf(
        SpamListOffer(
            "CallShield", "$RAW/SysAdminDoc/CallShield/HEAD/data/spam_numbers.txt",
            "$GITHUB/SysAdminDoc/CallShield/blob/HEAD/LICENSE", "MIT", R.string.spam_list_covers_callshield, 157, "1",
        ),
        SpamListOffer(
            "SpamCallerBlocklist", "$RAW/foureight84/SpamCallerBlocklist/master/dist/blocklist.txt",
            "$GITHUB/foureight84/SpamCallerBlocklist", "MIT", R.string.spam_list_covers_foureight, 266, "1",
        ),
        SpamListOffer(
            "Teleph0ne", "$RAW/rafgomindo/teleph0ne-spam-list/main/spam_list.csv",
            "$GITHUB/rafgomindo/teleph0ne-spam-list/blob/main/LICENSE", "ODbL 1.0",
            R.string.spam_list_covers_teleph0ne, 0, "1",
        ),
        SpamListOffer(
            "OpenCallShield", "$RAW/jhonsu01/OpenCallShield/main/spam_numbers.json",
            "$GITHUB/jhonsu01/OpenCallShield/blob/main/LICENSE", "MIT", R.string.spam_list_covers_colombia, null, "57",
        ),
        SpamListOffer(
            "SpamChile", "$RAW/racuna/SpamChile/main/ChileSpam.csv",
            "$GITHUB/racuna/SpamChile/blob/main/LICENSE", "GPL-2.0", R.string.spam_list_covers_chile, null, "56",
        ),
        SpamListOffer(
            "Turkish Spam Numbers", "$RAW/symbuzzer/Turkish-Spam-Numbers/main/numbers",
            "$GITHUB/symbuzzer/Turkish-Spam-Numbers/blob/main/LICENSE", "GPL-3.0",
            R.string.spam_list_covers_turkey, null, "90",
        ),
        SpamListOffer(
            "Lista Hũ", "https://listahu.org/api/v1/lista/?added_from=2025-01-01",
            "https://listahu.org", null, R.string.spam_list_covers_paraguay, null, "595",
        ),
    )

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
        return SpamListOffer(
            name = if (onGitHub) "${parts[0]}/${parts[1]}" else host,
            url = url,
            termsUrl = if (onGitHub) "$GITHUB/${parts[0]}/${parts[1]}" else "https://$host/",
            countryCode = homeCountryCode,
        )
    }
}
