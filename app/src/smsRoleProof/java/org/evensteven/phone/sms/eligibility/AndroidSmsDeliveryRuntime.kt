package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.sms.isUnconfirmedSend
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.telephony.SubscriptionManager
import android.util.Log
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.sms.AndroidSmsProviderGateway
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.smspersistence.SqlDatabase
import org.evensteven.smspersistence.SqliteSmsStore
import org.evensteven.phone.screening.withSharedCallScreeningLists
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.evensteven.smsprovider.ContactResult
import org.evensteven.smsinbound.InboundAlertMode

private const val SMS_ROLE_LOG_TAG = "SmsRoleProof"

/**
 * Production attribution logger for the SMS role proof paths. Lines stay
 * category-only, and a logging failure must never escape an instrumented path.
 */
internal val smsRoleLogger: (String) -> Unit = { line ->
    runCatching { Log.w(SMS_ROLE_LOG_TAG, line) }
}

internal fun deliverOnAndroid(
    context: Context,
    complete: IntakeOutcome.Complete,
    log: (String) -> Unit = smsRoleLogger,
) {
    val role = AndroidSmsRoleGate(context)
    val gate = role.checkHeldWithError("delivery_runtime", log)
    when (gate.check) {
        GateCheck.HELD -> Unit
        GateCheck.ROLE_LOST -> {
            log.logSafely("ROLE_LOST category=delivery_runtime")
            FlightSmsRxRecorder.emit(org.evensteven.flightrecorder.SmsRxCode.EXIT_ROLE_LOST, f = mapOf("stage" to "delivery_runtime"))
            return
        }
        GateCheck.EXCEPTION -> {
            FlightSmsRxRecorder.emit(
                org.evensteven.flightrecorder.SmsRxCode.EXIT_GATE_EXCEPTION,
                f = FlightSmsRxRecorder.exceptionFields(gate.error).plus("stage" to "delivery_runtime"),
            )
            return // gate_exception already logged
        }
    }
    AndroidSmsProofDatabase(context).use { helper ->
        val sql = SmsProofSqlDatabase(helper.writableDatabase)
        val store = SqliteSmsStore(sql)
        val journal = SqliteDeliveryJournal(sql)
        val gateway = AndroidSmsProviderGateway(context.contentResolver, role)
        // #448 intake wiring: screen the assembled message before any
        // durable storage/provider insert. Blocked messages go to the
        // blocked folder + audit trail only (never the system inbox,
        // never an alert); Allow/NoResponse fail open into the
        // existing durable path unchanged. ES-SMS23 Texts choices ride the
        // same decision: MOVE_TO_BLOCKED -> Reject(SPAM_LIST) blocked folder,
        // WARN -> Allow plus exactly one warning notice ([screened.warnListName]).
        val screened = screenIncomingSms(context, complete)
        val outcome = screened.outcome
        when (outcome) {
            is org.evensteven.phone.screening.ScreeningOutcome.Reject,
            is org.evensteven.phone.screening.ScreeningOutcome.SilentReject -> {
                val reason = when (outcome) {
                    is org.evensteven.phone.screening.ScreeningOutcome.Reject ->
                        outcome.reason
                    is org.evensteven.phone.screening.ScreeningOutcome.SilentReject ->
                        outcome.reason
                    else -> error("unreachable")
                }
                val message = complete.message
                store.saveBlockedSms(
                    org.evensteven.smspersistence.StoredMessage(
                        subscriptionId = message.key.subscriptionId,
                        sender = message.key.sender,
                        reference = message.key.reference,
                        body = message.body,
                        receivedAt = message.completedAt,
                        generation = message.firstPartAt,
                    ),
                )
                // Blocked rows live only in our private DB: no provider URI
                // changes, so the history ContentObserver would never fire.
                // Nudge it as soon as the row is committed, before anything
                // later in this branch (audit) can throw and skip the refresh.
                runCatching {
                    context.contentResolver.notifyChange(
                        android.provider.Telephony.Sms.CONTENT_URI, null,
                    )
                }
                store.auditSmsDecision(
                    org.evensteven.smspersistence.SmsAuditEntry(
                        messageId = complete.wireIdentity ?: "blocked",
                        sender = message.key.sender,
                        decision = org.evensteven.smspersistence.SmsDecision.BLOCKED,
                        reason = reason.name,
                        timestampMs = message.completedAt,
                    ),
                )
                log.logSafely("SMS_SCREENED category=blocked reason=${reason.name}")
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.SmsRxCode.EXIT_SCREENING_BLOCKED,
                    f = mapOf("reason" to reason.name, "stage" to "delivery_runtime"),
                )
                // A later blocked decision in the same thread clears the banner:
                // the latest decision is no longer Warn. Fail-open cleanup.
                runCatching {
                    org.evensteven.phone.sms.TextsWarnBannerStore.drop(
                        context,
                        org.evensteven.phone.data.CarrierSmsHistoryMapper.carrierThreadKey(
                            complete.message.key.subscriptionId,
                            complete.message.key.sender,
                        ),
                    )
                }.onFailure { failure ->
                    log.logSafely("TEXTS_WARN_BANNER category=blocked_drop_failed error=${failure.javaClass.simpleName}")
                }
                return
            }
            else -> Unit // Allow / NoResponse: fail open, existing path
        }
        // A later plain-Allow decision in the same thread clears the banner:
        // the thread's latest decision is no longer Warn (protected/allowed
        // senders never warn). Fail-open cleanup never disturbs delivery.
        if (screened.warnListName == null &&
            outcome is org.evensteven.phone.screening.ScreeningOutcome.Allow
        ) {
            runCatching {
                org.evensteven.phone.sms.TextsWarnBannerStore.drop(
                    context,
                    org.evensteven.phone.data.CarrierSmsHistoryMapper.carrierThreadKey(
                        complete.message.key.subscriptionId,
                        complete.message.key.sender,
                    ),
                )
            }.onFailure { failure ->
                log.logSafely("TEXTS_WARN_BANNER category=drop_failed error=${failure.javaClass.simpleName}")
            }
        }
        // ES-SMS23 WARN: exactly ONE warning notice per assembled message when
        // the Texts scan chose WARN and the decision is Allow (deliver normally).
        // Fail-open: a notice failure never disturbs delivery.
        if (screened.warnListName != null) {
            runCatching {
                postTextsWarnNotice(context, complete.message.key.subscriptionId, complete.message.key.sender, screened.warnListName)
            }.onFailure { failure ->
                log.logSafely("TEXTS_WARN_NOTICE category=failed error=${failure.javaClass.simpleName}")
            }
            // Persist delivery's recorded AllowWithWarn decision for the open
            // thread banner: same effective decision as the notice, no re-match.
            runCatching {
                val app = context.applicationContext as? org.evensteven.phone.EvenStevenApp
                val version = app?.settingsRepository?.warnVersion?.value ?: 0
                org.evensteven.phone.sms.TextsWarnBannerStore.record(
                    context,
                    org.evensteven.phone.data.CarrierSmsHistoryMapper.carrierThreadKey(
                        complete.message.key.subscriptionId,
                        complete.message.key.sender,
                    ),
                    screened.warnListName,
                    version,
                )
            }.onFailure { failure ->
                log.logSafely("TEXTS_WARN_BANNER category=failed error=${failure.javaClass.simpleName}")
            }
        }
        // Alert mode from the same persisted setting the intake used
        // (default OFF = alert all senders; §1-B.5 + missing-notification
        // fix). Screening suppression still applies upstream via
        // complete.alertAllowed (blocked/screened senders stay silent).
        DurableSmsDelivery(
            store, journal, gateway, role, log = log,
            alertMode = smsAlertModeFor(context),
        ) { _tag ->
            // Pure alert posting; the single ALERT_POSTED/ALERT_SUPPRESSED record is
            // DurableSmsDelivery's one-per-decision emit (spec B.5).
            when (role.checkHeld("delivery_runtime", log)) {
                GateCheck.HELD -> {
                    val posted = postCarrierSmsAlert(context, complete)
                    if (posted) AlertOutcome.Posted
                    else AlertOutcome.Suppressed("notification_permission_off_or_channel_blocked")
                }
                GateCheck.ROLE_LOST -> {
                    log.logSafely("ROLE_LOST category=delivery_runtime")
                    AlertOutcome.Suppressed("role_lost")
                }
                GateCheck.EXCEPTION -> {
                    AlertOutcome.Suppressed("gate_exception")
                }
            }
        }.deliver(complete)
    }
}

