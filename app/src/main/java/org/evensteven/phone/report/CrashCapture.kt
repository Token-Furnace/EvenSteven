package org.evensteven.phone.report

import android.content.Context
import android.os.Build
import org.evensteven.phone.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Issue #828: bounded local crash capture. No network, no uploads. Runs only
 * after the user opted in ([CrashReportingOptIn]).
 *
 * Coverage: uncaught Java/Kotlin exceptions. Freezes (ANR), native crashes and
 * kills come from the system's exit history instead ([ProcessExitReader],
 * Android 11+).
 *
 * Why not ACRA (5.14.2, Apache-2.0, looked at first): its stack trace field
 * holds exception messages, it ends the process itself and sends from a second
 * ":acra" process, which would start this app's calling stack twice, its dialog
 * does not show the report, and it does not see freezes. The parts left over
 * would be this one handler.
 *
 * The handler writes ONE sanitized record to app-private storage, chains to
 * the previous handler afterwards, and never throws: capture must never turn
 * a crash into a second failure. The write is small and wrapped so a storage
 * failure cannot break the crash path.
 */
object CrashCapture {

    private const val DIR_NAME = "report-crash"
    private const val RECORD_FILE = "last-crash.json"
    private const val HISTORY_FILE = "history.json"
    private const val PENDING_FILE = "pending-crash.json"
    private const val HOUR_MS = 3_600_000L

    /** Install once at app start (EvenStevenApp.onCreate). */
    fun install(context: Context) {
        val app = context.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        if (prev is CaptureHandler) return // already installed
        val dir = crashDir(context)
        Thread.setDefaultUncaughtExceptionHandler(
            CaptureHandler(
                prev = prev,
                enabled = { CrashReportingOptIn.isEnabled(app) },
                writeRecord = { writeRecordFile(dir, it) },
                setPending = { writePendingFile(dir, it) },
                shouldPrompt = { nowMs -> !suppressPrompt(readHistory(dir), nowMs) },
                buildRecord = { nowMs, throwable ->
                    CrashRecord(
                        buildVersion = BuildConfig.VERSION_NAME,
                        buildCode = BuildConfig.VERSION_CODE,
                        apiLevel = Build.VERSION.SDK_INT,
                        errorClassSimpleName = throwable.javaClass.simpleName,
                        errorClassPackage = throwable.javaClass.getPackage()?.name ?: "",
                        frames = StackLines.ofThrowable(throwable),
                        timestampMs = nowMs,
                        crashLoopCounter = recordCrashTimestamp(dir, nowMs),
                    )
                },
            )
        )
    }

    fun crashDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    /** Crashes inside the last hour, this one included. */
    fun crashesWithinHour(timestamps: List<Long>, nowMs: Long, windowMs: Long = HOUR_MS): Int =
        timestamps.count { nowMs - it <= windowMs }

    fun suppressPrompt(timestamps: List<Long>, nowMs: Long, windowMs: Long = HOUR_MS): Boolean =
        crashesWithinHour(timestamps, nowMs, windowMs) >= 3

    internal class CaptureHandler(
        internal val prev: Thread.UncaughtExceptionHandler?,
        private val enabled: () -> Boolean = { true },
        private val writeRecord: (CrashRecord) -> Boolean,
        private val setPending: (Boolean) -> Unit,
        private val shouldPrompt: (Long) -> Boolean,
        private val buildRecord: (Long, Throwable) -> CrashRecord,
    ) : Thread.UncaughtExceptionHandler {

        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            val nowMs = System.currentTimeMillis()
            try {
                if (enabled()) {
                    val record = buildRecord(nowMs, throwable)
                    writeRecord(record)
                    // false also withdraws an unanswered prompt: no prompt loop.
                    setPending(shouldPrompt(nowMs))
                }
            } catch (_: Throwable) {
                // failure-safe: capture must never break the crash path
            }
            prev?.uncaughtException(thread, throwable)
                ?: thread.threadGroup?.uncaughtException(thread, throwable)
        }
    }

    // ---- app-private JSON files (small, atomic-ish single writes) ----

    internal fun readHistory(dir: File): List<Long> = runCatching {
        val raw = File(dir, HISTORY_FILE).readText()
        JSONArray(raw).let { arr -> List(arr.length()) { arr.getLong(it) } }
    }.getOrDefault(emptyList())

    internal fun recordCrashTimestamp(dir: File, nowMs: Long): Int {
        val recent = readHistory(dir).filter { nowMs - it <= HOUR_MS } + nowMs
        val pruned = recent.takeLast(50)
        File(dir, HISTORY_FILE).writeText(JSONArray(pruned).toString())
        return pruned.size
    }

    internal fun writeRecordFile(dir: File, record: CrashRecord): Boolean = runCatching {
        val json = JSONObject()
            .put("buildVersion", record.buildVersion)
            .put("buildCode", record.buildCode)
            .put("apiLevel", record.apiLevel)
            .put("errorClassSimpleName", record.errorClassSimpleName)
            .put("errorClassPackage", record.errorClassPackage)
            .put("frames", JSONArray(record.frames))
            .put("timestampMs", record.timestampMs)
            .put("crashLoopCounter", record.crashLoopCounter)
        File(dir, RECORD_FILE).writeText(json.toString())
        true
    }.getOrDefault(false)

    internal fun writePendingFile(dir: File, pending: Boolean) = runCatching {
        val json = JSONObject().put("pending", pending).put("atMs", System.currentTimeMillis())
        File(dir, PENDING_FILE).writeText(json.toString())
    }.getOrDefault(Unit)

    internal fun readLastRecord(dir: File): CrashRecord? = runCatching {
        val json = JSONObject(File(dir, RECORD_FILE).readText())
        val framesArr = json.getJSONArray("frames")
        CrashRecord(
            buildVersion = json.getString("buildVersion"),
            buildCode = json.getInt("buildCode"),
            apiLevel = json.getInt("apiLevel"),
            errorClassSimpleName = json.getString("errorClassSimpleName"),
            errorClassPackage = json.getString("errorClassPackage"),
            frames = List(framesArr.length()) { framesArr.getString(it) },
            timestampMs = json.getLong("timestampMs"),
            crashLoopCounter = json.getInt("crashLoopCounter"),
        )
    }.getOrNull()

    internal fun deleteRecord(dir: File): Boolean = File(dir, RECORD_FILE).delete()

    /** Persisted pending-crash flag; cleared once the user answered (CrashPromptState). */
    internal fun readPending(dir: File): Boolean = runCatching {
        JSONObject(File(dir, PENDING_FILE).readText()).optBoolean("pending", false)
    }.getOrDefault(false)

    fun clearPending(dir: File): Boolean = File(dir, PENDING_FILE).delete()
}
