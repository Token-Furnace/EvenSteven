package org.evensteven.phone.report

import android.content.Context
import android.os.Build
import android.os.Process
import androidx.annotation.ChecksSdkIntAtLeast
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.data.UnexpectedExitCategory
import org.evensteven.phone.data.UnexpectedExitMapping
import org.evensteven.phone.data.UnexpectedExitRecord
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Issue #828: process-exit history reader (API 30+). Unseen
 * prompt-worthy deaths are deduped by a persisted watermark; pre-install
 * history never prompts.
 *
 * PROMPT POLICY (newest-only, explicit): when several unseen prompt-worthy
 * deaths arrive in one launch, only the NEWEST unseen record is persisted to
 * exit-record.json and evaluated for the single pending prompt; older unseen
 * deaths are consumed by the watermark advance and deliberately dropped (one
 * boolean pending dialog, one report per foreground). The returned list still
 * carries every unseen record for logging only — the app discards it. This
 * KDoc no longer claims one prompt per death.
 *
 * Threading: safe to call off-main. The binder query lives in
 * [ProcessExitHistory30] and is only dispatched when SDK_INT >= 30; failures
 * return empty and never throw, so startup cannot break.
 *
 * Explicitly NOT stored anywhere: raw trace streams, the system description
 * string, process name, pss/rss, uid/user handle and processStateSummary
 * bytes (issue #828 allowlist).
 *
 * System notes: exit history is persisted by the system
 * (/data/system/procexitstore), survives reboot, is cleared by uninstall and
 * KEPT across in-place updates; `am clear-exit-info <pkg>` resets it for
 * device tests.
 */
object ProcessExitReader {

    private const val WATERMARK_FILE = "exit-watermark.json"
    private const val EXIT_RECORD_FILE = "exit-record.json"
    private const val EXIT_HISTORY_FILE = "exit-history.json"
    private const val HOUR_MS = 3_600_000L
    private const val SAME_DEATH_WINDOW_MS = 60_000L

    /** Persisted watermark state. */
    internal data class ExitWatermark(val atMs: Long, val seeded: Boolean)

    /**
     * Read unseen prompt-worthy process exits, persisting watermark / exit
     * history / exit record / pending side effects. Empty list on API < 30,
     * on any failure, on seeding, and on a corrupt watermark (suppressed
     * launch) — never throws.
     */
    fun readUnseen(context: Context): List<UnexpectedExitRecord> = runCatching {
        readUnseenChecked(context)
    }.getOrDefault(emptyList())

    private fun readUnseenChecked(context: Context): List<UnexpectedExitRecord> {
        if (!shouldQuery()) return emptyList()
        val dir = CrashCapture.crashDir(context)
        val snapshots = ProcessExitHistory30.query(context) ?: return emptyList()
        return consumeSnapshots(dir, snapshots, Process.myPid(), System.currentTimeMillis())
    }

    /**
     * One exit's allowlisted query fields (no Android types), produced by
     * [ProcessExitHistory30] and consumed purely here.
     */
    data class ExitSnapshot(
        val reason: Int,
        val timestampMs: Long,
        val status: Int,
        val importance: Int,
        val pid: Int,
        /** Freeze stack lines; called only for the one death that is recorded. */
        val readFrames: () -> List<String> = { emptyList() },
    )

    /**
     * Pure dispatch body: filter live-self records, map, watermark, unseen,
     * prompt side effects. Testable without Android; [myPid] drives the
     * live-self filter so a GWP-ASan recoverable record for our own live pid
     * can never prompt.
     */
    internal fun consumeSnapshots(
        dir: File,
        snapshots: List<ExitSnapshot>,
        myPid: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<UnexpectedExitRecord> {
        val deaths = snapshots.filter { isDeathOfAnotherProcess(it.pid, myPid) }
        // build/API fields are stamped at READ time (current build/device), not
        // at death — an updated build re-reads an old death under the new ids.
        val records = deaths.mapNotNull { snapshot ->
            UnexpectedExitMapping.fromReason(
                reason = snapshot.reason,
                timestampMs = snapshot.timestampMs,
                status = snapshot.status,
                importance = snapshot.importance,
                buildVersion = BuildConfig.VERSION_NAME,
                buildCode = BuildConfig.VERSION_CODE,
                apiLevel = Build.VERSION.SDK_INT,
            )
        }
        // Every exit's timestamp (all reasons, prompt-worthy or not) drives the
        // watermark: the history cursor must consume non-prompt exits too, or a
        // suppressed/ignored death older than the cursor would re-prompt on the
        // next launch, and pre-install history could stay "unseen" forever.
        val allTimestamps = deaths.map { it.timestampMs }
        val watermark = readValidWatermark(dir)
        if (watermark == null) {
            // Missing file (first run) or corrupt/invalid cursor: seed/re-seed to
            // max(now, newest seen) so pre-install history never prompts. A
            // corrupt cursor NEVER becomes a 0 cursor: this launch is
            // suppressed (empty result) and re-seeded atomically.
            seedWatermark(dir, nowMs, allTimestamps)
            return emptyList()
        }
        val unseen = UnexpectedExitMapping.unseen(records, watermark.atMs)
        if (unseen.isNotEmpty()) {
            val last = unseen.last()
            val newest = last.copy(
                frames = deaths.firstOrNull { it.timestampMs == last.timestampMs }
                    ?.readFrames?.invoke() ?: emptyList(),
            )
            // Persist the newest unseen record FIRST; a failed write leaves the
            // death unseen (watermark not advanced) so the next launch retries.
            if (!writeExitRecordFile(dir, newest)) return unseen
            // Decision BEFORE any exit-history write: prior history only, so the
            // current unseen deaths are counted exactly once (never twice) even
            // when a retry re-sees them after a failed step below.
            val exitHistoryBefore = readExitHistory(dir)
            val jvmRecord = CrashCapture.readLastRecord(dir)
            val allowed = exitPromptAllowed(dir, jvmRecord, newest, unseen, exitHistoryBefore, nowMs)
            var pendingOk = true
            if (allowed) {
                CrashCapture.writePendingFile(dir, true)
                pendingOk = CrashCapture.readPending(dir)
            }
            // pending write failed: do NOT append history, do NOT advance — the
            // deaths stay unseen AND unrecorded, so the next-launch retry counts
            // them once instead of double-counting persisted history + unseen.
            if (!pendingOk) return unseen
            // Suppression decision consumed (allowed=false: same-death/loop-guard)
            // or pending write succeeded: persist all unseen exit timestamps now,
            // after the decision, so a failed pending write never leaves them
            // recorded while still unseen.
            if (!recordExitTimestamps(dir, unseen.map { it.timestampMs })) return unseen
        }
        advanceWatermark(dir, watermark.atMs, allTimestamps)
        return unseen
    }

    /** Dispatch: the API-30 query only runs on API 30+ devices. */
    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    internal fun shouldQuery(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= Build.VERSION_CODES.R

    /**
     * Prompt decision for the newest unseen exit death.
     *
     * 1. Double-prompt guard over the JVM timestamp WINDOW: any JVM crash
     *    timestamp within [SAME_DEATH_WINDOW_MS] of the exit death counts as the
     *    same death (first consumer wins) — this covers a matching JVM record
     *    even after it was overwritten by a newer unrelated crash, because the
     *    crash timestamp stays in the JVM history window. Limitation, documented:
     *    a genuinely different death inside the window is also guarded (the
     *    window cannot tell deaths apart).
     * 2. A newer pending JVM death wins: if the last JVM record is newer than the
     *    exit death, do not overwrite its pending prompt (still persist the exit
     *    record and advance the watermark).
     * 3. Crash-loop suppression across sources: JVM history + exit history +
     *    all current unseen timestamps, >=3 deaths inside the hour suppresses.
     */
    internal fun exitPromptAllowed(
        dir: File,
        jvmRecord: CrashRecord?,
        exit: UnexpectedExitRecord,
        unseenAll: List<UnexpectedExitRecord>,
        exitHistoryBefore: List<Long>,
        nowMs: Long,
    ): Boolean {
        val jvmTimestamps = CrashCapture.readHistory(dir)
        if (jvmTimestamps.any { kotlin.math.abs(it - exit.timestampMs) <= SAME_DEATH_WINDOW_MS }) {
            return false
        }
        if (jvmRecord != null && UnexpectedExitMapping.isSameDeath(jvmRecord.timestampMs, exit.timestampMs)) {
            return false
        }
        if (jvmRecord != null && jvmRecord.timestampMs > exit.timestampMs) {
            return false
        }
        // suppression across sources: JVM history + prior exit history + all
        // current unseen timestamps. Dedupe the combined list so a retry that
        // re-sees deaths already persisted in exit-history (crash between the
        // append and the watermark advance) can never double-count them into a
        // false >=3 suppression.
        val combined = (jvmTimestamps + exitHistoryBefore + unseenAll.map { it.timestampMs }).distinct()
        return !CrashCapture.suppressPrompt(combined, nowMs)
    }

    /**
     * Pure filter decision: a recorded pid equal to our own live pid means a
     * recoverable death record for the still-running process, not an exit;
     * pid <= 0 is not a death at all.
     */
    internal fun isDeathOfAnotherProcess(exitPid: Int, myPid: Int): Boolean =
        exitPid > 0 && exitPid != myPid

    // ---- watermark ----

    /**
     * Seed (first run) or re-seed (corrupt cursor): max(now, newest seen) so
     * pre-install history never prompts.
     */
    internal fun seedWatermark(dir: File, nowMs: Long, allTimestamps: List<Long>): Long {
        val seed = maxOf(nowMs, allTimestamps.maxOrNull() ?: 0L)
        writeWatermark(dir, atMs = seed, seeded = true)
        return seed
    }

    /**
     * Advance the watermark to the newest seen exit timestamp (all reasons,
     * not only prompt-worthy ones) so consumed history never re-prompts;
     * never regresses below the current cursor. Callers advance ONLY after the
     * record/pending writes succeeded, so a failed prompt side effect leaves
     * the death unseen for the next launch.
     */
    internal fun advanceWatermark(dir: File, watermarkAtMs: Long, allTimestamps: List<Long>): Long {
        val newestSeen = allTimestamps.maxOrNull() ?: return watermarkAtMs
        val next = maxOf(watermarkAtMs, newestSeen)
        if (next > watermarkAtMs && !writeWatermark(dir, atMs = next, seeded = true)) {
            return watermarkAtMs
        }
        return next
    }

    internal fun readWatermark(dir: File): ExitWatermark = runCatching {
        val json = JSONObject(File(dir, WATERMARK_FILE).readText())
        ExitWatermark(
            atMs = json.optLong("atMs", 0L),
            seeded = json.optBoolean("seeded", false),
        )
    }.getOrDefault(ExitWatermark(atMs = 0L, seeded = false))

    /**
     * Valid cursor only: parsed, seeded, atMs > 0. Missing file, unparseable/
     * empty JSON, missing keys or seeded=false/atMs<=0 are INVALID (corrupt) —
     * never a 0 cursor.
     */
    internal fun readValidWatermark(dir: File): ExitWatermark? {
        val wm = readWatermark(dir)
        return if (wm.seeded && wm.atMs > 0L) wm else null
    }

    internal fun writeWatermark(dir: File, atMs: Long, seeded: Boolean): Boolean {
        val json = JSONObject().put("atMs", atMs).put("seeded", seeded)
        return writeAtomic(File(dir, WATERMARK_FILE), json.toString())
    }

    // ---- exit history (separate file; JVM history stays untouched) ----

    internal fun readExitHistory(dir: File): List<Long> = runCatching {
        val raw = File(dir, EXIT_HISTORY_FILE).readText()
        JSONArray(raw).let { arr -> List(arr.length()) { arr.getLong(it) } }
    }.getOrDefault(emptyList())

    internal fun recordExitTimestamps(dir: File, timestamps: List<Long>): Boolean {
        if (timestamps.isEmpty()) return true
        // dedupe: a retry must never append the same death twice
        val all = (readExitHistory(dir) + timestamps).distinct()
        val maxTs = all.maxOrNull() ?: return true
        // hour-window prune around the newest appended death, bounded 50
        val recent = all.filter { maxTs - it <= HOUR_MS }.takeLast(50)
        val json = JSONArray(recent).toString()
        return writeAtomic(File(dir, EXIT_HISTORY_FILE), json)
    }

    // ---- sanitized exit record (allowlist only) ----

    internal fun writeExitRecordFile(dir: File, record: UnexpectedExitRecord): Boolean {
        val json = JSONObject()
            .put("category", record.category.name)
            .put("timestampMs", record.timestampMs)
            .put("status", record.status)
            .put("importance", record.importance)
            .put("buildVersion", record.buildVersion)
            .put("buildCode", record.buildCode)
            .put("apiLevel", record.apiLevel)
            .put("frames", JSONArray(record.frames))
        return writeAtomic(File(dir, EXIT_RECORD_FILE), json.toString())
    }

    internal fun readLastExit(dir: File): UnexpectedExitRecord? = runCatching {
        val json = JSONObject(File(dir, EXIT_RECORD_FILE).readText())
        UnexpectedExitRecord(
            category = UnexpectedExitCategory.valueOf(json.getString("category")),
            timestampMs = json.getLong("timestampMs"),
            status = json.getInt("status"),
            importance = json.getInt("importance"),
            buildVersion = json.getString("buildVersion"),
            buildCode = json.getInt("buildCode"),
            apiLevel = json.getInt("apiLevel"),
            frames = json.optJSONArray("frames")
                ?.let { array -> List(array.length()) { array.getString(it) } } ?: emptyList(),
        )
    }.getOrNull()

    internal fun deleteRecord(dir: File): Boolean = File(dir, EXIT_RECORD_FILE).delete()

    // ---- atomic single-file writes (temp file in same dir + rename) ----

    internal fun writeAtomic(file: File, text: String): Boolean = runCatching {
        val tmp = File(file.parentFile ?: File("."), file.name + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(file)
    }.getOrDefault(false)
}
