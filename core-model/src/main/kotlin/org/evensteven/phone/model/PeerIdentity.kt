package org.evensteven.phone.model

import java.text.Normalizer
import java.util.Locale

/**
 * How one caller or texter is shown on every screen (#1489). The far end
 * chooses the name it sends (RFC 3261 section 20.20, From display-name; the
 * section warns it is not authenticated), so it never takes the place of a
 * saved contact name and is only ever drawn with a label.
 *
 * [title]: the saved contact name, else the number/address; null when neither
 * is known. [sentName]: the far end's own name, to draw labelled; null when
 * it sent none or it says the same as [title] or [number]. [number]: to draw
 * beside [title]; null when the title already is the number. [personalLabel]:
 * the user's own note on this number (#37), drawn labelled below the rest; it
 * never takes the place of [title], [sentName] or [number].
 */
data class PeerIdentity(
    val title: String?,
    val sentName: String?,
    val number: String?,
    val personalLabel: String? = null,
) {
    companion object {
        private const val MAX_NAME = 80

        fun of(contactName: String?, sentName: String?, number: String?): PeerIdentity {
            val contact = clean(contactName)
            val address = clean(number)
            val sent = clean(sentName)?.takeUnless { name ->
                (contact != null && sameText(name, contact)) || (address != null && sameAddress(name, address))
            }
            return PeerIdentity(contact ?: address, sent, if (contact != null) address else null)
        }

        /** No control, bidi-override or line-break characters: a sent name must not forge a second line or label. */
        private fun clean(value: String?): String? = value
            ?.replace(Regex("[\\p{Cc}\\p{Zl}\\p{Zp}\\s]+"), " ")
            ?.replace(Regex("[\\u200B\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]"), "")
            ?.trim()
            ?.take(MAX_NAME)
            ?.takeIf { it.isNotEmpty() }

        /** Case, spacing and punctuation alone are not a difference. Accents and other letters are. */
        private fun sameText(a: String, b: String): Boolean = key(a) == key(b)

        private fun key(value: String): String {
            val folded = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            val letters = folded.replace(Regex("[\\p{P}\\p{Z}]+"), "")
            return letters.ifEmpty { folded }
        }

        private fun sameAddress(name: String, address: String): Boolean {
            if (sameText(name, address) || sameText(name, address.removePrefix("sip:").substringBefore('@'))) return true
            val phoneLike = Regex("[+0-9 ().\\-]+")
            // A +1 number lets the matcher equate the ten-digit form many providers send as the name.
            val code = "1".takeIf { address.startsWith("+1") }
            return phoneLike.matches(name) && CallIdentityMatcher.match(name, address, code)
        }
    }
}
