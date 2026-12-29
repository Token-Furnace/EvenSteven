package org.evensteven.phone.sms.eligibility

import android.app.Activity
import android.app.AlertDialog
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.graphics.BitmapFactory
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID
import org.evensteven.phone.R
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.sms.CARRIER_SEND_UNKNOWN
import org.evensteven.phone.sms.CarrierSmsHistoryHolder
import org.evensteven.phone.sms.carrierFailureText
import org.evensteven.phone.ui.MainActivity
import org.evensteven.phone.sms.AndroidSmsRoleGate
import org.evensteven.phone.sms.flightrecorder.FlightSmsRxRecorder
import org.evensteven.smsprovider.InboundMmsHeaders
import org.evensteven.smsprovider.InboundMmsDescriptorParser
import org.evensteven.smsprovider.InboundMmsParseResult
import org.evensteven.smsprovider.SmsRoleGate
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision
import org.evensteven.phone.telecom.homeCountry

/** This flavor proves entry shape only. No result authorizes handling a payload. */
internal enum class EntryRefusal {
    WRONG_INTENT,
    ROLE_REQUIRED,
    UNIMPLEMENTED,
}

/** inspect() answer: the refusal plus the gate throwable when the role check itself failed. */
internal data class EntryRefusalResult(val refusal: EntryRefusal, val gateError: Throwable? = null)

internal enum class SmsRoleEntry(
    private val expectedAction: String,
    private val expectedType: String? = null,
    private val needsMessagingScheme: Boolean = false,
) {
    SMS(Telephony.Sms.Intents.SMS_DELIVER_ACTION),
    MMS(Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION, expectedType = "application/vnd.wap.mms-message"),
    COMPOSE(Intent.ACTION_SENDTO, needsMessagingScheme = true),
    RESPOND(TelephonyManager.ACTION_RESPOND_VIA_MESSAGE, needsMessagingScheme = true);

    fun matches(intent: Intent?): Boolean {
        // Fail-closed getter reads (spec B.5): a throwing getter refuses as a non-match so
        // the caller takes its wrong-action exit without a crash, mode off included.
        val action = runCatching { intent?.action }
        if (action.isFailure || action.getOrDefault(null) != expectedAction) return false
        val type = runCatching { intent?.type }
        if (type.isFailure || type.getOrDefault(null) != expectedType) return false
        return if (needsMessagingScheme) {
            val scheme = runCatching { intent?.scheme }
            if (scheme.isFailure) return false
            val s = scheme.getOrDefault(null)
            s != null && s in MESSAGING_SCHEMES
        } else {
            val data = runCatching { intent?.data }
            if (data.isFailure) return false
            data.getOrDefault(null) == null
        }
    }

    fun inspect(intent: Intent?, role: SmsRoleGate, log: (String) -> Unit = {}): EntryRefusalResult {
        if (!matches(intent)) return EntryRefusalResult(EntryRefusal.WRONG_INTENT)
        val held = try {
            role.isSmsRoleHeld()
        } catch (e: Throwable) {
            log.logSafely("GATE_EXCEPTION category=role_entry gate=${e.javaClass.simpleName}")
            return EntryRefusalResult(EntryRefusal.ROLE_REQUIRED, e)
        }
        if (held) return EntryRefusalResult(EntryRefusal.UNIMPLEMENTED)
        log.logSafely("ROLE_LOST category=role_entry")
        return EntryRefusalResult(EntryRefusal.ROLE_REQUIRED)
    }

    private companion object {
        val MESSAGING_SCHEMES = setOf("sms", "smsto", "mms", "mmsto")
    }
}

private fun Context.inspect(entry: SmsRoleEntry, intent: Intent?) {
    // No extras, recipient, provider access or notification work in this proof.
    entry.inspect(intent, AndroidSmsRoleGate(this), smsRoleLogger)
}

class MmsDeliveryEligibilityReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val mmsId = FlightSmsRxRecorder.nextMmsId()
        val deliverMono = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
        FlightSmsRxRecorder.bindRxId(mmsId)
        FlightSmsRxRecorder.bindDeliverMono(deliverMono)
        FlightSmsRxRecorder.emit(
            org.evensteven.flightrecorder.MmsRxCode.WAP_PUSH_INTENT,
            f = FlightSmsRxRecorder.wapPushIntentFields(context, intent),
            id = mmsId,
        )
        val refusal = SmsRoleEntry.MMS.inspect(intent, org.evensteven.phone.sms.AndroidSmsRoleGate(context), smsRoleLogger)
        when (refusal.refusal) {
            EntryRefusal.WRONG_INTENT -> {
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.MmsRxCode.EXIT_NOT_WAP_PUSH,
                    f = mapOf(
                        "action" to runCatching { intent.action }.getOrDefault(null),
                        "type" to runCatching { intent.type }.getOrDefault(null),
                    ),
                    id = mmsId,
                )
                // goAsync() was never taken before the action match: close with
                // FINISHED via finishPending(null) and return (spec B.5 MMS paragraph).
                mmsFinishPending(null, intent, mmsId, deliverMono)
                return
            }
            EntryRefusal.ROLE_REQUIRED -> {
                // One terminal, then exit: no fallthrough into QUEUED/WORKER_START and no
                // second role check inside MmsLive.arrived for this delivery (spec B.5).
                val gateError = refusal.gateError
                if (gateError != null) {
                    FlightSmsRxRecorder.emit(
                        org.evensteven.flightrecorder.MmsRxCode.EXIT_GATE_EXCEPTION,
                        f = FlightSmsRxRecorder.exceptionFields(gateError).plus("category" to "role_entry"),
                        id = mmsId,
                    )
                } else {
                    FlightSmsRxRecorder.emit(
                        org.evensteven.flightrecorder.MmsRxCode.EXIT_ROLE_LOST,
                        f = mapOf("category" to "role_entry"),
                        id = mmsId,
                    )
                }
                // Same gate exit as WRONG_INTENT: no goAsync() before the role gate, so
                // close with FINISHED via finishPending(null) and return (spec B.5 MMS).
                mmsFinishPending(null, intent, mmsId, deliverMono)
                return
            }
            EntryRefusal.UNIMPLEMENTED -> Unit
        }
        // goAsync() only after the action match and the role gate, per the B.5 MMS
        // paragraph ("same idea, smaller"): every exit before it closes with FINISHED
        // via mmsFinishPending(null) before return, so the broadcast window never
        // extends past the gates (ordering as the SMS receiver, spec B.5 table).
        val pending = runCatching { goAsync() }.getOrDefault(null)
        context.logMmsDescriptorOutcome(intent)
        val app = context.applicationContext
        // Measured, after the delivery is actually queued (spec B.5 QUEUED row).
        val queued = mmsInFlight.incrementAndGet()
        FlightSmsRxRecorder.emit(
            org.evensteven.flightrecorder.MmsRxCode.QUEUED,
            f = mapOf("queue_length" to queued),
            id = mmsId,
        )
        val mmsThread = Thread {
            FlightSmsRxRecorder.bindRxId(mmsId)
            FlightSmsRxRecorder.bindDeliverMono(deliverMono)
            val waitMs = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L) - deliverMono
            FlightSmsRxRecorder.emit(
                org.evensteven.flightrecorder.MmsRxCode.WORKER_START,
                f = mapOf("wait_in_queue_ms" to waitMs),
                id = mmsId,
            )
            try { MmsLive.arrived(app, intent) } catch (e: Throwable) {
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.MmsRxCode.EXIT_EXCEPTION,
                    f = FlightSmsRxRecorder.exceptionFields(e),
                    id = mmsId,
                )
                MmsLive.log("PUSH category=${e.javaClass.simpleName}")
            } finally {
                mmsInFlight.decrementAndGet()
                val totalMs = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L) - deliverMono
                FlightSmsRxRecorder.emit(
                    org.evensteven.flightrecorder.MmsRxCode.FINISHED,
                    f = mapOf(
                        "total_ms" to totalMs,
                        "flag_receiver_foreground" to FlightSmsRxRecorder.foregroundFlag(intent),
                    ),
                    id = mmsId,
                )
                FlightSmsRxRecorder.clearRxId()
                FlightSmsRxRecorder.clearDeliverMono()
                pending?.finish()
            }
        }
        try {
            mmsThread.start()
        } catch (e: Throwable) {
            // Thread.start failure: QUEUED is already on file, so close this delivery with a
            // terminal, the FINISHED record and the in-flight cleanup (spec B.5 one terminal).
            FlightSmsRxRecorder.emit(
                org.evensteven.flightrecorder.MmsRxCode.EXIT_EXCEPTION,
                f = FlightSmsRxRecorder.exceptionFields(e),
                id = mmsId,
            )
            mmsInFlight.decrementAndGet()
            mmsFinishPending(pending, intent, mmsId, deliverMono)
        }
        // This thread's delivery bookkeeping is done; clear so the next main-thread
        // delivery cannot inherit this id (spec B.5).
        FlightSmsRxRecorder.clearRxId()
        FlightSmsRxRecorder.clearDeliverMono()
    }

    companion object {
        val mmsInFlight = java.util.concurrent.atomic.AtomicInteger(0)
    }
}

private fun mmsFinishPending(
    pending: android.content.BroadcastReceiver.PendingResult?,
    intent: Intent,
    mmsId: String,
    deliverMono: Long,
) {
    val totalMs = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L) - deliverMono
    FlightSmsRxRecorder.emit(
        org.evensteven.flightrecorder.MmsRxCode.FINISHED,
        f = mapOf(
            "total_ms" to totalMs,
            "flag_receiver_foreground" to FlightSmsRxRecorder.foregroundFlag(intent),
        ),
        id = mmsId,
    )
    FlightSmsRxRecorder.clearRxId()
    FlightSmsRxRecorder.clearDeliverMono()
    pending?.finish()
}