/**
 * One screened assembled message: the coordinator outcome plus the ES-SMS23
 * Texts-channel WARN notice name (non-null only for WARN -> Allow, when the
 * notice gate passes), null otherwise.
 */
internal data class SmsScreeningResult(
    val outcome: org.evensteven.phone.screening.ScreeningOutcome,
    val warnListName: String? = null,
)

/**
 * Runs the #448 SMS screening coordinator over one assembled inbound
 * message, with the ES-SMS23 per-list Texts scan ([textsScan]) threaded as
 * textsListAction. Config comes from the `evensteven_sms_screening` prefs via
 * the persisted codec (defaults fail-open/disabled until a settings
 * surface writes config — blocked-folder UI is a follow-up slice).
 * Snapshot mapping: SMS role held + permissions feed the coordinator's
 * SMS gates; call-screening fields stay neutral (SMS screening is
 * independent of CALL_SCREENING by design).
 */
private fun screenIncomingSms(
    context: Context,
    complete: IntakeOutcome.Complete,
): SmsScreeningResult {
    val producer = AndroidSmsRoleSnapshotProducer(context)
    val coordinator = org.evensteven.phone.screening.SmsScreeningCoordinator(
        snapshots = org.evensteven.phone.screening.RoleSnapshotSource { nowMs ->
            val s = producer.snapshot()
            org.evensteven.phone.screening.RoleSnapshot(
                takenAtMs = nowMs,
                sdkInt = Build.VERSION.SDK_INT,
                roleAvailable = s.roleAvailable,
                roleHeld = false,
                ownComponentEligible = s.roleHeld,
                screeningPermissionGranted = s.permissionsGranted,
                smsRoleHeld = s.roleHeld && s.permissionsGranted && !s.observationFailed,
            )
        },
        configProvider = {
            val prefs = context.getSharedPreferences(
                "evensteven_sms_screening", Context.MODE_PRIVATE,
            )
            val sms = org.evensteven.phone.data.SmsScreeningConfigCodec.decode(
                prefs.all.filterValues { it != null },
            )
            // Shared #36 lists (issue #448): union call-screening
            // explicit deny/allow from the main settings prefs so one
            // blocked-sender list governs calls and SMS. SMS toggles
            // stay SMS-specific; deny precedence is unchanged.
            val callPrefs = context.getSharedPreferences(
                "evensteven_settings", Context.MODE_PRIVATE,
            )
            val call = org.evensteven.phone.data.ScreeningConfigCodec.decode(
                callPrefs.all.filterValues { it != null },
            )
            sms.withSharedCallScreeningLists(call)
        },
        clockMs = { android.os.SystemClock.elapsedRealtime() },
    )
    val scan = textsScan(context, complete.message.key.subscriptionId, complete.message.key.sender)
    val outcome = coordinator.onIncomingSms(
        org.evensteven.phone.screening.IncomingSms(
            sender = complete.message.key.sender,
            presentation = smsPresentation(complete.message.key.sender),
            identity = complete.contact.toScreeningIdentity(complete.message.displayName),
            body = complete.message.body,
        ),
        scan.action,
    )
    val warnListName = when {
        scan.action != org.evensteven.phone.screening.TextsListAction.Warn -> null
        outcome !is org.evensteven.phone.screening.ScreeningOutcome.AllowWithWarn -> null
        scan.warnListName == null -> null
        else -> scan.warnListName
    }
    return SmsScreeningResult(outcome, warnListName)
}

