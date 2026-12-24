package org.evensteven.phone.messaging

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.data.smsScreeningConfig
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.IncomingSms
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.ScreeningDecision
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.screening.SpamListParser
import org.evensteven.phone.screening.TextsListAction
import org.evensteven.phone.screening.TextsListChoice
import org.evensteven.phone.screening.chooseListName
import org.evensteven.phone.screening.strongestTextsAction
import org.evensteven.phone.screening.withSharedCallScreeningLists
import org.evensteven.phone.telecom.homeCountry
import org.evensteven.phone.telecom.screeningIdentity
import org.evensteven.phone.ui.ring.RingAccountKeys

/**
 * ES-SMS23 residual repair F: Texts screening for SIP incoming texts.
 *
 * The decision core is the carrier path's own ([ScreeningRules.decideSms] with
 * the per-list Texts action threaded exactly like the carrier SMS intake), so
 * SIP texts get identical carrier semantics: per-line Texts modes through the
 * ONE shared resolver ([SettingsRepository.effectiveTextsChoiceFor] chain)
 * with the SIP line key ([RingAccountKeys.sip(accountId)]) as the account
 * identity, explicit manual deny/allow shared per boss958 E ruling
 * ([withSharedCallScreeningLists]), publisher lists reached only through the
 * per-line Texts modes, saved/allowed/emergency protections winning, and every
 * uncertainty failing open exactly as the carrier path does.
 *
 * Role gates do not apply: SIP never passes Android's call screening (same
 * ruling as [screenSipCall]); only the SMS master switch gates.
 */
internal data class SipTextsScan(
    val action: TextsListAction?,
    val warnListName: String?,
)

internal data class SipTextsVerdict(
    val decision: ScreeningDecision,
    val warnListName: String?,
)

/** Blocked pseudo-thread of SIP texts screening (Blocked folder parity). */
internal const val SIP_BLOCKED_THREAD_KEY = "sip:blocked"

internal val ScreeningDecision.blockedForSipTexts: Boolean
    get() = this is ScreeningDecision.Reject || this is ScreeningDecision.SilentReject

internal val ScreeningDecision.blockReasonForSipTexts: RejectReason?
    get() = when (this) {
        is ScreeningDecision.Reject -> reason
        is ScreeningDecision.SilentReject -> reason
        else -> null
    }

internal fun logSipTexts(message: String) {
    try { android.util.Log.w("EvenStevenSipTexts", message) } catch (_: Throwable) { }
}

/**
 * Per-line Texts scan for one SIP line, mirroring the carrier textsScan belts
 * with the SIP line key account identity in place of the subscription: unknown
 * line -> no filtering match at all (fail open, deliver normally); store not
 * ready / every bound copy degraded -> bounded normal fallback, no match;
 * per-line country uncertain with a national sender -> unattributable, no match
 * unless explicit '+'; sender unattributable -> no match. Lists not yet loaded
 * -> no match for that list (fail open). Every failure fails open to null.
 */
