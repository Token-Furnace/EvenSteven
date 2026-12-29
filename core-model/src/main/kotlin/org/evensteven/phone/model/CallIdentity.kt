package org.evensteven.phone.model

/**
 * Transport-aware identity of a call or message endpoint.
 *
 * A SIP address and a cellular number are different kinds of identity: a SIP
 * user part may look numeric, but its digits are never a phone number.
 */
sealed class CallIdentity {
    data class Phone(val digits: String, val international: Boolean) : CallIdentity()

    data class Sip(val address: String) : CallIdentity()

    companion object {
        /**
         * [raw] without a leading SIP or SIPS scheme, matched in any letter case.
         * Shared with :core-messaging's thread-key policy so both agree on
         * what a scheme is.
         */
        fun stripSipScheme(raw: String): String = when {
            raw.startsWith("sip:", ignoreCase = true) -> raw.substring(4)
            raw.startsWith("sips:", ignoreCase = true) -> raw.substring(5)
            else -> raw
        }

        /** Parses an address, or null when it carries no usable identity. */
        fun parse(raw: String): CallIdentity? {
            val text = raw.trim()
            if (text.isEmpty()) return null
            val withoutScheme = stripSipScheme(text)
            val sip = when {
                withoutScheme != text -> withoutScheme
                text.contains('@') -> text
                else -> null
            }
            if (sip != null) {
                val withoutParams = sip.substringBefore(';').substringBefore('?').trim()
                val at = withoutParams.indexOf('@')
                if (at <= 0 || at == withoutParams.lastIndex) return null
                val user = withoutParams.substring(0, at).trim()
                val host = withoutParams.substring(at + 1).trim().trimEnd('.')
                if (user.isEmpty() || host.isEmpty()) return null
                return Sip("$user@${host.lowercase()}")
            }
            val number = text.removePrefix("+")
            if (!number.codePoints().allMatch { cp ->
                    Character.isDigit(cp) || Character.isSpaceChar(cp) || (cp <= Char.MAX_VALUE.code && cp.toChar() in "-().")
                }) return null
            val digits = DeviceContact.searchDigits(number)
            if (digits.isEmpty()) return null
            return Phone(digits, international = text.startsWith("+"))
        }
    }
}

/** Outcome of matching a remote address against the device contacts. */
sealed class ContactMatch {
    data object None : ContactMatch()

    data class Unique(val contact: DeviceContact) : ContactMatch()

    /** Several contacts are plausible: never attach one of them silently. */
    data class Ambiguous(val candidates: List<DeviceContact>) : ContactMatch()
}

/**
 * One identity matcher for the recents list and the contact card.
 *
 * Exact identities win. Phone numbers are compared by their full digits, and a
 * national number is only joined to an international one when the region's
 * calling code supplies enough context. Suffix matching is never used, and a
 * SIP identity is never joined to a cellular number by extracting digits.
 */
object CallIdentityMatcher {

    fun match(first: String, second: String, countryCallingCode: String? = null): Boolean {
        val a = CallIdentity.parse(first) ?: return false
        val b = CallIdentity.parse(second) ?: return false
        return when {
            a is CallIdentity.Sip && b is CallIdentity.Sip ->
                a.address == b.address

            a is CallIdentity.Phone && b is CallIdentity.Phone ->
                phonesMatch(a, b, countryCallingCode)

            else -> false
        }
    }

    private fun phonesMatch(
        a: CallIdentity.Phone,
        b: CallIdentity.Phone,
        countryCallingCode: String?,
    ): Boolean {
        // Same digits in the same form is the same identity; mixing a national
        // and an international form needs the region's calling code below.
        if (a.digits == b.digits) return a.international == b.international
        val code = countryCallingCode?.trim()?.trimStart('+')?.takeIf { it.isNotEmpty() } ?: return false
        val (international, national) = when {
            a.international && !b.international -> a to b
            b.international && !a.international -> b to a
            else -> return false
        }
        // An extension or a partial number is not enough context to equate forms.
        if (national.digits.length < 7) return false
        return international.digits == code + national.digits
    }

    /**
     * Resolves a remote address to at most one contact. An exact stored number
     * wins; ambiguous equivalents are returned as [ContactMatch.Ambiguous] so
     * the caller can show the original entry or a chooser instead of attaching
     * another person's photo, edit target or history.
     */
    fun contactFor(
        remoteNumber: String,
        contacts: List<DeviceContact>,
        countryCallingCode: String? = null,
    ): ContactMatch {
        if (CallIdentity.parse(remoteNumber) == null) return ContactMatch.None
        val wanted = remoteNumber.trim()
        val exact = contacts.filter { it.number.trim() == wanted }
        if (exact.size == 1) return ContactMatch.Unique(exact.single())
        if (exact.size > 1) return ContactMatch.Ambiguous(exact)
        val equivalent = contacts.filter { match(remoteNumber, it.number, countryCallingCode) }
        return when {
            equivalent.isEmpty() -> ContactMatch.None
            equivalent.size == 1 -> ContactMatch.Unique(equivalent.single())
            else -> ContactMatch.Ambiguous(equivalent)
        }
    }

    fun contactFor(record: UnifiedCallRecord, contacts: List<DeviceContact>): ContactMatch {
        // A bare SIP extension has no domain and cannot identify a phone contact.
        if (record.transportType == CallTransportType.SIP &&
            CallIdentity.parse(record.remoteNumber) !is CallIdentity.Sip) return ContactMatch.None
        return contactFor(record.remoteNumber, contacts)
    }

    /** The calls that genuinely belong to [contactNumber], capped for display. */
    fun historyFor(
        contactNumber: String,
        calls: List<UnifiedCallRecord>,
        countryCallingCode: String? = null,
        limit: Int = 3,
        source: UnifiedCallRecord? = null,
        samePhoneOnLine: ((String, UnifiedCallRecord) -> Boolean)? = null,
    ): List<UnifiedCallRecord> {
        val address = CallIdentity.parse(contactNumber)
        val transport = source?.transportType ?: if (address is CallIdentity.Sip) {
            CallTransportType.SIP
        } else CallTransportType.CELLULAR
        return calls.asSequence().filter { record ->
            if (record.transportType != transport) return@filter false
            if (transport == CallTransportType.SIP && address !is CallIdentity.Sip) {
                return@filter source != null && (record.uniqueKey == source.uniqueKey ||
                    (source.lineId != null && source.lineId == record.lineId &&
                        source.remoteNumber == record.remoteNumber))
            }
            if (transport == CallTransportType.CELLULAR && address is CallIdentity.Phone && samePhoneOnLine != null) {
                samePhoneOnLine(contactNumber, record)
            } else {
                match(contactNumber, record.remoteNumber, countryCallingCode)
            }
        }.take(limit).toList()
    }
}