/**
 * ES-SMS23 Texts-channel scan (board-aligned storage, ownership 02:07): for
 * the incoming message's subscription S, every subscribed list whose effective
 * Texts choice != OFF is matched against the sender's international digits.
 * Choice resolution per list L on subscription S is ONE shared resolver,
 * SettingsRepository.effectiveTextsChoiceFor(S, L) - the same resolver the
 * dialog/list rendering uses, so display and delivery can never disagree
 * (SIM-per-list override malformed -> explicit OFF fail-closed; unset ->
 * inherited per-list cell else all-line default). Unknown subscription
 * or unresolvable line -> null action, NO filtering match at all (fail-open,
 * deliver normally). Lists not yet loaded -> no match (fail-open, documented).
 * Matching collects (listName, choice) for choice != OFF lists containing the
 * sender; strongestTextsAction + chooseListName pick ONE action and ONE warn
 * list name. Every failure fails open to null (deliver normally).
 */
internal data class TextsScan(
    val action: org.evensteven.phone.screening.TextsListAction?,
    val warnListName: String?,
)

internal fun textsScan(
    context: Context,
    subscriptionId: Int,
    sender: String?,
): TextsScan = runCatching {
    val store = EvenStevenApp.instance.spamLists
    // Belt: unknown subscription / unresolvable line -> no filtering match at all.
    if (subscriptionId < 0 || subscriptionId == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID) {
        return@runCatching TextsScan(null, null)
    }
    val active = runCatching {
        context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
            .map { it.subscriptionId }.toSet()
    }.getOrDefault(emptySet())
    if (subscriptionId !in active) return@runCatching TextsScan(null, null)
    val bindings = runCatching { EvenStevenApp.instance.simRepository.inventory.value.bindings }
        .getOrDefault(emptyList())
    if (bindings.none { it.subscriptionId == subscriptionId }) return@runCatching TextsScan(null, null)

    val perLineIso = runCatching {
        SubscriptionManager.from(context).activeSubscriptionInfoList
            ?.firstOrNull { it.subscriptionId == subscriptionId }?.getCountryIso()
            ?.takeIf { it.isNotBlank() }?.uppercase(java.util.Locale.ROOT)
    }.getOrNull()
    val callingCode = if (perLineIso != null) {
        org.evensteven.phone.screening.CallerCountry.callingCode(perLineIso)
    } else {
        // Per-line country uncertain: national-format senders stay unattributable
        // (no match action); explicit '+' international remains unambiguous.
        if (sender.orEmpty().trimStart().startsWith("+")) null else return@runCatching TextsScan(null, null)
    }
    // Reuse the existing sender normalization (#455/#580): unattributable sender -> no match.
    val digits = org.evensteven.phone.screening.SpamListParser.internationalDigits(sender.orEmpty(), callingCode)
        ?: return@runCatching TextsScan(null, null)

    val lists = store.lists.value
    val matching = mutableListOf<Pair<String, org.evensteven.phone.screening.TextsListChoice>>()
    val repo = org.evensteven.phone.EvenStevenApp.instance.settingsRepository
    for (list in lists) {
        // boss958 02:20Z: SIM override distinguishes list as well as subscription. ONE shared
        // resolver (SettingsRepository.effectiveTextsChoiceFor) decides display and delivery alike.
        val repoChoice = repo.effectiveTextsChoiceFor(subscriptionId, list.id)
        val choice = repoChoice?.let { org.evensteven.phone.screening.TextsListChoice.entries.firstOrNull { it.name == repoChoice.name } }
            ?: org.evensteven.phone.screening.TextsListChoice.OFF
        if (choice == org.evensteven.phone.screening.TextsListChoice.OFF) continue
        // Lists not yet loaded (or unreadable) -> no match for this list, fail open.
        val numbers = store.loadedNumbers[list.id] ?: continue
        if (!numbers.contains(digits)) continue
        matching.add(list.offer.name to choice)
    }
    val action = org.evensteven.phone.screening.strongestTextsAction(matching.map { it.second })
    val warnListName = if (action == org.evensteven.phone.screening.TextsListAction.Warn) {
        org.evensteven.phone.screening.chooseListName(matching)
    } else null
    smsRoleLogger.logSafely(
        "SMS_TEXTS category=scan matches=${matching.size} action=${action?.javaClass?.simpleName}",
    )
    TextsScan(action, warnListName)
}.getOrDefault(TextsScan(null, null))

