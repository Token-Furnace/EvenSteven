package org.evensteven.phone.push

import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/**
 * Pure push transport session: the state machine behind `PushNotificationManager`.
 *
 * It owns the runtime state, the direct-ntfy client lifetime and the wake path,
 * and reaches the outside world only through the injected contracts
 * ([PushSettingsProvider], [PushWakeCallbacks], [PushUnifiedPushOps],
 * [PushClientFactory], [PushScheduler], [PushWakeLock], [PushClock],
 * [WebPushKeyProvider]), so it runs unchanged on a plain JVM with fakes
 * (see `PushSessionTest`). The Android module only supplies the real
 * implementations of those contracts.
 *
 * Behaviour is the historical `PushNotificationManager` behaviour, step for
 * step: disabled stops the client and publishes an inactive state; a mode
 * switch stops the other transport; an identical SSE signature keeps the
 * existing client; a changed server/topic/token stops then starts; network
 * return reconnects only direct mode while disconnected; teardown clears the
 * client and deactivates the state; endpoint/token mismatches are ignored;
 * Web Push decryption failure and `{"type":"cancel"}` suppress the wake while
 * a plain message wakes SIP.
 */
class PushSession(
    private val settings: PushSettingsProvider,
    private val wakeCallbacks: PushWakeCallbacks,
    private val unifiedPush: PushUnifiedPushOps,
    private val clientFactory: PushClientFactory,
    private val scheduler: PushScheduler,
    private val wakeLock: PushWakeLock,
    private val clock: PushClock,
    private val webPushKeys: WebPushKeyProvider,
    private val elapsed: PushMonotonicClock,
    private val decrypt: (ByteArray, WebPushCrypto.Keys) -> ByteArray? = WebPushCrypto::decrypt,
    private val onStateChanged: (PushRuntimeState) -> Unit = {},
) : PushProviderHost {

    private var currentState = PushRuntimeState()
    private var directClient: PushClient? = null
    private var activeSseSignature: String = ""
    // Distributor switch bookkeeping (fault F1 fix + PR #906 repair): previous
    // distributors retire only after a FRESH inbound proof through the CURRENT
    // target distributor bound to the armed epoch; state is persisted so a
    // recreated session completes the switch.
    private val pendingRetireDistributors = mutableListOf<String>()
    private var switchTarget: String? = null
    private var switchEpoch = 0
    private var switchArmEpoch = -1
    private var switchEndpointReceived = false
    // Fault H1 proof-attribution bookkeeping: how the armed proof window was
    // established through the current distributor itself.
    private var switchRestored = false
    private var switchReDelivered = false
    private var switchLateReArmed = false
    // Residual (c): the endpoint last landed through a legacy adopt-once token
    // echo; a later adopted-legacy echo moving the live endpoint away from it
    // is an old distributor's stale echo (stale-endpoint-overwrite guard).
    private var adoptedLegacyEndpoint: String? = null
    // Leaving-UnifiedPush bookkeeping (fault F3 fix): unregister the current
    // distributor once per leave-cycle; reset when entering UnifiedPush again.
    private var upLeaveUnregistered = false
    private var lastPushMode: PushMode? = null
    // Invalidates pending wake-retry chains: a newer wake or stop() wins.
    // Atomic: handleIncomingPushWake runs on the direct-ntfy SSE worker
    // thread while stop()/scheduling run on main (ccpump defect 2 on #667).
    private val wakeRetryGeneration = AtomicInteger(0)

    init {
        // PR #906 repair R-D: a recreated session (process death) restores a
        // pending distributor switch from the persisted settings store.
        settings.loadSwitchPending()?.let { state ->
            // Fault H4 fix: restore only a same-device pending switch, bound to
            // this device's distributor token. A backup/restore bringing stale
            // switch bookkeeping from another device (or an old-format state
            // without the binding) is foreign junk: clear it so no unrelated
            // inbound message can resurrect the retire.
            val binding = switchDeviceBinding()
            if (state.deviceToken.isBlank() || state.deviceToken != binding) {
                clearSwitchPending()
                switchEndpointReceived = false
                switchTarget = null
                settings.saveSwitchPending(null)
                return@let
            }
            pendingRetireDistributors.clear()
            pendingRetireDistributors.addAll(state.distributors)
            switchTarget = state.target.ifBlank { null }
            switchEpoch = state.epoch
            switchArmEpoch = state.armEpoch
            switchEndpointReceived = state.endpointReceived
            switchRestored = true
        }
    }

    /** Latest published runtime state. */
    override val state: PushRuntimeState get() = currentState

    private fun publish(state: PushRuntimeState) {
        currentState = state
        onStateChanged(state)
    }

    override fun startOrUpdate() {
        val nowUp = settings.pushEnabled && settings.pushMode == PushMode.UNIFIED_PUSH
        val wasUp = lastPushMode == PushMode.UNIFIED_PUSH
        lastPushMode = settings.pushMode
        if (!settings.pushEnabled) {
            // Fault F3 fix: push disabled while leaving UnifiedPush unregisters
            // the current distributor once per leave-cycle. Spec DBUS_0.3.0
            // Distributor2.Unregister: "The connector MUST call this method to
            // unregister for push messages."
            if (wasUp && !upLeaveUnregistered) unregisterCurrentDistributorOnce()
            // PR #906 repair R-D caveat 4: push disabled aborts any pending
            // switch even in a fresh session (no resurrection on re-enable).
            clearSwitchPending()
            switchEndpointReceived = false
            switchTarget = null
            settings.saveSwitchPending(null)
            stopDirectClient()
            publish(
                PushRuntimeState(
                    active = false,
                    connected = false,
                    endpointUrl = "",
                    statusDetail = "",
                )
            )
            return
        }
        if (wasUp && settings.pushMode != PushMode.UNIFIED_PUSH && !upLeaveUnregistered) {
            // Fault F3 fix: leaving UnifiedPush mode unregisters the current
            // distributor once; the new transport starts below.
            unregisterCurrentDistributorOnce()
        }
        if (nowUp) upLeaveUnregistered = false
        when (settings.pushMode) {
            PushMode.UNIFIED_PUSH -> startUnifiedPush()
            PushMode.DIRECT_NTFY -> startDirectNtfy()
        }
    }

    private fun unregisterCurrentDistributorOnce() {
        upLeaveUnregistered = true
        clearSwitchPending()
        switchEndpointReceived = false
        switchTarget = null
        settings.saveSwitchPending(null)
        val distributor = settings.pushDistributorPackage
        if (distributor.isBlank()) return
        val token = settings.getOrCreateToken(distributor)
        unifiedPush.unregister(distributor, token)
        settings.setPushUnifiedEndpoint(distributor, "")
        settings.removePushToken(distributor)
        settings.setPushDistributorPackage("")
        wakeCallbacks.log("UnifiedPush: unregistered $distributor on leaving UnifiedPush")
    }

    private fun startUnifiedPush() {
        stopDirectClient()
        val configuredDistributor = settings.pushDistributorPackage
        val distributor = configuredDistributor.ifBlank {
            unifiedPush.discoverDistributorPackage()
        }
        if (distributor.isBlank()) {
            publish(
                PushRuntimeState(
                    active = true,
                    connected = false,
                    endpointUrl = settings.pushUnifiedEndpoint,
                    statusDetail = PushStatusText.NO_DISTRIBUTOR,
                )
            )
            return
        }
        if (distributor != configuredDistributor) {
            settings.setPushDistributorPackage(distributor)
        }
        val token = settings.getOrCreateToken()
        val existingEndpoint = settings.pushUnifiedEndpoint
        publish(
            PushRuntimeState(
                active = true,
                connected = existingEndpoint.isNotBlank(),
                endpointUrl = existingEndpoint,
                statusDetail = if (existingEndpoint.isNotBlank()) {
                    "Ready ($distributor)"
                } else {
                    "Registering with $distributor…"
                },
                lastWakeAtMs = currentState.lastWakeAtMs,
            )
        )
        unifiedPush.register(distributor, token)
        // Fault F1 fix: the new registration goes out first; the pending previous
        // distributor (beginDistributorSwitch) is retired only after endpoint +
        // proof, never up front.
    }

    private fun startDirectNtfy() {
        val topic = settings.pushNtfyTopic.ifBlank {
            PushConfigHelper.generateRandomTopic().also { settings.setPushNtfyTopic(it) }
        }
        val endpoint = PushConfigHelper.buildDirectNtfyEndpoint(settings.pushNtfyServerUrl, topic)
        val sseUrl = PushConfigHelper.buildDirectNtfySseUrl(settings.pushNtfyServerUrl, topic)
        if (endpoint.isEmpty() || sseUrl.isEmpty()) {
            stopDirectClient()
            publish(
                PushRuntimeState(
                    active = true,
                    connected = false,
                    endpointUrl = "",
                    statusDetail = PushStatusText.INVALID_NTFY_SERVER,
                )
            )
            return
        }
        val authToken = settings.getNtfyAuthToken()
        val signature = "$sseUrl|${authToken.hashCode()}"
        if (directClient != null && activeSseSignature == signature) {
            return
        }
        stopDirectClient()
        activeSseSignature = signature
        publish(
            PushRuntimeState(
                active = true,
                connected = false,
                endpointUrl = endpoint,
                statusDetail = "Connecting…",
                lastWakeAtMs = currentState.lastWakeAtMs,
            )
        )
        directClient = clientFactory.create(
            sseUrl = sseUrl,
            authToken = authToken,
            onStateChanged = { connected, detail ->
                scheduler.post {
                    if (!settings.pushEnabled || settings.pushMode != PushMode.DIRECT_NTFY) {
                        return@post
                    }
                    publish(
                        currentState.copy(
                            active = true,
                            connected = connected,
                            endpointUrl = endpoint,
                            statusDetail = detail,
                        )
                    )
                }
            },
            onWake = { handleIncomingPushWake() },
            logSink = { line -> scheduler.post { wakeCallbacks.log(line) } },
        ).also { it.start() }
    }

    fun reregisterUnifiedPush() {
        if (!settings.pushEnabled || settings.pushMode != PushMode.UNIFIED_PUSH) return
        val distributor = settings.pushDistributorPackage.ifBlank {
            unifiedPush.discoverDistributorPackage()
        }
        if (distributor.isBlank()) {
            startOrUpdate()
            return
        }
        val token = settings.getOrCreateToken()
        unifiedPush.register(distributor, token)
        wakeCallbacks.log("UnifiedPush: requested registration")
    }

    fun unregisterUnifiedPushIfNeeded(previousDistributor: String) {
        // Fault F1 fix: retiring the previous distributor up front is the fault;
        // this now begins the switch (retire only after new endpoint + proof).
        beginDistributorSwitch(previousDistributor)
    }

    /**
     * Begin a distributor switch away from [previousDistributor]. The old
     * distributor retires only after a FRESH inbound proof through the CURRENT
     * target distributor bound to the armed epoch; rapid switches queue every
     * superseded previous distributor and start a new proof epoch so stale
     * proofs (PR #906 R-B) never retire. A blank previous distributor clears
     * pending switches without retiring anything (PR #906 R-A: preserve the
     * old route until a fresh inbound proof completes the switch).
     */
    fun beginDistributorSwitch(previousDistributor: String) {
        switchEpoch++
        if (previousDistributor.isBlank()) {
            clearSwitchPending()
            switchEndpointReceived = false
            switchTarget = null
            settings.saveSwitchPending(null)
            return
        }
        if (!pendingRetireDistributors.contains(previousDistributor)) {
            pendingRetireDistributors.add(previousDistributor)
        }
        persistSwitchPending()
        // Fault H3 fix: a late begin (the new distributor's endpoint callback
        // already ran before the begin) must re-arm the switch on the current
        // distributor's live endpoint so the begun switch still completes on a
        // fresh inbound proof through it. Never clobbers an already-armed
        // switch bound to the current distributor (stale-epoch proofs stay dead).
        val current = settings.pushDistributorPackage
        if (
            previousDistributor.isNotBlank() &&
            previousDistributor != current &&
            current.isNotBlank() &&
            !switchEndpointReceived &&
            switchTarget != current &&
            pendingRetireDistributors.any { it != current }
        ) {
            val live = settings.pushUnifiedEndpoint.takeIf { it.isNotBlank() }
                ?: settings.getPushUnifiedEndpoint(current).takeIf { it.isNotBlank() }
            if (live != null) {
                switchEndpointReceived = true
                switchTarget = current
                switchArmEpoch = switchEpoch
                switchLateReArmed = true
                persistSwitchPending()
            }
        }
    }

    private fun persistSwitchPending() {
        settings.saveSwitchPending(
            PushSettingsProvider.SwitchPendingState(
                distributors = pendingRetireDistributors.toList(),
                target = switchTarget.orEmpty(),
                epoch = switchEpoch,
                endpointReceived = switchEndpointReceived,
                armEpoch = switchArmEpoch,
                deviceToken = switchDeviceBinding(),
            )
        )
    }

    /** The device-bound token the pending switch was armed for (fault H4). */
    private fun switchDeviceBinding(): String {
        val current = settings.pushDistributorPackage
        return if (current.isNotBlank()) settings.getOrCreateToken(current) else settings.getOrCreateToken()
    }

    private fun clearSwitchPending() {
        pendingRetireDistributors.clear()
        switchTarget = null
        switchRestored = false
        switchReDelivered = false
        switchLateReArmed = false
    }



    override fun stop() {
        // A stop invalidates pending wake-retry chains: never restart SIP for them.
        wakeRetryGeneration.incrementAndGet()
        stopDirectClient()
        publish(currentState.copy(active = false, connected = false))
        // PR #906 repair R-D: stop clears any pending switch so it never
        // resurrects after restart.
        clearSwitchPending()
        switchEndpointReceived = false
        switchTarget = null
        settings.saveSwitchPending(null)
    }

    /**
     * Terminal in-service startForeground failure reported by
     * SipForegroundService after its own retries are exhausted.
     *
     * The dispatch itself had succeeded, so no push retry chain exists; only
     * the recorded outcome still claimed success. This does not schedule a
     * retry - the service owns that ladder.
     */
    fun onSipForegroundStartFailed() {
        // Terminal failure supersedes any in-flight push retry chain.
        wakeRetryGeneration.incrementAndGet()
        publish(PushWakeRetry.terminalFailureState(currentState))
        wakeCallbacks.log("Push wake: SIP foreground service failed to start")
    }

    fun onNetworkAvailable() {
        if (!settings.pushEnabled || settings.pushMode != PushMode.DIRECT_NTFY) return
        if (directClient != null && !currentState.connected) {
            directClient?.reconnectNow()
        } else if (directClient == null) {
            startOrUpdate()
        }
    }

    fun onUnifiedPushNewEndpoint(token: String, endpoint: String) {
        // PR #906 repair R-C: capture target/token at callback entry; revalidate
        // before any write so a stale queued callback cannot land under a
        // distributor that changed by execution time.
        val capturedDistributor = settings.pushDistributorPackage
        val expectedToken = settings.getOrCreateToken(capturedDistributor)
        if (token.isBlank() || token != expectedToken) return
        if (settings.pushDistributorPackage != capturedDistributor) return
        // Fault H5 fix: a legacy adopt-once token collision makes an old
        // distributor's stale NEW_ENDPOINT echo indistinguishable by token
        // alone; when it would move the live endpoint elsewhere ignore it (the
        // current distributor re-registers and re-delivers). Residual (c): the
        // guard must hold OUTSIDE a matched-armed switch too - an unarmed stale
        // echo must never clobber the live endpoint (stale-endpoint-overwrite).
        // The current distributor's own first registration echo must still land
        // (adoptedLegacyEndpoint == null), and re-deliveries equal to its last
        // landed echo stay allowed; anything else moving the live endpoint away
        // is a stale echo until the token is re-minted distinct.
        val adoptedLegacyEcho =
            capturedDistributor.isNotBlank() &&
                settings.tokenAdoptedFromLegacy(capturedDistributor, token)
        if (
            adoptedLegacyEcho &&
            settings.pushUnifiedEndpoint.isNotBlank() &&
            endpoint != settings.pushUnifiedEndpoint &&
            adoptedLegacyEndpoint != null &&
            endpoint != adoptedLegacyEndpoint
        ) return
        if (adoptedLegacyEcho && endpoint.isNotBlank()) adoptedLegacyEndpoint = endpoint
        val changed = settings.pushUnifiedEndpoint != endpoint
        settings.setPushUnifiedEndpoint(endpoint)
        // Fault F2 fix: store the endpoint under the current distributor's entry;
        // a stale callback from another distributor (different token) never
        // reaches here (token filter), and per-distributor entries keep old
        // distributors' addresses separate.
        val currentDistributor = capturedDistributor
        if (currentDistributor.isNotBlank()) {
            settings.setPushUnifiedEndpoint(currentDistributor, endpoint)
        }
        val superseded = pendingRetireDistributors.any { it != currentDistributor }
        if (superseded && endpoint.isNotBlank()) {
            val wasArmed = switchEndpointReceived
            switchEndpointReceived = true
            switchTarget = currentDistributor
            switchArmEpoch = switchEpoch
            if (wasArmed) switchReDelivered = true
            persistSwitchPending()
        }
        scheduler.post {
            // PR #906 repair R-C: the queued publish was captured at callback
            // entry; if the distributor changed by execution time it is stale.
            if (settings.pushDistributorPackage != currentDistributor) return@post
            // Fault H6 fix: revalidate the captured token too - a distributor
            // re-mint between callback entry and this queued publish supersedes
            // the callback's token, so its publish is stale and must be dropped.
            val tokenNow = settings.getOrCreateToken(currentDistributor)
            if (token.isBlank() || token != tokenNow) return@post
            publish(
                currentState.copy(
                    active = settings.pushEnabled,
                    connected = true,
                    endpointUrl = endpoint,
                    statusDetail = "Ready",
                )
            )
            wakeCallbacks.log("UnifiedPush endpoint registered")
            if (changed) wakeCallbacks.onEndpointChanged(endpoint)
        }
    }

    fun onUnifiedPushRegistrationFailed(token: String) {
        val expectedToken = settings.getOrCreateToken(settings.pushDistributorPackage)
        if (token.isBlank() || token != expectedToken) return
        val currentDistributor = settings.pushDistributorPackage
        if (
            currentDistributor.isNotBlank() &&
            settings.tokenAdoptedFromLegacy(currentDistributor, token)
        ) return
        scheduler.post {
            publish(
                currentState.copy(
                    active = settings.pushEnabled,
                    connected = false,
                    statusDetail = "Registration failed",
                )
            )
            wakeCallbacks.log("UnifiedPush registration failed")
        }
        // Fault F1 fix: the new registration failed - abort the switch, the old
        // distributor was never unregistered, its route stays.
        if (pendingRetireDistributors.isNotEmpty()) {
            pendingRetireDistributors.clear()
            switchEndpointReceived = false
            switchTarget = null
            switchRestored = false
            switchReDelivered = false
            switchLateReArmed = false
            settings.saveSwitchPending(null)
            wakeCallbacks.log("UnifiedPush: distributor switch aborted, previous route kept")
        }
    }

    fun onUnifiedPushUnregistered(token: String) {
        // Fault F2 fix: only the distributor whose token matches is unregistered;
        // a stale callback from another distributor (different token) is ignored.
        val expectedToken = settings.getOrCreateToken(settings.pushDistributorPackage)
        if (token.isBlank() || token != expectedToken) return
        // Fault H5 fix: a legacy adopt-once token collision - the token was
        // adopted from the pre-migration single token that old registrations
        // share - makes an old distributor's stale echo indistinguishable by
        // token alone; ignore it (the current distributor re-registers).
        val current = settings.pushDistributorPackage
        if (current.isNotBlank() && settings.tokenAdoptedFromLegacy(current, token)) return
        val distributor = settings.pushDistributorPackage
        settings.setPushUnifiedEndpoint("")
        if (distributor.isNotBlank()) settings.setPushUnifiedEndpoint(distributor, "")
        scheduler.post {
            publish(
                currentState.copy(
                    connected = false,
                    endpointUrl = "",
                    statusDetail = "Unregistered",
                )
            )
            wakeCallbacks.log("UnifiedPush unregistered")
            wakeCallbacks.onEndpointChanged("")
        }
        // Fault H2 fix: the current distributor unregistered mid-switch - its
        // endpoint is revoked, so the armed switch can never prove through it.
        // Abort the pending switch exactly like RegistrationFailed: the old
        // distributor was never unregistered, its route stays.
        if (pendingRetireDistributors.isNotEmpty()) {
            pendingRetireDistributors.clear()
            switchEndpointReceived = false
            switchTarget = null
            switchRestored = false
            switchReDelivered = false
            switchLateReArmed = false
            settings.saveSwitchPending(null)
            wakeCallbacks.log("UnifiedPush: distributor switch aborted, previous route kept")
        }
    }

    /**
     * A UnifiedPush message. With encrypted Web Push on, it must decrypt with
     * this device's keys (anything else is dropped), and a JSON payload with
     * `"type":"cancel"` ends a wake-up instead of starting one; otherwise the
     * message itself is the wake-up. The fixed [MESSAGE_WAKE] word wakes
     * without decryption: it only makes the app ask its own server.
     */
    fun handleUnifiedPushMessage(bytes: ByteArray, token: String? = null) {
        // "Look for new messages": a fixed word without content. It only makes the app ask its own server, so it
        // needs no encryption; whoever knows the push address could cause that check and nothing else.
        if (!settings.pushWebPushEncrypted || bytes.contentEquals(MESSAGE_WAKE)) {
            handleIncomingPushWake()
            // PR #906 repair R-A: fresh inbound message through the distributor
            // completes the armed switch proof (bound target + epoch).
            completeSwitchProof(token)
            return
        }
        val plain = decrypt(bytes, webPushKeys.getOrCreateKeys())
        if (plain == null) {
            scheduler.post {
                wakeCallbacks.log("UnifiedPush: message not encrypted for this device, ignored")
            }
            return
        }
        val payload = runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull()
        if (payload?.optString("type") == "cancel") {
            scheduler.post { wakeCallbacks.log("UnifiedPush: wake-up cancelled") }
            return
        }
        handleIncomingPushWake()
        completeSwitchProof(token)
    }

    fun handleIncomingPushWake() {
        wakeLock.acquireBriefWakeLock()
        // Start as early as possible inside the distributor's raise window:
        // startForegroundService is safe off the scheduler thread, and the
        // scheduler round-trip below may spend the ~5 s window.
        val startedAtMs = elapsed.nowMs()
        val started = wakeCallbacks.startSipService()
        val generation = wakeRetryGeneration.incrementAndGet()
        scheduler.post {
            val now = clock.nowMs()
            publish(PushWakeRetry.wakeState(currentState, now, started))
            wakeCallbacks.log("Push wake received — waking SIP")
            if (!started) {
                val bindAgeMs = PushBindState.lastBindAgeMs(elapsed.nowMs())
                val bindAge = if (bindAgeMs == null) "never bound" else "bind age $bindAgeMs ms"
                wakeCallbacks.log("Push wake: SIP FGS start denied (distributor $bindAge)")
            }
            wakeCallbacks.onWakeSip()
            if (!started) {
                scheduleWakeRetry(attempt = 0, startedAtMs = startedAtMs, generation = generation)
            }
        }
        // PR #906 repair R-A: a generic wake (TEST button, direct-ntfy SSE,
        // provider fallthrough) NEVER completes a distributor switch proof; only
        // a fresh inbound message through the CURRENT target distributor does.
    }

    private fun retireSupersededNow() {
        val superseded = pendingRetireDistributors.toList()
        pendingRetireDistributors.clear()
        settings.saveSwitchPending(null)
        switchRestored = false
        switchReDelivered = false
        switchLateReArmed = false
        for (prev in superseded) retireDistributorNow(prev)
    }

    /**
     * Complete the armed switch proof: FRESH inbound proof through the CURRENT
     * target distributor, bound to the epoch the switch was armed for (PR #906
     * R-A/R-B), attributed to the current distributor's broadcast token (fault
     * H1). Local timers, generic wakes and stale epochs never retire.
     */
    private fun completeSwitchProof(messageToken: String? = null) {
        if (!switchEndpointReceived) return
        if (switchTarget == null || switchTarget != settings.pushDistributorPackage) return
        if (switchEpoch != switchArmEpoch) return
        if (!proofRouteTrusted(messageToken)) return
        switchEndpointReceived = false
        switchTarget = null
        retireSupersededNow()
    }

    /**
     * Fault H1 fix: the proof must be attributed to the CURRENT distributor.
     * [messageToken] is the distributor broadcast's token when the receiver
     * could attribute the message: it must equal the current distributor's
     * token, so a message delivered through the old distributor's still-live
     * route (its own token) never completes the switch and never retires the
     * old distributor by its own message. An unattributed message (null/blank)
     * proofs only when the proof window was freshly established through the
     * current distributor itself - re-delivered endpoint, late-begin re-arm,
     * same-device crash-resume restore, encrypted Web Push - or when a pending
     * old distributor still owns a live per-distributor endpoint entry.
     */
    private fun proofRouteTrusted(messageToken: String?): Boolean {
        if (messageToken != null && messageToken.isNotBlank()) {
            val current = settings.pushDistributorPackage
            if (current.isBlank()) return false
            val expected = settings.getOrCreateToken(current)
            if (messageToken != expected) return false
            // Residual (b): legacy adopt-once token collision - the token was
            // adopted from the pre-migration single token that old registrations
            // share, so an old distributor's stale MESSAGE carrying it is
            // indistinguishable from the current distributor's own delivery.
            // Never let a colliding legacy token complete the proof: the old
            // route is kept, and distinctness (re-mint/re-register) restores
            // valid current proof through the recovery paths.
            if (settings.tokenAdoptedFromLegacy(current, messageToken)) return false
            return true
        }
        if (settings.pushWebPushEncrypted) return true
        if (switchRestored) return true
        if (switchReDelivered) return true
        if (switchLateReArmed) return true
        // Residual (a): a missing/blank-token wake is ambiguous evidence - the
        // sender is unknowable (it may have ridden the old distributor's still-
        // live route). Retain the old route: only the trusted windows above
        // (freshly established through the current distributor itself) proof an
        // unattributed wake; a live old-distributor endpoint entry alone never
        // retires the old route prematurely.
        return false
    }

    private fun retireDistributorNow(prev: String) {
        if (prev.isBlank() || prev == settings.pushDistributorPackage) return
        val token = settings.getOrCreateToken(prev)
        unifiedPush.unregister(prev, token)
        settings.setPushUnifiedEndpoint(prev, "")
        settings.removePushToken(prev)
        wakeCallbacks.log("UnifiedPush: retired previous distributor $prev")
        // Spec AND_3.1.0 UNREGISTER: "After sending this action, the end user
        // application MUST remove the connection token from the valid tokens
        // even if the unregistration is not acknowledged by the distributor
        // with org.unifiedpush.android.connector.UNREGISTERED." The entry and
        // token are cleared here; the distributor's UNREGISTERED echo carries
        // the old token and is ignored by the current-distributor token filter.
    }

    // PR #906 repair R-A/D1: a provider wake (incl. the synthetic TEST-wake
    // route through UnifiedPushProvider.testWake) NEVER completes the switch
    // proof; only a fresh inbound connector message does (handleUnifiedPushMessage).
    /** [PushProviderHost]: a provider wake is the historical bare wake. */
    override fun deliverWake() = handleIncomingPushWake()

    /** [PushProviderHost]: a provider payload keeps the decrypt/cancel rules. */
    override fun deliverMessage(payload: ByteArray) = handleUnifiedPushMessage(payload)

    private fun scheduleWakeRetry(attempt: Int, startedAtMs: Long, generation: Int) {
        // A newer wake or stop() invalidates this chain: never restart SIP for it.
        if (generation != wakeRetryGeneration.get()) return
        val delayMs = PushWakeRetry.nextDelayMs(attempt, effectiveElapsedMs(startedAtMs))
        if (delayMs == null) {
            wakeCallbacks.log("Push wake: SIP FGS start retry exhausted (attempt $attempt)")
            return
        }
        scheduler.postDelayed({
            if (generation != wakeRetryGeneration.get()) return@postDelayed
            // Re-check at fire time: scheduler jitter must not start a retry
            // after the raise window is spent. Only the window boundary
            // matters here; requiring room for another full delay would skip
            // this attempt even though it is still inside the window.
            if (!PushWakeRetry.retryStartAllowed(effectiveElapsedMs(startedAtMs))) {
                wakeCallbacks.log("Push wake: SIP FGS start retry window spent (attempt $attempt)")
                return@postDelayed
            }
            val ok = wakeCallbacks.startSipService()
            publish(PushWakeRetry.wakeState(currentState, clock.nowMs(), ok))
            if (ok) {
                wakeCallbacks.log("Push wake: SIP FGS start succeeded on retry $attempt")
            } else {
                wakeCallbacks.log("Push wake: SIP FGS start denied on retry $attempt")
                scheduleWakeRetry(attempt + 1, startedAtMs, generation)
            }
        }, delayMs)
    }

    /**
     * Elapsed time for the raise-window budget: the later of wake receipt and
     * the distributor's last still-live bind. A bind older than the window
     * lends no foreground importance, so it is ignored like no bind; with no
     * bind the wake receipt anchors the budget (the distributor may send
     * unbound and another exemption may still apply).
     */
    private fun effectiveElapsedMs(startedAtMs: Long): Long {
        val sinceWake = elapsed.nowMs() - startedAtMs
        return PushWakeRetry.wakeWindowAnchorMs(
            sinceWake, PushBindState.lastBindAgeMs(elapsed.nowMs())
        )
    }

    fun currentRfc8599Endpoint(): String? {
        if (!settings.pushEnabled || !settings.pushRfc8599Enabled) return null
        val endpoint = when (settings.pushMode) {
            PushMode.UNIFIED_PUSH -> settings.pushUnifiedEndpoint
            PushMode.DIRECT_NTFY ->
                PushConfigHelper.buildDirectNtfyEndpoint(settings.pushNtfyServerUrl, settings.pushNtfyTopic)
        }
        return endpoint.takeIf { it.isNotBlank() }
    }

    /** What to paste in the PBX: the endpoint, or with encrypted Web Push the subscription JSON. */
    fun currentShareableEndpoint(): String {
        val endpoint = currentDisplayEndpoint()
        if (endpoint.isBlank() ||
            !settings.pushWebPushEncrypted ||
            settings.pushMode != PushMode.UNIFIED_PUSH
        ) {
            return endpoint
        }
        return WebPushCrypto.subscriptionJson(endpoint, webPushKeys.getOrCreateKeys())
    }

    fun currentDisplayEndpoint(): String = when (settings.pushMode) {
        PushMode.UNIFIED_PUSH -> settings.pushUnifiedEndpoint
        PushMode.DIRECT_NTFY ->
            PushConfigHelper.buildDirectNtfyEndpoint(settings.pushNtfyServerUrl, settings.pushNtfyTopic)
    }

    private fun stopDirectClient() {
        directClient?.stop()
        directClient = null
        activeSseSignature = ""
    }

    companion object {
        /** The fixed word a paired message server pushes to wake the app (#42): no content, no encryption needed. */
        val MESSAGE_WAKE = "evensteven-messages".toByteArray()
    }
}
