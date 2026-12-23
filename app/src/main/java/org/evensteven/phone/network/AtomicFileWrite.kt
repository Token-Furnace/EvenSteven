package org.evensteven.phone.network

import java.io.File
import java.io.FileOutputStream

/**
 * Atomic replacement of a small state file (issue #783 follow-up): write a temp file in the
 * same directory, fsync it, then rename over the target. A failure before the rename leaves
 * the old file byte-for-byte intact. The temp file is owner-only, like the node state it
 * carries. Pure java.io so it is unit-testable on the JVM.
 */
internal object AtomicFileWrite {
    fun writeAtomically(target: File, bytes: ByteArray): Boolean {
        val dir = target.parentFile ?: return false
        if (!dir.exists() && !dir.mkdirs()) return false
        val tmp = File(dir, target.name + ".tmp")
        return try {
            // Owner-only before the first secret byte is in it.
            tmp.delete()
            if (!tmp.createNewFile()) return false
            tmp.setReadable(false, false)
            tmp.setWritable(false, false)
            if (!tmp.setReadable(true, true) || !tmp.setWritable(true, true)) {
                tmp.delete()
                return false
            }
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (tmp.renameTo(target)) {
                true
            } else {
                tmp.delete()
                false
            }
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }
}