/**
 * Proof-only descriptor parse after inspect. Only `intent.type` is present in
 * this proof receiver; WAP-push transaction/message/report headers are not
 * sourced from new extras, so they are passed as absent. Parts are likewise
 * unavailable here and passed as an empty list. No descriptor is persisted or
 * surfaced, and only the category is logged.
 */
private fun Context.logMmsDescriptorOutcome(intent: Intent) {
    val line = runCatching {
        val contentType = intent.type
        // Content-type is the only intent-available header in the proof receiver.
        val headers = if (contentType != null) {
            mapOf(InboundMmsHeaders.CONTENT_TYPE to contentType)
        } else {
            emptyMap()
        }
        val result = InboundMmsDescriptorParser.parse(headers, emptyList())
        when (result) {
            // Issue #42 Slice B: a convertible descriptor (sender +
            // subscription present) is delivered into the proof MMS
            // runtime. Today's bare intent never gets here: the parse
            // fails earlier (MissingTransactionId — no transaction or
            // message ids are sourced), and even a Parsed descriptor
            // without sender/subscription converts to null -> "parsed".
            // Category-only either way.
            is InboundMmsParseResult.Parsed ->
                if (ProofMmsRuntime.deliver(result.descriptor)) {
                    "MMS_DESCRIPTOR category=delivered"
                } else {
                    "MMS_DESCRIPTOR category=parsed"
                }

            else -> "MMS_DESCRIPTOR category=${result.javaClass.simpleName}"
        }
    }.getOrElse { "MMS_DESCRIPTOR category=error" }
    smsRoleLogger.logSafely(line)
}

/** Which SIM may carry a text requested from outside the app. */
internal sealed interface EntrySim {
    data class Use(val subscriptionId: Int) : EntrySim
    data class None(val category: String) : EntrySim
}

/**
 * One text requested from outside the app: compose intent or respond-via-message
 * (issue #41). It takes the same path as the app's own Send, so it has a stored
 * row, and every end other than "handed to the network" is given to [show].
 * Returns a category only; no recipient or body is ever logged.
 */
internal fun sendFromEntry(
    recipient: String,
    body: String,
    sim: () -> EntrySim,
    send: (Int, String, String) -> VoipMessageSendResult?,
    show: (Int, VoipMessageSendResult) -> Unit,
): String {
    if (recipient.isBlank() || body.isBlank()) {
        show(-1, VoipMessageSendResult.Failed("invalid_carrier_send"))
        return "invalid"
    }
    return when (val chosen = sim()) {
        is EntrySim.None -> {
            show(-1, VoipMessageSendResult.Failed(chosen.category))
            chosen.category
        }
        is EntrySim.Use -> {
            // A throw leaves open whether the text went out.
            val result = try {
                send(chosen.subscriptionId, recipient, body) ?: VoipMessageSendResult.Failed("no_carrier_support")
            } catch (_: RuntimeException) {
                VoipMessageSendResult.Failed(CARRIER_SEND_UNKNOWN, mayHaveLeft = true)
            }
            if (result !is VoipMessageSendResult.Dispatched) show(chosen.subscriptionId, result)
            result.javaClass.simpleName.lowercase()
        }
    }
}

/**
 * One picture (with optional words) requested from outside the app (#1106):
 * the same stored path as the app's own Send, for 1..10 distinct people in
 * ONE group message. [sendPicture] is called exactly once, with the whole
 * de-duplicated recipient list; the carrier path below never splits it per
 * person. Every end other than "handed to the network" is given to [show].
 * Returns a category only; no recipient, body or picture is ever logged.
 */
internal fun sendPictureFromEntry(
    recipient: String,
    body: String,
    pictureUri: String?,
    sim: () -> EntrySim,
    sendPicture: (Int, String, String, String) -> VoipMessageSendResult,
    show: (Int, VoipMessageSendResult) -> Unit,
): String {
    val people = MmsRules.recipients(recipient)
    if (pictureUri.isNullOrBlank() || !MmsRules.pictureRecipientsOk(people)) {
        show(-1, VoipMessageSendResult.Failed("invalid_picture_send"))
        return "invalid"
    }
    return when (val chosen = sim()) {
        is EntrySim.None -> {
            show(-1, VoipMessageSendResult.Failed(chosen.category))
            chosen.category
        }
        is EntrySim.Use -> {
            // A throw leaves open whether the picture went out.
            val result = try {
                sendPicture(chosen.subscriptionId, people.joinToString(";"), body, pictureUri)
            } catch (_: RuntimeException) {
                show(chosen.subscriptionId, VoipMessageSendResult.Failed(CARRIER_SEND_UNKNOWN, mayHaveLeft = true))
                return CARRIER_SEND_UNKNOWN
            }
            if (result is VoipMessageSendResult.Dispatched) {
                "dispatched"
            } else {
                // #1153: the refusal's category travels on (a lost role names
                // itself) instead of being flattened to the generic code.
                show(chosen.subscriptionId, result)
                (result as? VoipMessageSendResult.Failed)?.reason ?: "failed"
            }
        }
    }
}

