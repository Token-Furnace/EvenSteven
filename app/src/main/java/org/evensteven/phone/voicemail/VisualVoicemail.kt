package org.evensteven.phone.voicemail

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.telephony.VisualVoicemailSmsFilterSettings
import android.util.Log
import java.io.DataInputStream
import java.io.IOException
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.evensteven.phone.telecom.DefaultDialerHelper
import org.evensteven.voicemail.omtp.ActivationReply
import org.evensteven.voicemail.omtp.OmtpConstants
import org.evensteven.voicemail.omtp.VvmImapClient
import org.evensteven.voicemail.omtp.VvmImapExceptions
import org.evensteven.voicemail.omtp.activationReply
import org.evensteven.voicemail.omtp.isHeard

/**
 * Carrier visual voicemail for one SIM (GSMA TS.46): turn on by text, then read, mark and delete
 * messages in the carrier's mailbox.
 *
 * Off until the user accepts the notice in [VoicemailActivity]. All network and mailbox work runs
 * on one thread, so two jobs never change the mailbox at the same time. Logs carry no number, no
 * login and no message content.
 */
class VisualVoicemail private constructor(private val app: Context) {
    val appContext: Context get() = app
    val store = VoicemailStore(app)
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "visual-voicemail") }
    // A busy mailbox worker must not stretch the visible Undo period.
    private val timer = Handler(Looper.getMainLooper())
    private val deletes = VoicemailDeletes(
        update = { change -> store.update(change = change) },
        schedule = { delay, expire -> timer.postDelayed({ expire() }, delay) },
        flush = { worker.execute { flushDeletes() } },
    )
    /** Read-only binding of the provisioning verification in flight, if any, kept across recreation. */
    private val verification = ProvisioningVerification(PrefsVerificationPersist(store))

    /** The SIM that can use the service, or null when no active SIM's carrier is supported. */
    fun supportedSim(): Pair<Int, VoicemailCarrier>? = supportedSims().firstOrNull()

    @SuppressLint("MissingPermission")
    private fun supportedSims(): List<Pair<Int, VoicemailCarrier>> = runCatching {
        app.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty()
            .mapNotNull { sim ->
                voicemailCarrierFor(phone(sim.subscriptionId).simCarrierId)?.let { sim.subscriptionId to it }
            }
    }.getOrDefault(emptyList())

    fun samsungVoicemailAppPresent(): Boolean = hasSamsungVoicemail { name, flags ->
        app.packageManager.getApplicationInfo(name, flags).flags
    }

    /** The provider's name as the SIM gives it, for texts shown to the user. */
    fun providerName(subId: Int): String? =
        runCatching { phone(subId).simCarrierIdName ?: phone(subId).simOperatorName }.getOrNull()
            ?.toString()?.takeIf { it.isNotBlank() }

    /** Sends the activation text. Call only after the user accepted the notice. */
    fun turnOn() {
        if (!DefaultDialerHelper.isDefaultDialer(app)) return fail(VoicemailProblem.NOT_DEFAULT_DIALER)
        val (subId, carrier) = supportedSim() ?: return fail(VoicemailProblem.SIM_NOT_FOUND)
        activate(subId, carrier)
    }

    /** Recheck the reviewed subscription at confirmation, before changing filters or saved state. */
    internal fun retrySetup(reviewed: VoicemailState): RetryIssue? {
        val sims = supportedSims()
        val roleHeld = DefaultDialerHelper.isDefaultDialer(app)
        return synchronized(store) {
            retryActivation(reviewed, store.state.value, roleHeld, sims, ::activate)
        }
    }

    private fun activate(subId: Int, carrier: VoicemailCarrier) {
        try {
            setServiceEnabled(true)
            verification.provisioningEntry()
            store.update {
                it.copy(
                    phase = VoicemailPhase.WAITING_FOR_CARRIER,
                    subscriptionId = subId,
                    requestedAtMs = System.currentTimeMillis(),
                    problem = null,
                )
            }
            manualActivation(
                object : VvmLifecycleSink {
                    // The components are already enabled before the activation state is stored.
                    override fun setComponents(enabled: Boolean) = Unit
                    override fun setFilter(subId: Int, activationNumber: String) = setFilter(subId, carrier)
                    override fun clearFilter(subId: Int) {
                        runCatching { phone(subId).setVisualVoicemailSmsFilterSettings(null) }
                    }
                    override fun sendActivation(subId: Int, activationNumber: String, text: String) =
                        send(subId, carrier, carrier.activationText)
                },
                subId,
                carrier,
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "activation text failed: ${e.javaClass.simpleName}")
            fail(VoicemailProblem.TEXT_NOT_SENT)
        }
    }

    /** Tells the carrier to stop and removes the login and every saved message from this phone. */
    fun turnOff() {
        val subId = store.state.value.subscriptionId
        // No reply ever arrived: nothing was turned on that a text would have to stop.
        val nothingArrived =
            store.state.value.phase == VoicemailPhase.WAITING_FOR_CARRIER && store.readLogin() == null
        store.markOff()
        if (!nothingArrived) {
            runCatching {
                voicemailCarrierFor(phone(subId).simCarrierId)?.let { send(subId, it, it.deactivationText) }
            }.onFailure { Log.w(TAG, "deactivation text failed: ${it.javaClass.simpleName}") }
        }
        forget(subId)
    }

    /** Local cleanup only: the SIM is gone, or the user turned the service off. */
    fun forget(subId: Int) {
        store.markOff()
        verification.abandon()
        release(subId)
        worker.execute { store.clear() }
    }

    /** Leaves the carrier's voicemail texts to the phone's own app again. */
    private fun release(subId: Int) {
        VoicemailSyncJob.cancel(app)
        runCatching { phone(subId).setVisualVoicemailSmsFilterSettings(null) }
        setServiceEnabled(false)
    }

    /**
     * Asks telephony to hand the carrier's voicemail texts to [CarrierVoicemailService]. They are
     * "type zero" texts (3GPP TS 23.040 section 9.2.3.9), which Android otherwise drops, so a
     * normal SMS receiver never sees them.
     */
    fun restoreFilter() {
        val state = store.state.value
        if (state.phase == VoicemailPhase.OFF) return
        runCatching {
            voicemailCarrierFor(phone(state.subscriptionId).simCarrierId)?.let { setFilter(state.subscriptionId, it) }
        }.onFailure { Log.w(TAG, "filter not set: ${it.javaClass.simpleName}") }
    }

    private fun setFilter(subId: Int, carrier: VoicemailCarrier) {
        phone(subId).setVisualVoicemailSmsFilterSettings(
            VisualVoicemailSmsFilterSettings.Builder()
                .setClientPrefix(OmtpConstants.DEFAULT_CLIENT_PREFIX)
                // Any port: a carrier may also answer with ordinary texts. Only its own number
                // counts, so that nobody else can point the app at another server.
                .setDestinationPort(VisualVoicemailSmsFilterSettings.DESTINATION_PORT_ANY)
                .setOriginatingNumbers(listOf(carrier.activationNumber))
                .build(),
        )
        Log.i(TAG, "filter set for sub $subId")
    }

    private fun send(subId: Int, carrier: VoicemailCarrier, text: String) {
        val sent = Intent(ACTION_SENT).setPackage(app.packageName)
        // Port 0 means an ordinary text, which is what Telus expects.
        phone(subId).sendVisualVoicemailSms(
            carrier.activationNumber,
            0,
            text,
            PendingIntent.getBroadcast(app, 0, sent, PendingIntent.FLAG_IMMUTABLE),
        )
        Log.i(TAG, "text handed to telephony: ${text.substringBefore(':')}")
    }

    /** A voicemail text from the carrier, already split into fields by Android. */
    fun onCarrierText(event: String?, fields: Map<String, String>, done: () -> Unit, receivedSubId: Int) {
        Log.i(
            TAG,
            "carrier text $event keys=${fields.keys} st=${fields["st"]} rc=${fields["rc"]} ev=${fields["ev"]}",
        )
        fun belongsToMailbox() = store.state.value.let {
            it.phase != VoicemailPhase.OFF && receivedSubId >= 0 && it.subscriptionId == receivedSubId
        }
        if (!belongsToMailbox()) return done()
        worker.execute {
            try {
                // The user may have switched lines while this task waited behind a sync.
                if (!belongsToMailbox()) return@execute
                when (event) {
                    OmtpConstants.STATUS_SMS_PREFIX -> onStatus(fields)
                    OmtpConstants.SYNC_SMS_PREFIX -> if (store.readLogin() != null) syncAfterNotice()
                    else -> Log.i(TAG, "carrier text ignored")
                }
            } finally {
                done()
            }
        }
    }

    fun isCarrierNumber(sender: String): Boolean =
        voicemailCarrierFor(phone(store.state.value.subscriptionId).simCarrierId)?.activationNumber == sender

    /** Something may have changed in the mailbox. Looks at most once in half a minute. */
    fun onMailboxNotice(done: () -> Unit) {
        val state = store.state.value
        if (state.phase != VoicemailPhase.READY) return done()
        worker.execute {
            try {
                if (System.currentTimeMillis() - store.state.value.lastSyncAtMs > NOTICE_PAUSE_MS) sync()
            } finally {
                done()
            }
        }
    }

    private fun onStatus(fields: Map<String, String>) {
        when (val reply = activationReply(fields)) {
            is ActivationReply.Refused -> fail(VoicemailProblem.valueOf(reply.reason.name))
            is ActivationReply.Ready -> {
                val old = store.readLogin()
                Log.i(TAG, "login saved: first=${old == null} changed=${old != null && old != reply}")
                if (!store.saveLogin(reply)) return fail(VoicemailProblem.INCOMPLETE_REPLY)
                // Telus changes the password with every new message, which needs no new consent.
                // Another server does.
                if (needsNewConsent(old, reply)) {
                    store.update { it.copy(unencryptedAccepted = false) }
                }
                // A Ready STATUS is a provisioning verification entry, also for new or changed
                // credentials: its first listing stays read-only until it completes cleanly.
                verification.provisioningEntry()
                store.update { it.copy(phase = VoicemailPhase.READY, problem = null) }
                scheduleChecks()
                sync()
            }
        }
    }

    fun refresh() = worker.execute { sync() }

    /** Like [refresh], and says when it is over, for the periodic check. */
    fun refresh(done: () -> Unit) = worker.execute {
        try {
            if (store.state.value.phase == VoicemailPhase.READY) sync()
        } finally {
            done()
        }
    }

    /** The carrier may announce a message before its mailbox has it: look once more. */
    private fun syncAfterNotice() {
        val before = store.state.value.messages.mapTo(mutableSetOf()) { it.uid }
        sync()
        if (store.state.value.messages.all { it.uid in before }) {
            worker.schedule({ if (store.state.value.phase == VoicemailPhase.READY) sync() }, 30, TimeUnit.SECONDS)
        }
    }

    /**
     * Where Samsung's app takes the carrier's texts, asking the mailbox now and then is the only way
     * a new message arrives.
     */
    private fun scheduleChecks() {
        if (samsungVoicemailAppPresent()) VoicemailSyncJob.schedule(app) else VoicemailSyncJob.cancel(app)
    }

    fun useMobileDataOnly(only: Boolean) = store.update { it.copy(mobileDataOnly = only) }

    /** The user read the warning about the missing encryption and wants to go on. */
    fun acceptUnencrypted() {
        store.update { it.copy(unencryptedAccepted = true) }
        // The cleartext-consent retry stays part of the provisioning verification in flight: the
        // binding survived recreation, and re-entering keeps the retry read-only until clean.
        if (store.state.value.problem == VoicemailProblem.NOT_ENCRYPTED) verification.provisioningEntry()
        refresh()
    }

    @Synchronized
    fun markHeard(uid: Long) {
        val message = store.state.value.messages.firstOrNull { it.uid == uid } ?: return
        if (message.heard) return
        store.update { s ->
            s.copy(messages = s.messages.map { if (it.uid == uid) it.copy(heard = true, heardNotSent = true) else it })
        }
        refresh()
    }

    fun requestDelete(uid: Long) = deletes.request(uid)

    fun undoDelete(uid: Long, window: DeleteWindow? = store.state.value.undoWindows[uid]) {
        if (window != null) deletes.undo(uid, window)
    }

    private fun flushDeletes() {
        if (store.state.value.phase != VoicemailPhase.READY || store.state.value.dueDeletes.isEmpty()) return
        // A provisioning verification keeps the mailbox read-only; its sync goes first.
        if (verification.listing() == ListingMode.READ_ONLY) return sync()
        var rebuilt = false
        withMailbox { mailbox -> if (openInbox(mailbox)) rebuilt = true else deleteDue(mailbox) }
        // The numbers changed: nothing is deleted, and the new list shows what is really there.
        if (rebuilt) sync()
    }

    /** Deletes at the carrier first; the local copy goes only after the server agreed. */
    private fun deleteDue(mailbox: VvmImapClient) {
        for (uid in store.state.value.dueDeletes) {
            val message = store.state.value.messages.firstOrNull { it.uid == uid }
            if (message != null) {
                try {
                    mailbox.deleteAndExpunge(uid)
                } catch (e: VvmImapExceptions.ImapException) {
                    // Refused, not unreachable: show the message again instead of hiding it for good.
                    store.update { it.copy(pendingDelete = it.pendingDelete - uid) }
                    throw e
                }
                store.deleteAudio(message)
                Log.i(TAG, "deleted at the carrier")
            }
            store.update { s ->
                s.copy(messages = s.messages.filterNot { it.uid == uid }, pendingDelete = s.pendingDelete - uid)
            }
        }
    }

    private fun sync() = sync(firstAuth = verification.listing() == ListingMode.READ_ONLY)

    /**
     * Lists the inbox. While a provisioning verification is in flight the listing stays read-only:
     * it opens the mailbox with EXAMINE and never issues STORE/EXPUNGE, so a pending local heard
     * write (heardNotSent) is deferred to an ordinary sync instead of being flushed at the carrier
     * during that first listing. The binding ends with the provisioning's first clean listing and
     * survives process recreation, so a plaintext-consent pause cannot turn the retry writable;
     * playback, delete and every other sync keep their existing behaviour.
     */
    private fun sync(firstAuth: Boolean) = withMailbox { mailbox ->
        // A rebuilt mailbox renumbers its messages: the saved list stays on screen until the new one
        // is complete, and nothing stored under the old numbers is sent to the server.
        val rebuilt = if (firstAuth) openInboxReadOnly(mailbox) else openInbox(mailbox)
        if (rebuilt) store.update { it.copy(pendingDelete = emptySet(), undoWindows = emptyMap()) }
        if (!firstAuth && !rebuilt) {
            verification.flushPendingHeard(OmptMailboxSession(mailbox), store.state.value.messages) { uid ->
                store.update { s ->
                    s.copy(messages = s.messages.map { if (it.uid == uid) it.copy(heardNotSent = false) else it })
                }
            }
            deleteDue(mailbox)
        }
        val onServer = mailbox.listFlags()
        Log.i(TAG, "mailbox has ${onServer.size}, flags ${onServer.values.flatten().groupingBy { it }.eachCount()}")
        val usesUnheard = onServer.values.any { VvmImapClient.hasFlag(it, "\\UNHEARD") }

        val saved = store.state.value.messages
        if (rebuilt) {
            rebuildMailbox(mailbox, onServer, usesUnheard, saved)
        } else {
            syncMessages(mailbox, onServer, usesUnheard, saved)
        }
        val quota = runCatching { mailbox.messageQuota() }.getOrNull()
        store.update {
            it.copy(
                lastSyncAtMs = System.currentTimeMillis(),
                mailboxUsed = quota?.used()?.toInt() ?: 0,
                mailboxLimit = quota?.limit()?.toInt() ?: 0,
            )
        }
        Log.i(TAG, "sync done")
        if (firstAuth) verification.cleanListing()
    }

    private fun syncMessages(
        mailbox: VvmImapClient,
        onServer: Map<Long, Set<String>>,
        usesUnheard: Boolean,
        saved: List<SavedVoicemail>,
    ) {
        saved.filter { it.uid !in onServer }.forEach(store::deleteAudio)
        store.update { s ->
            s.copy(
                messages = s.messages.filter { it.uid in onServer }.map {
                    it.copy(heard = it.heard || isHeard(onServer.getValue(it.uid), usesUnheard))
                },
            )
        }
        val known = store.state.value.messages.mapTo(mutableSetOf()) { it.uid }
        for ((uid, flags) in onServer) {
            if (uid in known) continue
            val message = try {
                download(mailbox, uid, isHeard(flags, usesUnheard))
            } catch (e: VvmImapExceptions.ImapException) {
                Log.w(TAG, "one message not fetched: ${masked(e)}")
                continue
            } catch (e: RuntimeException) {
                Log.w(TAG, "one message not understood: ${masked(e)}")
                continue
            }
            store.update { s -> s.copy(messages = (s.messages + message).sortedByDescending { it.receivedAtMs }) }
        }
    }

    private fun rebuildMailbox(
        mailbox: VvmImapClient,
        onServer: Map<Long, Set<String>>,
        usesUnheard: Boolean,
        saved: List<SavedVoicemail>,
    ) {
        // A skipped UID would make a partial replacement look complete. Propagate the
        // failure to withMailbox so refresh retries against the original UIDVALIDITY.
        val fresh = mutableListOf<SavedVoicemail>()
        try {
            for ((uid, flags) in onServer) {
                val message = download(mailbox, uid, isHeard(flags, usesUnheard))
                fresh += message
                if (!message.heard && saved.any { it.heard && sameRecording(it, message) }) {
                    fresh[fresh.lastIndex] = message.copy(heard = true)
                }
            }
        } catch (e: Exception) {
            fresh.forEach(store::deleteAudio)
            throw e
        }
        store.update(rebuiltValidity = mailboxValidity) {
            it.copy(
                messages = fresh.sortedByDescending { message -> message.receivedAtMs },
                pendingDelete = emptySet(),
                undoWindows = emptyMap(),
            )
        }
        saved.forEach(store::deleteAudio)
    }

    // A caller can leave two recordings with the same timestamp and duration.
    private fun sameRecording(old: SavedVoicemail, fresh: SavedVoicemail): Boolean {
        if (old.receivedAtMs != fresh.receivedAtMs || old.durationSeconds != fresh.durationSeconds ||
            old.caller != fresh.caller
        ) return false
        val previous = store.audio(old) ?: return false
        val current = store.audio(fresh) ?: return false
        var remaining = previous.length()
        if (remaining != current.length()) return false
        DataInputStream(previous.inputStream()).use { left ->
            DataInputStream(current.inputStream()).use { right ->
                val a = ByteArray(DEFAULT_BUFFER_SIZE)
                val b = ByteArray(DEFAULT_BUFFER_SIZE)
                while (remaining > 0) {
                    val count = minOf(remaining, a.size.toLong()).toInt()
                    left.readFully(a, 0, count)
                    right.readFully(b, 0, count)
                    if (!a.contentEquals(b)) return false
                    remaining -= count
                }
            }
        }
        return true
    }

    /** True when the mailbox was rebuilt since the saved list was made. */
    private fun openInbox(mailbox: VvmImapClient) = openInboxWith(mailbox) { it.selectInbox() }

    /** Read-only mailbox open for the read-only listing; the server rejects STORE/EXPUNGE itself. */
    private fun openInboxReadOnly(mailbox: VvmImapClient) = openInboxWith(mailbox) { it.examineInbox() }

    private fun openInboxWith(mailbox: VvmImapClient, open: (VvmImapClient) -> Long): Boolean {
        val validity = open(mailbox)
        mailboxValidity = validity
        if (validity == store.uidValidity || validity == VvmImapClient.UID_VALIDITY_UNKNOWN) return false
        if (store.state.value.messages.isNotEmpty()) return true
        store.uidValidity = validity
        return false
    }

    private fun download(mailbox: VvmImapClient, uid: Long, heard: Boolean): SavedVoicemail {
        val fetched = mailbox.fetchMessage(uid)
        val mail = fetched.voicemail
        Log.i(TAG, "message: type=${mail.audioMimeType} bytes=${mail.audioBytes.size} secs=${mail.durationSeconds}")
        val file = if (mail.codecSupported && mail.audioBytes.isNotEmpty()) {
            val extension = when {
                mail.audioMimeType.startsWith("audio/amr-wb") -> "awb"
                mail.audioMimeType.startsWith("audio/amr") -> "amr"
                else -> "wav"
            }
            store.writeAudio(uid, extension, mail.audioBytes, mailboxValidity)
        } else {
            null
        }
        return SavedVoicemail(
            uid = uid,
            caller = callerNumber(mail.from),
            receivedAtMs = parseInternalDate(fetched.internalDate) ?: System.currentTimeMillis(),
            durationSeconds = mail.durationSeconds,
            heard = heard,
            heardNotSent = false,
            audioFile = file,
        )
    }

    private fun withMailbox(block: (VvmImapClient) -> Unit) {
        val login = store.readLogin() ?: return fail(VoicemailProblem.INCOMPLETE_REPLY)
        val state = store.state.value
        store.update { it.copy(syncing = true, problem = null) }
        val problem = try {
            VoicemailNetwork(app, state.subscriptionId).use(state.mobileDataOnly) { open ->
                val config = VvmImapClient.Config(
                    login.host, login.port, login.userName, login.password,
                    // Without the user's agreement, stop before the login if the server offers no
                    // encryption. With it, encryption is still used whenever it is offered.
                    if (state.unencryptedAccepted) {
                        VvmImapClient.TlsPolicy.STARTTLS_IF_OFFERED
                    } else {
                        VvmImapClient.TlsPolicy.REQUIRE_TLS
                    },
                    null, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, null, null,
                )
                VvmImapClient(config) { host, port, timeout ->
                    open(host, port, timeout).also { it.soTimeout = READ_TIMEOUT_MS }
                }.use { mailbox ->
                    mailbox.connectAndAuthenticate()
                    Log.i(TAG, "mailbox login ok, encrypted=${mailbox.isTlsActive}")
                    block(mailbox)
                }
            }
            null
        } catch (e: NoMobileNetworkException) {
            VoicemailProblem.NO_MOBILE_NETWORK
        } catch (e: VvmImapExceptions.TlsRequiredException) {
            Log.i(TAG, "server offers no encryption, waiting for the user")
            VoicemailProblem.NOT_ENCRYPTED
        } catch (e: VvmImapExceptions.AuthenticationException) {
            Log.w(TAG, "mailbox login refused")
            VoicemailProblem.LOGIN_REFUSED
        } catch (e: VvmImapExceptions.ImapException) {
            Log.w(TAG, "mailbox answered with an error: ${masked(e)}")
            VoicemailProblem.CARRIER_ERROR
        } catch (e: IOException) {
            Log.w(TAG, "connection failed: ${masked(e)}")
            VoicemailProblem.CONNECTION
        } catch (e: RuntimeException) {
            Log.w(TAG, "mailbox data not understood: ${masked(e)}")
            VoicemailProblem.CARRIER_ERROR
        }
        store.update { it.copy(syncing = false, problem = problem) }
    }

    private fun fail(problem: VoicemailProblem) {
        Log.w(TAG, "problem $problem")
        store.update {
            // Setting up again after a refused login must not throw away the saved messages.
            val phase = when {
                it.phase != VoicemailPhase.WAITING_FOR_CARRIER -> it.phase
                it.messages.isNotEmpty() || store.readLogin() != null -> VoicemailPhase.READY
                else -> VoicemailPhase.OFF
            }
            it.copy(phase = phase, problem = problem)
        }
        if (store.state.value.phase == VoicemailPhase.OFF) {
            verification.abandon()
            release(store.state.value.subscriptionId)
        }
    }

    private fun setServiceEnabled(enabled: Boolean) {
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        for (part in listOf(CarrierVoicemailService::class.java, CarrierDataTextReceiver::class.java)) {
            app.packageManager.setComponentEnabledSetting(
                ComponentName(app, part), state, PackageManager.DONT_KILL_APP,
            )
        }
    }

    /**
     * Normal local app component lifecycle for the VVM components: reconcile them with the
     * persisted explicit opt-in and the current default-dialer role. An in-place install onto a
     * build that lacked these components leaves EvenSteven's own service disabled (the manifest
     * ships them disabled), so this repairs the enabled state without sending any activation text;
     * opt-out and role loss disable again.
     */
    fun reconcileComponents() {
        val phase = store.state.value.phase
        val roleHeld = DefaultDialerHelper.isDefaultDialer(app)
        val sim = supportedSim()
        reconcileLifecycle(
            object : VvmLifecycleSink {
                override fun setComponents(enabled: Boolean) = setServiceEnabled(enabled)
                override fun setFilter(subId: Int, activationNumber: String) = restoreFilter()
                override fun clearFilter(subId: Int) {
                    runCatching { phone(subId).setVisualVoicemailSmsFilterSettings(null) }
                }
                override fun sendActivation(subId: Int, activationNumber: String, text: String) =
                    throw IllegalStateException("lifecycle reconciliation never sends")
            },
            phase,
            roleHeld,
            sim,
            store.state.value.subscriptionId,
        )
        if (phase == VoicemailPhase.READY && roleHeld) scheduleChecks() else VoicemailSyncJob.cancel(app)
    }

    private fun phone(subId: Int): TelephonyManager =
        app.getSystemService(TelephonyManager::class.java).createForSubscriptionId(subId)

    /** UIDVALIDITY of the inbox opened last; only the voicemail thread uses it. */
    private var mailboxValidity = 0L

    private val sentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.i(TAG, "text result $resultCode")
            if (resultCode != Activity.RESULT_OK && store.state.value.phase == VoicemailPhase.WAITING_FOR_CARRIER) {
                fail(VoicemailProblem.TEXT_NOT_SENT)
            }
        }
    }

    init {
        app.registerReceiver(sentReceiver, IntentFilter(ACTION_SENT), Context.RECEIVER_NOT_EXPORTED)
    }

    companion object {
        private const val TAG = "EsVoicemail"
        private const val ACTION_SENT = "org.evensteven.phone.voicemail.TEXT_SENT"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val NOTICE_PAUSE_MS = 30_000L

        @Volatile
        private var instance: VisualVoicemail? = null

        fun get(context: Context): VisualVoicemail = instance ?: synchronized(this) {
            instance ?: VisualVoicemail(context.applicationContext).also { instance = it }
        }

        private fun masked(e: Exception) =
            "${e.javaClass.simpleName} ${e.message.orEmpty().replace(Regex("\\d{4,}"), "#").take(120)}"
    }
}

