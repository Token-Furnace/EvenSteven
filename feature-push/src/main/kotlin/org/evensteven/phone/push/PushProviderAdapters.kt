package org.evensteven.phone.push

/**
 * UnifiedPush distributors behind [PushProvider].
 *
 * This adapter adds no transport logic of its own: start/stop go through the
 * existing [PushProviderHost] (which still dispatches on [PushSettingsProvider.pushMode]),
 * and inbound events go through the same [PushProviderHost] the Android
 * receiver/host path already uses. Availability only mirrors the check the
 * session already does: a configured distributor, or one discovered through
 * the existing connector ops.
 */
class UnifiedPushProvider(
    private val host: PushProviderHost,
    private val settings: PushSettingsProvider,
    private val unifiedPush: PushUnifiedPushOps,
) : PushProvider {

    override val id: PushProviderId = PushProviderId.UNIFIED_PUSH
    override val kind: PushProviderKind = PushProviderKind.UNIFIED_PUSH

    override fun availability(): PushProviderAvailability {
        val distributor = settings.pushDistributorPackage.ifBlank {
            unifiedPush.discoverDistributorPackage()
        }
        return if (distributor.isBlank()) {
            PushProviderAvailability.Unavailable(PushStatusText.NO_DISTRIBUTOR)
        } else {
            PushProviderAvailability.Available
        }
    }

    override fun state(): PushRuntimeState = host.state

    override fun start() {
        if (settings.pushMode == PushMode.UNIFIED_PUSH) host.startOrUpdate()
    }

    override fun stop() {
        if (settings.pushMode == PushMode.UNIFIED_PUSH) host.stop()
    }

    override fun testWake(): Boolean {
        if (availability() != PushProviderAvailability.Available) return false
        host.deliverWake()
        return true
    }

    override fun deliver(event: PushProviderEvent) {
        when (event) {
            PushProviderEvent.Wake -> host.deliverWake()
            is PushProviderEvent.Message -> host.deliverMessage(event.payload)
        }
    }
}

/**
 * The direct ntfy SSE stream behind [PushProvider].
 *
 * Start/stop still go through [PushProviderHost]; the SSE client, its
 * signature dedupe and reconnect rules stay in [PushSession]. ntfy messages
 * carry no wake semantics beyond "something arrived", so both event kinds
 * take the historical bare wake path.
 */
class DirectNtfyProvider(
    private val host: PushProviderHost,
    private val settings: PushSettingsProvider,
) : PushProvider {

    override val id: PushProviderId = PushProviderId.DIRECT_NTFY
    override val kind: PushProviderKind = PushProviderKind.DIRECT_NTFY

    override fun availability(): PushProviderAvailability {
        val raw = settings.pushNtfyServerUrl
        if (raw.isBlank()) {
            return PushProviderAvailability.NeedsConfiguration(PushStatusText.NTFY_SERVER_NOT_CONFIGURED)
        }
        if (PushConfigHelper.normalizeNtfyServerUrl(raw).isEmpty()) {
            return PushProviderAvailability.Unavailable(PushStatusText.INVALID_NTFY_SERVER)
        }
        return PushProviderAvailability.Available
    }

    override fun state(): PushRuntimeState = host.state

    override fun start() {
        if (settings.pushMode == PushMode.DIRECT_NTFY) host.startOrUpdate()
    }

    override fun stop() {
        if (settings.pushMode == PushMode.DIRECT_NTFY) host.stop()
    }

    override fun testWake(): Boolean {
        if (availability() != PushProviderAvailability.Available) return false
        host.deliverWake()
        return true
    }

    override fun deliver(event: PushProviderEvent) {
        host.deliverWake()
    }
}