internal fun sipTextsScan(context: Context, accountId: String, sender: String?): SipTextsScan = runCatching {
    if (accountId.isBlank()) {
        logSipTexts("SIP_TEXTS category=invalid_line")
        return@runCatching SipTextsScan(null, null)
    }
    val app = EvenStevenApp.instance
    val account = app.sipAccountRepository.getAccount(accountId)
    if (account == null || !account.enabled) {
        logSipTexts("SIP_TEXTS category=line_unknown_fail_open")
        return@runCatching SipTextsScan(null, null)
    }
    val store = app.spamLists
    val health = store.health()
    if (health != org.evensteven.phone.spamlist.SpamListStore.Health.READY &&
        health != org.evensteven.phone.spamlist.SpamListStore.Health.DEGRADED
    ) {
        logSipTexts("SIP_TEXTS category=store_not_ready_normal_fallback")
        return@runCatching SipTextsScan(null, null)
    }
    val copiesReadyAny = store.lists.value.any { store.listCopyReady(it.id) }
    if (!copiesReadyAny) {
        logSipTexts("SIP_TEXTS category=all_bound_degraded_normal_fallback")
        return@runCatching SipTextsScan(null, null)
    }
    // Per-line country: the SIP line has no SIM country of its own; the phone's
    // home country stands in exactly as the carrier's per-line country does.
    val perLineIso = homeCountry(context)?.uppercase(java.util.Locale.ROOT)
    val callingCode = if (perLineIso != null) {
        org.evensteven.phone.screening.CallerCountry.callingCode(perLineIso)
    } else {
        if (sender.orEmpty().trimStart().startsWith("+")) null else {
            logSipTexts("SIP_TEXTS category=line_country_unknown")
            return@runCatching SipTextsScan(null, null)
        }
    }
    val digits = SpamListParser.internationalDigits(sender.orEmpty(), callingCode)
        ?: run {
            logSipTexts("SIP_TEXTS category=sender_unattributable")
            return@runCatching SipTextsScan(null, null)
        }
    logSipTexts("SIP_TEXTS category=sender_normalized ok=true")
    val lists = store.lists.value
    val matching = mutableListOf<Pair<String, TextsListChoice>>()
    val repo = app.settingsRepository
    for (list in lists) {
        // ONE shared resolver (boss958): display and delivery can never disagree;
        // the SIP line key account identity names the line, the inherited chain
        // resolves its Texts mode (SIP lines carry no SIM override cells).
        val repoChoice = repo.effectiveTextsChoiceFor(null, list.id)
        val choice = repoChoice?.let { TextsListChoice.entries.firstOrNull { it.name == repoChoice.name } }
            ?: TextsListChoice.OFF
        if (choice == TextsListChoice.OFF) continue
        if (!store.listCopyReady(list.id)) continue
        val numbers = store.loadedNumbers[list.id] ?: continue
        if (!numbers.contains(digits)) continue
        matching.add(list.offer.name to choice)
    }
    val action = strongestTextsAction(matching.map { it.second })
    val warnListName = if (action == TextsListAction.Warn) chooseListName(matching) else null
    logSipTexts("SIP_TEXTS category=scan matches=${matching.size} action=${action?.javaClass?.simpleName}")
    SipTextsScan(action, warnListName)
}.getOrDefault(SipTextsScan(null, null))

/**
 * Screens one incoming SIP text with the carrier's own decision core.
 * Fail open: any exception delivers normally, byte-unchanged.
 */
internal fun screenIncomingSipText(
    context: Context,
    accountId: String,
    fromAddress: String,
    fromName: String,
    body: String,
): SipTextsVerdict = runCatching {
    val app = EvenStevenApp.instance
    val settings = app.settingsRepository.current
    val config = settings.smsScreeningConfig.withSharedCallScreeningLists(settings.screeningConfig)
    val senderDigits = senderDigitsOf(fromAddress)
    val scan = sipTextsScan(context, accountId, senderDigits)
    val presentation = if (senderDigits.isNullOrBlank()) CallerPresentation.WITHHELD else CallerPresentation.ALLOWED
    val identity = runCatching { screeningIdentity(context.applicationContext, senderDigits.orEmpty()) }
        .getOrDefault(CallerIdentity.ContactsUnavailable)
    val sms = IncomingSms(
        sender = senderDigits.orEmpty(),
        presentation = presentation,
        identity = identity,
        body = body,
        homeCountry = homeCountry(context),
    )
    val decision = ScreeningRules.decideSms(sms, config, scan.action)
    val warnListName = when {
        scan.action != TextsListAction.Warn -> null
        decision !is ScreeningDecision.AllowWarn -> null
        scan.warnListName == null -> null
        else -> scan.warnListName
    }
    SipTextsVerdict(decision, warnListName)
}.getOrDefault(SipTextsVerdict(ScreeningDecision.AllowRing, null))