/** Board-aligned storage parse: String OFF|WARN|MOVE_TO_BLOCKED; absent/wrong -> OFF fail-open. */
internal fun textsChoiceFrom(raw: Any?): org.evensteven.phone.screening.TextsListChoice =
    org.evensteven.phone.screening.TextsListChoice.entries.firstOrNull {
        it.name == (raw as? String)
    } ?: org.evensteven.phone.screening.TextsListChoice.OFF

/**
 * Sender-attribution mapping mirroring the call side's [callerIdentity]
 * per call semantics: a resolved saved contact is Saved, a missing contact
 * is Unsaved, and anything unattributable (contacts access revoked /
 * lookup timed out) is ContactsUnavailable/LookupError so the rules fail
 * open exactly as calls do instead of rejecting everyone while contacts
 * is unreadable. The intake lookup resolves Found without carrying the
 * contact's display name today; the decision branches on the identity
 * only, so the display name (when assembly carried one) is passed through.
 */
private fun ContactResult.toScreeningIdentity(displayName: String?): CallerIdentity = when (this) {
    is ContactResult.Found -> CallerIdentity.Saved(displayName.orEmpty())
    ContactResult.Missing -> CallerIdentity.Unsaved
    ContactResult.TimedOut -> CallerIdentity.LookupError
    ContactResult.AccessRevoked -> CallerIdentity.ContactsUnavailable
}