/** Even a disabled package can receive voicemail texts. Only count this user's installations. */
internal fun hasSamsungVoicemail(applicationFlags: (String, Int) -> Int): Boolean =
    listOf("com.samsung.vvm", "com.samsung.vvm.se").any { name ->
        try {
            val flags = applicationFlags(name, PackageManager.MATCH_DISABLED_COMPONENTS)
            flags and ApplicationInfo.FLAG_INSTALLED != 0
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

/** A new password alone is not a new server: the user's agreement to it still holds. */
internal fun needsNewConsent(old: ActivationReply.Ready?, new: ActivationReply.Ready) =
    old != null && (old.host != new.host || old.port != new.port)

/** RFC 3501 section 9, `date-time`, for example ` 7-Dec-2026 13:15:50 -0400`. */
internal fun parseInternalDate(text: String): Long? = runCatching {
    OffsetDateTime.parse(text.trim(), INTERNAL_DATE).toInstant().toEpochMilli()
}.getOrNull()

private val INTERNAL_DATE = DateTimeFormatter.ofPattern("d-MMM-yyyy HH:mm:ss Z", Locale.US)

/**
 * The caller from a `From` header: the part before `@` when it is a number. TS.46 section 2.1.5.1
 * puts words there when the caller hid the number.
 */
internal fun callerNumber(from: String): String? {
    val address = from.substringAfterLast('<').substringBefore('>')
    return address.substringBefore('@').trim().trim('"')
        .takeIf { it.isNotEmpty() && it.trimStart('+').all(Char::isDigit) }
}
