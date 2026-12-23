package org.evensteven.phone.report

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Issue #828: whether the crash prompt is due. [CrashCapture] and
 * [ProcessExitReader] persist the flag; MainActivity reads it once per
 * foreground and its CrashPromptHost shows the prompt.
 */
object CrashPromptState {

    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    private var dir: File? = null

    fun bind(context: Context) = bind(CrashCapture.crashDir(context))

    internal fun bind(crashDir: File) {
        dir = crashDir
    }

    /** MainActivity.onStart: read the persisted flag once on foreground. */
    fun foregroundReadOnce(): Boolean {
        val d = dir ?: return false
        val seen = CrashCapture.readPending(d)
        CrashCapture.clearPending(d)
        // Only ever switched on here: turning the phone starts the activity again,
        // and that must not take away a prompt nobody has answered yet.
        if (seen) _pending.value = true
        return seen
    }

    /** "Not now": forget the recorded death as well. */
    fun discard() {
        dir?.let(LastFailure::discard)
        consumed()
    }

    fun consumed() {
        _pending.value = false
    }
}
