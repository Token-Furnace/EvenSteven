package org.evensteven.phone.data

import org.evensteven.phone.telecom.DefaultDialerHelper
import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.screening.RecentlyDialled
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.SipCaller
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.CaptionDirection
import org.evensteven.phone.model.CaptionKind
import org.evensteven.phone.model.CaptionSegment
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.TranscriptMeta
import org.evensteven.phone.model.callLogLabelRes
import org.evensteven.phone.model.FavoriteContact
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.R
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified Call Log & Favorites repository:
 * - Persists SIP call history and Favorites (with optional pinned CallLineId) in local SQLite.
 * - Reads Android's system CallLog.Calls (GSM/VoLTE/CDMA) and resolves custom SIM names.
 * - Merges both streams chronologically into [callLogs].
 */
class UnifiedCallLogRepository(
    context: Context,
    private val simRepository: SimRepository,
    private val sipAccountRepository: SipAccountRepository
) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appContext = context.applicationContext
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshGeneration = AtomicLong(0L)
    private val refreshMutex = Mutex()

    /**
     * #834: serializes every mutation of `sip_call_logs` and the transcript
     * tables (insert, delete, clear-all), giving late transcript writes and
     * deletes one total order instead of relying on ioScope scheduling
     * (DESIGN-C 3.3).
     */
    private val historyWriteMutex = Mutex()

    /** #834: epoch/tombstone policy shared with deletes (DESIGN-C 3.3). */
    private val transcriptWriteGuard = TranscriptWriteGuard()

    private val _callLogs = MutableStateFlow<List<UnifiedCallRecord>>(emptyList())
    val callLogs: StateFlow<List<UnifiedCallRecord>> = _callLogs.asStateFlow()

    /** #834: call ids that have a persisted transcript (Recents surface). */
    private val _transcriptCallIds = MutableStateFlow<Set<Long>>(emptySet())
    val transcriptCallIds: StateFlow<Set<Long>> = _transcriptCallIds.asStateFlow()

    private val favoritesGeneration = AtomicLong(0L)
    private val _favorites = MutableStateFlow<List<FavoriteContact>>(emptyList())
    val favorites: StateFlow<List<FavoriteContact>> = _favorites.asStateFlow()

    /**
     * Android writes a blocked SIM call to its log some time after the screening
     * answer, and no call of ours ends then, so only this tells us to show it (#957).
     */
    private val systemCallLogObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        private val handler = Handler(Looper.getMainLooper())
        private val refresh = Runnable { refreshAll() }

        override fun onChange(selfChange: Boolean) {
            handler.removeCallbacks(refresh)
            handler.postDelayed(refresh, CALL_LOG_CHANGE_DELAY_MS)
        }
    }
    private val observingSystemCallLog = AtomicBoolean(false)

    init {
        refreshAll()
    }

    /** Every permission or role change ends in [refreshAll], so access gained later is noticed. */
    private fun observeSystemCallLog() {
        if (!DefaultDialerHelper.hasCallLogAccess(appContext)) return
        if (!observingSystemCallLog.compareAndSet(false, true)) return
        runCatching {
            appContext.contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, systemCallLogObserver)
        }.onFailure { observingSystemCallLog.set(false) }
    }

    // Called on the main thread from resume and the dialer-change receiver.
    // Invalidate pending reads even if a role is lost and immediately regained.
    fun onRoleOrPermissionChanged() {
        refreshGeneration.incrementAndGet()
        if (!DefaultDialerHelper.hasCallLogAccess(appContext)) {
            _callLogs.value = _callLogs.value.filter { it.transportType == CallTransportType.SIP }
        }
        refreshAll()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sip_call_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                remote_number TEXT NOT NULL,
                remote_name TEXT NOT NULL,
                account_id TEXT NOT NULL,
                account_label TEXT NOT NULL,
                direction TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                duration_sec INTEGER NOT NULL,
                name_source TEXT NOT NULL DEFAULT 'UNKNOWN',
                cause TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE favorites (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                number TEXT NOT NULL,
                pinned_line_key TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(CALLER_LABELS_SCHEMA)
        db.execSQL(MERGED_CALL_SEQ_SCHEMA)
        db.execSQL(SCREENED_CALLS_SCHEMA)
        db.execSQL(SIP_CALL_TRANSCRIPT_META_SCHEMA)
        db.execSQL(SIP_CALL_TRANSCRIPT_SEGMENTS_SCHEMA)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // #834: FK enforcement is per connection; every open goes through this
        // helper. The transcript deletes also run explicitly, so cascade is a
        // backstop, not the primary mechanism (DESIGN-C 3.3).
        db.execSQL("PRAGMA foreign_keys = ON")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // SQLiteOpenHelper owns the transaction and updates user_version on success.
        // #833 lab builds added sip_call_logs.cause while still at version 5.
        val hasCause = db.rawQuery("PRAGMA table_info(sip_call_logs)", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getString(1) else null }.any { it == "cause" }
        }
        migrateCallLog(oldVersion, newVersion, CALL_LOG_MIGRATIONS) {
            if (!isAppliedMigration(it, hasCause)) db.execSQL(it)
        }
        // Early #957 test builds were version 6 with screened_calls but no cause.
        if (oldVersion == 6 && !hasCause) db.execSQL(SIP_CAUSE_ALTER)
    }

    fun refreshAll() {
        observeSystemCallLog()
        val gen = refreshGeneration.incrementAndGet()
        ioScope.launch {
            // Serialize refreshes (#34 step 4): warm role-loss bursts (resume +
            // dialer-change receiver + permission callbacks) otherwise launch
            // overlapping reads on Dispatchers.IO. A superseded refresh's
            // publication is suppressed by generation, and concurrent reads of
            // this one SQLiteOpenHelper can fail; together they could strand
            // the UI on the synchronously filtered (or still-initial empty)
            // list and hide SIP rows that cold start showed. With the mutex,
            // reads never overlap, a stale refresh skips before reading, and
            // the latest refresh always runs to publication.
            refreshMutex.withLock {
                if (gen != refreshGeneration.get()) return@withLock
                val contactLookup = buildContactNameLookup()
                val callerLabels = readCallerLabels()
                // Null = local read failed, not "no SIP rows": publication
                // below then retains the previously visible rows instead of
                // publishing an authoritative empty history.
                // #609 follow-up: localDbId (sip_call_logs.id AUTOINCREMENT =
                // persisted insert order) is PRIMARY; wall timestampMs stays
                // display-only secondary, so a backward clock jump between two
                // calls cannot reorder Recents. SQL already returns insert
                // order; this comparator keeps publication aligned with it.
                val sipLogs = readLocalSipLogs()
                    ?.sortedWith(
                        compareByDescending<UnifiedCallRecord> { it.localDbId ?: 0L }
                            .thenByDescending(UnifiedCallRecord::timestampMs)
                    )
                    ?.take(300)
                    // Without call-log access these rows are published as they are.
                    ?.let { withBlockReasons(it, readScreenedCalls()) }
                val merged = if (sipLogs == null) {
                    emptyList()
                } else {
                    // #609 merged ordering: SIP/cellular ids are incomparable
                    // and wall reorders under clock jumps, so sort by the
                    // persisted unified seq (failure: empty map, wall-only
                    // for this publication).
                    val encounter = withBlockReasons(sipLogs + readSystemCellularLogs(gen), readScreenedCalls())
                    val seqs = runCatching { assignMergedCallSeqs(encounter) }
                        .getOrDefault(emptyMap())
                    sortMergedCallRecords(encounter, seqs).take(300)
                }
                // Personal labels are local data, so they are applied to both the
                // resolved and the raw publication paths: contacts permission gates
                // contact names, never a label the user set on this device.
                val labeledSip = sipLogs?.map { applyPersonalLabel(it, callerLabels) }
                val labeledMerged = merged.map { applyPersonalLabel(it, callerLabels) }
                // #834: transcript availability for the Recents details surface.
                // A failed read keeps the previous set (never an authoritative
                // empty), same rule as the SIP rows above.
                val transcriptIds = readTranscriptCallIds()
                withContext(Dispatchers.Main.immediate) {
                    if (gen != refreshGeneration.get()) return@withContext
                    if (transcriptIds != null) _transcriptCallIds.value = transcriptIds
                    _callLogs.value = HistoryPublication.visible(
                        previous = _callLogs.value,
                        sipLogs = labeledSip,
                        merged = labeledMerged,
                        callLogAccess = DefaultDialerHelper.hasCallLogAccess(appContext),
                        contactsAccess = ContextCompat.checkSelfPermission(
                            appContext, Manifest.permission.READ_CONTACTS
                        ) == PackageManager.PERMISSION_GRANTED,
                        resolveName = { applyContactName(it, contactLookup) }
                    )
                }
            }
            refreshFavorites()
        }
    }

    // A favorite edit supersedes earlier favorite reads, never a permission refresh.
    private suspend fun refreshFavorites() {
        val generation = favoritesGeneration.incrementAndGet()
        val rows = readFavorites()
        withContext(Dispatchers.Main.immediate) {
            if (generation == favoritesGeneration.get()) _favorites.value = rows
        }
    }

    fun addSipCallRecord(
        remoteNumber: String,
        remoteName: String,
        accountId: String,
        accountLabel: String,
        direction: CallDirection,
        timestampMs: Long,
        durationSec: Long,
        // #37 slice C: provenance of the stored display name, as the live
        // call's enum name only (no new personal data). Callers with a live
        // UnifiedCallInfo pass its nameSource explicitly; the default keeps
        // any other caller on the pre-v3 UNKNOWN behaviour.
        nameSource: CallerNameSource = CallerNameSource.UNKNOWN,
        // #834: optional finished transcript. The row, meta and segments
        // commit in ONE transaction after the bounded end-of-call drain
        // (DESIGN-C 3.3/5.3). Rejected/missed calls pass none.
        transcript: ClosedTranscript? = null,
        blockReason: RejectReason? = null
    ) {
        // Captured on the caller thread: a delete/clear scheduled after this
        // point bumps the epoch and rejects the transcript (the call row is
        // still written, matching today's record-the-call behaviour).
        val capturedEpoch = transcriptWriteGuard.currentEpoch()
        ioScope.launch {
            historyWriteMutex.withLock {
                val db = writableDatabase
                val values = ContentValues().apply {
                    put("remote_number", remoteNumber)
                    put("remote_name", remoteName)
                    put("account_id", accountId)
                    put("account_label", accountLabel)
                    put("direction", direction.name)
                    put("timestamp_ms", timestampMs)
                    put("duration_sec", durationSec)
                    put("name_source", nameSource.name)
                }
                db.beginTransaction()
                try {
                    val rowId = db.insert("sip_call_logs", null, values)
                    check(rowId != -1L) { "sip_call_logs insert failed" }
                    blockReason?.let { insertScreenedCall(db, CallTransportType.SIP, timestampMs, it) }
                    if (transcript != null && transcriptWriteGuard.mayWrite(rowId, capturedEpoch)) {
                        writeTranscriptRows(db, rowId, transcript)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            refreshAll()
        }
    }

    /**
     * #834: idempotent lazy-create guard for a restored DB file that skipped
     * onUpgrade (same pattern as assignMergedCallSeqs). No-op when the v5
     * migration already created both tables.
     */
    private fun ensureTranscriptTables(db: SQLiteDatabase) {
        db.execSQL(SIP_CALL_TRANSCRIPT_META_SCHEMA)
        db.execSQL(SIP_CALL_TRANSCRIPT_SEGMENTS_SCHEMA)
    }

    /**
     * #834: meta + segments of one call. Caller owns the transaction.
     */
    private fun writeTranscriptRows(db: SQLiteDatabase, callId: Long, transcript: ClosedTranscript) {
        ensureTranscriptTables(db)
        val meta = transcript.meta.copy(segmentCount = transcript.segments.size)
        val metaValues = ContentValues().apply {
            put("call_id", callId)
            put("requested", meta.requested)
            put("actual", meta.actual)
            put("fallback_reason", meta.fallbackReason)
            put("evidence", meta.evidence)
            put("rtf_summary", meta.rtfSummary)
            put("gap_count", meta.gapCount)
            put("segment_count", meta.segmentCount)
            put("truncated", if (meta.truncated) 1 else 0)
        }
        db.insertWithOnConflict(
            "sip_call_transcript_meta", null, metaValues, SQLiteDatabase.CONFLICT_REPLACE
        )
        for (segment in transcript.segments) {
            val segmentValues = ContentValues().apply {
                put("call_id", callId)
                put("seq", segment.seq)
                put("direction", segment.direction.name)
                put("kind", segment.kind.name)
                put("text", segment.text)
                put("t_ms", segment.tMs)
                put("end_ms", segment.endMs)
            }
            // insertOrThrow: a violating segment fails the whole transaction,
            // including the call row (DESIGN-C 6.2 atomicity).
            db.insertOrThrow("sip_call_transcript_segments", null, segmentValues)
        }
    }

    /**
     * #834: persisted transcript of one call, or null when it has none. A
     * synchronous SQLite read: callers must stay off the main thread (same
     * contract as [labelFor]).
     */
    fun transcriptForCall(callId: Long): ClosedTranscript? {
        val meta = runCatching {
            readableDatabase.rawQuery(
                "SELECT requested, actual, fallback_reason, evidence, rtf_summary," +
                    " gap_count, segment_count, truncated FROM sip_call_transcript_meta" +
                    " WHERE call_id = ? LIMIT 1",
                arrayOf(callId.toString())
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                TranscriptMeta(
                    requested = cursor.getString(0),
                    actual = cursor.getString(1),
                    fallbackReason = cursor.getString(2),
                    evidence = cursor.getString(3),
                    rtfSummary = cursor.getString(4),
                    gapCount = cursor.getInt(5),
                    segmentCount = cursor.getInt(6),
                    truncated = cursor.getInt(7) != 0,
                )
            }
        }.getOrNull() ?: return null
        val segments = mutableListOf<CaptionSegment>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT seq, direction, kind, text, t_ms, end_ms" +
                    " FROM sip_call_transcript_segments WHERE call_id = ?" +
                    " ORDER BY t_ms, seq",
                arrayOf(callId.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val direction = runCatching { CaptionDirection.valueOf(cursor.getString(1)) }
                        .getOrNull() ?: continue
                    val kind = runCatching { CaptionKind.valueOf(cursor.getString(2)) }
                        .getOrNull() ?: continue
                    segments.add(
                        CaptionSegment(
                            seq = cursor.getLong(0),
                            direction = direction,
                            kind = kind,
                            text = cursor.getString(3).orEmpty(),
                            tMs = cursor.getLong(4),
                            endMs = cursor.getLong(5),
                        )
                    )
                }
            }
        }
        return ClosedTranscript(segments = segments, meta = meta)
    }

    /** #834: call ids with a transcript header; null when the read failed. */
    private fun readTranscriptCallIds(): Set<Long>? = runCatching {
        val ids = mutableSetOf<Long>()
        readableDatabase.rawQuery(
            "SELECT DISTINCT call_id FROM sip_call_transcript_meta",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) ids.add(cursor.getLong(0))
        }
        ids
    }.getOrNull()

    fun clearSipCallLogs() {
        // Synchronous epoch bump: a transcript write scheduled before this
        // point is rejected inside its transaction (DESIGN-C 3.3).
        transcriptWriteGuard.bumpEpoch()
        ioScope.launch {
            historyWriteMutex.withLock {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    ensureTranscriptTables(db)
                    // Explicit transcript deletes are primary; FK cascade is
                    // the backstop (DESIGN-C 3.3).
                    db.delete("sip_call_transcript_segments", null, null)
                    db.delete("sip_call_transcript_meta", null, null)
                    db.delete("sip_call_logs", null, null)
                    db.delete("screened_calls", "transport = ?", arrayOf(CallTransportType.SIP.name))
                    // #609 merged seq: a history wipe drops its seq rows too, so a
                    // repopulated history reseeds instead of inheriting stale seqs.
                    db.delete(
                        "merged_call_seq",
                        "source = ?",
                        arrayOf(MergedSeqOrdering.SOURCE_SIP_CALL),
                    )
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            refreshAll()
        }
    }

    fun deleteCallRecord(record: UnifiedCallRecord) {
        deleteCallRecords(listOf(record))
    }

    fun deleteCallRecords(records: List<UnifiedCallRecord>) {
        if (records.isEmpty()) return
        // Synchronous epoch bump before the async delete: late transcript
        // writes for these calls are rejected (DESIGN-C 3.3).
        transcriptWriteGuard.bumpEpoch()
        ioScope.launch {
            historyWriteMutex.withLock {
                val db = writableDatabase
                val localIds = records.mapNotNull { it.localDbId }
                if (localIds.isNotEmpty()) {
                    db.beginTransaction()
                    try {
                        ensureTranscriptTables(db)
                        localIds.chunked(200).forEach { chunk ->
                            val placeholders = chunk.joinToString(",") { "?" }
                            val args = chunk.map { it.toString() }.toTypedArray()
                            db.delete("sip_call_transcript_segments", "call_id IN ($placeholders)", args)
                            db.delete("sip_call_transcript_meta", "call_id IN ($placeholders)", args)
                            db.delete("sip_call_logs", "id IN ($placeholders)", args)
                            chunk.forEach { transcriptWriteGuard.tombstone(it) }
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }

                val sysIds = records.mapNotNull { it.systemCallLogId }
                if (sysIds.isNotEmpty() && DefaultDialerHelper.isDefaultDialer(appContext) &&
                    ContextCompat.checkSelfPermission(appContext, Manifest.permission.WRITE_CALL_LOG)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    sysIds.chunked(200).forEach { chunk ->
                        if (!DefaultDialerHelper.isDefaultDialer(appContext)) return@forEach
                        val placeholders = chunk.joinToString(",") { "?" }
                        runCatching {
                            appContext.contentResolver.delete(
                                CallLog.Calls.CONTENT_URI,
                                "${CallLog.Calls._ID} IN ($placeholders)",
                                chunk.map { it.toString() }.toTypedArray()
                            )
                        }
                    }
                }
            }
            refreshAll()
        }
    }

    /**
     * Adds a favorite or updates the existing favorite if the same normalized number/URI already exists.
     * Prevents unlimited duplicate entries for the same phone number.
     */
    fun addFavorite(contact: FavoriteContact) {
        val cleanNumber = contact.number.trim()
        if (cleanNumber.isEmpty()) return
        val cleanName = contact.name.trim().ifBlank { cleanNumber }
        ioScope.launch {
            val existing = readFavorites().firstOrNull {
                canonicalFavoriteNumber(it.number) == canonicalFavoriteNumber(cleanNumber)
            }
            val values = ContentValues().apply {
                put("name", cleanName)
                put("number", cleanNumber)
                put("pinned_line_key", contact.pinnedLineKey)
            }
            if (existing != null) {
                writableDatabase.update("favorites", values, "id = ?", arrayOf(existing.id.toString()))
            } else {
                writableDatabase.insert("favorites", null, values)
            }
            refreshFavorites()
        }
    }

    fun updateFavorite(contact: FavoriteContact) {
        val cleanNumber = contact.number.trim()
        if (cleanNumber.isEmpty()) return
        val cleanName = contact.name.trim().ifBlank { cleanNumber }
        ioScope.launch {
            val all = readFavorites()
            val canonical = canonicalFavoriteNumber(cleanNumber)
            // Remove any other duplicate row with the same number if user edited number to match another favorite
            all.filter { it.id != contact.id && canonicalFavoriteNumber(it.number) == canonical }
                .forEach { dup ->
                    writableDatabase.delete("favorites", "id = ?", arrayOf(dup.id.toString()))
                }
            val values = ContentValues().apply {
                put("name", cleanName)
                put("number", cleanNumber)
                put("pinned_line_key", contact.pinnedLineKey)
            }
            writableDatabase.update("favorites", values, "id = ?", arrayOf(contact.id.toString()))
            refreshFavorites()
        }
    }

    fun removeFavorite(id: Long) {
        ioScope.launch {
            writableDatabase.delete("favorites", "id = ?", arrayOf(id.toString()))
            refreshFavorites()
        }
    }

    /**
     * Stores a personal caller label for [number], or deletes it when [label]
     * is blank. Writes happen on [ioScope], followed by [refreshAll] (same
     * pattern as [addSipCallRecord]) so the joined label is republished
     * without waiting for an unrelated refresh. Labels are presentation-only
     * local data: they are never read by screening and never leave the device.
     */
    fun setLabel(number: String, label: String) {
        val key = callerLabelKey(number)
        if (key.isEmpty()) return
        val cleanLabel = label.trim()
        ioScope.launch {
            if (cleanLabel.isEmpty()) {
                writableDatabase.delete("caller_labels", "number_key = ?", arrayOf(key))
            } else {
                val values = ContentValues().apply {
                    put("number_key", key)
                    put("label", cleanLabel)
                    put("updated_ms", System.currentTimeMillis())
                }
                writableDatabase.insertWithOnConflict(
                    "caller_labels",
                    null,
                    values,
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            refreshAll()
        }
    }

    fun clearLabel(number: String) {
        val key = callerLabelKey(number)
        if (key.isEmpty()) return
        ioScope.launch {
            writableDatabase.delete("caller_labels", "number_key = ?", arrayOf(key))
            refreshAll()
        }
    }

    /**
     * Returns the personal label stored for [number], or null. This is a
     * synchronous SQLite read, so callers must stay off the main thread.
     */
    fun labelFor(number: String): String? {
        val key = callerLabelKey(number)
        if (key.isEmpty()) return null
        return runCatching {
            readableDatabase.rawQuery(
                "SELECT label FROM caller_labels WHERE number_key = ? LIMIT 1",
                arrayOf(key)
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun buildContactNameLookup(): Map<String, String> {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyMap()
        }
        // Row collection only; keying/dedupe policy lives in :data
        // buildContactNameLookup so tests exercise the real loop (#517).
        return runCatching {
            appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                ),
                null,
                null,
                null
            )?.use { cursor ->
                buildContactNameLookup(sequence {
                    while (cursor.moveToNext()) {
                        yield(cursor.getString(0).orEmpty() to cursor.getString(1).orEmpty())
                    }
                })
            } ?: emptyMap()
        }.getOrElse { emptyMap() }
    }

    /**
     * Null means the local read itself failed — distinct from "no SIP rows",
     * so publication never treats it as an authoritative empty history
     * (#34 step 4). One unreadable row is skipped without discarding the
     * rows already read. Rows are read unconditionally (no account or
     * permission filter): a row whose account was deleted keeps its stored
     * label and stays visible.
     */
    private fun readLocalSipLogs(): List<UnifiedCallRecord>? {
        val list = mutableListOf<UnifiedCallRecord>()
        try {
            readableDatabase.rawQuery(
                "SELECT id, remote_number, remote_name, account_id, account_label, direction, timestamp_ms, duration_sec, name_source " +
                    // #609 follow-up: id (AUTOINCREMENT, persisted at insert) is
                    // PRIMARY so the LIMIT-200 cap is arrival-newest: a backward
                    // clock jump must not let wall-newest-200 drop just-arrived
                    // older-stamped rows. timestamp_ms stays display-only
                    // secondary; with id unique it never reorders (equal-wall
                    // rows are already id DESC).
                    "FROM sip_call_logs ORDER BY id DESC, timestamp_ms DESC LIMIT 200",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    runCatching {
                        val id = cursor.getLong(0)
                        val number = cursor.getString(1).orEmpty()
                        val name = cursor.getString(2).orEmpty()
                        val accountId = cursor.getString(3).orEmpty()
                        val storedLabel = cursor.getString(4).orEmpty()

                        SystemCallLogMapper.mapSipRow(
                            SipCallLogRow(
                                id = id,
                                remoteNumber = number,
                                remoteName = name,
                                accountId = accountId,
                                storedDirection = cursor.getString(5).orEmpty(),
                                timestampMs = cursor.getLong(6),
                                durationSec = cursor.getLong(7),
                                // Legacy-safe decode, mirroring storedDirection:
                                // pre-v3 rows carry the column default, and any
                                // unreadable value falls back to UNKNOWN rather
                                // than inventing provenance.
                                nameSource = runCatching {
                                    CallerNameSource.valueOf(cursor.getString(8).orEmpty())
                                }.getOrDefault(CallerNameSource.UNKNOWN)
                            ),
                            // The stored account_label is the call-time
                            // snapshot; only legacy blank rows fall back to
                            // the account's current (possibly renamed) label.
                            lineLabel = SipHistoryLineLabel.resolve(storedLabel) {
                                sipAccountRepository.getAccount(accountId)?.effectiveLabel
                            }
                        )
                    }.getOrNull()?.let { list.add(it) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return list
    }

    private fun readSystemCellularLogs(gen: Long): List<UnifiedCallRecord> {
        if (!DefaultDialerHelper.isDefaultDialer(appContext) ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val list = mutableListOf<UnifiedCallRecord>()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME,
            CallLog.Calls.PHONE_ACCOUNT_ID,
            CallLog.Calls.NUMBER_PRESENTATION
        )

        runCatching {
            // #609 follow-up: _ID (the platform's insert order, persisted at
            // insert; device/provider-internal, not contractual across
            // backup/restore or vendor resets) is PRIMARY so the count<200 cap
            // is arrival-newest: a backward clock jump must not let
            // wall-newest-200 drop just-arrived older-DATE rows. DATE stays
            // display-only secondary.
            appContext.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls._ID} DESC, ${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                var count = 0
                while (gen == refreshGeneration.get() && count < 200 && cursor.moveToNext()) {
                    val sysId = cursor.getLong(0)
                    val number = cursor.getString(1).orEmpty()
                    val cachedName = cursor.getString(2).orEmpty()
                    val callType = cursor.getInt(3)
                    val dateMs = cursor.getLong(4)
                    val durationSec = cursor.getLong(5)
                    val compName = cursor.getString(6)
                    val phoneAccId = cursor.getString(7)
                    val numberPresentation = cursor.getInt(8)

                    // Avoid duplicating our own SIP account entries if Android ever logs them
                    if (compName?.contains(appContext.packageName) == true) continue

                    val (simLineId, simLabel) = simRepository.resolveBySystemLogIds(compName, phoneAccId)

                    list.add(
                        SystemCallLogMapper.mapSystemRow(
                            SystemCallLogRow(
                                systemCallLogId = sysId,
                                number = number,
                                cachedName = cachedName,
                                providerType = callType,
                                timestampMs = dateMs,
                                durationSec = durationSec,
                                lineId = simLineId,
                                lineLabel = simLabel,
                                numberPresentation = numberPresentation
                            ),
                            // Issue #29 AC2: a row with no showable identity
                            // is labelled with the presentation's own
                            // localized string when the provider int maps to
                            // one (private/withheld/payphone/unavailable),
                            // and with the generic unknown label otherwise.
                            // The :data mapper stays Android-free: the label
                            // is resolved here and injected.
                            noIdentityLabel = callLogLabelRes(SystemCallLogMapper.Presentation.labelKey(numberPresentation))
                                ?.let { appContext.getString(it) }
                                ?: appContext.getString(R.string.history_unknown),
                        )
                    )
                    count++
                }
            }
        }
        return list
    }

    /**
     * #609 merged-seq adapter (call-log DB): one AUTOINCREMENT seq per
     * (source, source_id) in `merged_call_seq`; newly seen pairs insert in
     * [MergedSeqOrdering.newKeysInAssignOrder] order, known pairs never
     * update, authoritative seqs are read back, and past the prune bound
     * non-visible rows are deleted. Refresh IO scope only, never main.
     */
    private fun assignMergedCallSeqs(encounter: List<UnifiedCallRecord>): Map<MergedSeqKey, Long> {
        val encounterKeys = encounter.mapNotNull { it.mergedSeqKey() }
        val db = writableDatabase
        // Lazy-create guard for any database that reached this build
        // without the v4 step (e.g. a restored file); the migration is
        // the primary path, this is a no-op when the table exists.
        db.execSQL(MERGED_CALL_SEQ_SCHEMA)
        val existing = readMergedCallSeqs()
        val newKeys = MergedSeqOrdering.newKeysInAssignOrder(existing.keys, encounterKeys)
        if (newKeys.isNotEmpty()) {
            db.beginTransaction()
            try {
                for (key in newKeys) {
                    val values = ContentValues().apply {
                        put("source", key.source)
                        put("source_id", key.sourceId.toLong())
                    }
                    db.insertWithOnConflict(
                        "merged_call_seq", null, values,
                        SQLiteDatabase.CONFLICT_IGNORE,
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        var seqs = readMergedCallSeqs()
        if (MergedSeqOrdering.shouldPrune(seqs.size)) {
            val stale = seqs.keys - encounterKeys.toSet()
            if (stale.isNotEmpty()) {
                db.beginTransaction()
                try {
                    for (key in stale) {
                        db.delete(
                            "merged_call_seq",
                            "source = ? AND source_id = ?",
                            arrayOf(key.source, key.sourceId),
                        )
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                seqs = seqs.filterKeys { it in encounterKeys.toSet() }
            }
        }
        return seqs
    }

    private fun readMergedCallSeqs(): Map<MergedSeqKey, Long> {
        val seqs = LinkedHashMap<MergedSeqKey, Long>()
        readableDatabase.rawQuery(
            "SELECT source, source_id, seq FROM merged_call_seq",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                seqs[MergedSeqKey(cursor.getString(0), cursor.getLong(1).toString())] =
                    cursor.getLong(2)
            }
        }
        return seqs
    }

    private fun readFavorites(): List<FavoriteContact> {
        val list = mutableListOf<FavoriteContact>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT id, name, number, pinned_line_key FROM favorites ORDER BY name ASC",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(
                        FavoriteContact(
                            id = cursor.getLong(0),
                            name = cursor.getString(1),
                            number = cursor.getString(2),
                            pinnedLineKey = cursor.getString(3)
                        )
                    )
                }
            }
        }
        return list
    }

    /**
     * True when the user dialled [number] within [RecentlyDialled.WINDOW_MS], on any
     * line. Reads the stored history, because a call can be what starts the app and
     * [callLogs] is still empty then. A failed read throws, so that the caller can
     * let the call ring instead of taking the number for never dialled.
     */
    fun wasRecentlyDialled(number: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val since = (nowMs - RecentlyDialled.WINDOW_MS).toString()
        return dialledLately(
            number,
            sipNumbers = { sipNumbersDialledSince(since) },
            simNumbers = { simNumbersDialledSince(since) },
            simHistoryAllowed = ContextCompat.checkSelfPermission(
                appContext, Manifest.permission.READ_CALL_LOG
            ) == PackageManager.PERMISSION_GRANTED,
        )
    }

    private fun sipNumbersDialledSince(sinceMs: String): List<String> =
        readableDatabase.rawQuery(
            "SELECT remote_number FROM sip_call_logs WHERE direction = ? AND timestamp_ms >= ?",
            arrayOf(CallDirection.OUTGOING.name, sinceMs)
        ).use { c -> buildList { while (c.moveToNext()) SipCaller.dialledNumber(c.getString(0))?.let(::add) } }

    private fun simNumbersDialledSince(sinceMs: String): List<String> {
        val cursor = appContext.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER),
            "${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.DATE} >= ?",
            arrayOf(CallLog.Calls.OUTGOING_TYPE.toString(), sinceMs),
            null
        )
        // A null cursor means the provider died, which is not an empty history.
        return checkNotNull(cursor) { "call log not readable" }
            .use { c -> buildList { while (c.moveToNext()) c.getString(0)?.let(::add) } }
    }

    /** Records why a SIM call that started at [startedMs] was blocked or silenced. */
    fun recordScreenedSimCall(startedMs: Long, reason: RejectReason) {
        ioScope.launch {
            historyWriteMutex.withLock {
                runCatching { insertScreenedCall(writableDatabase, CallTransportType.CELLULAR, startedMs, reason) }
            }
            refreshAll()
        }
    }

    /** The user declined a silenced SIM call: the row is then their own choice, not a block. */
    fun forgetScreenedSimCall(startedMs: Long) {
        ioScope.launch {
            historyWriteMutex.withLock {
                runCatching {
                    writableDatabase.delete(
                        "screened_calls",
                        "transport = ? AND timestamp_ms = ?",
                        arrayOf(CallTransportType.CELLULAR.name, startedMs.toString())
                    )
                }
            }
            refreshAll()
        }
    }

    private fun insertScreenedCall(
        db: SQLiteDatabase, transport: CallTransportType, startedMs: Long, reason: RejectReason
    ) {
        db.insertOrThrow("screened_calls", null, ContentValues().apply {
            put("transport", transport.name)
            put("timestamp_ms", startedMs)
            put("reason", reason.name)
        })
        db.execSQL(
            "DELETE FROM screened_calls WHERE id NOT IN " +
                "(SELECT id FROM screened_calls ORDER BY id DESC LIMIT $MAX_SCREENED_CALLS)"
        )
    }

    private fun readScreenedCalls(): List<ScreenedCall> = runCatching {
        readableDatabase.rawQuery("SELECT transport, timestamp_ms, reason FROM screened_calls", null).use { c ->
            buildList {
                while (c.moveToNext()) add(ScreenedCall(c.getString(0), c.getLong(1), c.getString(2)))
            }
        }
    }.getOrDefault(emptyList())

    private fun readCallerLabels(): Map<String, String> {
        val labels = HashMap<String, String>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT number_key, label FROM caller_labels",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val key = cursor.getString(0).orEmpty()
                    val label = cursor.getString(1).orEmpty()
                    if (key.isNotBlank() && label.isNotBlank()) labels[key] = label
                }
            }
        }
        return labels
    }

    companion object {
        private const val DB_NAME = "evensteven.db"
        private const val DB_VERSION = 7

        // #957: why a call was blocked, matched to its history row by transport
        // and start time. The caller's number is deliberately not stored.
        private val SCREENED_CALLS_SCHEMA = """
            CREATE TABLE IF NOT EXISTS screened_calls (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                transport TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                reason TEXT NOT NULL
            )
        """.trimIndent()
        private const val MAX_SCREENED_CALLS = 500

        /** One call can change several log columns in a row; one refresh is enough. */
        private const val CALL_LOG_CHANGE_DELAY_MS = 180L

        private val CALLER_LABELS_SCHEMA = """
            CREATE TABLE caller_labels (
                number_key TEXT PRIMARY KEY NOT NULL,
                label TEXT NOT NULL,
                updated_ms INTEGER NOT NULL
            )
        """.trimIndent()

        // #37 slice C: caller-name provenance for SIP history rows, stored as
        // the CallerNameSource enum name only (no new personal data). The
        // UNKNOWN default is what pre-v3 rows decode with: their provenance
        // was never recorded, so it is never invented.
        private val SIP_NAME_SOURCE_ALTER =
            "ALTER TABLE sip_call_logs ADD COLUMN name_source TEXT NOT NULL DEFAULT 'UNKNOWN'"

        // #833 cause carry: failure-snapshot JSON per SIP history row. Nullable
        // with no default, so pre-v5 rows (and rows written without a cause)
        // decode exactly as before.
        private val SIP_CAUSE_ALTER =
            "ALTER TABLE sip_call_logs ADD COLUMN cause TEXT"

        // #609 merged ordering: one persisted unified seq per
        // (source, source_id) call row. `seq` AUTOINCREMENT never reuses
        // a value, so assignment order alone defines the merged order and
        // pruning cannot resurrect an old seq for a different row.
        private val MERGED_CALL_SEQ_SCHEMA = """
            CREATE TABLE IF NOT EXISTS merged_call_seq (
                source TEXT NOT NULL,
                source_id INTEGER NOT NULL,
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                UNIQUE(source, source_id)
            )
        """.trimIndent()

        // #834 (DESIGN-C 3.1): per-call transcript header. `evidence` is a
        // nullable opaque actual-mode string from the backend (DESIGN-D
        // checkStatus etc.); it is recorded, never parsed into a claim.
        internal val SIP_CALL_TRANSCRIPT_META_SCHEMA = """
            CREATE TABLE IF NOT EXISTS sip_call_transcript_meta (
                call_id        INTEGER PRIMARY KEY,
                requested      TEXT,
                actual         TEXT,
                fallback_reason TEXT,
                evidence       TEXT,
                rtf_summary    TEXT,
                gap_count      INTEGER NOT NULL DEFAULT 0,
                segment_count  INTEGER NOT NULL DEFAULT 0,
                truncated      INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY (call_id) REFERENCES sip_call_logs(id) ON DELETE CASCADE
            )
        """.trimIndent()

        // #834 (DESIGN-C 3.1): FINAL and GAP segments only; the CHECKs are
        // the storage-side proof that no partial ever reaches the DB.
        internal val SIP_CALL_TRANSCRIPT_SEGMENTS_SCHEMA = """
            CREATE TABLE IF NOT EXISTS sip_call_transcript_segments (
                call_id   INTEGER NOT NULL,
                seq       INTEGER NOT NULL,
                direction TEXT    NOT NULL CHECK (direction IN ('NEAR','FAR')),
                kind      TEXT    NOT NULL CHECK (kind IN ('FINAL','GAP')),
                text      TEXT    NOT NULL DEFAULT '',
                t_ms      INTEGER NOT NULL CHECK (t_ms >= 0),
                end_ms    INTEGER NOT NULL CHECK (end_ms >= t_ms),
                PRIMARY KEY (call_id, seq),
                FOREIGN KEY (call_id) REFERENCES sip_call_logs(id) ON DELETE CASCADE
            )
        """.trimIndent()

        internal fun isAppliedMigration(sql: String, hasCause: Boolean): Boolean =
            hasCause && sql == SIP_CAUSE_ALTER

        /**
         * Each key upgrades that version to the next: 1 -> 2 creates the
         * caller-label table (version 1 is the original schema, so that step
         * is keyed at 1, never 2), 2 -> 3 adds sip_call_logs.name_source,
         * 3 -> 4 creates the #609 merged_call_seq table (empty: existing
         * rows are seeded by the first refresh publication after upgrade),
         * 4 -> 5 creates the #834 transcript tables (empty: rows arrive
         * with calls recorded after the upgrade), 5 -> 6 adds #833
         * sip_call_logs.cause (the same step as in #1004, so that version 6
         * means one thing whichever lands first; nothing here writes it),
         * and 6 -> 7 creates the #957 screened_calls table.
         */
        internal val CALL_LOG_MIGRATIONS: Map<Int, List<String>> = mapOf(
            1 to listOf(CALLER_LABELS_SCHEMA),
            2 to listOf(SIP_NAME_SOURCE_ALTER),
            3 to listOf(MERGED_CALL_SEQ_SCHEMA),
            4 to listOf(SIP_CALL_TRANSCRIPT_META_SCHEMA, SIP_CALL_TRANSCRIPT_SEGMENTS_SCHEMA),
            5 to listOf(SIP_CAUSE_ALTER),
            6 to listOf(SCREENED_CALLS_SCHEMA)
        )

    }
}
