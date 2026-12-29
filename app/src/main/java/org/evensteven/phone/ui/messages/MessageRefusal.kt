package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.VoipMsDirectPort
import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.service.SipCallTransitions
import org.evensteven.phone.ui.components.ProviderIssue
import org.evensteven.phone.ui.components.ProviderIssueFill
import org.evensteven.phone.ui.components.ProviderIssueTime
import org.evensteven.phone.ui.components.providerIssueById

/** What the help sheet of one rejected message shows. */
internal data class MessageRefusal(val issue: ProviderIssue, val fill: ProviderIssueFill)

private const val TOKEN_ROUTE_ROW = "provider.voipms.token-route-switch-off"

/** The 3CX event name of a refusal; only the direct voip.ms token route uses it. */
private const val TOKEN_ROUTE_ANSWER = "message.sending_failed"

/** Sent to the provider's support as it is, so without the message text and without any login data. */
private const val SUPPORT_MESSAGE =
    "I sent {what I did} from my {provider} account. I expected {expected}. Instead {exactly happened}.\n" +
        "Exact error: {exact error}\n" +
        "Message id / time (UTC): {call id/time UTC}\n" +
        "My number: {my number} — other number: {other number}\n" +
        "Could you tell me why this was rejected / fix this?"

/** The provider's name for a refusal, or null when the line does not tell who the provider is. */
internal fun refusalProviderName(account: SipAccount?): String? = when {
    account == null -> null
    SipCallTransitions.isAudioOnlyProviderDomain(account.domain) -> "voip.ms"
    account.preset in setOf(ProviderPreset.CUSTOM, ProviderPreset.LOCAL_PBX, ProviderPreset.TAILSCALE_PBX) -> null
    else -> account.preset.brandName
}

/**
 * The sheet for [item], built from that message's own words. A cause is named only where it is known:
 * the catalogue's token row fits a refusal without words on the direct voip.ms route, nothing else.
 * Null when EvenSteven itself did not send the message: no provider refused it.
 */
internal fun messageRefusal(
    item: MessageItemUi,
    providerName: String?,
    hasPicture: Boolean,
    myNumber: String?,
    issues: List<ProviderIssue>
): MessageRefusal? {
    val words = item.errorDetail
    if (VoipMsDirectPort.isLocalRefusal(words)) return null
    val directWordless = words == VoipMsDirectPort.REFUSED_NO_REASON
    val authRefusal = words == VoipMsDirectPort.REFUSED_AUTH
    val exactWords = if (directWordless || authRefusal || words.isBlank()) emptyList() else listOf(words)
    // The literal event is 3CX-specific only when the line identifies voip.ms.
    // The direct port's wordless sentinel already proves its origin.
    // HTTP 401/403 remains a separate auth refusal, not the 3CX switch.
    val tokenRow = if (
        directWordless || (providerName == "voip.ms" && words == TOKEN_ROUTE_ANSWER)
    ) providerIssueById(issues, TOKEN_ROUTE_ROW) else null
    val issue = tokenRow?.copy(exactWords = exactWords, isLimitation = false) ?: ProviderIssue(
        id = "message_refused",
        provider = if (directWordless || authRefusal) "voip.ms" else providerName.orEmpty(),
        whereShows = emptyList(),
        plainText = when {
            authRefusal -> "The provider refused the sending token or account (HTTP 401/403)."
            exactWords.isEmpty() -> "The provider refused this message and gave no reason."
            else -> ""
        },
        exactWords = exactWords,
        supportMessage = SUPPORT_MESSAGE,
        resultsPageAnchor = null,
        triggerWhen = "",
        fallbackNote = "",
        isLimitation = false
    )
    val fill = ProviderIssueFill(
        whatIdid = if (hasPicture) "a picture message" else "a text message",
        expected = "it to be delivered",
        exactlyHappened = "it was refused",
        exactError = exactWords.firstOrNull() ?: if (authRefusal) "HTTP 401/403 (token or account refused)" else "no reason given",
        callIdTimeUtc = item.id + ", " + ProviderIssueTime.utcStamp(item.timestampMs),
        myNumber = myNumber?.takeIf { it.isNotBlank() },
        otherNumber = item.remoteAddress.takeIf { it.isNotBlank() }
    )
    return MessageRefusal(issue, fill)
}
