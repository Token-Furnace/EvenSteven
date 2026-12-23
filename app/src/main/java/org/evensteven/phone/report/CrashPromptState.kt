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

    /**
     * MainActivity.onStart. The flag stays on disk until the user answers, so a
     * prompt held back by a call survives the end of the process.
     */
    fun onForeground(): Boolean {
        val d = dir ?: return false
        // Reading the record also deletes one that is older than a week.
        val seen = LastFailure.read(d) != null && CrashCapture.readPending(d)
        _pending.value = seen
        return seen
    }

    /** "Not now": forget the recorded death as well. */
    fun discard() {
        dir?.let(LastFailure::discard)
        consumed()
    }

    /** The user answered the prompt, or opted out. */
    fun consumed() {
        dir?.let(CrashCapture::clearPending)
        _pending.value = false
    }
}
