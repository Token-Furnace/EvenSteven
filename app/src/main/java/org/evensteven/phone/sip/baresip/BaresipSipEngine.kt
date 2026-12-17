package org.evensteven.phone.sip.baresip

import java.util.concurrent.atomic.AtomicLong
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.AudioCodecInfo
import org.evensteven.phone.model.AudioCodecPreference
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipCallStatsSnapshot
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.routing.SipTarget
import org.evensteven.phone.sip.EncryptionGuard
import org.evensteven.phone.sip.MediaRelayGuard
import org.evensteven.phone.sip.SignalingProxyType
import org.evensteven.phone.sip.SignalingRoute
import org.evensteven.phone.sip.SipAudioDevicePolicy
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.sip.sendDtmfOnce

/**
 * baresip-backed [SipEngine] for EvenSteven.
 *
 * This is an engine candidate only: nothing here selects it, registers it or
 * falls back to/from another engine. The actual baresip binding is injected as
 * [BaresipNativePort], so the adapter is fully unit-testable on the JVM.
 *
 * Main-thread confined, like the upstream LinphoneEngine contract: callbacks
 * from the native port must be delivered on the same thread as the engine
 * calls. A native implementation must post them there.
 *
 * Delivery confinement (#45 F2): the port listener is wrapped so every
 * event, registration included, is delivered through `eventPoster` with
 * the `engineEpoch` captured at capture time. A queued delivery whose
 * epoch no longer matches, or that arrives after close, is dropped
 * silently. The production factory MUST inject a main-looper poster
 * (for example `Handler(Looper.getMainLooper())::post`, as in
 * LinphoneEngine) when #43 wires this engine; the direct default runs
 * the delivery inline and is for JVM tests/staging only, where it keeps
 * existing single-threaded tests behaviour-identical. No locks are
 * added: poster-only confinement is deliberate, and a lock held across
 * `port.*` calls could deadlock against a native thread trying to
 * deliver while the engine thread waits inside the port. A callback
 * a port posts during `port.makeCall` therefore runs only after
 * makeCall returns and the call entry has been inserted.
 *
 * Recycled native ids (#45 F3a, interim only): `endedNativeIds` is a
 * tombstone set suppressing a post-end incoming resurrection for an
 * ended id until `makeCall` rebinds that id and clears it. This is not
 * F3 proper: without a capture-time epoch on port events, a delayed
 * event from a dead incarnation remains indistinguishable from a live
 * event for a rebound id. Epoch fields on events and logical call
 * keys are deferred to the #43 port design; no port API change is
 * made here.
 *
 * Off-thread attribution (#45 F1): an event (or a `makeCall` port
 * call) arriving off the constructing thread logs one category-only
 * line (event type plus `off-thread`, plus call present/absent, never
 * ids, names or numbers) through [VoipEngineListener.onSipLog].
 *
 * Fail-closed rules:
 * - an account that requests encryption the native build cannot provide is
 *   rejected (never registered without it);
 * - an account whose signaling route the shared descriptor refuses, or that
 *   requires the embedded relay this port does not implement, is rejected
 *   (never registered direct);
 * - an account that requires a network signaling proxy (issue #52) is
 *   rejected unconditionally today: no SOCKS capability is claimed and no
 *   port carries a proxy password yet (never registered direct);
 * - an account whose media must use a relay (issue #53, RELAY_ONLY) is
 *   rejected while the build cannot restrict media to relay
 *   (`Capabilities.turnRelay` false, today always) (never registered
 *   direct); RELAY_PREFERRED is advisory only until a TURN surface
 *   exists and behaves exactly as OFF;
 * - mandatory encryption additionally requires TLS signalling and a non-NONE
 *   media encryption;
 * - an audio route that is not available is not applied;
 * - a call ends if the reported media encryption differs from its required mode.
 */
