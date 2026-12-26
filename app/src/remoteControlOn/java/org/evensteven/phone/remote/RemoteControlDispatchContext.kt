package org.evensteven.phone.remote

/**
 * Marks the dynamic extent of a remote-control (API) dispatch so downstream
 * call-placement code can distinguish an API-originated dial from a user
 * touch (#489 P5).
 *
 * The remote-control dispatcher executes semantics actions on the main
 * thread, so this context is confined to the main thread and backed by a
 * [ThreadLocal] rather than global mutable state. The ordinary touch path
 * never sets it: [isRemoteDispatch] defaults to `false`, which is the
 * fail-closed value (an unmarked dial is treated as user-originated and keeps
 * today's behavior, including emergency-cellular routing).
 *
 * Callers dispatching a remote tap MUST wrap the whole dispatch (including
 * the semantics action that may eventually reach
 * `UnifiedCallCoordinator.placeCall`) with [withRemoteDispatch]. The wrapper
 * is nest-safe: it restores the previous value, including when the block
 * throws.
 */
object RemoteControlDispatchContext {

    private val remoteDispatch = ThreadLocal<Boolean>()

    /**
     * Runs [block] with the remote-dispatch marker set to `true` and restores
     * the previous value afterwards (also on exception). Nested calls restore
     * each enclosing value. Main-thread use only.
     */
    fun <T> withRemoteDispatch(block: () -> T): T {
        val previous = remoteDispatch.get()
        remoteDispatch.set(true)
        return try {
            block()
        } finally {
            remoteDispatch.set(previous)
        }
    }

    /** `true` only inside [withRemoteDispatch]; `false` otherwise (fail-closed). */
    fun isRemoteDispatch(): Boolean = remoteDispatch.get() == true
}
