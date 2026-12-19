package org.evensteven.phone

import android.app.Application
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.sip.LinphoneEngine
import org.evensteven.phone.sip.MediaRelayGuard
import org.evensteven.phone.sip.baresip.BaresipNativePort
import org.evensteven.phone.sip.baresip.BaresipSipEngine
import org.evensteven.phone.sip.baresip.NativeBaresipDialogPort
import org.evensteven.phone.sip.baresip.NativeBaresipPort
import org.evensteven.phone.sip.SignalingRoute
import org.evensteven.phone.sip.resolve
import org.evensteven.phone.sip.resolveTurn
import org.evensteven.phone.sip.SipEngineKind
import org.evensteven.phone.sip.SipTrustStore
import org.evensteven.phone.sip.VoipEngineListener
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningCoordinator
import org.evensteven.phone.telecom.ScreeningRoleSnapshotSource
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.messaging.ProviderMediaStore
import org.evensteven.phone.messaging.ProviderMessageService
import org.evensteven.phone.messaging.RelayMessagePort
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.network.EmbeddedTailscaleManager
import org.evensteven.phone.network.TailscaleMonitor
import org.evensteven.phone.push.AppPushWakeCallbacks
import org.evensteven.phone.push.PushConfigHelper
import org.evensteven.phone.push.PushHostRegistry
import org.evensteven.phone.push.PushLifecycle
import org.evensteven.phone.push.PushManagerLifecycle
import org.evensteven.phone.push.PushNotificationHost
import org.evensteven.phone.push.PushNotificationManager
import org.evensteven.phone.push.PushSettingsProvider
import org.evensteven.phone.push.PushWakeCallbacks
import org.evensteven.phone.push.SettingsPushSettingsProvider
import org.evensteven.phone.push.SipAccountWebPushKeyProvider
import org.evensteven.phone.push.WebPushKeyProvider
import org.evensteven.phone.service.NothingGlyphManager
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.service.UnifiedCallCoordinator
import org.evensteven.phone.telecom.CellularCallManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.evensteven.feature.FeatureManager
import org.evensteven.feature.FeatureReadModel
import org.evensteven.feature.MapFeatureStateStore
import org.evensteven.phone.feature.createAppFeatureManager
import java.io.File

class EvenStevenApp : Application() {

    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var simRepository: SimRepository
        private set
    lateinit var sipAccountRepository: SipAccountRepository
        private set
    lateinit var callLogRepository: UnifiedCallLogRepository
        private set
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
    lateinit var callCoordinator: UnifiedCallCoordinator
        private set
    lateinit var screeningCoordinator: ScreeningCoordinator
        private set
    lateinit var featureManager: FeatureManager
        private set

    /** #489 W4: remote-control session lifecycle (indicator/idle/kill). */
    lateinit var remoteControlSessionManager: org.evensteven.phone.remote.RemoteControlSessionManager
        private set

    /** #489 W4: paired Ed25519 controller keys (adb-provisioned in debug). */
    lateinit var remoteControlKeyStore: org.evensteven.phone.remote.RemoteControlKeyStore
        private set

    /** Latest committed feature read model (issue #13 activation wiring). */
    val featureReadModel = MutableStateFlow(FeatureReadModel(emptyList()))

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