class BaresipSipEngine(
    private val port: BaresipNativePort,
    private val listener: VoipEngineListener,
    private val eventPoster: (Runnable) -> Unit = { it.run() },
) : SipEngine {

    private class AccountEntry(val account: SipAccount, var attemptId: Long? = null)

    private companion object {
        // A native port can outlive an engine instance. Never reuse its old attempt IDs.
        val registrationIds = AtomicLong()
    }

    private class CallEntry(
        val key: String,
        val accountId: String,
        incoming: Boolean,
        // Issue #49 residual: the mandatory-encryption mode is pinned from the
        // account snapshot at binding time (INVITE for incoming, makeCall for
        // outgoing). Account edits afterwards must never change it; a new call
        // binds a new snapshot. Null is a real pin meaning "no mode required".
        private val pinnedRequiredEncryption: SipMediaEncryption?,
        var held: Boolean = false,
    ) {
        var awaitingAnswer = incoming
        var terminating = false
        // A mandatory call only connects once its pinned mode was negotiated.
        var encryptionConfirmed = false
        var pendingConnected = false
        var pendingConnectedCodec = ""

        /**
         * The binding-time pin read by every later negotiation check
         * ([handleEncryption]); answer/connected paths must never re-resolve
         * it from the live account. Every entry this engine creates is pinned,
         * so this never consults the live account. If an unpinned entry is
         * ever introduced, resolve the fallback at that call site - never
         * here - with `accounts[accountId]?.account?.requiredEncryption`
         * (commented on purpose: a live fallback here would re-open #49).
         */
        val requiredEncryptionAtBinding: SipMediaEncryption?
            get() = pinnedRequiredEncryption
    }

    private val SipAccount.requiredEncryption: SipMediaEncryption?
        get() = EncryptionGuard.requiredEncryption(mediaEncryption, mediaEncryptionMandatory)

    // Constructing thread, for #45 F1 off-thread attribution only.
    private val engineThread: Thread = Thread.currentThread()
    // Bumped by close() so queued-but-undelivered events are dropped (#45 F2).
    private val engineEpoch = AtomicLong(0)
    // #45 F3a interim tombstone: ended native ids, cleared on makeCall rebind.
    private val endedNativeIds = mutableSetOf<String>()

    private val accounts = LinkedHashMap<String, AccountEntry>()
    private val calls = LinkedHashMap<String, CallEntry>()

    // MessageState carries no accountId; only ids accepted from a known
    // account (received) or sent via a known account may forward state.
    private val messageAccounts = LinkedHashMap<String, String>()
    private var closed = false
    // Mirrors [closed] for the poster wrapper; no second source of truth.
    private val closedFlag: Boolean
        get() = closed
    private var initialized = false
    private var initFailure: String? = null
    private var muted = false

    init {
        port.setEventListener { e ->
            val g = engineEpoch.get()
            eventPoster {
                if (g == engineEpoch.get() && !closedFlag) onNativeEvent(e)
            }
        }
    }

    private fun markEnded(nativeId: String) {
        endedNativeIds += nativeId
    }

    // #45 F1: category-only attribution. Never ids, names or numbers.
    private fun logIfOffThread(category: String, callPresent: Boolean) {
        if (Thread.currentThread() !== engineThread) {
            val presence = if (callPresent) "present" else "absent"
            listener.onSipLog("evensteven: off-thread $category call=$presence")
        }
    }

    private fun logOffThreadEvent(event: BaresipNativePort.Event) {
        if (Thread.currentThread() === engineThread) return
        val callId = when (event) {
            is BaresipNativePort.Event.IncomingCall -> event.callId
            is BaresipNativePort.Event.CallRinging -> event.callId
            is BaresipNativePort.Event.CallConnected -> event.callId
            is BaresipNativePort.Event.CallEnded -> event.callId
            is BaresipNativePort.Event.RemoteHold -> event.callId
            is BaresipNativePort.Event.Encryption -> event.callId
            is BaresipNativePort.Event.VideoState -> event.callId
            else -> null
        }
        logIfOffThread(
            event.javaClass.simpleName,
            callId != null && callId in calls,
        )
    }

    // ------------------------------------------------------------ accounts

    override fun syncAccounts(list: List<SipAccount>) {
        if (closed) return
        val desired = list.filter { it.enabled }.associateBy { it.id }

        accounts.keys.toList().forEach { id ->
            if (id !in desired) {
                removeAccount(id)
                listener.onRegistrationChanged(
                    AccountStatus(id, RegistrationState.UNREGISTERED, "removed"),
                )
            }
        }

        val failure = ensureInitialized()
        if (failure != null) {
            desired.keys.forEach {
                listener.onRegistrationChanged(AccountStatus(it, RegistrationState.ERROR, failure))
            }
            return
        }

        for ((id, account) in desired) {
            val existing = accounts[id]
            if (existing != null && existing.account == account) continue
            val routeResult = SignalingRoute.resolve(account)
            val rejection = validateAccount(account, routeResult)
            if (rejection != null) {
                if (existing != null) {
                    removeAccount(id)
                }
                listener.onRegistrationChanged(
                    AccountStatus(id, RegistrationState.ERROR, rejection),
                )
                listener.onSipLog("evensteven: account rejected: $rejection")
                continue
            }
            if (!account.mediaEncryptionMandatory &&
                (account.transport != SipTransport.TLS ||
                    account.mediaEncryption == SipMediaEncryption.NONE)
            ) {
                listener.onSipLog(
                    "evensteven: WARNING account explicitly configured without encryption",
                )
            }
            // Invalidate old callbacks before entering native code, including on update failure.
            accounts.remove(id)
            // validateAccount above refused every non-Spec route, so this cast holds.
            val routeSpec = (routeResult as SignalingRoute.Spec)
            val native = account.toNative(routeSpec)
            val result = if (existing == null) port.addAccount(native) else port.updateAccount(native)
            if (result is BaresipNativePort.Result.Ok) {
                accounts[id] = AccountEntry(account)
                val droppedOrClampedFields =
                    SignalingRoute.droppedOrClampedFields(account, SipEngineKind.BARESIP)
                if (droppedOrClampedFields.isNotEmpty()) {
                    val fieldNames = droppedOrClampedFields.sorted().joinToString(",")
                    listener.onSipLog("evensteven: account route fields not applied by this engine: $fieldNames")
                }
                register(id, refresh = false, announce = true)
            } else {
                if (existing != null) removeAccount(id)
                reportRegistrationFailure(id, result)
            }
        }
    }

    /**
     * Returns a rejection reason, or null when the account may be used.
     * A requested encryption capability that is missing is always a failure -
     * never a silent downgrade to plaintext. Likewise a refused signaling
     * route, an embedded-relay requirement this port cannot satisfy, or a
     * required signaling proxy (issue #52) no dialer implements, is refused
     * here (field names and the proxy type token only, no stored host,
     * username or password values) instead of being registered direct.
     * Likewise a RELAY_ONLY media policy (issue #53) is refused while the
     * build cannot restrict media to a relay (`turnRelay` false): field
     * name only, never a direct fallback. OFF and RELAY_PREFERRED pass
     * this check unchanged today (PREFERRED is advisory only until TURN
     * exists).
     */
    private fun validateAccount(account: SipAccount, routeResult: SignalingRoute.Result): String? {
        when (routeResult) {
            is SignalingRoute.Refused -> {
                val proxyToken = if (account.signalingProxyType != SignalingProxyType.NONE) {
                    " " + account.signalingProxyType.name + " signalingProxyType"
                } else {
                    ""
                }
                return "invalid signaling route fields: " +
                    routeResult.fields.sorted().joinToString(",") + proxyToken
            }
            is SignalingRoute.Spec -> {
                if (routeResult.requiresRelay) {
                    return "embedded relay required but unavailable in this engine: useEmbeddedTailscale"
                }
                routeResult.proxy?.let { proxy ->
                    return "signaling proxy unavailable in this engine: " + proxy.type.name +
                        " signalingProxyType"
                }
            }
        }
        val caps = port.capabilities()
        if (MediaRelayGuard.requiredRelay(account.mediaRelayPolicy) && !caps.turnRelay) {
            return "baresip build cannot restrict media to relay; refusing direct fallback: mediaRelayPolicy"
        }
        if (account.mediaEncryptionMandatory) {
            if (account.mediaEncryption == SipMediaEncryption.NONE) {
                return "mandatory encryption requested but media encryption is NONE"
            }
            if (account.transport != SipTransport.TLS) {
                return "mandatory encryption requires TLS signalling, got ${account.transport}"
            }
        }
        if (!supportsMediaEncryption(caps, account.mediaEncryption)) {
            return "baresip does not support ${account.mediaEncryption}; refusing unencrypted fallback"
        }
        if (account.transport == SipTransport.TLS && !caps.tls) {
            return "baresip has no TLS; refusing plaintext signalling fallback"
        }
        return null
    }

    private fun supportsMediaEncryption(
        caps: BaresipNativePort.Capabilities,
        encryption: SipMediaEncryption,
    ): Boolean = when (encryption) {
        SipMediaEncryption.NONE -> true
        SipMediaEncryption.SRTP -> caps.srtp
        SipMediaEncryption.DTLS -> caps.dtls
        SipMediaEncryption.ZRTP -> caps.zrtp
    }

    private fun register(id: String, refresh: Boolean, announce: Boolean = false) {
        val entry = accounts[id] ?: return
        val attempt = registrationIds.incrementAndGet()
        entry.attemptId = attempt
        if (announce) {
            listener.onRegistrationChanged(AccountStatus(id, RegistrationState.REGISTERING))
            // The listener can synchronously remove the account or start a newer attempt.
            if (accounts[id]?.attemptId != attempt) return
        }
        val result = port.register(id, refresh, attempt)
        if (accounts[id]?.attemptId != attempt) return
        if (result !is BaresipNativePort.Result.Ok) {
            entry.attemptId = null
            reportRegistrationFailure(id, result)
        }
    }

    private fun reportRegistrationFailure(id: String, result: BaresipNativePort.Result) {
        val detail = when (result) {
            is BaresipNativePort.Result.Ok -> return
            is BaresipNativePort.Result.Error -> "registration failed (${result.code})"
            is BaresipNativePort.Result.Unsupported -> "unsupported ${result.feature}"
        }
        listener.onRegistrationChanged(AccountStatus(id, RegistrationState.ERROR, detail))
    }

    override fun refreshRegistrations() {
        accounts.keys.toList().forEach { register(it, refresh = false) }
    }

    override fun onAppForeground() = reregisterAll()

    override fun onNetworkAvailable() = reregisterAll()

    override fun onPushWake() = reregisterAll()

    private fun reregisterAll() {
        accounts.keys.toList().forEach { register(it, refresh = true) }
    }

    private fun removeAccount(id: String) {
        accounts.remove(id)
        messageAccounts.filterValues { it == id }.keys.toList()
            .forEach { messageAccounts.remove(it) }
        // Revoke all pending answers before native calls can re-enter the listener.
        // Established calls retain their original media policy.
        val pending = calls.values.filter { it.accountId == id && it.awaitingAnswer }
        pending.forEach { it.awaitingAnswer = false }
        pending.forEach { call ->
            if (calls[call.key] === call && !hangup(call.key)) {
                listener.onSipLog("evensteven: pending call hangup failed on account removal")
            }
        }
        reportPortResult(port.removeAccount(id), "removeAccount")
    }

    override fun removeAll() {
        calls.keys.toList().forEach { key ->
            // A synchronous CallEnded still needs the entry to notify the listener.
            release("hangup") { port.hangup(key) is BaresipNativePort.Result.Ok }
            if (calls.remove(key) != null) markEnded(key)
        }
        accounts.keys.toList().forEach { id ->
            accounts.remove(id)
            release("removeAccount") { port.removeAccount(id) is BaresipNativePort.Result.Ok }
        }
        messageAccounts.clear()
        muted = false
    }

    /**
     * Full teardown of the injected native port. Kept working as
     * before for existing callers/tests; the interface terminal op
     * is [shutdown], which delegates here. Note the pre-existing
     * close() semantics are unchanged (issue #46): `closed` is set
     * before [removeAll], so synchronous CallEnded events raised by
     * the close-hangups are suppressed by the detach/`closed` guard
     * rather than forwarded as per-call ends.
     */
    fun close() {
        if (closed) return
        // Invalidate queued-but-undelivered events first (#45 F2).
        engineEpoch.incrementAndGet()
        closed = true
        try {
            release("detach listener") {
                port.setEventListener { }
                true
            }
            removeAll()
        } finally {
            if (initialized) {
                initialized = false
                port.shutdown()
            }
        }
    }

    /**
     * Issue #46: interface terminal close. Delegates to [close] and
     * returns true when this instance is closed afterwards (a repeat
     * call is also true and does not re-run teardown). The success
     * log is category-only (engine token + category, no ids), and is
     * emitted only by the call that actually closes the instance.
     */
    override fun shutdown(): Boolean {
        val wasClosed = closed
        close()
        if (!wasClosed && closed) {
            listener.onSipLog("evensteven: engine shutdown engine=baresip category=terminal")
        }
        return closed
    }

    // A failed native release must not prevent the remaining releases.
    private inline fun release(operation: String, action: () -> Boolean) {
        val success = try {
            action()
        } catch (_: Exception) {
            false
        }
        if (!success) listener.onSipLog("evensteven: $operation failed during teardown")
    }

    // -------------------------------------------------------------- codecs

    override fun getAudioCodecs(): List<AudioCodecInfo> {
        if (closed) {
            listener.onSipLog("evensteven: getAudioCodecs refused: engine closed")
            return emptyList()
        }
        return port.audioCodecs().map {
            AudioCodecInfo(it.key, it.mimeType, it.clockRate, it.channels, it.enabled, it.description)
        }
    }

    override fun applyAudioCodecPreferences(preferences: List<AudioCodecPreference>) {
        if (closed) {
            listener.onSipLog("evensteven: applyAudioCodecPreferences refused: engine closed")
            return
        }
        val effective = preferences.map { preference ->
            val mime = preference.key.substringBefore('/').trim()
            if (!preference.enabled && AudioCodecInfo.isMandatoryFallback(mime)) {
                preference.copy(enabled = true)
            } else {
                preference
            }
        }
        port.applyCodecPreferences(effective)
    }

    private fun availableAccount(id: String): SipAccount? =
        accounts[id]?.takeIf { it.attemptId != null }?.account

    private fun targetUriOf(target: String, domain: String): String? =
        when (val resolved = SipTarget.resolve(target, domain)) {
            is SipTarget.Result.Resolved -> resolved.uri
            is SipTarget.Result.Invalid -> {
                listener.onSipLog("evensteven: invalid target")
                null
            }
        }

    // ----------------------------------------------------------- messaging

    override fun sendSipMessage(accountId: String, target: String, body: String): String? {
        val account = availableAccount(accountId)
        if (account == null) {
            listener.onSipLog("evensteven: sendSipMessage unavailable account")
            return null
        }
        if (!port.capabilities().messaging) {
            listener.onSipLog("evensteven: SIP messaging unsupported by this baresip build")
            return null
        }
        if (target.isBlank() || body.isBlank()) {
            listener.onSipLog("evensteven: sendSipMessage needs a target and a body")
            return null
        }
        val resolvedTarget = targetUriOf(target, account.domain) ?: return null
        return when (val result = port.sendMessage(accountId, resolvedTarget, body)) {
            is BaresipNativePort.Result.Ok -> {
                val messageId = result.value
                if (messageId != null) messageAccounts[messageId] = accountId
                messageId
            }
            is BaresipNativePort.Result.Unsupported -> {
                listener.onSipLog("evensteven: SIP messaging unsupported: ${result.feature}")
                null
            }
            is BaresipNativePort.Result.Error -> {
                listener.onSipLog("evensteven: SIP message failed: ${result.code}")
                null
            }
        }
    }

    // --------------------------------------------------------------- calls

    /**
     * The adapter owns target resolution: [target] is resolved with
     * [SipTarget.resolve] against the selected account's domain before the
     * port is called, mirroring LinphoneEngine. Invalid targets never
     * reach the port.
     *
     * Sync-during-dial (#45 F2): the call entry is inserted only after
     * `port.makeCall` returns. With a production poster, a callback the
     * port posts during the call is queued and runs after that return,
     * so the entry exists when it is delivered. With the direct
     * (test/staging) poster it runs inline before the entry exists,
     * as before.
     */
    override fun makeCall(
        accountId: String,
        target: String,
        withVideo: Boolean,
        onCreated: (String) -> Unit
    ): String? {
        val account = availableAccount(accountId)
        if (account == null) {
            listener.onSipLog("evensteven: makeCall unavailable account")
            return null
        }
        if (target.isBlank()) {
            listener.onSipLog("evensteven: makeCall needs a target")
            return null
        }
        if (!port.capabilities().audio) {
            listener.onSipLog("evensteven: audio call unsupported by this baresip build: AUDIO_CALL")
            return null
        }
        if (withVideo && !port.capabilities().video) {
            listener.onSipLog("evensteven: video call unsupported by this baresip build")
            return null
        }
        val resolvedTarget = targetUriOf(target, account.domain) ?: return null
        val result = port.makeCall(accountId, resolvedTarget, withVideo)
        // #45 F1: present/absent is sampled before insertion below.
        logIfOffThread(
            "makeCall",
            (result as? BaresipNativePort.Result.Ok)?.value?.let { it in calls } ?: false,
        )
        val key = when (result) {
            is BaresipNativePort.Result.Ok -> {
                val created = result.value
                if (created == null) {
                    listener.onSipLog("evensteven: call failed: missing call id")
                    null
                } else {
                    // Rebind clears the #45 F3a tombstone for a recycled id.
                    endedNativeIds.remove(created)
                    calls[created] = CallEntry(
                        created, accountId, incoming = false,
                        pinnedRequiredEncryption = account.requiredEncryption,
                    )
                    created
                }
            }
            is BaresipNativePort.Result.Unsupported -> {
                listener.onSipLog("evensteven: call unsupported: ${result.feature}")
                null
            }
            is BaresipNativePort.Result.Error -> {
                listener.onSipLog("evensteven: call failed: ${result.code}")
                null
            }
        }
        return key?.also(onCreated)
    }

    override fun answer(key: String, withVideo: Boolean) {
        val call = calls[key] ?: return
        if (!call.awaitingAnswer) return
        if (!port.capabilities().audio) {
            listener.onSipLog("evensteven: audio answer unsupported by this baresip build: AUDIO_CALL")
            return
        }
        if (withVideo && !port.capabilities().video) {
            listener.onSipLog("evensteven: video answer unsupported by this baresip build")
            return
        }
        when (val result = port.answer(key, withVideo)) {
            is BaresipNativePort.Result.Ok -> call.awaitingAnswer = false
            is BaresipNativePort.Result.Unsupported ->
                listener.onSipLog("evensteven: answer unsupported: ${result.feature}")
            is BaresipNativePort.Result.Error ->
                listener.onSipLog("evensteven: answer failed: ${result.code}")
        }
    }

    override fun setVideoWindows(remoteView: Any?, previewView: Any?) {
        if (closed) {
            listener.onSipLog("evensteven: setVideoWindows refused: engine closed")
            return
        }
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: video windows unsupported by this baresip build")
            return
        }
        reportPortResult(port.setVideoWindows(remoteView, previewView), "setVideoWindows")
    }

    override fun setVideoEnabled(key: String, enabled: Boolean) {
        if (!knownCall(key)) return
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: video enable unsupported by this baresip build")
            return
        }
        reportPortResult(port.setVideoEnabled(key, enabled), "setVideoEnabled")
    }

    override fun respondToRemoteVideoUpgrade(key: String, accept: Boolean) {
        if (!knownCall(key)) return
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: video upgrade unsupported by this baresip build")
            return
        }
        reportPortResult(port.respondToVideoUpgrade(key, accept), "respondToRemoteVideoUpgrade")
    }

    override fun switchCamera(): Boolean {
        if (closed) {
            listener.onSipLog("evensteven: switchCamera refused: engine closed")
            return false
        }
        if (!port.capabilities().video) {
            listener.onSipLog("evensteven: camera switch unsupported by this baresip build")
            return false
        }
        return when (val result = port.switchCamera()) {
            is BaresipNativePort.Result.Ok -> true
            is BaresipNativePort.Result.Unsupported -> {
                listener.onSipLog("evensteven: camera switch unsupported: ${result.feature}")
                false
            }
            is BaresipNativePort.Result.Error -> {
                listener.onSipLog("evensteven: camera switch failed: ${result.code}")
                false
            }
        }
    }

    override fun canSwitchCamera(): Boolean =
        port.capabilities().video && port.canSwitchCamera()

    override fun verifyZrtpSas(key: String, verified: Boolean) {
        if (!knownCall(key)) return
        if (!port.capabilities().zrtpSas) {
            listener.onSipLog("evensteven: ZRTP SAS verification unsupported by this baresip build")
            return
        }
        reportPortResult(port.verifyZrtpSas(key, verified), "verifyZrtpSas")
    }

    override fun decline(key: String, busy: Boolean): Boolean {
        if (!knownCall(key) || port.decline(key, busy) !is BaresipNativePort.Result.Ok) return false
        if (calls.remove(key) != null) markEnded(key)
        return true
    }

    override fun hangup(key: String): Boolean {
        if (!knownCall(key)) return false
        val entry = calls[key] ?: return false
        // The peer may answer while the native hangup runs; mark first so a
        // re-entrant CallConnected is suppressed like a late one. The call
        // is removed below on the existing success/reentry paths only.
        entry.terminating = true
        return if (port.hangup(key) is BaresipNativePort.Result.Ok) {
            // A synchronous native end may already have consumed this call.
            if (calls.remove(key) != null) {
                markEnded(key)
                listener.onCallEnded(key, "local hangup")
            }
            true
        } else {
            // Failed hangup: keep the call available unless a synchronous
            // native end already consumed it (then it stays ended).
            if (calls[key] === entry) entry.terminating = false
            false
        }
    }

    override fun hasCall(key: String): Boolean = calls.containsKey(key)

    override fun reconcileEnd(key: String): Boolean {
        val entry = calls[key] ?: return false
        return when (port.dialogState(key)) {
            BaresipNativePort.DialogState.Ended -> {
                // The port query may re-enter; only end the entry queried.
                if (calls[key] !== entry) {
                    false
                } else {
                    if (calls.remove(key) != null) markEnded(key)
                    listener.onCallEnded(key, "Call ended")
                    false
                }
            }
            BaresipNativePort.DialogState.Alive -> calls[key] === entry
            BaresipNativePort.DialogState.Unknown -> false
        }
    }

    override fun getCallStats(key: String): SipCallStatsSnapshot? {
        if (key !in calls) return null
        if (!port.capabilities().callStats) {
            listener.onSipLog("evensteven: call stats unsupported by this baresip build")
            return null
        }
        return port.callStats(key)?.toSnapshot()
    }

    override fun setMute(muted: Boolean) {
        if (closed) {
            listener.onSipLog("evensteven: setMute refused: engine closed")
            return
        }
        val result = port.setMute(muted)
        reportPortResult(result, "setMute")
        if (result is BaresipNativePort.Result.Ok) this.muted = muted
    }

    override fun setHold(key: String, hold: Boolean): Boolean {
        if (!knownCall(key)) return false
        val entry = calls[key] ?: return false
        if (!port.capabilities().hold) {
            listener.onSipLog("evensteven: hold unsupported by this baresip build: HOLD")
            return false
        }
        // The port exposes no local-hold confirmation signal: Event has no
        // local-hold event, DialogState only encodes {Alive, Ended, Unknown},
        // and entry.held is adapter-local. Result.Ok below is acceptance, not
        // confirmation, so accepted holds stay pending in the coordinator and
        // expire to LocalHoldState.UNCERTAIN by design. Never emit
        // onSipLocalHoldChanged from this engine.
        val result = port.hold(key, hold)
        reportPortResult(result, "setHold")
        return if (result is BaresipNativePort.Result.Ok && calls[key] === entry) {
            entry.held = hold
            true
        } else {
            false
        }
    }

    // Issue #60 S2 staging: no recording port operation exists yet, so every
    // recording op fails closed pre-port, whether or not caps.recording is
    // set. The adapter never touches the port for recording.
    override fun canRecordCall(): Boolean {
        if (!port.capabilities().recording) {
            listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
            return false
        }
        listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
        return false
    }

    override fun startRecording(key: String, path: String): Boolean {
        if (!knownCall(key)) return false
        if (!port.capabilities().recording) {
            listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
            return false
        }
        listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
        return false
    }

    override fun stopRecording(key: String): Boolean {
        if (!knownCall(key)) return false
        if (!port.capabilities().recording) {
            listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
            return false
        }
        listener.onSipLog("evensteven: recording unsupported by this baresip build: RECORDING")
        return false
    }

    // Issue #59 staging: gate on caps.conf like the video operations.
    // The port exposes no conference operation yet (#44), so even a
    // conf-capable build cannot delegate today; fail explicitly and
    // leave the port untouched either way.
    override fun mergeIntoConference(keys: List<String>): Boolean {
        if (!port.capabilities().conf) {
            listener.onSipLog("evensteven: mergeIntoConference unsupported: " + BaresipNativePort.Feature.CONFERENCE.name)
            return false
        }
        listener.onSipLog("evensteven: mergeIntoConference unsupported: " + BaresipNativePort.Feature.CONFERENCE.name)
        return false
    }

    override fun removeParticipant(key: String): Boolean {
        if (!port.capabilities().conf) {
            listener.onSipLog("evensteven: removeParticipant unsupported: " + BaresipNativePort.Feature.CONFERENCE.name)
            return false
        }
        listener.onSipLog("evensteven: removeParticipant unsupported: " + BaresipNativePort.Feature.CONFERENCE.name)
        return false
    }

    override fun sendDtmf(key: String, digit: Char) {
        if (key !in calls) return listener.onSipLog("DTMF refused: unknown call")
        if (!port.capabilities().dtmf) {
            listener.onSipLog("evensteven: DTMF unsupported by this baresip build: DTMF")
            return
        }
        listener.sendDtmfOnce(digit) { port.sendDtmf(key, it) is BaresipNativePort.Result.Ok }
    }

    // The port controls a global route. Only an explicit null key or a live call may use it.
    override fun setAudioRoute(key: String?, route: AudioRoute) {
        val target = key?.let { calls[it] ?: return }
        if (!port.capabilities().audioRoute) {
            listener.onSipLog("evensteven: audio route unsupported by this baresip build: AUDIO_ROUTE")
            return
        }
        if (route !in availableRoutes()) {
            listener.onSipLog(
                "evensteven: " + SipAudioDevicePolicy.describe(
                    route = route,
                    outputType = null,
                    inputType = null,
                    inputMatchesRoute = false,
                    outputPresent = false
                )
            )
            // #56: the same unavailable classification is published for the
            // live call. The port reports no confirmed device route here, so
            // both confirmed sides stay unknown (null) instead of echoing the
            // request. No capture route is exposed by this port at all.
            if (key != null) {
                val classes = SipAudioDevicePolicy.unavailableRouteClasses(route)
                listener.onAudioRouteReported(key, classes.requested, classes.playback, classes.capture)
            }
            return
        }
        // Native route discovery can end a call and reuse its key before returning.
        if (key != null && calls[key] !== target) return
        // #56 parity deferred on this path: BaresipNativePort.Result.Ok carries
        // no route class, and Event.AudioDevicesChanged has no route payload.
        // currentRoute() would be a second query, not the applied-route event,
        // so nothing is published here rather than fabricating a confirmation.
        // A native per-call playback/capture route event is needed to close it.
        reportPortResult(port.setAudioRoute(route), "setAudioRoute")
    }

    override fun availableRoutes(): Set<AudioRoute> {
        if (closed) {
            listener.onSipLog("evensteven: availableRoutes refused: engine closed")
            return emptySet()
        }
        return port.availableRoutes()
    }

    override fun currentRoute(key: String?): AudioRoute? =
        if (key == null || key in calls) port.currentRoute(key) else null

    // ------------------------------------------------------ native mapping

    private fun onNativeEvent(event: BaresipNativePort.Event) {
        logOffThreadEvent(event)
        if (closed) return
        when (event) {
            is BaresipNativePort.Event.Registration -> {
                if (accounts[event.accountId]?.attemptId != event.attemptId) return
                listener.onRegistrationChanged(
                    AccountStatus(event.accountId, event.state, event.detail),
                )
            }
            is BaresipNativePort.Event.IncomingCall -> {
                if (event.callId in calls) return
                // #45 F3a: a post-end incoming for an ended native id is
                // suppressed, not resurrected. makeCall rebind clears it.
                if (event.callId in endedNativeIds) {
                    listener.onSipLog("evensteven: incoming for ended call suppressed")
                    return
                }
                val account = accounts[event.accountId]?.account
                if (account == null) {
                    port.hangup(event.callId)
                    return
                }
                calls[event.callId] = CallEntry(
                    event.callId, event.accountId, incoming = true,
                    pinnedRequiredEncryption = account.requiredEncryption,
                )
                // Native event carries name and number separately; name == number is the folded username.
                listener.onIncomingCall(
                    event.callId, event.accountId, event.number, event.name, event.hasVideoOffer,
                    hasDisplayName = event.name.isNotBlank() && event.name != event.number,
                )
            }
            is BaresipNativePort.Event.CallRinging -> {
                if (event.callId in calls) {
                    listener.onCallRinging(event.callId, event.earlyMedia)
                } else {
                    listener.onSipLog("evensteven: late ringing for ended call suppressed")
                }
            }
            is BaresipNativePort.Event.CallConnected -> {
                val call = calls[event.callId]
                if (call != null && !call.terminating) {
                    call.awaitingAnswer = false
                    // Hold the connect until a mandatory call has negotiated its
                    // pinned mode; a matching Encryption event then connects it.
                    if (call.requiredEncryptionAtBinding != null && !call.encryptionConfirmed) {
                        call.pendingConnected = true
                        call.pendingConnectedCodec = event.codecName
                    } else {
                        listener.onCallConnected(event.callId, event.codecName)
                    }
                } else {
                    listener.onSipLog("evensteven: late connect for ended call suppressed")
                }
            }
            is BaresipNativePort.Event.CallEnded -> {
                // Terminate exactly once: a duplicate/late end for an already
                // terminated (or never-known) call is suppressed.
                if (calls.remove(event.callId) != null) {
                    markEnded(event.callId)
                    listener.onCallEnded(event.callId, event.reason)
                } else {
                    listener.onSipLog("evensteven: duplicate/late end for call suppressed")
                }
            }
            is BaresipNativePort.Event.RemoteHold -> {
                val entry = calls[event.callId]
                if (entry != null) {
                    entry.held = event.onHold
                    listener.onRemoteHoldChanged(event.callId, event.onHold)
                } else {
                    listener.onSipLog("evensteven: late remote-hold for ended call suppressed")
                }
            }
            is BaresipNativePort.Event.Encryption -> handleEncryption(event)
            is BaresipNativePort.Event.VideoState -> {
                // Suppressed silently for unknown/ended calls: video-state
                // chatter must not resurrect UI, and must not pollute the
                // SIP log stream other tests/consumers observe verbatim.
                if (event.callId in calls) {
                    listener.onCallVideoStateChanged(
                        event.callId, event.localVideoEnabled, event.remoteVideoEnabled,
                        event.incomingVideoOffer, event.canSwitchCamera,
                    )
                }
            }
            BaresipNativePort.Event.AudioDevicesChanged -> listener.onAudioDevicesChanged()
            is BaresipNativePort.Event.SipLog ->
                listener.onSipLog("evensteven: native diagnostic suppressed")
            is BaresipNativePort.Event.MessageReceived -> {
                if (event.accountId !in accounts) {
                    listener.onSipLog("evensteven: message for unknown account suppressed")
                } else {
                    if (event.messageId.isNotBlank()) {
                        messageAccounts[event.messageId] = event.accountId
                    }
                    listener.onSipMessageReceived(
                        event.accountId, event.fromAddress, event.fromName, event.body, event.messageId,
                    )
                }
            }
            is BaresipNativePort.Event.MessageState -> {
                if (event.messageId !in messageAccounts) {
                    listener.onSipLog("evensteven: message state for unknown message suppressed")
                } else {
                    listener.onSipMessageStateChanged(
                        event.messageId, event.status, event.errorDetail,
                    )
                }
            }
        }
    }

    /** Check every negotiation against the mode required when the call started. */
    private fun handleEncryption(event: BaresipNativePort.Event.Encryption) {
        val entry = calls[event.callId]
        if (entry == null) {
            // Late encryption callback for an already-terminated call: the
            // mandatory-encryption hangup must not fire twice, and no
            // encryption-change may be forwarded for a dead call.
            listener.onSipLog("evensteven: late encryption for ended call suppressed")
            return
        }
        val required = entry.requiredEncryptionAtBinding
        val encName = event.encryption.name
        val reqName = required?.name ?: SipMediaEncryption.NONE.name
        if (EncryptionGuard.decide(required, event.encryption) == EncryptionGuard.Decision.Terminate) {
            val reason = if (event.encryption == SipMediaEncryption.NONE) {
                "unencrypted media rejected"
            } else {
                "unexpected media encryption"
            }
            listener.onSipLog("evensteven: call " + reason + "; terminating (no fallback) enc=" + encName + " required=" + reqName)
            // Remove BEFORE the port hangup: the native side may re-enter
            // synchronously with CallEnded, which must then be recognised as
            // the duplicate it is (exactly one onCallEnded overall). The
            // synthetic end below is emitted only if the call is still ours
            // to end — i.e. remove() returned the entry. Removal also discards
            // any deferred connect: the listener never sees this call connected.
            val removed = calls.remove(event.callId)
            if (removed != null) markEnded(event.callId)
            port.hangup(event.callId)
            if (removed != null) {
                listener.onCallEnded(event.callId, reason)
            }
            return
        }
        entry.encryptionConfirmed = true
        listener.onSipLog("evensteven: encryption enc=" + encName + " required=" + reqName)
        if (entry.pendingConnected) {
            entry.pendingConnected = false
            // The log above may re-enter and end the call; only connect the
            // entry still current for this key.
            if (calls[event.callId] === entry) {
                listener.onCallConnected(event.callId, entry.pendingConnectedCodec)
            }
        }
        listener.onCallEncryptionChanged(
            event.callId, event.encryption, event.verified, event.sasToken,
        )
    }

    private fun knownCall(key: String): Boolean {
        if (key in calls) return true
        listener.onSipLog("evensteven: unknown call")
        return false
    }

    private fun reportPortResult(result: BaresipNativePort.Result, operation: String) {
        when (result) {
            is BaresipNativePort.Result.Ok -> Unit
            is BaresipNativePort.Result.Unsupported ->
                listener.onSipLog("evensteven: $operation unsupported: ${result.feature}")
            is BaresipNativePort.Result.Error ->
                listener.onSipLog("evensteven: $operation failed: ${result.code}")
        }
    }

    private fun ensureInitialized(): String? {
        if (initialized) return null
        initFailure?.let { return it }
        val failure = when (val result = port.initialize(BaresipNativePort.Config())) {
            is BaresipNativePort.Result.Ok -> null
            is BaresipNativePort.Result.Unsupported -> "initialize unsupported: ${result.feature}"
            is BaresipNativePort.Result.Error -> "initialize failed: ${result.code}"
        }
        if (failure == null) initialized = true else initFailure = failure
        return failure
    }

    private fun SipAccount.toNative(spec: SignalingRoute.Spec) = BaresipNativePort.Account(
        id = id,
        uri = sipUri,
        authUser = effectiveAuthUser,
        password = password,
        transport = spec.transport,
        mediaEncryption = mediaEncryption,
        mediaEncryptionMandatory = mediaEncryptionMandatory,
        outboundProxy = outboundProxy.trim().ifBlank { null },
        registerExpirySec = registerExpirySec,
        keepAliveIntervalSec = keepAliveIntervalSec,
        port = port,
        routeHostBare = spec.routeHostBare,
        routePort = spec.routePort,
        tlsServerName = spec.tlsServerName,
        requiresRelay = spec.requiresRelay,
        // Filled from the descriptor spec; unreachable for proxy accounts
        // today because validateAccount refuses them before the port. The
        // proxy password is not carried into the port contract (issue #52).
        signalingProxyType = spec.proxy?.type ?: SignalingProxyType.NONE,
        signalingProxyHost = spec.proxy?.hostBare ?: "",
        signalingProxyPort = spec.proxy?.port,
        signalingProxyUsername = spec.proxy?.username ?: "",
        signalingProxyAuthRequired = spec.proxy?.authRequired ?: false,
        // Staged/unconsumed beyond validation (issue #53): RELAY_ONLY is
        // refused in validateAccount while turnRelay is false, so this
        // carries OFF/RELAY_PREFERRED at the port boundary today.
        mediaRelayPolicy = mediaRelayPolicy,
    )

    private fun BaresipNativePort.CallStats.toSnapshot() = SipCallStatsSnapshot(
        remotePeer = remotePeer,
        sipCallId = sipCallId,
        audioCodec = audioCodec,
        audioSampleRateHz = audioSampleRateHz,
        videoCodec = videoCodec,
        encryption = encryption,
        downloadKbps = downloadKbps,
        uploadKbps = uploadKbps,
        packetsRecv = packetsRecv,
        packetsSent = packetsSent,
        bytesRecv = bytesRecv,
        bytesSent = bytesSent,
        lossRateRxPercent = lossRateRxPercent,
        lossRateTxPercent = lossRateTxPercent,
        discardedPackets = discardedPackets,
        jitterMs = jitterMs,
        roundTripMs = roundTripMs,
        iceState = iceState,
    )
}