/**
 * Presentation carry: a numberless text (blank sender) is presented WITHHELD
 * so the rejectWithheld toggle is live for it; every attributed sender is
 * ALLOWED (SMS PDUs carry no caller presentation here).
 */
private fun smsPresentation(sender: String?): CallerPresentation =
    if (sender.isNullOrBlank()) CallerPresentation.WITHHELD else CallerPresentation.ALLOWED

/**
 * Blocked-folder rows for the Messages UI (issue #448): every blocked
 * message across subscriptions, oldest first, presented as incoming
 * read messages under the single blocked pseudo-thread. Role-gated;
 * empty when the role is not held or the store is unreadable.
 * Oldest first = arrival order (ascending blocked_sms.id, one global
 * AUTOINCREMENT space across subscriptions); received_at is display-only
 * and never the sort key (issue #609).
 */
internal fun loadBlockedCarrierMessages(
    context: Context,
): List<org.evensteven.phone.model.VoipMessage> {
    if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return emptyList()
    return runCatching {
        AndroidSmsProofDatabase(context).use { helper ->
            val sql = SmsProofSqlDatabase(helper.readableDatabase)
            val store = SqliteSmsStore(sql)
            val subs = sql.query(
                "SELECT DISTINCT subscription_id FROM blocked_sms ORDER BY subscription_id",
            ).map { (it.getValue("subscription_id") as Number).toInt() }
            subs.flatMap { store.blockedMessages(it) }
                // Cross-subscription merge primary is the insertion id: single
                // global AUTOINCREMENT space keeps oldest-first = arrival across
                // subscriptions (issue #609); wall receivedAt display-only.
                .sortedWith(compareBy({ it.id }))
                .map { row ->
                    org.evensteven.phone.model.VoipMessage(
                        id = "blocked:${row.id}",
                        threadKey = org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY,
                        accountId = org.evensteven.phone.data.CarrierSmsHistoryMapper
                            .carrierAccountId(row.message.subscriptionId),
                        remoteAddress = row.message.sender,
                        remoteDisplayName = row.message.sender,
                        body = row.message.body,
                        direction = org.evensteven.phone.model.VoipMessageDirection.INCOMING,
                        status = org.evensteven.phone.model.VoipMessageStatus.RECEIVED,
                        transport = org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS,
                        timestampMs = row.message.receivedAt,
                        isRead = true,
                    )
                }
        }
    }.onFailure { failure ->
        smsRoleLogger.logSafely(
            "BLOCKED_LOAD category=failed gate=${failure.javaClass.simpleName}",
        )
    }.getOrDefault(emptyList())
}

/** [org.evensteven.phone.sms.PrivateInboundCopies.remove] on the app's own database (issue #1014). */
internal fun deletePrivateInboundCopies(
    context: Context,
    threadKey: String?,
    smsIds: Set<Long>,
    texts: Map<Long, org.evensteven.phone.sms.InboxText>,
): Boolean = AndroidSmsProofDatabase(context).use { helper ->
    val sql = SmsProofSqlDatabase(helper.writableDatabase)
    // Both create their tables on a phone that never received a text.
    SqliteSmsStore(sql)
    SqliteDeliveryJournal(sql)
    org.evensteven.phone.sms.PrivateInboundCopies(sql).remove(threadKey, smsIds, texts)
}

/** Deletes one blocked text, or with a null [id] the whole blocked folder. */
internal fun deletePrivateBlockedCopies(context: Context, id: Long?) {
    AndroidSmsProofDatabase(context).use { helper ->
        val sql = SmsProofSqlDatabase(helper.writableDatabase)
        SqliteSmsStore(sql)
        if (id == null) sql.execute("DELETE FROM blocked_sms") else sql.execute("DELETE FROM blocked_sms WHERE id = ?", listOf(id))
    }
}

private class AndroidSmsProofDatabase(context: Context) :
    SQLiteOpenHelper(context, "sms-delivery-proof-v1.db", null, 1) {
    // Each donor schema runs in a transaction on the same private connection.
    override fun onCreate(db: SQLiteDatabase) = Unit
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("unexpected SMS proof database version")
    }
}

