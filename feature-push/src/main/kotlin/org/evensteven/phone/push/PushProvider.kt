package org.evensteven.phone.push

/**
 * One wake provider behind the single provider interface (#19 slice 7, #597).
 *
 * A provider is a wake transport the user can choose in the settings:
 * a UnifiedPush distributor, the direct ntfy stream, or (where the build has
 * it) Google's push. The interface is pure JVM on purpose: `:feature-push`
 * stays a plain JVM leaf, so Android specifics (distributor discovery,
 * FCM bootstrap) live in adapters outside this module.
 *
 * Providers do not own the wake state machine: every inbound event is
 * delivered into the existing [PushProviderHost] (implemented by
 * [PushSession]) so the historical wake path, the cancel/decrypt rules and
 * the [PushWakeCallbacks] side effects stay exactly where they were.
 */
interface PushProvider {

    /** Stable identity, used as the registry key and persisted user choice. */
    val id: PushProviderId

    /** What family of transport this is; the choice UI groups by it. */
    val kind: PushProviderKind

    /**
     * Whether this provider can work right now (distributor installed,
     * configuration valid). An unavailable provider still reports a state;
     * it is never silently replaced by another one.
     */
    fun availability(): PushProviderAvailability

    /** Latest runtime state published for this provider. */
    fun state(): PushRuntimeState

    /** Start or update this provider's transport. */
    fun start()

    /** Stop this provider's transport. */
    fun stop()

    /**
     * The settings TEST button: prove the wake path by delivering exactly one
     * synthetic wake through [PushProviderHost]. Returns false (and delivers
     * nothing) while [availability] is not [PushProviderAvailability.Available].
     */
    fun testWake(): Boolean

    /** Deliver one inbound transport event into the shared wake path. */
    fun deliver(event: PushProviderEvent)
}

/** Identity of one wake provider. */
@JvmInline
value class PushProviderId(val value: String) {
    init {
        require(value.isNotBlank()) { "push provider id must not be blank" }
    }

    companion object {
        val UNIFIED_PUSH = PushProviderId("unifiedpush")
        val DIRECT_NTFY = PushProviderId("direct-ntfy")
        val GOOGLE = PushProviderId("google")
    }
}

enum class PushProviderKind {
    UNIFIED_PUSH,
    DIRECT_NTFY,
    GOOGLE,
}

/**
 * User-visible availability of a provider. [reason] is a short category
 * line, never message content or endpoint material.
 */
sealed interface PushProviderAvailability {
    data object Available : PushProviderAvailability
    data class Unavailable(val reason: String) : PushProviderAvailability
    data class NeedsConfiguration(val reason: String) : PushProviderAvailability
}

/** One inbound event from a provider's transport. */
sealed interface PushProviderEvent {

    /** A bare wake: something arrived, wake SIP. */
    data object Wake : PushProviderEvent

    /**
     * An opaque provider payload. [PushSession] applies the existing
     * decrypt/cancel rules before waking; providers never interpret it.
     */
    class Message(val payload: ByteArray) : PushProviderEvent
}

/**
 * The existing wake path as a provider sees it. [PushSession] is the only
 * production implementation; providers call it instead of duplicating wake,
 * scheduling, wake-lock or callback logic. Tests use a recording fake.
 */
interface PushProviderHost {

    /** Latest published runtime state (the session's [PushRuntimeState]). */
    val state: PushRuntimeState

    fun startOrUpdate()

    fun stop()

    /** Historical wake path: wake lock, lastWakeAt, log, SIP service, wake callback. */
    fun deliverWake()

    /** Historical UnifiedPush message path: decrypt/cancel rules, then wake. */
    fun deliverMessage(payload: ByteArray)
}

/** The provider that backs a push mode; the mode stays the persisted choice. */
val PushMode.pushProviderId: PushProviderId
    get() = when (this) {
        PushMode.UNIFIED_PUSH -> PushProviderId.UNIFIED_PUSH
        PushMode.DIRECT_NTFY -> PushProviderId.DIRECT_NTFY
    }

/**
 * Status categories shared by the session and the provider adapters, so a
 * provider's availability and the session's published state cannot drift.
 */
object PushStatusText {
    const val NO_DISTRIBUTOR = "No UnifiedPush distributor installed"
    const val INVALID_NTFY_SERVER = "Invalid ntfy server URL"
    const val NTFY_SERVER_NOT_CONFIGURED = "ntfy server URL not configured"
}