/** Blocks until the picture is handed to the carrier stack; never call it on the main thread. */
private fun sendPictureFromEntry(context: Context, recipient: String, body: String, pictureUri: String): String =
    sendPictureFromEntry(
        recipient, body, pictureUri,
        sim = { entrySim(context, null) },
        sendPicture = { sub, to, text, picture ->
            CarrierSmsHistoryHolder.sendPicture(context, sub, to, Uri.parse(picture), text)
        },
        show = { sub, result ->
            showEntryResult(
                context, recipient,
                body.ifBlank { context.getString(R.string.messages_mms_picture_attached) },
                sub, result,
            )
        },
    )

/** Blocks for the carrier's sent report; never call it on the main thread. */
private fun sendFromEntry(context: Context, recipient: String, body: String, requestedSim: Int? = null): String =
    sendFromEntry(
        recipient, body,
        sim = { entrySim(context, requestedSim) },
        send = { sub, to, text -> CarrierSmsHistoryHolder.send(context, sub, to, text) },
        show = { sub, result -> showEntryResult(context, recipient, body, sub, result) },
    )

/**
 * #1152: what another app's ACTION_SEND share asks of EvenSteven. Pure: it
 * sends nothing, creates no row and touches no URI, so the host can test it.
 * [ShareEntry.Picture] carries the stream and the caption words; [ShareEntry.Text]
 * is a text-only share, treated as compose text exactly like SENDTO's
 * EXTRA_TEXT prefill below; [Refused] is every unsupported shape, refused
 * visibly by the caller.
 */
internal sealed class ShareEntry {
    data class Picture(val uri: String, val caption: String?) : ShareEntry()
    data class Text(val caption: String?) : ShareEntry()
    data object Refused : ShareEntry()
}

internal const val SHARE_ACTION_SEND = "android.intent.action.SEND"

/** Our own FileProvider authority prefix (packageName + .mmspdu family); own authorities are refused in shares. */
internal const val SHARE_OWN_AUTHORITY = "org.evensteven.phone"

/** #1152: bounded copy cap at share entry, the pick path's MAX_PICK_BYTES (16 MiB, MessagePictures.kt:47). */
internal const val SHARE_COPY_MAX_BYTES = 16 * 1024 * 1024

internal fun shareEntryOf(action: String?, type: String?, streamUri: String?, caption: String?): ShareEntry {
    if (action != SHARE_ACTION_SEND) return ShareEntry.Refused
    val mime = type.orEmpty().lowercase()
    val words = caption?.takeIf { it.isNotBlank() }
    return when {
        !streamUri.isNullOrBlank() -> when (mime) {
            "image/jpeg", "image/gif" -> ShareEntry.Picture(streamUri, words)
            else -> ShareEntry.Refused
        }
        mime == "text/plain" || mime.isEmpty() -> ShareEntry.Text(words)
        else -> ShareEntry.Refused
    }
}

/**
 * #1299 review gate: a share opens ANY Uri another app passes in EXTRA_STREAM
 * with our own rights. Accept only scheme content (case-insensitive), and
 * refuse authorities that belong to our package (applicationId and
 * applicationId.*) so a hostile app cannot attach one of our private files
 * through file:///data/... or our own content authorities; everything else is
 * refused the same way (unsupported attachment notice upstream). Pure, so it
 * is table-testable.
 */
internal fun shareUriAllowed(uri: String, ownAuthorityPrefix: String): Boolean =
    shareAuthorityAllowed(Uri.parse(uri)?.scheme, Uri.parse(uri)?.authority, ownAuthorityPrefix)

/**
 * share address checks tightened: the SAME Uri object that is opened decides.
 * scheme content only; authority decoded by Android, user id stripped (part
 * after the last '@'), compared in lower case; never an authority that belongs
 * to this package (exact or prefix+dot).
 */
internal fun shareAuthorityAllowed(scheme: String?, authority: String?, ownPackage: String): Boolean {
    if (scheme?.lowercase() != "content") return false
    if (authority.isNullOrEmpty()) return false
    val host = authority.substringAfterLast('@').lowercase()
    if (host.isEmpty()) return false
    val own = ownPackage.lowercase()
    if (host == own || host.startsWith("$own.")) return false
    return true
}

/**
 * A shared picture is read only when this app was handed access to it (normal
 * shares do that), when the sender itself may read it, or when any app may read
 * that provider. This app's own permissions never count.
 *
 * Android records no handover when this app already holds the provider's
 * permission; [senderCanRead] covers that case, but only Android 15 and later
 * can tell. It is never the only test: for a media store picture that was
 * handed over properly, Android 15 still answered no.
 */
