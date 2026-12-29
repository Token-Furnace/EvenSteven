package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.messaging.TextNoticeNames
import org.evensteven.phone.messaging.TextPeer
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
import android.util.Log
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.sms.AndroidSmsProviderGateway
import org.evensteven.phone.data.RoleConsent
import org.evensteven.phone.data.RoleConsentStore
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.smspersistence.SqlDatabase
import org.evensteven.smspersistence.SqliteSmsStore
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.TextsListAction
import org.evensteven.phone.screening.TextsListChoice
import org.evensteven.phone.screening.chooseListName
import org.evensteven.phone.screening.strongestTextsAction
import org.evensteven.phone.screening.withSharedCallScreeningLists
import org.evensteven.phone.data.TextsChoice
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.evensteven.smsprovider.ContactResult
import org.evensteven.smsinbound.InboundAlertMode
import org.evensteven.smsinbound.decideInboundAlert
import org.evensteven.smsinbound.toSenderContactOutcome
import org.evensteven.phone.telecom.carrierCountries
import org.evensteven.phone.telecom.homeCountry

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
    flashText: Boolean = false,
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
    // #1513: our own database must never keep a text out of Android's store.
    AndroidSmsProofDatabase(context).use { helper ->
        val (store, journal) = try {
            val sql = SmsProofSqlDatabase(helper.writableDatabase)
            SqliteSmsStore(sql) to SqliteDeliveryJournal(sql) { hideHeldText(context, it) }
        } catch (e: Exception) {
            log.logSafely("DELIVERY_EXCEPTION category=private_database error=${e.javaClass.simpleName}")
            deliverWithoutPrivateDatabase(context, complete, role, flashText, log)
            return
        }
        val gateway = AndroidSmsProviderGateway(context.contentResolver, role)
        // #448/#958 intake wiring: screen the assembled message before any
        // durable storage/provider insert. Blocked messages go to the
        // blocked folder + audit trail only (never the system inbox,
        // never an alert); Allow/NoResponse fail open into the existing
        // durable path unchanged. Texts-list AllowWithWarn delivers to the
        // inbox; its may-be-spam warning rides the single carrier arrival
        // alert inside postCarrierAlert (spamListName), gated exactly once
        // after every gate as before; the coordinator's outcome is trusted
        // (no list block is applied after it).
        val result = screenIncomingSms(context, complete)
        when (val outcome = result.outcome) {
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
                try {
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
                } catch (e: Exception) {
                    log.logSafely("DELIVERY_EXCEPTION category=blocked_store error=${e.javaClass.simpleName}")
                    deliverWithoutPrivateDatabase(context, complete, role, flashText, log)
                    return
                }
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
                return
            }
            else -> Unit // Allow / AllowWithWarn / NoResponse: fail open, existing path;
            // the WARN may-be-spam warning rides the single arrival alert (#1391)
        }
        // Class-0 flash, after screening: blocked senders already returned
        // above (blocked folder + audit, never shown). A shown flash is
        // displayed immediately and not stored (3GPP TS 23.038 §4); one that
        // cannot be shown falls through to the durable store path below.
        // Before the user agreed it is stored instead: the display shows sender and text.
        if (flashText && RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)) {
            val display = complete.message.displayName?.takeIf { it.isNotBlank() }
                ?: complete.message.key.sender
            if (FlashSms.showText(context, display, complete.message.body)) {
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.SmsRxCode.ALERT_POSTED,
                    f = mapOf("flash" to true, "reason" to "flash_displayed"),
                )
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.SmsRxCode.FLASH_DISPLAYED,
                    f = mapOf("flash" to true),
                )
                return
            }
        }
        // Alert mode from the same persisted setting the intake used
        // (default OFF = alert all senders; §1-B.5 + missing-notification
        // fix). Screening suppression still applies upstream via
        // complete.alertAllowed (blocked/screened senders stay silent).
        // #1391: the WARN warning rides the single carrier arrival alert;
        // name the list only when the coordinator's outcome is AllowWithWarn
        // (protections/immunities downgrade it to Allow/AllowRing first, and
        // the warning must not fire then — the same gate the pre-post had).
        val warnListName =
            if (result.outcome is org.evensteven.phone.screening.ScreeningOutcome.AllowWithWarn) result.warnListName else null
        DurableSmsDelivery(
            store, journal, gateway, role, log = log,
            alertMode = smsAlertModeFor(context),
            postStorageFailureAlert = { reason -> postCarrierStorageFailureAlert(context, complete, reason) },
        ) { _tag ->
            // Pure alert posting; the single ALERT_POSTED/ALERT_SUPPRESSED record is
            // DurableSmsDelivery's one-per-decision emit (spec B.5).
            when (role.checkHeld("delivery_runtime", log)) {
                GateCheck.HELD -> {
                    val posted = postCarrierSmsAlert(context, complete, warnListName)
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
 * Runs the #448 SMS screening coordinator over one assembled inbound
 * message. Config comes from the `evensteven_sms_screening` prefs via
 * the persisted codec (defaults fail-open/disabled until a settings
 * surface writes config — blocked-folder UI is a follow-up slice).
 * Snapshot mapping: SMS role held + permissions feed the coordinator's
 * SMS gates; call-screening fields stay neutral (SMS screening is
 * independent of CALL_SCREENING by design).
 */
/**
 * Result of [screenIncomingSms]: the coordinator's screening outcome plus the
 * texts-list action that was applied and, for a WARN decision, the list to
 * name in the single warning notice.
 */
internal data class SmsScreeningResult(
    val outcome: org.evensteven.phone.screening.ScreeningOutcome,
    val textsAction: TextsListAction? = null,
    val warnListName: String? = null,
)

/**
 * Runs the #448/#958 SMS screening coordinator over one assembled inbound
 * message. Config comes from the `evensteven_sms_screening` prefs via
 * the persisted codec (defaults fail-open/disabled until a settings
 * surface writes config — blocked-folder UI is a follow-up slice).
 * Snapshot mapping: SMS role held + permissions feed the coordinator's
 * SMS gates; call-screening fields stay neutral (SMS screening is
 * independent of CALL_SCREENING by design).
 *
 * Texts-list wiring (#958): the sender is matched against the user's spam
 * lists via [SpamListStore.find]; each match is mapped through the 401
 * [SettingsRepository.effectiveTextsChoice] to a [TextsListChoice]; the
 * strongest action via [strongestTextsAction] is passed into
 * [SmsScreeningCoordinator.onIncomingSms] as `textsListAction` (default OFF
 * => null). The emergency-callback window and recently-dialled flags are
 * filled the same way the call path does. The SMS-role membership gate
 * fails open: no list filtering when ROLE_SMS is not held.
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

    val message = complete.message
    val sender = message.key.sender
    val region = homeCountry(context, message.key.subscriptionId)
    val settings = EvenStevenApp.instance.settingsRepository

    // Fill the emergency-callback window and recently-dialled flags the same
    // way the call path does (ScreeningCallScreeningService / SpamWarning).
    // A failed read fails open (false) — never invents a second window.
    val afterEmergencyCall = runCatching { settings.isAfterEmergencyCall() }.getOrDefault(false)
    val recentlyDialled =
        runCatching { EvenStevenApp.instance.callLogRepository.wasRecentlyDialled(sender, region = region) }
            .getOrDefault(false)

    // SMS-role membership gate: if ROLE_SMS is not held, fail open (no list
    // filtering). (deliverOnAndroid already returns early when the role is
    // lost; this guard makes the list scan itself role-gated as required.)
    val roleHeld = runCatching { AndroidSmsRoleGate(context).isSmsRoleHeld() }.getOrDefault(false)
    val matchingLists = if (roleHeld) {
        val homeCountryCode = CallerCountry.callingCode(region)
        EvenStevenApp.instance.spamLists.find(sender, homeCountryCode, homeCountry(context))
    } else {
        emptyList()
    }

    // Map each matching list through the 401 texts-choice storage to a
    // TextsListChoice, then take the strongest action. Default OFF => null
    // action (legacy no-list behaviour).
    val choices = matchingLists.map { list ->
        // chooseListName's contract is name-first (screening-core TextsLists.kt):
        // pair the human list name with the choice; the per-list choice lookup
        // stays keyed by list.id (#1391 fault 2: the internal UUID was shown).
        list.offer.name.ifBlank { list.id } to settings.effectiveTextsChoice(list.id).toTextsListChoice()
    }
    val textsAction = strongestTextsAction(choices.map { it.second })
    // Name the strongest-choice list for the single warning notice (WARN only).
    val warnListName = when {
        textsAction == TextsListAction.Warn -> chooseListName(choices)
        else -> null
    }

    val outcome = coordinator.onIncomingSms(
        org.evensteven.phone.screening.IncomingSms(
            sender = sender,
            presentation = smsPresentation(sender),
            identity = complete.contact.toScreeningIdentity(message.displayName),
            body = message.body,
            afterEmergencyCall = afterEmergencyCall,
            recentlyDialled = recentlyDialled,
            homeCountry = region,
        ),
        textsListAction = textsAction,
    )
    return SmsScreeningResult(outcome, textsAction, warnListName)
}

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
internal fun ContactResult.toScreeningIdentity(displayName: String?): CallerIdentity = when (this) {
    is ContactResult.Found -> CallerIdentity.Saved(displayName.orEmpty())
    ContactResult.Missing -> CallerIdentity.Unsaved
    ContactResult.TimedOut -> CallerIdentity.LookupError
    ContactResult.AccessRevoked -> CallerIdentity.ContactsUnavailable
    // The lookup was deliberately skipped. A saved sender must not be
    // blocked by rejectUnknown while agreement is pending.
    ContactResult.ConsentGated -> CallerIdentity.ContactsUnavailable
}

/**
 * Presentation carry: a numberless text (blank sender) is presented WITHHELD
 * so the rejectWithheld toggle is live for it; every attributed sender is
 * ALLOWED (SMS PDUs carry no caller presentation here).
 */
private fun smsPresentation(sender: String?): CallerPresentation =
    if (sender.isNullOrBlank()) CallerPresentation.WITHHELD else CallerPresentation.ALLOWED

/** 401 stores TextsChoice; screening-core strongestTextsAction takes TextsListChoice. */
private fun TextsChoice.toTextsListChoice(): TextsListChoice = when (this) {
    TextsChoice.OFF -> TextsListChoice.OFF
    TextsChoice.WARN -> TextsListChoice.WARN
    TextsChoice.MOVE_TO_BLOCKED -> TextsListChoice.MOVE_TO_BLOCKED
}

/**
 * The one warn-aware post for a texts-list WARN decision (#1391): the
 * may-be-spam wording rides this single carrier arrival alert, warning-first,
 * while the expanded notice and the thread carry the text. The wording is the
 * locale-complete call-side key R.string.spam_warning (%1$s = the list name),
 * applied inside postCarrierAlert's builder from spamListName; no body-text
 * logging anywhere on this path.
 */
private fun postTextsWarnNotice(context: Context, complete: IntakeOutcome.Complete, listName: String): Boolean {
    val message = complete.message
    // Wording comes from R.string.spam_warning (%1$s = listName), applied inside
    // postCarrierAlert's builder from spamListName — never a fixed English literal.
    return postCarrierAlert(context, message.key.subscriptionId, message.key.sender, message.displayName, message.body, spamListName = listName)
}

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
    org.evensteven.phone.sms.PrivateInboundCopies(sql).remove(threadKey, smsIds, texts, carrierCountries(context))
}

/** Deletes one blocked text, or with a null [id] the whole blocked folder. */
internal fun deletePrivateBlockedCopies(context: Context, id: Long?) {
    AndroidSmsProofDatabase(context).use { helper ->
        val sql = SmsProofSqlDatabase(helper.writableDatabase)
        SqliteSmsStore(sql)
        if (id == null) sql.execute("DELETE FROM blocked_sms") else sql.execute("DELETE FROM blocked_sms WHERE id = ?", listOf(id))
    }
}

internal class AndroidSmsProofDatabase(context: Context) :
    SQLiteOpenHelper(context, "sms-delivery-proof-v1.db", null, 2) {
    // Each donor schema runs in a transaction on the same private connection.
    override fun onCreate(db: SQLiteDatabase) = MmsScreeningStore.createTable(db)
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2) { "unexpected SMS proof database version" }
        MmsScreeningStore.migrateFromV1(db)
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

private fun postCarrierSmsAlert(
    context: Context,
    complete: IntakeOutcome.Complete,
    warnListName: String?,
): Boolean = complete.message.let {
    when (warnListName) {
        // #1391: a WARN-listed text posts through the warn-aware helper so the
        // may-be-spam wording rides the single arrival alert (same slot, same
        // tag/id contract); every other arrival keeps today's notice.
        null -> postCarrierAlert(context, it.key.subscriptionId, it.key.sender, it.displayName, it.body)
        else -> postTextsWarnNotice(context, complete, warnListName)
    }
}

/**
 * A received text Android's store did not take (AUDIT Q9): queued first, then
 * the "not saved" notice for that row. No message body is logged.
 */
internal fun postCarrierStorageFailureAlert(context: Context, complete: IntakeOutcome.Complete, reason: String): AlertOutcome =
    HeldTextAlert.raise(
        reason,
        roleHeld = { AndroidSmsRoleGate(context).isSmsRoleHeld() },
        enqueue = { queueHeldText(context, complete, reason) },
        deliveryKey = HeldTextQueue.keyOf(complete),
        show = { rowId ->
            HeldTextPopup.show(
                context, complete.message.key.sender, complete.message.body, reason, rowId,
                receivedAt = complete.message.completedAt,
                homeCountry = homeCountry(context, complete.message.key.subscriptionId),
                subscriptionId = complete.message.key.subscriptionId,
                deliveryKey = HeldTextQueue.keyOf(complete),
            )
        },
    )

/** The held row for this text, the same one when it is raised again. */
private fun queueHeldText(context: Context, complete: IntakeOutcome.Complete, reason: String): Long? =
    AndroidSmsProofDatabase(context).use { helper ->
        val sql = SmsProofSqlDatabase(helper.writableDatabase)
        HeldTextQueue.schema(sql)
        HeldTextQueue.enqueue(
            sql,
            key = HeldTextQueue.keyOf(complete),
            subscriptionId = complete.message.key.subscriptionId,
            sender = complete.message.key.sender,
            reference = complete.message.key.reference,
            body = complete.message.body,
            receivedAt = complete.message.completedAt,
            reason = reason,
        )
    }

/**
 * The small line under a text that was not saved: the name of the error Android
 * threw, or null for "Android gave no reason". Our own labels for the failed step
 * are not Android's words: they stand under More info only.
 */
internal fun friendlyReason(reason: String): String? =
    reason.substringBefore(':').takeIf { ANDROID_ERROR_NAME.matches(it) }?.take(60)

private val ANDROID_ERROR_NAME = Regex("[A-Za-z0-9_$]*(Exception|Error)")

/** What More info lists (Shri, 27 December 2026): time, the SIM when known, the full error. */
internal fun heldTextDetails(timeLabel: String, time: String, simLabel: String, sim: String?, reason: String): String =
    listOfNotNull("$timeLabel: $time", sim?.let { "$simLabel: $it" }, reason.takeIf { it.isNotBlank() }).joinToString("\n")

/** "SIM 1" by slot. The SIM's own name can be a phone number, so it is never used here. */
internal fun simSlotName(slotIndex: Int): String? = slotIndex.takeIf { it >= 0 }?.let { "SIM ${it + 1}" }

/**
 * [reason] as More info may show it. A step label of ours has no colon and is
 * shown as it is. An error of Android reads "Name: message", and the message can
 * repeat the sender or the words in any form. So nothing is copied from it: when it
 * starts with wording of SQLite, that wording is written from [SQLITE_ERRORS], with
 * the code when it belongs to that wording. Otherwise the name stands alone.
 */
internal fun safeErrorDetail(reason: String): String {
    if (':' !in reason) return reason
    val name = friendlyReason(reason) ?: return ""
    val message = reason.substringAfter(':').trim().removePrefix("verify ").removePrefix("lookup ")
    val error = SQLITE_ERRORS.firstOrNull { message.startsWith(it.wording) } ?: return name
    // SQLite "Result and Error Codes": the low 8 bits of an extended code are its primary code.
    val code = SQLITE_CODE.matchAt(message, error.wording.length)?.groupValues?.get(1)?.toInt()
        ?.takeIf { it and 0xff == error.code }
    return "$name: ${error.wording}" + (code?.let { " (code $it ${error.codeName})" } ?: "")
}

private class SqliteError(val wording: String, val code: Int, val codeName: String)

private val SQLITE_ERRORS = listOf(
    SqliteError("database or disk is full", 13, "SQLITE_FULL"),
    SqliteError("database is locked", 5, "SQLITE_BUSY"),
    SqliteError("database table is locked", 6, "SQLITE_LOCKED"),
    SqliteError("disk I/O error", 10, "SQLITE_IOERR"),
    SqliteError("attempt to write a readonly database", 8, "SQLITE_READONLY"),
    SqliteError("unable to open database file", 14, "SQLITE_CANTOPEN"),
    SqliteError("database disk image is malformed", 11, "SQLITE_CORRUPT"),
)
private val SQLITE_CODE = Regex(" \\(code (\\d{1,5})\\b")

/**
 * Surface the held-text queue at app start: every queued text gets its notice
 * again, under the same tag, and the popup. Only Discard removes the row.
 */
internal fun surfaceHeldQueue(context: Context) {
    if (!mayShowHeldTexts(context)) return
    AndroidSmsProofDatabase(context).use { helper ->
        val sql = SmsProofSqlDatabase(helper.writableDatabase)
        runCatching { HeldTextQueue.schema(sql) }
        synchronized(providerInsertLock) {
            val rows = runCatching { HeldTextQueue.rows(sql) }.getOrDefault(emptyList())
            for (row in rows) {
                runCatching {
                    HeldTextPopup.show(
                        context, row.sender, row.body, row.reason, row.id,
                        receivedAt = row.receivedAt,
                        homeCountry = homeCountry(context, row.subscriptionId),
                        subscriptionId = row.subscriptionId,
                    )
                }
            }
        }
    }
}

/**
 * Discard. Off the caller's thread: a delivery or a retry pass may hold the lock.
 * [onGone] runs on that thread, and only once the text is deleted.
 */
internal fun removeHeldText(context: Context, id: Long, key: String, onGone: (rowId: Long?) -> Unit) {
    val app = context.applicationContext
    Thread {
        fun <T> database(use: (SmsProofSqlDatabase) -> T): T = AndroidSmsProofDatabase(app).use { helper ->
            synchronized(providerInsertLock) { use(SmsProofSqlDatabase(helper.writableDatabase)) }
        }
        discardOrKeep(
            id,
            discard = {
                runCatching { database { discardHeldText(it, id, key) } }
                    .onFailure { smsRoleLogger.logSafely("HELD_DISCARD category=failed error=${it.javaClass.simpleName}") }
                    .getOrThrow()
            },
            retryPending = { database { SqliteDeliveryJournal(it).hasRetry(key) } },
            waitBeforeRetry = { Thread.sleep(250) },
            onGone = onGone,
        )
    }.start()
}

/** Takes one held text off the screen and out of the notices; the database is not touched. */
internal fun hideHeldText(context: Context, id: Long) {
    org.evensteven.phone.ui.HeldTextLive.remove(id)
    HeldTextPopup.clear(context, id)
}

/** Runs [show] while the text of a tapped notice is still held; see [openHeldTextIfKept]. Reads off the caller's thread. */
internal fun ifHeldTextStillKept(context: Context, id: Long, key: String, show: () -> Unit) {
    if (id < 0 && key.isEmpty()) return show() // a text Android refused: nothing to look up
    val app = context.applicationContext
    Thread {
        openHeldTextIfKept(
            id,
            isKept = {
                AndroidSmsProofDatabase(app).use { helper ->
                    isStillHeld(SmsProofSqlDatabase(helper.writableDatabase), it, key)
                }
            },
            waitBeforeRetry = { Thread.sleep(1_000) },
            show = show,
            gone = { HeldTextPopup.clear(app, id) },
        )
    }.start()
}

/**
 * Held texts are shown again only while EvenSteven is the texting app and the
 * user agreed. Otherwise they stay queued, unchanged, until both are true.
 */
private fun mayShowHeldTexts(context: Context): Boolean =
    AndroidSmsRoleGate(context).isSmsRoleHeld() &&
        RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)

internal fun notifyHeldTexts(context: Context) {
    if (!mayShowHeldTexts(context)) return
    AndroidSmsProofDatabase(context).use { helper ->
        val sql = SmsProofSqlDatabase(helper.writableDatabase)
        val journal = SqliteDeliveryJournal(sql)
        synchronized(providerInsertLock) {
        val held = runCatching { journal.unacknowledgedHeld() }.getOrDefault(emptyList())
        for (ref in held) {
            val row = runCatching {
                sql.query(
                    "SELECT subscription_id, sender, reference, body, received_at FROM inbound_sms " +
                        "WHERE generation = ? AND received_at = ? ORDER BY id LIMIT 1",
                    listOf(ref.generation, ref.receivedAt),
                ).firstOrNull()
            }.getOrNull() ?: continue
            val complete = IntakeOutcome.Complete(
                message = org.evensteven.smsinbound.AssembledMessage(
                    key = org.evensteven.smsinbound.MessageKey(
                        subscriptionId = (row.getValue("subscription_id") as Number).toInt(),
                        sender = row.getValue("sender") as String,
                        reference = (row.getValue("reference") as Number).toInt(),
                    ),
                    body = row.getValue("body") as String,
                    partCount = 1,
                    completedAt = (row.getValue("received_at") as Number).toLong(),
                    firstPartAt = (row.getValue("received_at") as Number).toLong(),
                ),
                contact = org.evensteven.smsprovider.ContactResult.Missing,
                wireIdentity = ref.wireIdentity,
                alertAllowed = true,
            )
            val outcome = runCatching {
                postCarrierStorageFailureAlert(context, complete, HELD_AT_START)
            }.getOrDefault(AlertOutcome.Suppressed("alert_post_failed"))
            if (outcome is AlertOutcome.Posted) {
                runCatching { journal.markAlertAnnounced(ref.wireIdentity) }
            }
        }
        }
    }
}

private const val HELD_AT_START = "held_at_start"

private const val NO_CONTENT_TAG = "sms_no_content"

/**
 * One notice for all such texts, so that not even its tag names a sender. It is
 * also used when EvenSteven is no longer the texting app, so it asks for no role.
 * [threadKey] is opened by the tap, once the user agreed.
 */
internal fun postNoticeWithoutContent(context: Context, line: String, threadKey: String? = null): Boolean {
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) return false
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    val channel = "sms_carrier"
    manager.createNotificationChannel(
        NotificationChannel(channel, context.getString(R.string.tab_messages), NotificationManager.IMPORTANCE_DEFAULT),
    )
    if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
    val open = android.app.PendingIntent.getActivity(
        context,
        NO_CONTENT_TAG.hashCode(),
        android.content.Intent(context, org.evensteven.phone.ui.MainActivity::class.java).apply {
            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (threadKey != null) putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
        },
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
    )
    manager.notify(
        NO_CONTENT_TAG,
        line.hashCode(),
        Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(context.getString(R.string.tab_messages))
            .setContentText(line)
            .setStyle(Notification.BigTextStyle().bigText(line))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build(),
    )
    return true
}

