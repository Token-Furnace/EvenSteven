package org.evensteven.phone.sip

/** The SDK can report state inline, before it returns the outgoing call handle. */
internal class OutgoingInvite<C : Any> {
    private class Event<C>(val call: C, val terminal: Boolean, val deliver: () -> Unit)

    private var pending: MutableList<Event<C>>? = null
    val active: Boolean get() = pending != null

    // An ended call still owns its Released callback until its stored entry is removed.
    // Only an unbound call can belong to the invite currently being created.
    fun dispatchState(call: C, terminal: Boolean, storedKeyOf: (C) -> String?, deliver: () -> Unit) {
        if (active && storedKeyOf(call) == null) defer(call, terminal, deliver)
        else deliver()
    }

    fun defer(call: C, terminal: Boolean = false, deliver: () -> Unit) {
        checkNotNull(pending).add(Event(call, terminal, deliver))
    }

    fun start(
        create: () -> C?,
        bind: (C) -> Unit,
        matches: (C) -> Boolean,
        terminal: (C) -> Boolean,
        publish: () -> Unit
    ): C? {
        if (active) return null
        val events = mutableListOf<Event<C>>()
        pending = events
        val call = try {
            create()
        } finally {
            pending = null
        } ?: return null

        // Bind first so recreated SDK wrappers use the engine's normal identity checks.
        bind(call)
        val mine = events.filter { matches(it.call) }
        if (terminal(call) || mine.any { it.terminal }) return null

        // The coordinator must own the key before it can accept ringing or audio events.
        publish()
        mine.forEach { it.deliver() }
        return call
    }
}