private class SmsProofSqlDatabase(private val database: SQLiteDatabase) : SqlDatabase {
    override fun execute(sql: String, args: List<Any?>): Int {
        if (args.isEmpty()) {
            database.execSQL(sql)
            return 0
        }
        return database.compileStatement(sql).use { statement ->
            args.forEachIndexed { index, value ->
                when (value) {
                    null -> statement.bindNull(index + 1)
                    is Number -> statement.bindLong(index + 1, value.toLong())
                    is String -> statement.bindString(index + 1, value)
                    else -> error("unsupported SMS proof bind value")
                }
            }
            statement.executeUpdateDelete()
        }
    }

    override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> =
        database.rawQuery(sql, args.map { requireNotNull(it).toString() }.toTypedArray()).use { cursor ->
            val names = cursor.columnNames
            buildList {
                while (cursor.moveToNext()) {
                    add(names.indices.associate { index ->
                        names[index] to when (cursor.getType(index)) {
                            Cursor.FIELD_TYPE_NULL -> null
                            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                            Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
                            else -> error("unsupported SMS proof column type")
                        }
                    })
                }
            }
        }

    override fun <T> transaction(block: () -> T): T {
        database.beginTransaction()
        return try {
            val result = block()
            database.setTransactionSuccessful()
            result
        } finally {
            database.endTransaction()
        }
    }
}

/**
 * Carrier SMS arrival alert (overnight §1-B.5): sender + text, tap
 * opens the carrier thread, inline reply sends on the same SIM.
 * Body text stays in the notification only — never logged (the
 * caller logs categories). VISIBILITY_PRIVATE keeps content off
 * the secure lockscreen while showing sender+text in the shade.
 */
internal const val CARRIER_REPLY_ACTION = "org.evensteven.phone.sms.CARRIER_REPLY"
internal const val CARRIER_REPLY_INPUT_KEY = "carrier_reply_text"
internal const val EXTRA_CARRIER_SUBSCRIPTION_ID = "carrier_subscription_id"
internal const val EXTRA_CARRIER_ADDRESS = "carrier_address"
internal const val EXTRA_CARRIER_NOTIF_ID = "carrier_notif_id"

private fun postCarrierSmsAlert(context: Context, complete: IntakeOutcome.Complete): Boolean = complete.message.let {
    postCarrierAlert(context, it.key.subscriptionId, it.key.sender, it.displayName, it.body)
}

internal fun postCarrierAlert(
    context: Context,
    subscriptionId: Int,
    sender: String,
    displayName: String?,
    body: String,
    failureNotice: Boolean = false,
): Boolean {
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) return false
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return false
    val channel = "sms_carrier"
    manager.createNotificationChannel(
        NotificationChannel(
            channel,
            context.getString(R.string.tab_messages),
            NotificationManager.IMPORTANCE_DEFAULT,
        ),
    )
    if (manager.getNotificationChannel(channel)?.importance ==
        NotificationManager.IMPORTANCE_NONE
    ) return false

    val threadKey = org.evensteven.phone.data.CarrierSmsHistoryMapper
        .carrierThreadKey(subscriptionId, sender)
    val notifId = threadKey.hashCode()

    // #1159: a SIM text for the conversation that is on screen is read, not
    // announced. The coordinator's key is null while the activity is stopped
    // (#1155), so a text arriving behind Home or the lock screen still posts
    // its notice and stays unread; anything else (another thread, no activity)
    // falls through to the normal notification below. Failure notices (an MMS
    // download that never arrived) always post: they are not a text the user
    // can already see in the thread.
    val activeThreadKey = runCatching {
        (context.applicationContext as? org.evensteven.phone.EvenStevenApp)
            ?.callCoordinator?.activeMessageThreadKey
    }.getOrNull()
    if (!failureNotice && activeThreadKey == threadKey) {
        runCatching {
            org.evensteven.phone.sms.CarrierSmsHistoryHolder.markRead(context, threadKey)
        }
        return false
    }

    val openIntent = android.content.Intent(
        context,
        org.evensteven.phone.ui.MainActivity::class.java,
    ).apply {
        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
            android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
    }
    val openPending = android.app.PendingIntent.getActivity(
        context, notifId, openIntent,
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            android.app.PendingIntent.FLAG_IMMUTABLE,
    )
    val replyIntent = android.content.Intent(CARRIER_REPLY_ACTION).apply {
        setClass(context, CarrierSmsReplyReceiver::class.java)
        putExtra(EXTRA_CARRIER_SUBSCRIPTION_ID, subscriptionId)
        putExtra(EXTRA_CARRIER_ADDRESS, sender)
        putExtra(EXTRA_CARRIER_NOTIF_ID, notifId)
        putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
    }
    val replyPending = android.app.PendingIntent.getBroadcast(
        context, notifId, replyIntent,
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            android.app.PendingIntent.FLAG_MUTABLE,
    )
    val replyAction = Notification.Action.Builder(
        android.R.drawable.ic_menu_send,
        context.getString(R.string.notif_carrier_reply),
        replyPending,
    ).addRemoteInput(
        android.app.RemoteInput.Builder(CARRIER_REPLY_INPUT_KEY)
            .setLabel(context.getString(R.string.messages_input_hint))
            .build(),
    ).build()

    val notification = Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setContentTitle(displayName?.takeIf { it.isNotBlank() } ?: sender)
        .setContentText(body.take(120))
        .setStyle(Notification.BigTextStyle().bigText(body))
        .setContentIntent(openPending)
        .setAutoCancel(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .addAction(replyAction)
        .build()
    manager.notify(threadKey, notifId, notification)
    return true
}