internal fun shareReadAllowed(grantedToUs: Boolean, senderCanRead: Boolean, provider: ShareProvider?): Boolean =
    grantedToUs || senderCanRead || provider != null && provider.exported && !provider.guarded &&
        // The media store has no permission in its manifest, but checks each reader itself.
        provider.authority != android.provider.MediaStore.AUTHORITY

/** What the package manager says about a provider; [guarded]: it asks for a permission for some or all paths. */
internal data class ShareProvider(val authority: String, val exported: Boolean, val guarded: Boolean)

private fun shareReadAllowed(context: Activity, source: Uri): Boolean {
    // An error (for example an address that was not in the request) is a no.
    val senderCanRead = Build.VERSION.SDK_INT >= 35 && runCatching {
        context.initialCaller.checkContentUriPermission(source, Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
    val granted = context.checkUriPermission(
        source, android.os.Process.myPid(), android.os.Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION,
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    val host = source.authority.orEmpty().substringAfterLast('@')
    val provider = runCatching { context.packageManager.resolveContentProvider(host, 0) }.getOrNull()?.let {
        ShareProvider(host, it.exported, it.readPermission != null || !it.pathPermissions.isNullOrEmpty())
    }
    return shareReadAllowed(granted, senderCanRead, provider)
}

internal fun shareOwnAuthority(context: android.content.Context): String =
    context.packageName.orEmpty()

private fun showEntryResult(context: Context, recipient: String, body: String, sub: Int, result: VoipMessageSendResult) {
    val threadKey = CarrierSmsHistoryMapper.carrierThreadKey(sub, recipient, homeCountry(context, sub))
    val shown = runCatching {
        postCarrierSendResult(
            context, threadKey, threadKey.hashCode(),
            recipient.ifBlank { context.getString(R.string.tab_messages) }, body, result,
        )
    }.getOrDefault(false)
    // Notifications are off: say it on the screen instead.
    if (!shown) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, carrierSendProblem(context, body, result), Toast.LENGTH_LONG).show()
        }
    }
}

private fun Intent.entryRecipient(): String = data?.schemeSpecificPart?.substringBefore('?')?.trim().orEmpty()

/**
 * Compose request from outside the app. Android rebuilds the screen on
 * rotation, or after the process died, so what the user typed and whether Send
 * was pressed are saved; [composeStep] decides what the new screen may do.
 */
class ComposeEligibilityActivity : Activity() {
    private var dialog: AlertDialog? = null
    private var input: EditText? = null
    private var saved: ComposeSaved? = null
    private var pictureUri: String? = null
    private var previewImage: ImageView? = null
    private var removePictureButton: Button? = null

