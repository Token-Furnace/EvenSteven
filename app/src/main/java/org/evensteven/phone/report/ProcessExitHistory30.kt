package org.evensteven.phone.report

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import androidx.annotation.RequiresApi

/**
 * Issue #828: the API-30 exit-history query, isolated so no
 * ApplicationExitInfo reference is reachable from pre-30 code paths
 * (minSdk 26). [ProcessExitReader] dispatches here ONLY when SDK_INT >= 30
 * and hands the result to the pure [ProcessExitReader.consumeSnapshots].
 *
 * Reads only allowlisted fields (reason/timestamp/status/importance/pid for
 * the live-self filter) and, for a freeze, the main thread's stack lines
 * ([StackLines.ofAnrTrace]). Description strings, process names, pss/rss,
 * uid/user handles and processStateSummary bytes are never read.
 */
@RequiresApi(30)
object ProcessExitHistory30 {

    private const val MAX_EXITS = 20

    /** Bounded query (maxNum 20, pid 0 = all). null on any failure. */
    fun query(context: Context): List<ProcessExitReader.ExitSnapshot>? = runCatching {
        queryChecked(context)
    }.getOrNull()

    private fun queryChecked(context: Context): List<ProcessExitReader.ExitSnapshot> {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return emptyList()
        val exits: List<ApplicationExitInfo> =
            manager.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXITS) ?: emptyList()
        return exits.map {
            ProcessExitReader.ExitSnapshot(
                reason = it.reason,
                timestampMs = it.timestamp,
                status = it.status,
                importance = it.importance,
                pid = it.pid,
                readFrames = { anrFrames(it) },
            )
        }
    }

    private fun anrFrames(exit: ApplicationExitInfo): List<String> {
        if (exit.reason != ApplicationExitInfo.REASON_ANR) return emptyList()
        return runCatching {
            exit.traceInputStream?.bufferedReader()?.useLines(StackLines::ofAnrTrace)
        }.getOrNull() ?: emptyList()
    }
}
