package org.evensteven.phone.push

/**
 * The set of wake providers this process knows, keyed by [PushProviderId].
 *
 * Pure in-memory bookkeeping, no Android and no policy beyond identity:
 * - a duplicate id is rejected, never replaced (two providers must never
 *   fight over one persisted choice or one wake route);
 * - an unknown id is reported as unavailable with a visible reason, never
 *   silently mapped onto another provider;
 * - providers stay registered even while unavailable, so the settings can
 *   show "no distributor installed" instead of hiding the choice.
 */
class PushProviderRegistry(providers: Iterable<PushProvider> = emptyList()) {

    private val providersById = LinkedHashMap<PushProviderId, PushProvider>()

    init {
        for (provider in providers) {
            require(register(provider)) { "duplicate push provider id: ${provider.id.value}" }
        }
    }

    /** Adds [provider]; false when its id is already registered (no replacement). */
    fun register(provider: PushProvider): Boolean {
        if (providersById.containsKey(provider.id)) return false
        providersById[provider.id] = provider
        return true
    }

    /** The provider registered under [id], or null when there is none. */
    fun get(id: PushProviderId): PushProvider? = providersById[id]

    fun ids(): Set<PushProviderId> = providersById.keys.toSet()

    /** Every registered provider, available or not, in registration order. */
    fun registered(): List<PushProvider> = providersById.values.toList()

    /** Only the providers whose [PushProvider.availability] is Available. */
    fun available(): List<PushProvider> =
        providersById.values.filter { it.availability() == PushProviderAvailability.Available }

    /** Availability for any id, including one that was never registered. */
    fun availabilityOf(id: PushProviderId): PushProviderAvailability =
        providersById[id]?.availability()
            ?: PushProviderAvailability.Unavailable("Push provider not available: ${id.value}")

    /** State for any id; an unknown provider reports it visibly instead of throwing. */
    fun stateOf(id: PushProviderId): PushRuntimeState =
        providersById[id]?.state()
            ?: PushRuntimeState(active = false, statusDetail = "Push provider not available: ${id.value}")

    /** Runs the TEST wake of [id]; false when the provider is missing or unavailable. */
    fun testWake(id: PushProviderId): Boolean = providersById[id]?.testWake() == true
}