/**
 * Says in the shade how a text sent from outside the app ended. "Not sent" is
 * only claimed when that is known. False when it could not be shown.
 */
internal fun postCarrierSendResult(
    context: Context,
    threadKey: String,
    notifId: Int,
    address: String,
    text: String,
    result: org.evensteven.phone.messaging.VoipMessageSendResult?,
): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    val channel = "sms_carrier"
    manager.createNotificationChannel(
        NotificationChannel(channel, context.getString(R.string.tab_messages), NotificationManager.IMPORTANCE_DEFAULT),
    )
    val sent = result is org.evensteven.phone.messaging.VoipMessageSendResult.Dispatched
    val open = android.app.PendingIntent.getActivity(
        context, notifId,
        android.content.Intent(context, org.evensteven.phone.ui.MainActivity::class.java).apply {
            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
        },
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
    )
    manager.notify(
        threadKey, notifId,
        Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(address)
            .setContentText(if (sent) text else carrierSendProblem(context, text, result))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply { if (sent) setTimeoutAfter(1_000) }
            .build(),
    )
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
}
/**
 * ES-SMS23 Texts WARN notice (binding 4): exactly ONE warning notice per
 * sender, reusing the SpamWarningNotification pattern — channel `spam_warning`,
 * title = sender digits, content = list name warning string
 * (R.string.spam_warning with the single chosen list name), never the body.
 * ONE notice only even when several lists match (chooseListName single name;
 * never per-list duplicates). Never duplicates warnings for the same sender
 * within a short window: the tag is per sender (stable id) so a repeat
 * replaces the same notice, and setOnlyAlertOnce(true) suppresses repeat
 * alerting. Fail-open: a notice failure never disturbs delivery.
 */
