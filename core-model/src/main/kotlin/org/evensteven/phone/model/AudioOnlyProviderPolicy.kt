package org.evensteven.phone.model

/**
 * Issue #532/#49, #750 Part B: providers that reject video outright
 * (voip.ms serves audio-only; video INVITEs get 488). Domain-only check on
 * the stored account domain (scheme/port/brackets stripped). Pure and total.
 *
 * This is the SINGLE classifier implementation. It lives in :core-model so
 * every consumer can reach it without a module cycle: :data's
 * `SipAccountRecords` (legacy `videoEnabled` default on read), :sip-api's
 * `VideoCapabilityPolicy` and compatibility alias, both SIP engines at
 * INVITE time, and the app's `SipCallTransitions.isAudioOnlyProviderDomain`
 * (which delegates here). Engines pin the verdict into
 * `IncomingAccountSnapshot` so a later account edit cannot flip an
 * already-ringing call's answer policy (#49).
 */
object AudioOnlyProviderPolicy {
    fun isAudioOnlyProviderDomain(domain: String?): Boolean {
        if (domain.isNullOrBlank()) return false
        var host = domain.trim().lowercase()
        for (scheme in listOf("sips://", "sip://", "https://", "http://")) {
            if (host.startsWith(scheme)) {
                host = host.removePrefix(scheme)
                break
            }
        }
        host = host.substringBefore('/').substringBefore('?')
        host = if (host.startsWith("[")) {
            host.substringAfter('[').substringBefore(']')
        } else {
            host.substringBefore(':')
        }
        return host == "voip.ms" || host.endsWith(".voip.ms")
    }
}
