package org.evensteven.phone

import org.evensteven.phone.ui.withRefusedVideo
import org.evensteven.phone.ui.MainActivity
import org.evensteven.phone.service.IncomingCallUiVisibility
import org.evensteven.phone.service.CallNotices
import org.evensteven.phone.service.MainScreenVisibility
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.map
import android.widget.Toast
import android.app.Application
import android.os.Build
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.app.Notification
import android.app.NotificationChannel
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import org.evensteven.counterjoin.CounterJoinSplitSeamAdapter
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.MediaRelayGuard
import org.evensteven.phone.sip.SignalingRoute
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.sip.SipEngineFactoryContext
import org.evensteven.phone.sip.SipDiagMarker
import org.evensteven.phone.sip.SipDiagnostics
import org.evensteven.phone.sip.SipEngineFactoryProvider
import org.evensteven.phone.sip.resolve
import org.evensteven.phone.sip.resolveTurn
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.SipTrustStore
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningCoordinator
import org.evensteven.phone.telecom.MessageWaitingIndicator
import org.evensteven.phone.telecom.RealMessageWaitingPlatform
import org.evensteven.phone.telecom.ScreeningRoleSnapshotSource
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.diagnostics.EvenStevenEventStreamGate
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.messaging.LinePorts
import org.evensteven.phone.messaging.ProviderMediaStore
import org.evensteven.phone.messaging.ProviderMessageService
import org.evensteven.phone.messaging.RelayMessagePort
import org.evensteven.phone.messaging.SipTextKept
import org.evensteven.phone.messaging.UnsentTextNotices
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.network.EmbeddedTailscaleManager
import org.evensteven.phone.network.TailscaleMonitor
import org.evensteven.phone.network.TunnelNetworkGate
import org.evensteven.phone.push.AppPushWakeCallbacks
import org.evensteven.phone.push.AndroidPushDistributorProvider
import org.evensteven.phone.push.ManagerPushUiDelegate
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushDistributorProvider
import org.evensteven.phone.push.PushHostRegistry
import org.evensteven.phone.push.PushLifecycle
import org.evensteven.phone.push.PushManagerLifecycle
import org.evensteven.phone.push.PushNotificationHost
import org.evensteven.phone.push.PushNotificationManager
import org.evensteven.phone.push.PushSettingsProvider
import org.evensteven.phone.push.PushUiDelegate
import org.evensteven.phone.push.PushWakeCallbacks
import org.evensteven.phone.push.SettingsPushSettingsProvider
import org.evensteven.phone.push.SipAccountWebPushKeyProvider
import org.evensteven.phone.push.WebPushKeyProvider
import org.evensteven.phone.service.NothingGlyphManager
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.service.SavedCallAudioRemoval
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.UnifiedCallCoordinator
import org.evensteven.phone.telecom.CellularCallManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.ServiceLoader
import org.evensteven.feature.FeatureManager
import org.evensteven.feature.FeatureReadModel
import org.evensteven.feature.MapFeatureStateStore
import org.evensteven.feature.TailnetBridge
import org.evensteven.feature.TailnetBridgeProvider
import org.evensteven.phone.feature.createAppFeatureManager
import org.evensteven.phone.report.CrashReportingOptIn
import org.evensteven.phone.report.ReportDraftStore
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class EvenStevenApp : Application() {

    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var ringSettingsRepository: RingSettingsRepository
        private set
    lateinit var simRepository: SimRepository
        private set
    lateinit var sipAccountRepository: SipAccountRepository
        private set
    lateinit var callLogRepository: UnifiedCallLogRepository
        private set
    /** #1464: per-SIM message-waiting indicator state for the Recents badge. */
    internal lateinit var messageWaitingIndicator: MessageWaitingIndicator
        private set
    /** #1241 D6 cooldown: last switch-triggered refresh timestamp (elapsedRealtime ms). */
    private var lastSwitchRefreshMs = 0L
    /** #1241 D3: kept-leg verdicts run off the main looper (Go blocks up to ~2.6s). */
    private val networkCheckExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "network-kept-leg-check").apply { isDaemon = true }
    }
    lateinit var voipMessageRepository: VoipMessageRepository
        private set
    lateinit var providerMessages: ProviderMessageService
        private set
    lateinit var glyphManager: NothingGlyphManager
        private set
    lateinit var tailscaleMonitor: TailscaleMonitor
        private set
    lateinit var embeddedTailscaleManager: EmbeddedTailscaleManager
        private set
    lateinit var pushNotificationManager: PushNotificationManager
        private set
    lateinit var pushSettingsProvider: PushSettingsProvider
        private set
    lateinit var webPushKeyProvider: WebPushKeyProvider
        private set
    lateinit var pushWakeCallbacks: PushWakeCallbacks
        private set
    lateinit var pushLifecycle: PushLifecycle
        private set
    lateinit var pushDistributorProvider: PushDistributorProvider
        private set
    lateinit var pushUiDelegate: PushUiDelegate
        private set
    lateinit var callCoordinator: UnifiedCallCoordinator
        private set
    lateinit var screeningCoordinator: ScreeningCoordinator
        private set

    /** Screening results of ringing SIM calls, from the screening service to the in-call service. */
    internal val screenedSimCalls = org.evensteven.phone.telecom.ScreenedSimCalls()

    /** The screening settings with what the user chose for each spam list. */
    internal val effectiveScreeningConfig: org.evensteven.phone.screening.ScreeningConfig
        get() = settingsRepository.current.screeningConfig.let { it.copy(actions = spamLists.withListActions(it.actions)) }

    internal val spamLists by lazy { org.evensteven.phone.spamlist.SpamListStore(java.io.File(filesDir, "spam-lists")) }
    lateinit var featureManager: FeatureManager
        private set

    // Switch-on remote-control session + paired-key state is owned by
    // the switch-on LabControl variant's holder (src/remoteControlOn);
    // switch-off builds have neither. See docs/REMOTE-CONTROL.md.

    /** Latest committed feature read model (issue #13 activation wiring). */
    val featureReadModel = MutableStateFlow(FeatureReadModel(emptyList()))

    /**
     * Issue #755 REDIRECT: ONE engine-neutral diagnostics recorder shared by
     * both engines and the app-side clocks. It emits through the existing SIP
     * log convention (coordinator ring, gated by its own setting); there is no
     * new logging framework. Instrumentation only: it changes no behavior.
     */
    val sipDiagnostics: SipDiagnostics by lazy {
        SipDiagnostics(emit = { record ->
            val line = record.render()
            if (BuildConfig.DEBUG) Log.i("EvenStevenSipDiag", line)
            if (::callCoordinator.isInitialized) callCoordinator.onSipLog(line)
        })
    }

    val cellularCallManager: CellularCallManager
        get() = callCoordinator.cellularCallManager

    /**
     * Issue #52 Slice A: shared SOCKS5 signaling-only loopback provider
     * injected into BOTH engine adapters (engines interchangeable; plugin
     * lives below the port). Proxy password goes only to the bridge and is
     * never logged.
     */
    private fun socksPluginRelayPort(account: SipAccount): Int? {
        val route = SignalingRoute.resolve(account) as? SignalingRoute.Spec ?: return null
        val proxy = route.proxy ?: return null
        return embeddedTailscaleManager.ensureSocksSipRelay(
            proxyHost = proxy.hostBare,
            proxyPort = proxy.port,
            proxyUser = proxy.username,
            proxyPass = account.signalingProxyPassword,
            proxyTls = proxy.tls,
            remoteHost = route.routeHostBare,
            remotePort = route.routePort ?: account.transport.defaultPort,
        )
    }

    /**
     * Issue #25: app-side injections for a discovered SIP engine provider.
     * Built per engine creation so [listener] is the binding-wrapped owner
     * for exactly that instance. Every field is explicit; an engine that
     * does not need one ignores it rather than receiving a permissive
     * default from the contract module.
     */
    private fun sipEngineContext(listener: VoipEngineListener) = SipEngineFactoryContext(
        listener = listener,
        // Main-looper delivery confinement (issue #45 F2): native events
        // must land on the main thread, never inline on a port thread.
        postToMain = { runnable -> Handler(Looper.getMainLooper()).post(runnable) },
        socksRelayProvider = ::socksPluginRelayPort,
        embeddedTailscaleRelayProvider = { account ->
            // Fail-closed: a refused route yields no relay (null), never a
            // best-effort host split. Explicit-relay accounts then stay
            // unregistered; the adapter's descriptor gate normally refuses
            // first.
            when (val route = SignalingRoute.resolve(account)) {
                is SignalingRoute.Spec -> embeddedTailscaleManager.ensureSipRelay(
                    route.routeHostBare,
                    route.routePort ?: account.transport.defaultPort,
                    account.transport.name,
                )
                is SignalingRoute.Refused -> null
            }
        },
        socksTurnRelayProvider = ::socksTurnPluginRelayPort,
        relayTokenProvider = ::relayTokenForAccount,
        onTransportRecovery = { account ->
            if (account.signalingProxyType == SignalingProxyType.SOCKS5 &&
                MediaRelayGuard.requiredRelay(account.mediaRelayPolicy)
            ) {
                embeddedTailscaleManager.rebindSocksTurnRelays()
            } else if (account.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(account.domain)) {
                embeddedTailscaleManager.rebindRelays()
            }
        },
        pushContactParamsProvider = {
            pushNotificationManager.currentRfc8599Endpoint()?.let { ep ->
                PushConfigHelper.buildRfc8599ContactUriParams(ep)
            }
        },
        embeddedTailscaleRunningProvider = {
            embeddedTailscaleManager.status.value.isRunning
        },
        dataDir = filesDir,
        // Same root list for every engine (system + bundled Mozilla +
        // supplement, + lab CA in debug); native code reads
        // <filesDir>/sip-trust/roots.pem.
        prepareTrustStore = { SipTrustStore.ensure(this, includeLabCa = BuildConfig.DEBUG) },
        // Opaque host handle: the contract module has no Android import.
        applicationContext = this,
        debugBuild = BuildConfig.DEBUG,
        fdroidWithoutAmr = BuildConfig.FDROID_WITHOUT_AMR,
        isTailscaleAddress = { TailscaleMonitor.isTailscaleAddress(it) },
        // #1241: monOff is frozen at this creation site — the engine instance
        // reads it for its whole lifetime (watcher-off creation config +
        // onDnsServers push guard). Later account-composition transitions
        // (tunnel-only <-> mixed) apply at the next core creation (engine
        // switch/dispose); the runtime gates elsewhere re-evaluate
        // TunnelNetworkGate.tunnelOnly(accounts) dynamically per event.
        monOff = TunnelNetworkGate.tunnelOnly(sipAccountRepository.getAccounts()),
        sipTrustRoots = { SipTrustStore.ensure(this, includeLabCa = BuildConfig.DEBUG) },
        diagnostics = sipDiagnostics,
    )

    /**
     * Issue #25: discover engine adapters through ServiceLoader instead of
     * naming them here, so the same application source compiles with or
     * without engine modules.
     *
     * Fail-closed: discovery never substitutes an engine. A provider that
     * throws during construction is handled by the registry (sanitized
     * failure, localized unavailable message); a broken service registration
     * yields an empty map, which surfaces the same unavailable path instead
     * of crashing startup or half-registering engines.
     */
    /**
     * E6: switch-triggered refresh dedupe. One Wi-Fi<->mobile switch can fire the
     * F-fail branch, the VPN listener and the case-3 mixed path within seconds;
     * each would core.refreshRegisters() all accounts (REGISTER bursts on a
     * healthy switch). Suppress a second switch-triggered refresh within
     * SWITCH_REFRESH_COOLDOWN_MS of the first (logged). Failure-driven recovery
     * refreshes (engine-internal rungs) call refreshSipRegistrations directly
     * and stay untouched.
     */
    private fun switchTriggeredRefresh(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (lastSwitchRefreshMs != 0L && now - lastSwitchRefreshMs < SWITCH_REFRESH_COOLDOWN_MS) {
            callCoordinator.onSipLog("evensteven: switch refresh suppressed within cooldown")
            return false
        }
        lastSwitchRefreshMs = now
        callCoordinator.refreshSipRegistrations()
        return true
    }

    private fun discoverSipEngineFactories(): Map<SipEngineKind, (VoipEngineListener) -> SipEngine> {
        val providers = try {
            // Explicit app classloader: the thread-context classloader is not
            // guaranteed on every thread that reaches Application.onCreate.
            ServiceLoader.load(
                SipEngineFactoryProvider::class.java,
                javaClass.classLoader,
            ).toList()
        } catch (t: Throwable) {
            Log.e(TAG, "SIP engine provider discovery failed: ${t.javaClass.simpleName}")
            emptyList()
        }
        // Fail closed on duplicate providers for one kind: an ambiguous
        // registration must surface as unavailable, never a silent pick.
        val byKind = providers.groupBy { it.kind }
        for ((kind, dupes) in byKind) {
            if (dupes.size > 1) {
                Log.e(TAG, "duplicate SIP engine providers for kind=$kind: refusing discovery")
            }
        }
        val factories = mutableMapOf<SipEngineKind, (VoipEngineListener) -> SipEngine>()
        for ((kind, discovered) in byKind) {
            if (discovered.size != 1) continue
            val provider = discovered.single()
            // #1300: a provider whose native library this build does not
            // carry (or that does not load) is not available — withheld
            // here so selection, the picker and startup share one truth.
            if (!runCatching { provider.isConstructible() }.getOrDefault(false)) {
                Log.w(TAG, "sip engine provider unavailable kind=$kind")
                continue
            }
            factories[kind] = { listener: VoipEngineListener ->
                provider.create(sipEngineContext(listener))
            }
        }
        return factories
    }

    /**
     * Issue #23: discover the bundled gomobile bridge through ServiceLoader,
     * mirroring [discoverSipEngineFactories]. AAR-less builds register no
     * provider and get a null factory (manager fails closed unavailable).
     * Ambiguous registrations (0 is fine, >1 is not) never guess a bridge.
     */
    private fun discoverTailnetBridgeFactory(): (() -> TailnetBridge)? {
        val providers = try {
            ServiceLoader.load(
                TailnetBridgeProvider::class.java,
                javaClass.classLoader,
            ).toList()
        } catch (t: Throwable) {
            Log.e(TAG, "Tailnet bridge provider discovery failed: ${t.javaClass.simpleName}")
            emptyList()
        }
        if (providers.size > 1) {
            Log.e(TAG, "duplicate tailnet bridge providers (${providers.size}): refusing discovery")
            return null
        }
        val provider = providers.singleOrNull() ?: return null
        return { provider.create() }
    }

    /**
     * Issue #52/#53: shared SOCKS5+TURN network-plugin loopback provider
     * injected identically into BOTH `LinphoneEngine` and `BaresipSipEngine`.
     * Resolves both [SignalingRoute.resolve] and [MediaRelayGuard.resolveTurn]
     * above the bridge; any refusal or absent plugin yields null (fail-closed,
     * never direct). Passwords go only to the bridge and are never logged.
     */
    private fun socksTurnPluginRelayPort(account: SipAccount): Int? {
        val route = SignalingRoute.resolve(account) as? SignalingRoute.Spec ?: return null
        val proxy = route.proxy ?: return null
        if (!MediaRelayGuard.requiredRelay(account.mediaRelayPolicy)) return null
        val turn = (MediaRelayGuard.resolveTurn(account) as? MediaRelayGuard.TurnResult.Spec)?.turn
            ?: return null
        return embeddedTailscaleManager.ensureSocksTurnSipRelay(
            proxyHost = proxy.hostBare,
            proxyPort = proxy.port,
            proxyUser = proxy.username,
            proxyPass = account.signalingProxyPassword,
            proxyTls = proxy.tls,
            remoteHost = route.routeHostBare,
            remotePort = route.routePort ?: account.transport.defaultPort,
            turnHost = turn.hostBare,
            turnPort = turn.port,
            turnUser = turn.username,
            turnPass = account.turnRelayPassword,
            turnRealm = turn.realm,
            turnTransport = turn.transport.name,
        )
    }

    /**
     * Issue #491: relay auth token for LinphoneEngine's Contact params.
     * Mirrors the relay selection in LinphoneEngine.syncAccounts:
     * SOCKS+TURN-pool accounts use the SOCKS+TURN relay token,
     * SOCKS-bound accounts the SOCKS relay token, tailnet-relay
     * accounts the tailnet relay token, everything else null (no gate).
     * Fetching the token arms the bridge gate. Never logged.
     */
    private fun relayTokenForAccount(account: SipAccount): String? {
        val route = SignalingRoute.resolve(account) as? SignalingRoute.Spec ?: return null
        val remotePort = route.routePort ?: account.transport.defaultPort
        if (MediaRelayGuard.requiredRelay(account.mediaRelayPolicy)) {
            val turn = (MediaRelayGuard.resolveTurn(account) as? MediaRelayGuard.TurnResult.Spec)?.turn
            val proxy = route.proxy
            if (turn != null && proxy != null) {
                return embeddedTailscaleManager.socksTurnRelayToken(
                    proxyHost = proxy.hostBare,
                    proxyPort = proxy.port,
                    proxyUser = proxy.username,
                    proxyTls = proxy.tls,
                    remoteHost = route.routeHostBare,
                    remotePort = remotePort,
                    turnHost = turn.hostBare,
                    turnPort = turn.port,
                    turnTransport = turn.transport.name,
                )
            }
        }
        route.proxy?.let { proxy ->
            return embeddedTailscaleManager.socksRelayToken(
                proxyHost = proxy.hostBare,
                proxyPort = proxy.port,
                proxyUser = proxy.username,
                proxyTls = proxy.tls,
                remoteHost = route.routeHostBare,
                remotePort = remotePort,
            )
        }
        val relayWanted = route.requiresRelay ||
            TailscaleMonitor.isTailscaleAddress(route.routeHostBare) ||
            TailscaleMonitor.isTailscaleAddress(route.identityHost)
        if (!relayWanted) return null
        return embeddedTailscaleManager.sipRelayToken(
            remoteHost = route.routeHostBare,
            remotePort = remotePort,
            transport = account.transport.name,
        )
    }

    override fun onCreate() {
        super.onCreate()
        // Issue #834: the :npu process hosts only the NPU captions
        // service (src/nemotronNpu). Return before anything else here is
        // started: no SIP engines, push, notifications, repositories or
        // databases, no phone-account registration, no caption probing.
        // Code in that process must use applicationContext only, never
        // instance or any lateinit field above.
        if (isNpuProcess()) return
        instance = this
        // #1525: older versions left a readable copy of internet-line texts here.
        if (!org.evensteven.phone.messaging.SdkMessageCopy.deleteLeftovers(filesDir)) {
            android.util.Log.w("EvenStevenApp", "Old SDK message copy could not be removed")
        }
        // Issue #828: does nothing until the user opted in. Synchronous so the
        // prompt is ready before MainActivity.onStart asks for it.
        runCatching {
            if (isMainProcess()) {
                CrashReportingOptIn.start(this)
                // Creating the list deletes drafts older than a week.
                thread(name = "report-expiry") { runCatching { ReportDraftStore.of(this).list() } }
            }
            // ES-PEI23: ScamCallCheck verdict consumer; only a suspicious verdict
            // surfaces (other levels show nothing), bound to the ringing callId.
            org.evensteven.phone.scamcallcheck.ScamCallCheckLookups.listener =
                object : org.evensteven.phone.screening.scamcallcheck.ScamCallCheckListener {
                    override fun onLookupResult(
                        callId: String,
                        lookup: org.evensteven.phone.screening.scamcallcheck.ScamCallCheckLookup
                    ) {
                        if (!lookup.riskSuspicious) return
                        val verdict = org.evensteven.phone.model.ScamCallCheckVerdict(
                            riskLevel = "suspicious",
                            reportCount = lookup.reportCount,
                            canonicalUrl = lookup.canonicalLink.takeIf { it.isNotBlank() },
                        )
                        val carry = org.evensteven.phone.model.ScamCallCheckCarry(
                            lifetimeToken = lookup.lifetimeToken,
                            generation = lookup.lookupGeneration,
                            resolvedLineKey = lookup.resolvedLineKey,
                            callerIdentity = lookup.callerIdentityClass,
                            consentGeneration = lookup.consentGeneration,
                            consentLine = lookup.consentLine,
                            digits = lookup.requestedDigits,
                        )
                        val coordinator = org.evensteven.phone.EvenStevenApp.instance.callCoordinator
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            coordinator.cellularCallManager.applyScamVerdict(callId, verdict, carry)
                            coordinator.applyScamCallCheckVerdict(callId, verdict, carry)
                        }
                    }
                    override fun onLookupUnavailable(callId: String) = Unit
                }
        }
        // Issue #755 REDIRECT: screen-off is one of the 7.6 idle dimensions.
        ContextCompat.registerReceiver(
            this,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                        sipDiagnostics.mark(SipDiagMarker.SCREEN_OFF)
                    }
                }
            },
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // #834: start the NPU hardware check off the main thread before
        // the repository reads the gate - a cheap-gate failure is known
        // unsupported at once, a pass stays unknown until the :npu
        // driver probe lands (the repository must not persist off for
        // unknown), and a build without the engine never probes.
        LiveCaptionsSupport.startCheck(this)
        if (isMainProcess()) initializeOptionalMailbox()
        settingsRepository = SettingsRepository(this, transcriptTapAllowed = BuildConfig.DEBUG)
        // #844: per-account ring settings (each SIP account / SIM), read by
        // the incoming-ring controller and the settings sheet.
        ringSettingsRepository = RingSettingsRepository(this)
        // #624 HOLD rework: runtime master switch (pref debugEventStreamEnabled,
        // OFF by default) is the single source of truth in every variant,
        // consulted per emission. No build-type term: one app, one build.
        EvenStevenEvents.gateProvider = {
            EvenStevenEventStreamGate.enabled(settingsRepository.current.debugEventStreamEnabled)
        }
        EvenStevenEvents.setEnabled(EvenStevenEvents.isGateEnabled())
        // Remote control (#489): the switch-on variant owns the session
        // manager + pairing store, wires session lifecycle to the
        // event-stream switch above, and arms the foreground service when
        // the provisioning marker is present. The switch-off variant is a
        // no-op and never reads that marker.
        org.evensteven.phone.labcontrol.LabControl.init(this)
        screeningCoordinator = ScreeningCoordinator(
            snapshots = ScreeningRoleSnapshotSource(this),
            configProvider = { effectiveScreeningConfig },
            clockMs = { SystemClock.elapsedRealtime() },
        )
        kotlin.concurrent.thread(name = "spam-list-load") {
            spamLists.load()
            org.evensteven.phone.spamlist.SpamListRefreshJob.schedule(this, spamLists.lists.value.isNotEmpty())
            spamLists.refreshMissing()
        }
        org.evensteven.phone.data.DialledSimNumbersTidyJob.schedule(this)
        simRepository = SimRepository(this)
        sipAccountRepository = SipAccountRepository(this)
        callLogRepository = UnifiedCallLogRepository(this, simRepository, sipAccountRepository)
        // #1464: the Recents waiting-voicemail badges follow the platform
        // message-waiting listeners for the lifetime of the process; a refused
        // registration or permission loss leaves every badge hidden.
        messageWaitingIndicator =
            MessageWaitingIndicator(RealMessageWaitingPlatform(this)).also { it.start() }
        // #851 Telemetry 2: turn surviving in-flight call traces into history
        // once per process. Off the main thread, failure-safe: startup must not
        // wait for it and must not break on it.
        if (isMainProcess()) {
            kotlin.concurrent.thread(name = "telemetry2-reconcile") {
                runCatching { callLogRepository.reconcileTraceRows() }
            }
            SavedCallAudioRemoval.start(this, callLogRepository)
        }
        // #1513: finish what did not reach Android's message store before.
        if (isMainProcess()) {
            kotlin.concurrent.thread(name = "sms-insert-retry") {
                runCatching {
                    org.evensteven.phone.sms.eligibility.retryFailedProviderInserts(this@EvenStevenApp)
                }
                runCatching { org.evensteven.phone.sms.eligibility.MmsLive.finishKept(this@EvenStevenApp) }
            }
        }
        voipMessageRepository = VoipMessageRepository(this)
        sipAccountRepository.getAccounts().forEach { acc ->
            voipMessageRepository.migrateThreadsForAccountDomain(acc.id, acc.domain)
        }
        val linePorts = LinePorts(
            tokens = sipAccountRepository::getVoipMsTokens,
            relays = sipAccountRepository::getMessageRelays,
            topics = sipAccountRepository::getNtfyTopicUrls,
            didOf = sipAccountRepository::getVoipMsDid,
            accountOf = sipAccountRepository::getAccount,
        )
        providerMessages = ProviderMessageService(
            repository = voipMessageRepository,
            media = ProviderMediaStore(File(filesDir, "provider_media")),
            accounts = linePorts::accounts,
            portOf = linePorts::portOf,
            // Only UnifiedPush has an address that others can call; direct ntfy has the same shape.
            wakeEndpoint = { if (settingsRepository.current.pushEnabled) pushNotificationManager.currentDisplayEndpoint() else "" },
            relayOf = { id ->
                sipAccountRepository.getMessageRelays()[id]
                    ?.takeIf { it.isUsable && sipAccountRepository.getAccount(id)?.enabled == true }
                    ?.let(::RelayMessagePort)
            },
            mailboxOf = linePorts::mailboxBesideRelay,
            domainOf = { id -> sipAccountRepository.getAccount(id)?.domain.orEmpty() },
            unreadableNotice = {
                getString(R.string.messages_unreadable_sender) to getString(R.string.messages_unreadable_body)
            },
            onIncoming = { message -> Handler(Looper.getMainLooper()).post { callCoordinator.announceIncomingMessage(message) } },
            log = { line -> Log.i(TAG, line) },
        )
        glyphManager = NothingGlyphManager(this)
        val tailnetBridgeFactory = discoverTailnetBridgeFactory()
        embeddedTailscaleManager = EmbeddedTailscaleManager(
            context = this,
            settingsRepository = settingsRepository,
            sipAccountRepository = sipAccountRepository,
            logSink = { line ->
                if (::callCoordinator.isInitialized) callCoordinator.onSipLog(line)
            },
            onRunningChanged = { running ->
                sipDiagnostics.tunnel(running, "embedded-tsnet")
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onSipLog(
                        if (running) "Embedded Tailscale ready — syncing SIP accounts"
                        else "Embedded Tailscale stopped — updating SIP accounts"
                    )
                    callCoordinator.syncSipAccounts(sipAccountRepository.getAccounts())
                }
            },
            onNetworkRecovered = {
                if (::callCoordinator.isInitialized && sipAccountRepository.getAccounts().any {
                        it.enabled && (it.useEmbeddedTailscale || TailscaleMonitor.isTailscaleAddress(it.domain))
                    }
                ) {
                    val accounts = sipAccountRepository.getAccounts()
                    // #1241: tunnel-only phones must not refresh on a healthy
                    // network switch (G1: zero new REGISTER); a failed kept-leg
                    // check still refreshes via the existing path (F failure
                    // branch). Mixed phones keep today's refresh byte-for-byte.
                    if (TunnelNetworkGate.tunnelOnly(accounts)) {
                        // #1241 D3: the kept-leg verdict blocks in Go up to the
                        // kick deadline (~2.6s unanswered); evaluating it on the
                        // main looper freezes the UI mid network switch. Run the
                        // check on the background worker and post the decision
                        // back to main; onNetworkRecovered itself returns promptly.
                        networkCheckExecutor.execute {
                            val healthy = embeddedTailscaleManager.keptLegsHealthy()
                            Handler(Looper.getMainLooper()).post {
                                if (healthy) {
                                    callCoordinator.onSipLog("Network switched while Tailscale active — tunnel lines untouched")
                                } else {
                                    if (switchTriggeredRefresh()) {
                                        callCoordinator.onSipLog("Network switched while Tailscale active — kept leg failed, refreshing SIP registrations")
                                    } else {
                                        // #1282 (f): the kept-leg-failed refresh
                                        // is owed even inside the switch
                                        // cooldown — a silently dropped refresh
                                        // leaves registration stale exactly
                                        // when orphan-listen cut the old leg.
                                        // Run it anyway instead of dropping.
                                        callCoordinator.refreshSipRegistrations()
                                        callCoordinator.onSipLog("Network switched while Tailscale active — kept leg failed, refreshing SIP registrations inside cooldown")
                                    }
                                }
                            }
                        }
                    } else {
                        if (switchTriggeredRefresh()) {
                            callCoordinator.onSipLog("Network switched while Tailscale active — refreshing SIP registrations")
                        }
                    }
                }
            },
            onSocksTurnRebound = { relayKey ->
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onSocksTurnRelayRebound(relayKey)
                }
            },
            onSocksTurnMediaFailed = { relayKey, reason ->
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onSocksTurnRelayMediaFailed(relayKey, reason)
                }
            },
            onRelaySetupDateFailure = { relayKey, code ->
                // #1209: async wrong-date verdict; re-run the account gate so
                // the cached fail-closed code renders the clock-skew refusal.
                if (::callCoordinator.isInitialized) {
                    callCoordinator.syncSipAccounts(sipAccountRepository.getAccounts())
                }
            },
            bridgeFactory = tailnetBridgeFactory,
            bridgePresent = tailnetBridgeFactory != null
        )
        pushSettingsProvider = SettingsPushSettingsProvider(settingsRepository, sipAccountRepository)
        webPushKeyProvider = SipAccountWebPushKeyProvider(sipAccountRepository)
        pushWakeCallbacks = AppPushWakeCallbacks(
            wakeSip = {
                if (settingsRepository.current.embeddedTailscaleEnabled) {
                    embeddedTailscaleManager.startIfEnabled()
                    embeddedTailscaleManager.rebindRelays()
                }
                embeddedTailscaleManager.rebindSocksTurnRelays()
                if (::callCoordinator.isInitialized) {
                    callCoordinator.onPushWakeReceived()
                }
            },
            endpointChanged = {
                if (::callCoordinator.isInitialized && settingsRepository.current.pushRfc8599Enabled) {
                    callCoordinator.syncSipAccounts(sipAccountRepository.getAccounts())
                }
            },
            startService = { SipForegroundService.start(this) },
            logSink = { line ->
                if (::callCoordinator.isInitialized) callCoordinator.onSipLog(line)
            },
        )
        pushNotificationManager = PushNotificationManager(
            context = this,
            settings = pushSettingsProvider,
            webPushKeys = webPushKeyProvider,
            wakeCallbacks = pushWakeCallbacks,
        )
        pushLifecycle = PushManagerLifecycle(pushNotificationManager, pushSettingsProvider)
        pushDistributorProvider = AndroidPushDistributorProvider(this)
        pushUiDelegate = ManagerPushUiDelegate(pushNotificationManager)
        // Process-lifetime host for the UnifiedPush receiver. Registered once
        // in onCreate and never unregistered: it lives as long as the process.
        PushHostRegistry.register(PushNotificationHost(pushNotificationManager))
        // The UnifiedPush receiver lives in :feature-push-android and cannot
        // reach app settings; it reads the stable token through this supplier.
        PushHostRegistry.registerTokenSupplier { settingsRepository.getOrCreatePushToken() }
        callCoordinator = UnifiedCallCoordinator(
            context = this,
            simRepository = simRepository,
            sipAccountRepository = sipAccountRepository,
            settingsRepository = settingsRepository,
            ringSettingsRepository = ringSettingsRepository,
            callLogRepository = callLogRepository,
            glyphManager = glyphManager,
            voipMessageRepository = voipMessageRepository,
            providerMessages = providerMessages,
            /**
             * SIP engine factory map (issues #47/#44, #25): discovered from
             * SipEngineFactoryProvider service registrations instead of
             * naming adapter classes here, so an engine-free build compiles
             * this class unchanged. Discovery stays fail-closed: only engines
             * the build actually bundles join the map, a selected-but-absent
             * engine surfaces the localized unavailable error (no fallback,
             * no cellular reroute), and an absent persisted choice keeps the
             * historical default kind, so existing installations are
             * unchanged. Native initialization stays lazy inside each
             * adapter: a missing native library is an unavailable error, never
             * a startup crash and never a silent reroute to another engine.
             */
            sipEngineFactories = discoverSipEngineFactories(),
            counterJoinSplitSeam = CounterJoinSplitSeamAdapter(),
        )
        // #950: the decide path for a notice whose announce intent survived a crash (stored, never announced).
        voipMessageRepository.unsentNotices = UnsentTextNotices(
            openThread = { callCoordinator.activeMessageThreadKey },
            // The main thread also opens and closes conversations, so no text is announced behind an open one.
            later = { notice ->
                Handler(Looper.getMainLooper()).post {
                    runCatching(notice).onFailure { Log.w(TAG, "unsent text notice failed: ${it.javaClass.simpleName}") }
                }
            },
            show = callCoordinator::announceUnsentMessage,
            clear = { SipForegroundService.cancelUnsentMessageNotification(this, it.threadKey, it.id) },
        )
        voipMessageRepository.pendingAnnounceSink = { message -> callCoordinator.announceIncomingMessage(message) }
        // #950: texts spooled while the app died were stored by this start; nobody
        // announced them, so wire the notice now and deliver what the start buffered.
        voipMessageRepository.onHeldTextAnnounce = { text, kept ->
            callCoordinator.announceIncomingMessage(text, unsaved = kept != SipTextKept.STORED)
        }
        voipMessageRepository.flushPendingHeldAnnounces()
        voipMessageRepository.announcePendingAnnounces()
        // #750: refused and failed calls show once, whichever screen asked.
        MainScope().launch {
            CallNotices.relay(
                errors = callCoordinator.lastCallError,
                callScreenVisible = IncomingCallUiVisibility.visible,
                consume = callCoordinator::consumeCallError,
                show = { Toast.makeText(this@EvenStevenApp, it, Toast.LENGTH_LONG).show() },
            )
        }
        // #833: a call placed from another app may fail with no screen of ours up.
        MainScope().launch {
            val power = getSystemService(android.os.PowerManager::class.java)
            val keyguard = getSystemService(android.app.KeyguardManager::class.java)
            val notifications = getSystemService(android.app.NotificationManager::class.java)
            val failureNoticeText: (CauseChain) -> String = { chain ->
                val verdict = org.evensteven.phone.ui.chainToFailureVerdict(
                    chain, org.evensteven.phone.ui.callFailureWords(this@EvenStevenApp),
                    org.evensteven.phone.ui.callFailureAppEndedRingingLine(this@EvenStevenApp)
                ).withRefusedVideo(this@EvenStevenApp, chain, callCoordinator.placedWithVideo(chain), short = true)
                org.evensteven.phone.ui.components.callFailureLine(verdict)
            }
            CallNotices.relayFailures(
                failures = callCoordinator.lastCallFailure,
                mainScreens = MainScreenVisibility.started,
                callScreenVisible = IncomingCallUiVisibility.visible,
                callLive = callCoordinator.callState.map { it.hasActiveCall },
                callScreenBanner = IncomingCallUiVisibility.failureBanner,
                // Android drops a background toast on a dark or locked display,
                // and when the app's notifications are off.
                canShow = {
                    power.isInteractive && !keyguard.isKeyguardLocked && notifications.areNotificationsEnabled()
                },
                consume = callCoordinator::consumeLastCallFailure,
                show = { chain ->
                    Toast.makeText(this@EvenStevenApp, failureNoticeText(chain), Toast.LENGTH_LONG).show()
                },
                // #486: still locked or dark past the settle bound, the failure
                // is surfaced as a lock-screen notice instead of waiting unseen.
                showLocked = { chain -> postLockedFailureNotice(this@EvenStevenApp, failureNoticeText(chain)) },
            )
        }

        val mainHandler = Handler(Looper.getMainLooper())
        tailscaleMonitor = TailscaleMonitor(this) { connected ->
            sipDiagnostics.tunnel(connected, "vpn-monitor")
            sipDiagnostics.mark(SipDiagMarker.NETWORK_TRANSITION)
            mainHandler.post {
                val accs = sipAccountRepository.getAccounts()
                if (accs.any { it.enabled }) {
                    // External Tailscale VPN connect/disconnect always refreshes,
                    // exactly like base: no kept-leg CRLF kick precedes this event,
                    // so the F kept-leg verdict (keptLegsHealthy) would read vacuous
                    // true with no kick in flight and wrongly skip tunnel-only
                    // phones. The F-gate stays only at onNetworkRecovered, where a
                    // kick precedes the verdict.
                    if (switchTriggeredRefresh()) {
                        callCoordinator.onSipLog(
                            if (connected) "Tailscale VPN connected — refreshing SIP registrations"
                            else "Tailscale VPN disconnected — refreshing SIP registrations"
                        )
                    }
                } else {
                    callCoordinator.onSipLog(
                        if (connected) "Tailscale VPN connected" else "Tailscale VPN disconnected"
                    )
                }
            }
        }
        // Issue #13: construct the feature manager (restart reconciliation
        // runs on its serial executor) and publish its read model to settings.
        // Durable-store construction must never block app launch: fall back
        // to the in-memory store (state re-derives from the probe on restart).
        featureManager = try {
            createAppFeatureManager(
                context = this,
                fdroidWithoutAmr = BuildConfig.FDROID_WITHOUT_AMR,
                embeddedTailscaleBundled = !BuildConfig.WITHOUT_EMBEDDED_TAILSCALE,
                listener = { model -> featureReadModel.value = model },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "feature manager durable init failed; in-memory store fallback", t)
            createAppFeatureManager(
                context = this,
                fdroidWithoutAmr = BuildConfig.FDROID_WITHOUT_AMR,
                embeddedTailscaleBundled = !BuildConfig.WITHOUT_EMBEDDED_TAILSCALE,
                listener = { model -> featureReadModel.value = model },
                store = MapFeatureStateStore(mutableMapOf()),
            )
        }
        featureReadModel.value = featureManager.snapshot()
        wireFlightRecorder()
        callCoordinator.sipTelecomHelper.registerPhoneAccount()
        providerMessages.start()
    }

    /** #486: lock-screen notice for a failure no toast could reach. */
    private fun postLockedFailureNotice(context: Context, text: String) {
        val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return
        runCatching {
            val channelId = org.evensteven.phone.service.SipForegroundService.missedChannelId(null)
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    context.getString(R.string.channel_essential_missed),
                    android.app.NotificationManager.IMPORTANCE_HIGH,
                ).apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC }
            )
            val open = PendingIntent.getActivity(
                context,
                LOCKED_FAILURE_NOTICE_ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            nm.notify(
                LOCKED_FAILURE_NOTICE_ID,
                NotificationCompat.Builder(context, channelId)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(context.getString(R.string.app_name))
                    .setContentText(text)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                    .build(),
            )
        }
    }

    /** #1280: a call, also while another app uses audio, would make the speed check look slow. */
    /**
     * Issue #744 slice 1: the telephony flight recorder hangs on the ONE
     * runtime debug-mode switch. Until #507 lands the port resolves to the
     * always-off fallback, so nothing user-reachable turns it on; the hooks
     * start and stop exactly on the StateFlow.
     */
    private fun wireFlightRecorder() {
        val debugMode: org.evensteven.flightrecorder.DebugModeState =
            runCatching {
                ServiceLoader.load(
                    org.evensteven.flightrecorder.DebugModeState::class.java,
                    javaClass.classLoader,
                ).firstOrNull()
            }.getOrNull() ?: org.evensteven.phone.flightrecorder.DebugModeStateOff
        // Issue #744 slice 1 B.6: the hooks start/stop do synchronous binder polls
        // (one fill snapshot, process-start/exit-history reads) and stop() joins the
        // writer thread, so the wiring must never run on main: the collect (and with
        // it start()/stop()) runs on Dispatchers.Default, never the Main thread.
        debugScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        debugScope?.launch {
            debugMode.on.collect { on ->
                org.evensteven.phone.flightrecorder.FlightRecorderHooks.setMode(on, this@EvenStevenApp)
            }
        }
    }

    /** A deleted conversation takes its pictures with it. */
    fun deleteMessageThread(threadKey: String) {
        val gone = voipMessageRepository.getMessagesForThread(threadKey, Int.MAX_VALUE).map { it.id }
        voipMessageRepository.deleteThread(threadKey)
        providerMessages.forget(gone)
    }

    private fun currentProcessName(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            applicationInfo.processName
        }

    /** True when this process is the app's main process (single-writer guard). */
    private fun isMainProcess(): Boolean = currentProcessName() == packageName

    /** True in the NPU captions process (#834; engine-free and F-Droid builds have none). */
    private fun isNpuProcess(): Boolean = currentProcessName() == "$packageName:npu"

    companion object {
        private const val TAG = "EvenStevenApp"
        /** E6: switch-triggered refresh cooldown. */
        private const val SWITCH_REFRESH_COOLDOWN_MS = 3000L
        private const val LOCKED_FAILURE_NOTICE_ID = 1006

        lateinit var instance: EvenStevenApp
            private set

        var debugScope: CoroutineScope? = null
    }
}