    /** This screen's own end-of-send watcher, so destroying it cannot unwatched a rebuilt screen's (#1106 review). */
    private var endWatcher: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // #1152: a share from another app is handled at entry and never falls
        // into the SENDTO guard below, which would open the app silently.
        if (intent.action == Intent.ACTION_SEND) {
            shareFromEntry(intent)
            return
        }
        val recipient = intent.entryRecipient()
        // A tapped sms: link arrives as VIEW with the same address forms.
        val link = intent.action == Intent.ACTION_VIEW && SmsRoleEntry.COMPOSE.matches(Intent(intent).setAction(Intent.ACTION_SENDTO))
        if ((!link && !SmsRoleEntry.COMPOSE.matches(intent)) || recipient.isBlank()) {
            smsRoleLogger.logSafely("WRONG_INTENT category=compose")
            openApp()
            return
        }
        val body = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        saved = savedInstanceState?.getString(STATE_TEXT)?.let {
            ComposeSaved(it, savedInstanceState.getString(STATE_SEND), savedInstanceState.getString(STATE_PICTURE))
        }
        when (val step = composeStep(body.ifBlank { linkBody() }, saved, composeSends)) {
            is ComposeStep.Edit -> edit(recipient, step.text, step.pictureUri)
            is ComposeStep.Sending -> showSending(recipient, step.text, step.sendId, step.pictureUri)
            is ComposeStep.Interrupted -> {
                smsRoleLogger.logSafely("COMPOSE_SEND category=interrupted")
                showEntryResult(
                    applicationContext, recipient,
                    step.text.ifBlank {
                        if (step.pictureUri != null) getString(R.string.messages_mms_picture_attached) else ""
                    },
                    -1,
                    VoipMessageSendResult.Failed(CARRIER_SEND_UNKNOWN, mayHaveLeft = true),
                )
                finish()
            }
            ComposeStep.Done -> finish()
        }
    }

    /**
     * #1152 entry: another app shared something with EvenSteven. Supported
     * picture shares (and text-only shares) open the app's new-message compose
     * with the attachment pre-attached through the #1106 picture pipeline and
     * the recipient field empty for the user; nothing leaves before Send there.
     * Every unsupported shape is refused out loud and attaches nothing.
     */
    @Suppress("DEPRECATION")
    private fun shareFromEntry(intent: Intent) {
        val action = runCatching { intent.action }.getOrDefault(null)
        val type = runCatching { intent.type }.getOrDefault(null)
        val streamUri = runCatching {
            val raw = intent.extras?.get(Intent.EXTRA_STREAM)
            when (raw) {
                is Uri -> raw.toString()
                is ArrayList<*> -> raw.filterIsInstance<Uri>().firstOrNull()?.toString()
                else -> null
            }
        }.getOrDefault(null)
        val caption = runCatching { intent.getStringExtra(Intent.EXTRA_TEXT) }
            .getOrDefault(null)?.takeIf { it.isNotBlank() }
        when (val entry = shareEntryOf(action, type, streamUri, caption)) {
            ShareEntry.Refused -> {
                smsRoleLogger.logSafely("SHARE category=refused")
                Toast.makeText(this, R.string.messages_mms_unsupported_attachment, Toast.LENGTH_LONG).show()
                finish()
            }
            is ShareEntry.Picture -> {
                val deliveryId = UUID.randomUUID().toString()
                val cache = shareCachePicture(entry.uri, type.orEmpty().lowercase(), deliveryId)
                if (cache == null) {
                    smsRoleLogger.logSafely("SHARE category=unreadable_picture")
                    Toast.makeText(this, R.string.messages_mms_unsupported_attachment, Toast.LENGTH_LONG).show()
                    finish()
                } else {
                    shareOpenCompose(cache, entry.caption, deliveryId)
                }
            }
            is ShareEntry.Text -> {
                val deliveryId = UUID.randomUUID().toString()
                shareOpenCompose(null, entry.caption, deliveryId)
            }
        }
    }

    /**
     * #1152 D1: the sender's stream grant dies with this entry activity, so the
     * shared bytes are copied to app cache now, while the grant is live. Bounded
     * read after the pick path's cap pattern (MessagePictures.MAX_PICK_BYTES =
     * 16 MiB, MessagePictures.kt:47,200) via MmsWire.readBounded; unreadable or
     * oversize is a refusal, nothing attached. Returns the cache copy's
     * FileProvider uri (own provider, no grant needed later) or null.
     *
     * Round4 disclosure: this copy runs synchronously on the main thread, in
     * onCreate, before startActivity/finish — deliberate, see shareFromEntry.
     */
    private fun shareCachePicture(senderUri: String, mime: String, deliveryId: String): String? = runCatching {
        val source = Uri.parse(senderUri) ?: return@runCatching null
        // share address checks tightened: check the same Uri object that is
        // opened — scheme content only, authority decoded, user id stripped,
        // never an authority that belongs to this package.
        val own = shareOwnAuthority(this)
        if (!shareAuthorityAllowed(source.scheme, source.authority, own)) return@runCatching null
        if (!shareReadAllowed(this, source)) return@runCatching null
        val bytes = contentResolver.openInputStream(source)?.use { input ->
            MmsWire.readBounded(input, SHARE_COPY_MAX_BYTES)
        } ?: return@runCatching null
        // #1152 round3: empty bytes attach nothing, and every delivery gets its own
        // cache file, so a reshare re-seeds (unique uri) and the preview bytes are
        // exactly the bytes Send re-reads from the same uri.
        if (bytes.isEmpty()) return@runCatching null
        val dir = File(cacheDir, "mms").apply { mkdirs() }
        val ext = when (mime.lowercase()) {
            "image/jpeg" -> "jpg"
            "image/gif" -> "gif"
            else -> "bin"
        }
        val file = File(dir, "share_picture_${deliveryId.take(12)}.$ext")
        file.writeBytes(bytes)
        FileProvider.getUriForFile(this, packageName + ".mmspdu", file).toString()
    }.getOrNull()

    /** #1152: open the app's new-message compose; nothing leaves until its own Send. */
    private fun shareOpenCompose(uri: String?, words: String?, deliveryId: String) {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                if (uri != null) putExtra(MainActivity.EXTRA_SHARE_STREAM, uri)
                putExtra(MainActivity.EXTRA_SHARE_CAPTION, words ?: "")
                putExtra(MainActivity.EXTRA_SHARE_ID, deliveryId)
            }
        )
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val now = saved?.takeIf { it.sendId != null } ?: input?.let { ComposeSaved(it.text.toString(), null, pictureUri) } ?: return
        outState.putString(STATE_TEXT, now.text)
        outState.putString(STATE_SEND, now.sendId)
        outState.putString(STATE_PICTURE, now.pictureUri)
    }

    override fun onDestroy() {
        // Only this screen's own watcher: a rebuilt screen has registered its own by now (#1106 review).
        saved?.sendId?.let { id -> endWatcher?.let { composeSends.unwatch(id, it) } }
        dialog?.dismiss()
        super.onDestroy()
    }

    // RFC 5724 section 2.2: sms:number?body=text
    private fun linkBody(): String = intent.getStringExtra("sms_body")
        ?: intent.data?.encodedSchemeSpecificPart?.substringAfter('?', "")?.split('&')
            ?.firstOrNull { it.startsWith("body=") }?.removePrefix("body=")?.let(Uri::decode).orEmpty()

    /** Any text here was chosen by another app or a web page: nothing is sent until the user presses Send. */
    private fun edit(recipient: String, text: String, attachedPicture: String? = null, errorText: String? = null) {
        dialog?.dismiss()
        pictureUri = attachedPicture
        val field = EditText(this).apply {
            setHint(R.string.messages_input_hint)
            setText(text)
        }
        input = field
        val preview = ImageView(this).apply {
            contentDescription = getString(R.string.messages_mms_picture_attached)
            visibility = if (attachedPicture != null) android.view.View.VISIBLE else android.view.View.GONE
        }
        previewImage = preview
        val remove = Button(this).apply {
            setText(R.string.messages_mms_remove_picture)
            visibility = if (attachedPicture != null) android.view.View.VISIBLE else android.view.View.GONE
            setOnClickListener {
                pictureUri = null
                visibility = android.view.View.GONE
                preview.visibility = android.view.View.GONE
                preview.setImageBitmap(null)
            }
        }
        removePictureButton = remove
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(preview)
            addView(remove)
        }
        val addPicture = Button(this).apply {
            setText(R.string.messages_mms_add_picture)
            setOnClickListener { pickPicture() }
        }
        val error = TextView(this).apply {
            this.text = errorText.orEmpty()
            visibility = if (errorText != null) android.view.View.VISIBLE else android.view.View.GONE
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(field)
            addView(previewRow)
            addView(addPicture)
            addView(error)
        }
        if (attachedPicture != null) loadPreview(Uri.parse(attachedPicture))
        dialog = AlertDialog.Builder(this)
            .setTitle(recipient)
            .setView(form)
            .setPositiveButton(R.string.messages_send) { _, _ -> send(recipient, field.text.toString(), pictureUri) }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun pickPicture() {
        val contract = ActivityResultContracts.PickVisualMedia()
        startActivityForResult(
            contract.createIntent(this, PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)),
            REQUEST_PICTURE,
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICTURE) return
        // Picking only attaches the picture; Send sends it (#1106).
        val picked = ActivityResultContracts.PickVisualMedia().parseResult(resultCode, data)
        if (picked != null) {
            pictureUri = picked.toString()
            previewImage?.visibility = android.view.View.VISIBLE
            removePictureButton?.visibility = android.view.View.VISIBLE
            loadPreview(picked)
        }
    }

    /** Bounded thumbnail for the attached picture, off the main thread. */
    private fun loadPreview(uri: Uri) {
        val target = previewImage ?: return
        Thread {
            val bmp = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    null
                } else {
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > PREVIEW_PIXELS) sample *= 2
                    contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                    }
                }
            }.getOrNull()
            runOnUiThread {
                if (pictureUri == uri.toString() && bmp != null) target.setImageBitmap(bmp)
            }
        }.start()
    }

    private fun send(recipient: String, body: String, attachedPicture: String?) {
        if (attachedPicture != null) {
            sendPicture(recipient, body, attachedPicture)
            return
        }
        val sendId = UUID.randomUUID().toString()
        // Known before the worker starts, so a rebuilt screen never offers Send again.
        composeSends.begin(sendId)
        saved = ComposeSaved(body, sendId)
        // Send on a worker: the sender latch-waits for the carrier sent
        // broadcast, which is delivered on the main thread.
        val app = applicationContext
        Thread {
            try {
                val category = sendFromEntry(app, recipient, body)
                smsRoleLogger.logSafely("COMPOSE_SEND category=$category")
            } finally {
                composeSends.end(sendId)
            }
        }.start()
        showSending(recipient, body, sendId)
    }

    private fun sendPicture(recipient: String, body: String, attachedPicture: String) {
        if (!MmsRules.pictureRecipientsOk(MmsRules.recipients(recipient))) {
            // Never silent and never started: the user sees why and keeps picture and words.
            edit(recipient, body, attachedPicture, getString(R.string.messages_new_picture_too_many_recipients))
            return
        }
        val sendId = UUID.randomUUID().toString()
        // Known before the worker starts, so a rebuilt screen never offers Send again.
        composeSends.begin(sendId)
        saved = ComposeSaved(body, sendId, attachedPicture)
        val app = applicationContext
        val notSent = getString(R.string.messages_mms_picture_not_sent)
        Thread {
            try {
                val category = sendPictureFromEntry(app, recipient, body, attachedPicture)
                smsRoleLogger.logSafely("COMPOSE_SEND category=$category")
                // Process-wide on purpose: the screen that ends this send may be a rebuilt one (#1106 review).
                if (category != "dispatched") {
                    // #1153: a role-absent refusal names the cause and the fix on
                    // the screen, never the generic not-sent words alone.
                    composeSends.fail(sendId, sendFailureScreenText(this, category, notSent))
                }
            } finally {
                composeSends.end(sendId)
            }
        }.start()
        showSending(recipient, body, sendId, attachedPicture)
    }

    /** No Send button here. Closing it does not stop the send; a failure is still announced. */
    private fun showSending(recipient: String, body: String, sendId: String, attachedPicture: String? = null) {
        dialog = AlertDialog.Builder(this)
            .setTitle(recipient)
            .setMessage(getString(R.string.msg_status_sending) + ": " + body)
            .setNegativeButton(R.string.close) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
        val watcher: () -> Unit = {
            runOnUiThread {
                val failure = if (attachedPicture != null) composeSends.takeFailure(sendId) else null
                if (failure != null && !isFinishing) {
                    // The picture did not go out: offer the same words and picture again.
                    saved = ComposeSaved(body, null, attachedPicture)
                    edit(recipient, body, attachedPicture, failure)
                } else {
                    finish()
                }
            }
        }
        endWatcher = watcher
        composeSends.watch(sendId, watcher)
    }

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private companion object {
        const val STATE_TEXT = "compose_text"
        const val STATE_SEND = "compose_send"
        const val STATE_PICTURE = "compose_picture"
        const val REQUEST_PICTURE = 1106
        const val PREVIEW_PIXELS = 256

        /** Lives as long as the process, like the send threads it describes. */
        val composeSends = ComposeSends()
    }
}