    override fun onCreate() {
        super.onCreate()
        instance = this
        settingsRepository = SettingsRepository(this)
        // #489 W4: session manager + pairing store. Transport (W1/W5) sets
        // remoteControlSessionManager.onStopRequested and drives
        // onSessionOpened/onRequestObserved; nothing listens until then.
        remoteControlSessionManager =
            org.evensteven.phone.remote.RemoteControlSessionManager()
        // #489 W6: banner tap / kill switch / idle timeout close the W1
        // listener (contract: tapping the indicator ends the session).
        remoteControlSessionManager.onStopRequested = {
            org.evensteven.phone.remote.RemoteControlIntegration.stopServer()
        }
        // #489 W6 (emulator finding): SipForegroundService normally only
        // starts when SIP accounts exist, but the remote-control server
        // lives in it. With the settings marker present (remote enabled),
        // start the service explicitly so the listener comes up. The
        // service's own keep-alive predicate honors the same marker.
        runCatching {
            if (org.evensteven.phone.remote.RemoteControlKeyLoader.isEnabled(filesDir)) {
                org.evensteven.phone.service.SipForegroundService.start(this)
            }
        }
        // #489 W2/W4 seam: seen snapshots stamp remoteControlActive from
        // RemoteControlRegistry.sessionActive; keep it synced to the
        // session manager (banner-visible == session active).
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            remoteControlSessionManager.state.collect { rc ->
                org.evensteven.phone.remote.RemoteControlRegistry.sessionActive =
                    rc.indicatorRequired && rc.activeSessionCount > 0
            }
        }
        remoteControlKeyStore = org.evensteven.phone.remote.RemoteControlKeyStore(
            java.io.File(
                java.io.File(filesDir, org.evensteven.phone.remote.RemoteControlKeyStore.DIR_NAME),
                org.evensteven.phone.remote.RemoteControlKeyStore.JSON_FILE_NAME
            ),
            java.io.File(
                java.io.File(filesDir, org.evensteven.phone.remote.RemoteControlKeyStore.DIR_NAME),
                org.evensteven.phone.remote.RemoteControlKeyStore.TXT_FILE_NAME
            )
        )
        screeningCoordinator = ScreeningCoordinator(
            snapshots = ScreeningRoleSnapshotSource(this),
            configProvider = { settingsRepository.current.screeningConfig },
            clockMs = { SystemClock.elapsedRealtime() },
        )
        simRepository = SimRepository(this)
        sipAccountRepository = SipAccountRepository(this)
        callLogRepository = UnifiedCallLogRepository(this, simRepository, sipAccountRepository)
        voipMessageRepository = VoipMessageRepository(this)
        sipAccountRepository.getAccounts().forEach { acc ->
            voipMessageRepository.migrateThreadsForAccountDomain(acc.id, acc.domain)
        }
        providerMessages = ProviderMessageService(
            repository = voipMessageRepository,
            media = ProviderMediaStore(File(filesDir, "provider_media")),
            accounts = { sipAccountRepository.getMessageRelays().keys },
            portOf = { id ->
                sipAccountRepository.getMessageRelays()[id]
                    ?.takeIf { it.isUsable && sipAccountRepository.getAccount(id)?.enabled == true }
                    ?.let(::RelayMessagePort)
            },
            // Only UnifiedPush has an address that others can call; direct ntfy has the same shape.
            wakeEndpoint = { if (settingsRepository.current.pushEnabled) pushNotificationManager.currentDisplayEndpoint() else "" },
            domainOf = { id -> sipAccountRepository.getAccount(id)?.domain.orEmpty() },
            onIncoming = { message -> Handler(Looper.getMainLooper()).post { callCoordinator.announceIncomingMessage(message) } },
            log = { line -> Log.i(TAG, line) },
        )
        glyphManager = NothingGlyphManager(this)
        embeddedTailscaleManager = EmbeddedTailscaleManager(
            context = this,
            settingsRepository = settingsRepository,
            sipAccountRepository = sipAccountRepository,
            logSink = { line ->
                if (::callCoordinator.isInitialized) callCoordinator.onSipLog(line)
            },
            onRunningChanged = { running ->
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
                    callCoordinator.onSipLog("Network switched while Tailscale active — refreshing SIP registrations")
                    callCoordinator.refreshSipRegistrations()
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
            }
        )
        pushSettingsProvider = SettingsPushSettingsProvider(settingsRepository)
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
            settingsRepository = settingsRepository,
            sipAccountRepository = sipAccountRepository,
            logSink = { line -> pushWakeCallbacks.log(line) },
            onEndpointChanged = {
                pushWakeCallbacks.onEndpointChanged(settingsRepository.current.pushUnifiedEndpoint)
            },
            onWakeSip = { pushWakeCallbacks.onWakeSip() }
        )
        pushLifecycle = PushManagerLifecycle(pushNotificationManager, pushSettingsProvider)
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
            callLogRepository = callLogRepository,
            glyphManager = glyphManager,
            voipMessageRepository = voipMessageRepository,
            providerMessages = providerMessages,
            /**
             * SIP engine factory map (issues #47/#44): Linphone is the
             * bundled default. The BARESIP factory is registered
             * fail-closed: its native library loads lazily at initialize,
             * so a persisted BARESIP choice on a build without the staged
             * pinned libbaresip surfaces the localized unavailable error
             * (no fallback, no cellular reroute) until the library joins
             * the build via its feature path. Absent choice keeps the
             * Linphone default, so existing installations are unchanged.
             */
            sipEngineFactories = mapOf(
                // Issue #44: BARESIP factory registered fail-closed. The
                // native library loads lazily at engine initialize(); while
                // no pinned libbaresip is staged in this build, selection
                // surfaces the localized unavailable error and NEVER falls
                // back to Linphone or another route (registry contract).
                SipEngineKind.BARESIP to { listener: VoipEngineListener ->
                    BaresipSipEngine(
                        NativeBaresipDialogPort(NativeBaresipPort()),
                        listener,
                        // Issue #45 F2 delivery confinement: native events
                        // must land on the main thread via this poster,
                        // never inline on the baresip loop thread.
                        eventPoster = { runnable ->
                            Handler(Looper.getMainLooper()).post(runnable)
                        },
                        socksRelayProvider = ::socksPluginRelayPort,
                        socksTurnRelayProvider = ::socksTurnPluginRelayPort,
                        // Same root list as Linphone (system + bundled Mozilla +
                        // supplement, + lab CA in debug); the shim reads
                        // <dataDir>/sip-trust/roots.pem.
                        nativeConfig = {
                            SipTrustStore.ensure(this, includeLabCa = BuildConfig.DEBUG)
                            BaresipNativePort.Config(dataDir = filesDir.absolutePath)
                        },
                    )
                },
                SipEngineKind.LINPHONE to { listener: VoipEngineListener ->
                LinphoneEngine(
                    context = this,
                    listener = listener,
                    embeddedTailscaleRelayProvider = { account ->
                        // Fail-closed: a refused route yields no relay (null),
                        // never a best-effort host split. Explicit-relay
                        // accounts then stay unregistered in LinphoneEngine;
                        // descriptor gate there normally refuses first.
                        when (val route = SignalingRoute.resolve(account)) {
                            is SignalingRoute.Spec -> embeddedTailscaleManager.ensureSipRelay(
                                route.routeHostBare,
                                route.routePort ?: account.transport.defaultPort,
                                account.transport.name,
                            )
                            is SignalingRoute.Refused -> null
                        }
                    },
                    socksRelayProvider = ::socksPluginRelayPort,
                    socksTurnRelayProvider = ::socksTurnPluginRelayPort,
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
                    }
                )
                }
            )
        )
        val mainHandler = Handler(Looper.getMainLooper())
        tailscaleMonitor = TailscaleMonitor(this) { connected ->
            mainHandler.post {
                callCoordinator.onSipLog(
                    if (connected) "Tailscale VPN connected — refreshing SIP registrations"
                    else "Tailscale VPN disconnected"
                )
                if (sipAccountRepository.getAccounts().any { it.enabled }) {
                    callCoordinator.refreshSipRegistrations()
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
                smsRoleProof = BuildConfig.SMS_ROLE_PROOF,
                embeddedTailscaleBundled = !BuildConfig.WITHOUT_EMBEDDED_TAILSCALE,
                listener = { model -> featureReadModel.value = model },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "feature manager durable init failed; in-memory store fallback", t)
            createAppFeatureManager(
                context = this,
                fdroidWithoutAmr = BuildConfig.FDROID_WITHOUT_AMR,
                smsRoleProof = BuildConfig.SMS_ROLE_PROOF,
                embeddedTailscaleBundled = !BuildConfig.WITHOUT_EMBEDDED_TAILSCALE,
                listener = { model -> featureReadModel.value = model },
                store = MapFeatureStateStore(mutableMapOf()),
            )
        }
        featureReadModel.value = featureManager.snapshot()
        callCoordinator.sipTelecomHelper.registerPhoneAccount()
        providerMessages.start()
    }

    /** A deleted conversation takes its pictures with it. */
    fun deleteMessageThread(threadKey: String) {
        val gone = voipMessageRepository.getMessagesForThread(threadKey, Int.MAX_VALUE).map { it.id }
        voipMessageRepository.deleteThread(threadKey)
        providerMessages.forget(gone)
    }

    companion object {
        private const val TAG = "EvenStevenApp"

        lateinit var instance: EvenStevenApp
            private set
    }
}