internal fun postCarrierAlert(
    context: Context,
    subscriptionId: Int,
    sender: String,
    displayName: String?,
    body: String,
    failureNotice: Boolean = false,
    spamListName: String? = null,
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
        .carrierThreadKey(subscriptionId, sender, homeCountry(context, subscriptionId))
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

    // Not agreed yet: say that a text came, but not from whom or what it says.
    // A failure notice keeps its line, which is ours; only the sender is left out.
    if (!RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)) {
        val line = if (failureNotice) body else context.getString(R.string.notif_text_before_consent)
        return postNoticeWithoutContent(context, line, threadKey)
    }

    // #1391: a texts-list WARN arrival carries its may-be-spam wording inside
    // this single carrier alert — warning-first, so the collapsed shade shows
    // the warning while the expanded notice and the thread carry the text.
    // Non-WARN arrivals keep today's notice bytes verbatim.
    val warning = if (spamListName != null) context.getString(R.string.spam_warning, spamListName) else null
    val from = displayName?.takeIf { it.isNotBlank() } ?: sender
    val builder = Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setContentTitle(from)
        .setContentText(if (warning != null) warning else body.take(120))
        .setStyle(
            Notification.BigTextStyle()
                .bigText(if (warning != null) "$warning\n\n$body" else body),
        )
        .setContentIntent(openPending)
        .setAutoCancel(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .addAction(replyAction)
    manager.notify(threadKey, notifId, builder.build())
    TextNoticeNames.update(
        context, threadKey, notifId, listOf(from),
        homeCountry = homeCountry(context, subscriptionId),
    ) { contactOf ->
        builder.setContentTitle(contactOf(from) ?: from).setOnlyAlertOnce(true).build()
    }
    return true
}

