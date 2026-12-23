package org.evensteven.phone.ring

/** One incoming call that rings now. */
data class RingingCall(
    val owner: String,
    val transport: RingTransport,
    val accountKey: String,
    val lineLabel: String,
    /** The line's own settings make a sound or vibrate. */
    val hasAlert: Boolean,
    /** Telecom rings for this SIM call, so the app must not. */
    val rungByTelecom: Boolean = false,
    /** Rings with the tone for unwanted callers. */
    val screeningTone: Boolean = false,
    /** Silenced by call screening. */
    val quiet: Boolean = false,
)

/**
 * The calls that ring at the same time, at most one per transport, and which of
 * them is heard: the newest one that makes a sound and was not silenced. When it
 * ends, the one before it is heard again.
 *
 * Telecom rings only for a SIM call that came in alone. It starts its ringer for
 * the first ringing call and not again for a second one, and a SIP call of this
 * app counts as the first although Telecom plays nothing for it. So the app rings
 * for a SIM call that joins another ringing call.
 */
class RingingCalls {
    private val calls = ArrayList<RingingCall>()
    private val silenced = LinkedHashSet<String>()

    val heard: RingingCall?
        get() = calls.lastOrNull { it.hasAlert && it.owner !in silenced }

    val rungByTelecom: Boolean get() = calls.any { it.rungByTelecom }

    fun isEmpty(): Boolean = calls.isEmpty()

    fun has(owner: String): Boolean = calls.any { it.owner == owner }

    fun find(owner: String, accountKey: String): RingingCall? =
        calls.firstOrNull { it.owner == owner && it.accountKey == accountKey }

    /** Whether a call on another line than [transport]'s rings, heard or not. */
    fun anotherRings(transport: RingTransport): Boolean = calls.any { it.transport != transport }

    fun isSilenced(owner: String): Boolean = owner in silenced

    /** [call] replaces the one of its transport. A call that was silenced stays silenced. */
    fun add(call: RingingCall) {
        calls.removeAll { it.transport == call.transport }
        calls += call
    }

    fun remove(owner: String) {
        calls.removeAll { it.owner == owner }
    }

    fun clear() = calls.clear()

    fun silence(owner: String) {
        silenced += owner
        while (silenced.size > MAX_SILENCED) silenced -= silenced.first()
    }

    /** The user wants quiet: that means every call that rings now. */
    fun silenceAll() = calls.forEach { silence(it.owner) }

    /** Telecom was told to stop, so from now on the app rings for its call. */
    fun takeOverFromTelecom() = calls.replaceAll { it.copy(rungByTelecom = false) }

    private companion object {
        const val MAX_SILENCED = 16
    }
}
