package org.evensteven.phone.messaging

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.TextsChoice
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.data.smsScreeningConfig
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.IncomingSms
import org.evensteven.phone.screening.ScreeningDecision
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.screening.SipCaller
import org.evensteven.phone.screening.SmsScreeningConfig
import org.evensteven.phone.screening.TextsListChoice
import org.evensteven.phone.screening.chooseListName
import org.evensteven.phone.screening.strongestTextsAction
import org.evensteven.phone.screening.withSharedCallScreeningLists
import org.evensteven.phone.spamlist.spamListHits
import org.evensteven.phone.telecom.homeCountry
import org.evensteven.phone.telecom.screeningIdentity

/** Internet lines belong to the app even when another app holds the carrier texting role. */
internal fun screenIncomingInternetText(
    context: Context,
    address: String,
    body: String = "",
    region: String? = homeCountry(context),
): ScreeningOutcome = try {
    screenTextNumber(context, address, body, region)
} catch (failure: Exception) {
    android.util.Log.w("TextScreening", "screening unavailable: " + failure.javaClass.simpleName)
    ScreeningOutcome.Allow
}

private fun screenTextNumber(context: Context, address: String, body: String, region: String?): ScreeningOutcome {
    val number = SipCaller.phoneNumber(address) ?: return ScreeningOutcome.Allow
    val app = EvenStevenApp.instance
    val settings = app.settingsRepository
    if (settings.isAfterEmergencyCall()) return ScreeningOutcome.Allow
    val config = settings.current.smsScreeningConfig.withSharedCallScreeningLists(settings.current.screeningConfig)
    val incoming = IncomingSms(sender = number, body = body, homeCountry = region)
    val explicit = internetTextDecision(incoming, config, emptyList())
    if (explicit is ScreeningOutcome.Reject) return explicit
    app.spamLists.awaitLoaded(500)
    val lists = spamListHits(number, region, region).map { list ->
        val choice = when (settings.effectiveTextsChoice(list.id)) {
            TextsChoice.OFF -> TextsListChoice.OFF
            TextsChoice.WARN -> TextsListChoice.WARN
            TextsChoice.MOVE_TO_BLOCKED -> TextsListChoice.MOVE_TO_BLOCKED
        }
        list.offer.name.ifBlank { list.id } to choice
    }
    val hasListAction = lists.any { it.second != TextsListChoice.OFF }
    return internetTextDecision(
        incoming.copy(
            identity = if (hasListAction) screeningIdentity(context, number, region) else CallerIdentity.Unsaved,
            recentlyDialled = hasListAction && app.callLogRepository.wasRecentlyDialled(number, region = region),
        ),
        config, lists,
    )
}

internal fun internetTextDecision(
    sms: IncomingSms,
    config: SmsScreeningConfig,
    lists: List<Pair<String, TextsListChoice>>,
): ScreeningOutcome {
    // Only explicit numbers and the user's texts-list choices apply to internet lines.
    val numbers = SmsScreeningConfig(explicitDeny = config.explicitDeny, explicitAllow = config.explicitAllow)
    val decision = ScreeningRules.decideSms(sms, numbers, strongestTextsAction(lists.map { it.second }))
    return when (decision) {
        is ScreeningDecision.Reject -> ScreeningOutcome.Reject(decision.reason)
        is ScreeningDecision.AllowWarn -> ScreeningOutcome.AllowWithWarn(chooseListName(lists))
        else -> ScreeningOutcome.Allow
    }
}