/**
 * A text arrived that the strict inbound decoder refused (#1141): never
 * silent. Android's own decoder is tried as a fallback for sender and
 * text (it reads formats the strict adapter refuses, e.g. "3gpp2"); the
 * notice shows what it could read and says plainly when it could not.
 * Body text stays in the notification only, never logged. False when it
 * could not be shown (no permission, notifications off, role not held —
 * the role-loss notice covers that path).
 */
internal fun postRefusedSmsAlert(context: Context, intent: android.content.Intent): Boolean {
    if (Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) return false
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return false
    val channel = "sms_carrier"
    manager.createNotificationChannel(
        NotificationChannel(channel, context.getString(R.string.tab_messages), NotificationManager.IMPORTANCE_DEFAULT),
    )
    if (manager.getNotificationChannel(channel)?.importance ==
        NotificationManager.IMPORTANCE_NONE
    ) return false

    val decoded = runCatching {
        android.provider.Telephony.Sms.Intents.getMessagesFromIntent(intent)
    }.getOrNull().orEmpty()
    val sender = decoded.firstOrNull()?.originatingAddress?.takeIf(String::isNotBlank)
    val body = decoded.joinToString("") { it.messageBody.orEmpty() }

    // Open the sender's thread only when the subscription is known; a wrong
    // subscription would deep-link to a thread that does not exist.
    val subscriptionId = runCatching { intent.getIntExtra("subscription", -1) }.getOrDefault(-1)
    val threadKey = if (sender != null && subscriptionId >= 0) {
        org.evensteven.phone.data.CarrierSmsHistoryMapper.carrierThreadKey(subscriptionId, sender, homeCountry(context, subscriptionId))
    } else {
        null
    }
    val notifTag = threadKey ?: "sms_refused"
    val notifId = threadKey?.hashCode() ?: ("sms_refused" + body.hashCode()).hashCode()
    val openIntent = android.content.Intent(
        context,
        org.evensteven.phone.ui.MainActivity::class.java,
    ).apply {
        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
            android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
        if (threadKey != null) {
            putExtra(org.evensteven.phone.ui.MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
        }
    }
    val openPending = android.app.PendingIntent.getActivity(
        context, notifId, openIntent,
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or
            android.app.PendingIntent.FLAG_IMMUTABLE,
    )
    val builder = Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setContentTitle(sender ?: context.getString(R.string.tab_messages))
        .setContentText(context.getString(R.string.notif_refused_sms))
        .setContentIntent(openPending)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .apply {
            if (body.isNotBlank()) setStyle(Notification.BigTextStyle().bigText(body.take(400)))
        }
    manager.notify(notifTag, notifId, builder.build())
    if (sender != null) {
        val region = subscriptionId.takeIf { it >= 0 }?.let { homeCountry(context, it) }
        TextNoticeNames.update(context, notifTag, notifId, listOf(sender), homeCountry = region) { contactOf ->
            builder.setContentTitle(contactOf(sender) ?: sender).build()
        }
    }
    return true
}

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
    val builder = Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(address)
            .setContentText(if (sent) text else carrierSendProblem(context, text, result))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply { if (sent) setTimeoutAfter(1_000) }
    manager.notify(threadKey, notifId, builder.build())
    // A "sent" notice is gone in a second: not worth a rename.
    if (!sent) {
        TextNoticeNames.update(context, threadKey, notifId, listOf(address)) { contactOf ->
            builder.setContentTitle(contactOf(address) ?: address).build()
        }
    }
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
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
    val builder = Notification.Builder(context, channel)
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
    manager.notify(threadKey, row.toInt(), builder.build())
    TextNoticeNames.update(context, threadKey, row.toInt(), TextPeer.members(title)) { contactOf ->
        builder.setContentTitle(TextPeer.group(contactOf, title)).build()
    }
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
}

