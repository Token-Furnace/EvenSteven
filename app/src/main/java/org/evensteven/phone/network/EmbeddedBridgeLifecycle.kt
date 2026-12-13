package org.evensteven.phone.network

/**
 * Start and shutdown run on the manager's serial dispatcher. Network callbacks
 * can also read isActive. Only an explicit start may first touch the native bridge.
 */
internal class EmbeddedBridgeLifecycle(private val enabled: () -> Boolean) {
    private var needsCleanup = false
    @Volatile private var started = false

    val isActive: Boolean get() = started && enabled()

    fun start(action: () -> Unit) {
        if (!enabled()) return
        // A partially initialized bridge may still require cleanup if start throws.
        needsCleanup = true
        started = true
        try {
            action()
        } catch (failure: Throwable) {
            started = false
            throw failure
        }
    }

    fun shutdown(action: () -> Unit) {
        if (!needsCleanup) return
        started = false
        // The setting may already be off. Still shut down a previously started bridge.
        action()
        needsCleanup = false
    }
}