private fun postTextsWarnNotice(context: Context, subscriptionId: Int, sender: String?, listName: String) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    // #1159-style active-thread suppression (unified with postCarrierAlert): the
    // Warn notice never duplicates while the conversation is on screen; the
    // message is already delivered into the thread and stays read. Warn is never
    // a failure notice, so suppression always applies (Blocked/Move stays silent
    // by construction; MMS failure notices keep failureNotice=true in postCarrierAlert).
    if (sender != null) {
        val threadKey = org.evensteven.phone.data.CarrierSmsHistoryMapper
            .carrierThreadKey(subscriptionId, sender)
        val activeThreadKey = runCatching {
            (context.applicationContext as? org.evensteven.phone.EvenStevenApp)
                ?.callCoordinator?.activeMessageThreadKey
        }.getOrNull()
        if (activeThreadKey == threadKey) {
            runCatching {
                org.evensteven.phone.sms.CarrierSmsHistoryHolder.markRead(context, threadKey)
            }
            return
        }
    }
    val channel = "spam_warning"
    manager.createNotificationChannel(
        android.app.NotificationChannel(
            channel,
            context.getString(R.string.channel_spam_warnings),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply { setSound(null, null) },
    )
    if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return
    val notification = android.app.Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setContentTitle(sender ?: listName)
        .setContentText(context.getString(R.string.spam_warning, listName))
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setVisibility(android.app.Notification.VISIBILITY_PRIVATE)
        .apply {
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
                setContentIntent(
                    android.app.PendingIntent.getActivity(
                        context, TEXTS_WARN_NOTIF_ID, intent,
                        android.app.PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            }
        }
        .build()
    // Per-sender tag + stable id: same sender replaces its notice instead of
    // stacking duplicates; different senders keep separate notices.
    manager.notify("sms-texts-warn:$sender", TEXTS_WARN_NOTIF_ID, notification)
}

private const val TEXTS_WARN_NOTIF_ID = 959
/**
 * Inline notification reply (proof flavor): sends on the thread's bound
 * SIM via the carrier history support send path, then cancels the
 * notification. Category-only logging; the reply text is never logged.
 */
class CarrierSmsReplyReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        val results = android.app.RemoteInput.getResultsFromIntent(intent)
        val text = results?.getCharSequence(CARRIER_REPLY_INPUT_KEY)
            ?.toString()?.takeIf { it.isNotBlank() } ?: return
        val subscriptionId = intent.getIntExtra(EXTRA_CARRIER_SUBSCRIPTION_ID, -1)
        val address = intent.getStringExtra(EXTRA_CARRIER_ADDRESS).orEmpty()
        val notifId = intent.getIntExtra(EXTRA_CARRIER_NOTIF_ID, 0)
        val threadKey = intent.getStringExtra(
            org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD,
        )
        if (subscriptionId < 0 || address.isBlank()) return
        Thread {
            val result = org.evensteven.phone.sms.CarrierSmsHistoryHolder
                .send(context, subscriptionId, address, text)
            smsRoleLogger.logSafely(
                "CARRIER_REPLY category=" +
                    result?.javaClass?.simpleName?.lowercase(),
            )
            // The system keeps a notification that was replied to until the app
            // updates it, so a plain cancel leaves it in the shade. Update it:
            // sent = goes away by itself, otherwise it stays and says so.
            if (threadKey != null) postCarrierSendResult(context, threadKey, notifId, address, text, result)
        }.start()
    }
}


internal fun carrierSendProblem(
    context: Context,
    text: String,
    result: org.evensteven.phone.messaging.VoipMessageSendResult?,
): String = when {
    result.isUnconfirmedSend() ->
        context.getString(R.string.msg_status_not_confirmed) + ": " + text
    // #1103: say the plain reason instead of a bare "Not sent" when the
    // refusal is the lost SMS role.
    (result as? org.evensteven.phone.messaging.VoipMessageSendResult.Failed)
        ?.reason == "sms_role_not_held" ->
        context.getString(R.string.notif_sms_role_not_held_not_sent, text)
    // The entry gate reports the lost SMS role under its own category; same
    // plain words (#1153).
    (result as? org.evensteven.phone.messaging.VoipMessageSendResult.Failed)
        ?.reason == "role_lost" ->
        context.getString(R.string.notif_sms_role_not_held_not_sent, text)
    // #1153: without the phone role every SIM is invisible (unreadable
    // phone-account metadata), so the refusal names the cause and the fix
    // instead of a bare "Not sent".
    (result as? org.evensteven.phone.messaging.VoipMessageSendResult.Failed)
        ?.reason == "phone_role_not_held" ->
        "Not sent (EvenSteven is not the default phone app, so it cannot see the SIM; set EvenSteven as default phone app): " + text
    else -> context.getString(R.string.notif_carrier_not_sent, text)
}

/**
 * Says in the shade that a picture or group message (MMS) failed or is not
 * confirmed (#1117), the same promise [postCarrierSendResult] makes for
 * one-to-one texts. Tapping it opens the conversation. False when it could
 * not be shown. [row] is the provider MMS row id: one notice per failed
 * picture, never a stack of repeats for the same row.
 */
internal fun postMmsSendFailure(
    context: Context,
    threadKey: String,
    row: Long,
    title: String,
    unconfirmed: Boolean,
): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    val channel = "sms_carrier"
    manager.createNotificationChannel(
        NotificationChannel(channel, context.getString(R.string.tab_messages), NotificationManager.IMPORTANCE_DEFAULT),
    )
    val open = android.app.PendingIntent.getActivity(
        context, row.toInt(),
        android.content.Intent(context, org.evensteven.phone.ui.MainActivity::class.java).apply {
            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
        },
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
    )
    manager.notify(
        threadKey, row.toInt(),
        Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(
                context.getString(
                    if (unconfirmed) R.string.notif_mms_not_confirmed else R.string.notif_mms_not_sent,
                ),
            )
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build(),
    )
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
}
