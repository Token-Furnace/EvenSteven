package org.evensteven.phone.lab

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.CallLog
import android.util.Log
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.MergedSeqKey
import org.evensteven.phone.data.MergedSeqOrdering
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.data.mergedSeqKey
import org.evensteven.phone.telecom.DefaultDialerHelper
import java.io.File
import java.util.concurrent.Executors

/**
 * #1321 debug aggregate over the Recents merged ordering: blinded counts
 * only, read-only, no writes, no UI pass. Declared in the DEBUG manifest
 * only (release builds have no such component) and re-checks
 * [BuildConfig.DEBUG] here.
 *
 * ```
 * adb shell am broadcast -a org.evensteven.phone.LAB_RECENTS_AGGREGATE \
 *   -n org.evensteven.phone/.lab.LabRecentsAggregateReceiver \
 *   --es lab_run_id <runId> org.evensteven.phone
 * adb logcat -s EvenStevenLabRecentsAgg
 * ```
 *
 * Prints one `lab_recents_agg run=<runId> success=true <counts>` line (counts
 * and true/false flags only - no identifiers, keys, numbers or timestamps) to
 * logcat and binds the readback file `filesDir/lab_recents_agg_<token>.txt`
 * (token = sanitized caller-provided run id) to the SAME run id, success and
 * failure alike: a failed run overwrites its token file with
 * `run_id=<runId> success=false reason=error`, so a reader requiring exact
 * matching success (`run_id=<runId> success=true ` prefix on the file's line)
 * can never miscount a stale or failed readback as fresh. Read-only: the
 * merged_call_seq table is only SELECTed, so running the aggregate never
 * assigns seqs or repairs anything. All DB/provider work runs off the main
 * looper (goAsync + single background executor); the inversion pass is
 * O(n log n).
 */
class LabRecentsAggregateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) {
            Log.w(TAG, "lab_recents_agg run=ignored release build")
            return
        }
        val pending = goAsync()
        val runId = intent.getStringExtra(LAB_RUN_ID) ?: ""
        EXECUTOR.execute {
            try {
                runAggregate(context.applicationContext, runId)
            } finally {
                pending.finish()
            }
        }
    }

    private fun runAggregate(context: Context, runId: String) {
        val app = context as? EvenStevenApp
        if (app == null) {
            failReadback(context, runId, "app_unavailable")
            return
        }
        val repo = app.callLogRepository
        val counts = runCatching { aggregate(repo, context) }.getOrElse { e ->
            Log.w(TAG, "lab_recents_agg run=$runId success=false reason=error ${e::class.simpleName}")
            failReadback(context, runId, "error")
            return
        }
        val fields = counts.fields()
        Log.i(TAG, "lab_recents_agg run=$runId success=true $fields")
        writeReadback(context, runId, LabReadback.successLine(runId, "lab_recents_agg $fields"))
    }

    private fun failReadback(context: Context, runId: String, why: String) {
        Log.w(TAG, "lab_recents_agg run=$runId success=false reason=$why")
        writeReadback(context, runId, LabReadback.failureLine(runId))
    }

    private fun writeReadback(context: Context, runId: String, line: String) {
        val file = File(context.filesDir, LabReadback.fileName(runId))
        val tmp = File(context.filesDir, ".${LabReadback.fileName(runId)}.tmp")
        try {
            tmp.writeText(line + "\n")
            if (!tmp.renameTo(file)) {
                throw java.io.IOException("rename failed")
            }
        } catch (e: Exception) {
            // Never leave a stale same-token readback that a reader could
            // miscount as fresh: best-effort remove, then say so.
            try {
                file.delete()
            } catch (_: Exception) {
            }
            Log.w(TAG, "lab_recents_agg run=$runId write_failed=true")
        } finally {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun aggregate(repo: UnifiedCallLogRepository, context: Context): RecentsAggregate.Counts {
        val cap = repo.recentsHistoryCap
        val nowMs = System.currentTimeMillis()

        // Encounter read-only, mirroring the publication's two sources and
        // caps exactly (sip id DESC wall DESC LIMIT cap; cellular _ID DESC
        // DATE DESC capped in-loop).
        val sipRows = mutableListOf<RecentsAggregate.Row>()
        repo.readableDatabase.rawQuery(
            "SELECT id, timestamp_ms FROM sip_call_logs ORDER BY id DESC, timestamp_ms DESC LIMIT $cap",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                sipRows.add(
                    RecentsAggregate.Row(
                        key = MergedSeqKey(
                            MergedSeqOrdering.SOURCE_SIP_CALL,
                            cursor.getLong(0).toString(),
                        ),
                        wall = cursor.getLong(1),
                        source = MergedSeqOrdering.SOURCE_SIP_CALL,
                    )
                )
            }
        }

        val cellularRows = mutableListOf<RecentsAggregate.Row>()
        // Gate exactly like the publication's readSystemCellularLogs: default
        // dialer AND READ_CALL_LOG, else the merged view itself shows SIP only.
        val cellularOk = DefaultDialerHelper.hasCallLogAccess(context.applicationContext) &&
            hasReadCallLog(context.applicationContext)
        if (cellularOk) {
            val projection = arrayOf(CallLog.Calls._ID, CallLog.Calls.DATE)
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls._ID} DESC, ${CallLog.Calls.DATE} DESC",
            )?.use { cursor ->
                var count = 0
                while (count < cap && cursor.moveToNext()) {
                    cellularRows.add(
                        RecentsAggregate.Row(
                            key = MergedSeqKey(
                                MergedSeqOrdering.SOURCE_CELLULAR_CALL,
                                cursor.getLong(0).toString(),
                            ),
                            wall = cursor.getLong(1),
                            source = MergedSeqOrdering.SOURCE_CELLULAR_CALL,
                        )
                    )
                    count++
                }
            }
        }

        val encounter = sipRows + cellularRows

        // merged_call_seq read-only (SELECT only; never assign here).
        val seqs = LinkedHashMap<MergedSeqKey, Long>()
        repo.readableDatabase.rawQuery(
            "SELECT source, source_id, seq FROM merged_call_seq",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                seqs[MergedSeqKey(cursor.getString(0), cursor.getLong(1).toString())] =
                    cursor.getLong(2)
            }
        }

        // The rendered order the Recents ALL filter shows: seq DESC, wall DESC
        // tiebreak, exactly like sortMergedCallRecords with the read-only seqs.
        val seqOrder = encounter.sortedWith(
            compareByDescending<RecentsAggregate.Row> { r ->
                r.key?.let { seqs[it] } ?: Long.MIN_VALUE
            }.thenByDescending(RecentsAggregate.Row::wall)
        )

        // The live publication order (what the UI rendered last refresh).
        val publicationKeys = repo.callLogs.value.map { it.mergedSeqKey() }

        return RecentsAggregate.compute(
            seqOrder = seqOrder,
            seqs = seqs,
            nowMs = nowMs,
            publicationKeys = publicationKeys,
        )
    }

    private fun hasReadCallLog(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        const val ACTION_AGGREGATE = "org.evensteven.phone.LAB_RECENTS_AGGREGATE"
        const val LAB_RUN_ID = "lab_run_id"
        private const val TAG = "EvenStevenLabRecentsAgg"
        private val EXECUTOR = Executors.newSingleThreadExecutor()
    }
}