// ---------------------------------------------------------------------------
// #1513: nothing of ours may keep a text out of Android's own message store.
// ---------------------------------------------------------------------------

/**
 * A text our strict decoder refused, decoded by Android instead and handed to
 * the normal delivery path: same screening, duplicate check, notice and retry.
 * Null when Android cannot decode it either, or when it is a class-0 text,
 * which is shown and never stored (3GPP TS 23.038 section 4).
 *
 * TS 23.040 section 9.2.3.9 lets a receiver treat a protocol identifier it
 * does not support as an ordinary short message, so refusing one loses a text.
 */
internal fun decodeRefusedText(context: Context, intent: android.content.Intent): IntakeOutcome.Complete? {
    if (FlashSms.isFlash(intent)) return null
    val parts = runCatching { android.provider.Telephony.Sms.Intents.getMessagesFromIntent(intent) }
        .getOrNull()?.filterNotNull().orEmpty()
    val sender = parts.firstOrNull()?.originatingAddress?.takeIf(String::isNotBlank) ?: return null
    val body = parts.joinToString("") { it.messageBody.orEmpty() }.takeIf(String::isNotBlank) ?: return null
    val subscriptionId = refusedTextSubscription(intent) ?: return null
    val now = System.currentTimeMillis()
    return IntakeOutcome.Complete(
        message = org.evensteven.smsinbound.AssembledMessage(
            key = org.evensteven.smsinbound.MessageKey(subscriptionId, sender, -1),
            body = body,
            partCount = parts.size,
            completedAt = now,
        ),
        contact = MmsLive.contactOf(context, sender, homeCountry(context, subscriptionId)),
        wireIdentity = refusedTextIdentity(intent, subscriptionId) ?: return null,
        alertAllowed = true, // the alert mode is applied once, by DurableSmsDelivery
    )
}

