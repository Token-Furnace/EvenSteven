package org.evensteven.phone.report

/**
 * Issue #828: the optional contact e-mail a private report can carry. The
 * server keeps it in its own column, uses it to answer the report and never
 * echoes it back in a response.
 */
object ReportEmail {

    /** ASCII printable characters that may not appear anywhere in an address. */
    private const val FORBIDDEN = "<>(),;:\"[]\\"

    /**
     * The intake refuses anything else with 400 bad_request, and this app never
     * sends one: 3..254 ASCII characters, no spaces, controls or [FORBIDDEN],
     * exactly one @, a non-empty local part and a domain with at least one dot
     * and non-empty labels. An empty address is "no address", not invalid.
     */
    fun isValid(email: String): Boolean {
        if (email.length !in 3..254) return false
        if (email.count { it == '@' } != 1) return false
        email.forEach { c ->
            val code = c.code
            if (code !in 0x21..0x7e) return false
            if (FORBIDDEN.indexOf(c) >= 0) return false
        }
        val local = email.substringBefore('@')
        val domain = email.substringAfter('@')
        if (local.isEmpty()) return false
        val labels = domain.split('.')
        if (labels.size < 2) return false
        return labels.all { it.isNotEmpty() }
    }
}