/** Digits of the SIP peer the lists match, exactly like the carrier's sender digits. */
internal fun senderDigitsOf(fromAddress: String): String? {
    val clean = VoipMessageThreading.normalizeRemoteAddress(fromAddress)
    val user = clean.substringBefore('@').takeIf { it.isNotBlank() } ?: clean
    return user.takeIf { it.isNotBlank() }
}

/**
 * ES-SMS23 repair F WARN notice: exactly ONE warning notice per (line, sender),
 * reusing the carrier Texts WARN pattern - channel `spam_warning`, title =
 * sender digits, content = list name warning string (R.string.spam_warning
 * with the single chosen list name), never the body. ONE notice only even when
 * several lists match (chooseListName single name; never per-list duplicates).
 * The tag carries the SIP line key account identity too (area6 parity): the
 * same sender on two SIP lines keeps independent warning notices. A repeat
 * replaces the same (line, sender) slot and setOnlyAlertOnce(true) suppresses
 * repeat alerting. Fail-open: a notice failure never disturbs delivery.
 */
internal fun postSipTextsWarnNotice(
    context: Context,
    accountId: String,
    sender: String,
    listName: String,
    threadKey: String? = null,
) {
    val manager = context.getSystemService(android.app.NotificationManager::class.java) ?: return
    // #1159-style active-thread suppression (unified with the carrier notice):
    // the Warn notice never duplicates while the conversation is on screen; the
    // message is already delivered into the thread and stays read.
    val effectiveThreadKey = threadKey ?: VoipMessageRepository.threadKeyOf(accountId, sender)
    val activeThreadKey = runCatching {
        (context.applicationContext as? org.evensteven.phone.EvenStevenApp)
            ?.callCoordinator?.activeMessageThreadKey
    }.getOrNull()
    if (activeThreadKey == effectiveThreadKey) return
    val channel = "spam_warning"
    manager.createNotificationChannel(
        android.app.NotificationChannel(
            channel,
            context.getString(org.evensteven.phone.R.string.channel_spam_warnings),
            android.app.NotificationManager.IMPORTANCE_HIGH,
        ).apply { setSound(null, null) },
    )
    if (manager.getNotificationChannel(channel)?.importance == android.app.NotificationManager.IMPORTANCE_NONE) return
    val notification = android.app.Notification.Builder(context, channel)
        .setSmallIcon(org.evensteven.phone.R.drawable.ic_launcher_foreground)
        .setContentTitle(sender.ifBlank { listName })
        .setContentText(context.getString(org.evensteven.phone.R.string.spam_warning, listName))
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setVisibility(android.app.Notification.VISIBILITY_PRIVATE)
        .apply {
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
                setContentIntent(
                    android.app.PendingIntent.getActivity(
                        context, SIP_TEXTS_WARN_NOTIF_ID, intent,
                        android.app.PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            }
        }
        .build()
    // Per-(line, sender) tag + stable id: same sender on the same line replaces
    // its notice instead of stacking duplicates; other lines keep theirs.
    manager.notify("sms-texts-warn:sip:$accountId:$sender", SIP_TEXTS_WARN_NOTIF_ID, notification)
}

private const val SIP_TEXTS_WARN_NOTIF_ID = 959

/**
 * ES-SMS23 repair F blocked-decision audit, line-attributed (defect D parity):
 * one entry per blocked SIP text naming the SIP line key account identity, the
 * decision and the reason; sender digits and body never leave this record.
 * Fail-open: an audit failure never disturbs the blocked handling.
 */
internal fun recordSipBlockedAudit(context: Context, accountId: String, reason: String, messageId: String) {
    runCatching {
        val lineKey = RingAccountKeys.sip(accountId)
        val prefs = context.getSharedPreferences("evensteven_sip_blocked_audit", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("entry_$messageId", "$lineKey|BLOCKED|$reason|${System.currentTimeMillis()}")
            .apply()
    }.onFailure { failure ->
        logSipTexts("SIP_BLOCKED_AUDIT category=failed error=${failure.javaClass.simpleName}")
    }
}