/** The SIM named by the intent, else the default SIM for texts: a missing extra must not lose the text. */
private fun refusedTextSubscription(intent: android.content.Intent): Int? =
    listOf(
        intent.getIntExtra("subscription", -1),
        intent.getIntExtra(android.telephony.SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, -1),
        android.telephony.SubscriptionManager.getDefaultSmsSubscriptionId(),
    ).firstOrNull { it >= 0 && it != android.telephony.SubscriptionManager.DEFAULT_SUBSCRIPTION_ID }

/** Digest of the raw PDUs. They hold the carrier's time stamp, so a second identical text differs and only a redelivery matches. */
private fun refusedTextIdentity(intent: android.content.Intent, subscriptionId: Int): String? {
    @Suppress("DEPRECATION")
    val pdus = runCatching { intent.extras?.get("pdus") as? Array<*> }.getOrNull() ?: return null
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    digest.update("sms-refused-v1:$subscriptionId".toByteArray())
    for (pdu in pdus) {
        val bytes = pdu as? ByteArray ?: return null
        digest.update(java.nio.ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return "refused:" + digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/**
 * The app's private database does not open (storage full, damaged file): the
 * text goes straight to Android's store. If the Blocked folder cannot keep
 * a text, ordinary delivery and the user's usual alert policy apply.
 */
private fun deliverWithoutPrivateDatabase(
    context: Context,
    complete: IntakeOutcome.Complete,
    role: AndroidSmsRoleGate,
    flashText: Boolean,
    log: (String) -> Unit,
) {
    val assembled = complete.message
    // Before the user agreed it is stored instead: the display shows sender and text.
    if (flashText && RoleConsentStore.isAgreed(context, RoleConsent.TEXTS) && FlashSms.showText(context, assembled.displayName?.takeIf(String::isNotBlank) ?: assembled.key.sender, assembled.body)) return
    val inserted = runCatching {
        AndroidSmsProviderGateway(context.contentResolver, role).insert(
            org.evensteven.smspersistence.StoredMessage(
                assembled.key.subscriptionId, assembled.key.sender, assembled.key.reference,
                assembled.body, assembled.completedAt.coerceAtLeast(1), assembled.firstPartAt,
            ),
        )
    }.getOrElse { org.evensteven.smsprovider.ProviderInsert.Failed(it.javaClass.simpleName) }
    val stored = inserted.isInAndroidStore()
    log.logSafely("PRIVATE_DATABASE_DOWN category=delivery_runtime provider_stored=$stored")
    when {
        !stored -> postCarrierStorageFailureAlert(context, complete, STORE_SAVE_FAILED)
        decideInboundAlert(smsAlertModeFor(context), complete.contact.toSenderContactOutcome()) ->
            postCarrierSmsAlert(context, complete, null)
    }
}

/**
 * Tries every text again that did not reach Android's store, at app start and
 * when the history loads (so also after the texting role came back). A text
 * that fails again stays for the next time. No notice: the user was told when
 * the insert failed.
 */
internal fun retryFailedProviderInserts(context: Context): Int {
    val role = AndroidSmsRoleGate(context)
    if (!role.isSmsRoleHeld()) return 0
    return AndroidSmsProofDatabase(context).use { helper ->
        val sql = SmsProofSqlDatabase(helper.writableDatabase)
        SqliteDeliveryJournal(sql) { hideHeldText(context, it) }.retryProviderInserts(
            AndroidSmsProviderGateway(context.contentResolver, role), smsRoleLogger,
        )
    }
}
