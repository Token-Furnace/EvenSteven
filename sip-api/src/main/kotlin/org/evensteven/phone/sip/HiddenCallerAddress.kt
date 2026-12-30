package org.evensteven.phone.sip

/** Tells from the host of a From address whether the caller asked to stay anonymous. */
object HiddenCallerAddress {
    /**
     * RFC 3323 section 4.1.1.3: "the hostname value 'anonymous.invalid' SHOULD
     * be used for anonymous URIs". The user part can still be a phone number, so
     * the engines, which announce only the user part, report this separately.
     *
     * RFC 3261 section 19.1.4 compares the host without regard to case, and its
     * grammar (section 25.1) allows a dot at the end of a hostname.
     *
     * The Baresip shim has the same rule in C: `uri_host_is_anonymous` in
     * engine-baresip/src/main/cpp/account_uri.h.
     */
    fun isAnonymousHost(host: String?): Boolean =
        host.orEmpty().trim().removeSuffix(".").equals("anonymous.invalid", ignoreCase = true)
}
