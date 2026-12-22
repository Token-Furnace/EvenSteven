package org.evensteven.phone.network

import java.io.File

/** The restored node state could not be put in place; the previous state and settings are unchanged. */
class NodeStateWriteException : Exception("node state not written")

/**
 * The one ordered path that swaps the Tailscale node state during a settings restore (#783):
 * stop the node, replace the file, apply the other settings, start again. The caller runs it on
 * the lifecycle thread, so no start or reconnect can slip in between.
 *
 * All or nothing: when the node does not stop or the file cannot be written, no setting is
 * touched; when the settings cannot be applied, the previous node state is put back.
 */
internal object NodeStateReplacement {
    fun <T> run(
        file: File,
        bytes: ByteArray,
        stop: () -> Boolean,
        applySettings: () -> T,
        onApplied: () -> Unit,
        start: () -> Unit,
    ): T {
        var previous: ByteArray? = null
        try {
            if (!stop()) throw NodeStateWriteException()
            previous = try {
                if (file.isFile) file.readBytes() else null
            } catch (_: java.io.IOException) {
                throw NodeStateWriteException()
            }
            if (!AtomicFileWrite.writeAtomically(file, bytes)) throw NodeStateWriteException()
            val result = try {
                applySettings()
            } catch (failure: Exception) {
                val old = previous
                if (old != null) AtomicFileWrite.writeAtomically(file, old) else file.delete()
                throw failure
            }
            onApplied()
            return result
        } finally {
            previous?.fill(0)
            // Its failure shows in the node status; it must not hide the outcome of the restore.
            runCatching(start)
        }
    }
}