/**
 * Screen words for a refused send whose category names a lost role (#1153):
 * the cause and the fix in plain words, never the generic not-sent words
 * alone. Every other category keeps [fallback] unchanged.
 */
private fun sendFailureScreenText(context: Context, category: String, fallback: String): String = when (category) {
    "phone_role_not_held", "role_lost", "sms_role_not_held" -> carrierFailureText(
        VoipMessageSendResult.Failed(category),
        context.getString(org.evensteven.phone.R.string.msg_status_failed),
        context.getString(org.evensteven.phone.R.string.msg_status_not_confirmed),
    )
    else -> fallback
}

/**
 * SIM for a text from outside: [requested] by the caller, else the line
 * selected in the app, else the only eligible one (#41 uniqueness policy).
 * Never another SIM and never SIP.
 */
private fun entrySim(context: Context, requested: Int?): EntrySim {
    when (AndroidSmsRoleGate(context).checkHeld("entry_send", smsRoleLogger)) {
        GateCheck.HELD -> Unit
        GateCheck.ROLE_LOST -> return EntrySim.None("role_lost")
        GateCheck.EXCEPTION -> return EntrySim.None("role_unknown")
    }
    val app = context.applicationContext as? org.evensteven.phone.EvenStevenApp
        ?: return EntrySim.None("no_app")
    // Candidates come from active subscriptions, so texting works without the
    // default phone role / call inventory; the selected line resolves through
    // the same helper the text screens use (synthetic picker lines included).
    val decision = org.evensteven.phone.sms.decideTextSim(
        context = context,
        simInventory = app.simRepository.inventory.value,
        selectedLineId = app.settingsRepository.current.selectedLineId,
        requested = requested,
        roleReadyNow = true,
    )
    return when (decision) {
        is SmsSubscriptionEligibilityDecision.UniqueEligible -> EntrySim.Use(decision.candidate.subscriptionId)
        SmsSubscriptionEligibilityDecision.NoneEligible -> EntrySim.None(
            if (org.evensteven.phone.telecom.DefaultDialerHelper.phoneRoleBlocksSimAccess(context)) {
                // #1153: every SIM was dropped as metadata-unreadable because
                // EvenSteven is not the default phone app; name the cause and
                // the fix instead of a bare "no subscription".
                "phone_role_not_held"
            } else {
                "no_subscription"
            },
        )
        is SmsSubscriptionEligibilityDecision.AmbiguousRequiresChoice -> EntrySim.None("ambiguous_requires_choice")
        is SmsSubscriptionEligibilityDecision.SelectionStale -> EntrySim.None("selection_stale")
        is SmsSubscriptionEligibilityDecision.NotReady -> EntrySim.None("not_ready")
    }
}

/** "Reply with a text" on an incoming call (TelephonyManager.ACTION_RESPOND_VIA_MESSAGE). */
class RespondEligibilityService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || !SmsRoleEntry.RESPOND.matches(intent)) {
            smsRoleLogger.logSafely("WRONG_INTENT category=respond")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val recipient = intent.entryRecipient()
        val body = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val sim = intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, -1).takeIf { it >= 0 }
        Thread {
            try {
                val category = sendFromEntry(applicationContext, recipient, body, sim)
                smsRoleLogger.logSafely("RESPOND_SEND category=$category")
            } finally {
                stopSelf(startId)
            }
        }.start()
        return START_NOT_STICKY
    }
}
