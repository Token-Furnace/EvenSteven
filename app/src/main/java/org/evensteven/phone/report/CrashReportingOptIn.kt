package org.evensteven.phone.report

import android.content.Context
import java.io.File

/**
 * Issue #828: "offer a report after a crash or freeze" is off until the user
 * turns it on. While it is off nothing is recorded, the system's exit history
 * is not read and no prompt appears. Turning it off deletes what was recorded.
 */
object CrashReportingOptIn {

    private const val PREFS = "crash_reporting"
    private const val KEY_ENABLED = "enabled"

    fun isEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        // commit, not apply: a crash right after the choice must respect it.
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).commit()
        if (enabled) {
            start(context)
        } else {
            deleteRecords(CrashCapture.crashDir(context))
            CrashPromptState.consumed()
        }
    }

    /** App start, and right after opting in. Does nothing while opted out. */
    fun start(context: Context) {
        if (!isEnabled(context)) return
        CrashCapture.install(context)
        CrashPromptState.bind(context)
        // First run only sets the "seen up to here" mark, so deaths from
        // before the opt-in are never offered.
        ProcessExitReader.readUnseen(context)
        // Deletes a record older than a week, also when no screen asks for it.
        LastFailure.read(CrashCapture.crashDir(context))
    }

    /** Everything recorded, including the "seen up to here" mark. */
    internal fun deleteRecords(dir: File) {
        dir.listFiles()?.forEach { it.delete() }
    }
}
