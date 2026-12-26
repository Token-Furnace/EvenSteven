package org.evensteven.phone.remote

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * The one answer to "is remote control allowed?". The Settings switch shows
 * [allowed] and every request is checked with [refresh].
 *
 * Permission is the marker file, so it survives a restart and
 * `scripts/es-remote pair` can grant it. It is separate from a session: a
 * session that ends (idle, `session.stop`) leaves the permission as it is,
 * and no request can turn it on.
 */
class RemoteControlPermission(private val marker: File) {

    /** The user said no but the marker could not be deleted: still no. */
    private var revoked = false

    private val _allowed = MutableStateFlow(marker.isFile)
    val allowed: StateFlow<Boolean> = _allowed.asStateFlow()

    /** Reads the marker again and returns the current answer. */
    @Synchronized
    fun refresh(): Boolean {
        val present = marker.isFile
        if (!present) revoked = false
        _allowed.value = present && !revoked
        return _allowed.value
    }

    /** Switch on. Stays off if the marker cannot be written. */
    @Synchronized
    fun allow() {
        revoked = false
        runCatching {
            marker.parentFile?.mkdirs()
            marker.writeText("enabled\n")
        }
        refresh()
    }

    /** Switch off: refused from now on, also if the delete fails. */
    @Synchronized
    fun revoke() {
        revoked = true
        runCatching { marker.delete() }
        refresh()
    }
}
