package org.evensteven.phone.data

import org.evensteven.phone.telecom.DefaultDialerHelper
import org.evensteven.phone.telecom.BuiltInNumberNames
import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.evensteven.phone.sip.CallQualitySummary
import org.evensteven.phone.model.CallDirection
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.model.CallFailureFields
import org.evensteven.phone.screening.RecentlyDialled
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.SipCaller
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallOutcome
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.ClosedTranscript
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.callLogLabelRes
import org.evensteven.phone.model.FavoriteContact
import org.evensteven.phone.telecom.ContactNames
import org.evensteven.phone.telecom.PersonalLabels
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.isFailureClass
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.R
import org.evensteven.phone.report.CrashCapture
import org.evensteven.phone.report.CrashReportingOptIn
import org.evensteven.phone.report.ProcessExitReader
import org.evensteven.phone.report.StoppedCall
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified Call Log & Favorites repository:
 * - Persists SIP call history, transcripts, caller labels and Favorites in the
 *   encrypted [CallHistoryStore] (SQLCipher whole-database encryption, #851).
 * - Reads Android's system CallLog.Calls (GSM/VoLTE/CDMA) and resolves custom SIM names.
 * - Merges both streams chronologically into [callLogs].
 */
class UnifiedCallLogRepository(
    context: Context,
    private val simRepository: SimRepository,
    private val sipAccountRepository: SipAccountRepository
) {

    private val appContext = context.applicationContext

    /**
     * #851 step 3: one encrypted store for everything this repository owns
     * (call history, transcripts, labels, favorites, merged order). Its own
     * file and key, shared SQLCipher/Keystore mechanism with `:eventlog`.
     *
     * Lazy: the Keystore unwrap (milliseconds) and the SQLite open happen on
     * first use, which is the IO scope for every call-history path - never on
     * the main thread during app startup.
     */
    private val store by lazy { CallHistoryStore(appContext) }

    /** Exposed for instrumentation tests; production code uses the store via the repository. */
    val writableDatabase: SQLiteDatabase get() = store.writableDatabase
    val readableDatabase: SQLiteDatabase get() = store.readableDatabase

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshGeneration = AtomicLong(0L)
    private val refreshMutex = Mutex()
    /** #851 Telemetry 2: reconcileTraceRows runs once per process, whatever starts it. */
    private val traceReconciled = AtomicBoolean(false)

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

    /**
     * #1521: what the history read knows. [RecentsReadState.LOADING] from
     * construction until the first refresh publishes, so Recents can show a
     * loading state instead of the empty wording while the history is read;
     * [LOADED] once a publication landed; [FAILED] when the local SIP read
     * failed and nothing authoritative was read (cold start keeps no rows to
     * retain, so the empty wording must not stand for it).
     */
    private val _callLogsReadState = MutableStateFlow(RecentsReadState.LOADING)
    val callLogsReadState: StateFlow<RecentsReadState> = _callLogsReadState.asStateFlow()

    /**
     * #1521: the technical reason behind the last FAILED read, already filtered
     * so it can never carry a name, number or call detail. Null means no usable
     * reason: Recents shows the error alone, with no See more info / More info.
     */
    private val _callLogsReadError = MutableStateFlow<String?>(null)
    val callLogsReadError: StateFlow<String?> = _callLogsReadError.asStateFlow()

    /**
     * #1521: only the known-safe technical reasons may reach Recents; anything
     * else — arbitrary exception prose, names, numbers — is omitted rather
     * than shown. The whitelist holds the fixed keystore/quarantine strings
     * this codebase writes itself and the failure-kind class names of the
     * exceptions these read paths catch; exception messages are prose and
     * never pass it.
     */
    private val knownSafeReadReasons = setOf(
        "quarantined earlier; explicit reset required",
        "database exists but the wrapped key is missing",
        "wrapped key does not unwrap (keystore alias missing, key invalidated, or blob corrupt)",
        "SQLiteAbortException",
        "SQLiteAccessPermException",
        "SQLiteBindOrColumnIndexOutOfRangeException",
        "SQLiteBlobTooBigException",
        "SQLiteCantOpenDatabaseException",
        "SQLiteDatabaseLockedException",
        "SQLiteDiskIOException",
        "SQLiteException",
        "SQLiteFullException",
        "SQLiteMisuseException",
        "SQLiteReadOnlyDatabaseException",
        "SQLiteTableLockedException",
        "IOException",
        "KeyStoreException",
        "NoSuchAlgorithmException",
        "UnrecoverableKeyException",
        "CertificateException"
    )

    /**
     * #1521: only expose a technical reason from the known-safe set above.
     * Unknown reasons are omitted: a name, a short number or arbitrary
     * exception prose must never be shown behind See more info.
     */
    internal fun sanitisedReadError(reason: String?): String? {
        val text = reason?.trim().orEmpty()
        if (text.isEmpty()) return null
        return text.takeIf { knownSafeReadReasons.contains(text) }
    }

    /**
     * #1296: true when a history source hit its cap in the last refresh, so
     * Recents can say that older calls are not shown. Published with
     * [callLogs]; a failed local SIP read keeps the previous value (same
     * retain rule as the rows themselves).
     */
    private val _callLogsTruncated = MutableStateFlow(false)
    val callLogsTruncated: StateFlow<Boolean> = _callLogsTruncated.asStateFlow()

    /** #1296: the cap the Recents truncation footer interpolates. */
    val recentsHistoryCap: Int get() = RECENTS_HISTORY_CAP

    /** #834: call ids that have a persisted transcript (Recents surface). */
    private val _transcriptCallIds = MutableStateFlow<Set<Long>>(emptySet())
    val transcriptCallIds: StateFlow<Set<Long>> = _transcriptCallIds.asStateFlow()

    /** #834/#1280: calls whose own side an older version saved to be written up after the call. */
    private val _nearWriteUps = MutableStateFlow<Map<Long, NearWriteUp>>(emptyMap())
    val nearWriteUps: StateFlow<Map<Long, NearWriteUp>> = _nearWriteUps.asStateFlow()

    private val transcripts = CallTranscriptTables(StoreSql())

    private val favoritesGeneration = AtomicLong(0L)
    private val _favorites = MutableStateFlow<List<FavoriteContact>>(emptyList())
    val favorites: StateFlow<List<FavoriteContact>> = _favorites.asStateFlow()

    /** The old plaintext history could not be imported and is still on the device. */
    private val _legacyHistoryStranded = MutableStateFlow(false)
    val legacyHistoryStranded: StateFlow<Boolean> = _legacyHistoryStranded.asStateFlow()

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

    fun refreshAll() {
        observeSystemCallLog()
        val gen = refreshGeneration.incrementAndGet()
        ioScope.launch {
            runCatching { DialledSimNumbers.tidy(appContext) }
            // The first open imports the old plaintext history.
            if (store.isReady) runCatching { store.readableDatabase }
            _legacyHistoryStranded.value = store.legacyHistoryStranded
            // Quarantined/unavailable store: reads are empty, nothing to refresh.
            // #1521: the read cannot proceed, so the empty wording must not stand for it;
            // the technical reason is exposed behind See more info when there is one.
            if (!store.isReady) {
                _callLogsReadError.value = sanitisedReadError(store.loadReason)
                _callLogsReadState.value = RecentsReadState.FAILED
                return@launch
            }
            // Before the slow history read: a call may already be ringing (#37).
            publishLabels()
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
                val lines = simRepository.inventory.value.lines
                val contactLookup = buildContactNameLookup(lines.map { it.homeCountry }.toSet() + setOf(null))
                fun withContact(row: UnifiedCallRecord): UnifiedCallRecord {
                    val region = row.homeCountryOn(lines)
                    return applyContactName(row, contactLookup?.get(region).orEmpty(), region)
                }
                val callerLabels = readCallerLabels()
                // Null = local read failed, not "no SIP rows": publication
                // below then retains the previously visible rows instead of
                // publishing an authoritative empty history.
                // #609 follow-up: localDbId (sip_call_logs.id AUTOINCREMENT =
                // persisted insert order) is PRIMARY; wall timestampMs stays
                // display-only secondary, so a backward clock jump between two
                // calls cannot reorder Recents. SQL already returns insert
                // order; this comparator keeps publication aligned with it.
                val (rawSipLogs, readError) = readLocalSipLogs()
                val sipLogs = rawSipLogs
                    ?.sortedWith(
                        compareByDescending<UnifiedCallRecord> { it.localDbId ?: 0L }
                            .thenByDescending(UnifiedCallRecord::timestampMs)
                    )
                    // Without call-log access these rows are published as they are.
                    ?.let { withBlockReasons(it, readScreenedCalls()) }
                // #1296: a source that read exactly its cap stopped at it, so
                // older rows of that source are not in this publication.
                val sipTruncated = sipLogs?.let { hitRecentsCap(it.size, RECENTS_HISTORY_CAP) }
                var cellularTruncated = false
                val merged = if (sipLogs == null) {
                    emptyList()
                } else {
                    // #609 merged ordering: SIP/cellular ids are incomparable
                    // and wall reorders under clock jumps, so sort by the
                    // persisted unified seq (failure: empty map, wall-only
                    // for this publication).
                    val cellularRows = readSystemCellularLogs(gen)
                    // #1296: the Android source read exactly its cap, so older
                    // system rows are not in this publication either.
                    cellularTruncated = hitRecentsCap(cellularRows.size, RECENTS_HISTORY_CAP)
                    val encounter = withBlockReasons(sipLogs + cellularRows, readScreenedCalls())
                    val seqs = runCatching { assignMergedCallSeqs(encounter) }
                        .getOrDefault(emptyMap())
                    sortMergedCallRecords(encounter, seqs)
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
                publishNearWriteUps()
                // HistoryPublication resolves names on Main; do all platform
                // built-in lookups here while this refresh is still on IO.
                val builtInNames = BuiltInNumberNames(appContext)
                if (gen != refreshGeneration.get()) return@withLock
                // Keys go through builtInNumberNameKey: applyBuiltInName
                // canonicalizes the row's remoteNumber, so raw data-class keys
                // would miss formatted numbers (defect #1381 review).
                // #1489: SIP addresses the number map misses, asked of the
                // platform's PhoneLookup like the notices do.
                val sipNames = HashMap<String, String>()
                // #1475 trace: ContactNames.nameFor is a provider lookup; SIP rows
                // repeat users across rows, so resolve each distinct user once per
                // refresh and reuse the result (failure/permission semantics and
                // SIP name precedence unchanged).
                val sipNameMemo = HashMap<String, String?>()
                val distinct = linkedSetOf<Pair<CallLineId?, String>>()
                (labeledSip.orEmpty() + labeledMerged).forEach { record ->
                    val contacted = withContact(record)
                    if (contacted.nameSource != CallerNameSource.CONTACT) {
                        if (contactLookup != null && record.transportType == CallTransportType.SIP) {
                            val user = record.remoteNumber.removePrefix("sips:").removePrefix("sip:")
                                .substringBefore('@')
                            if (user.any(Char::isDigit) && user.all { it.isDigit() || it in "+ ().-" }) {
                                val name = if (sipNameMemo.containsKey(user)) {
                                    sipNameMemo[user]
                                } else {
                                    ContactNames.nameFor(appContext, user).also { sipNameMemo[user] = it }
                                }
                                name?.let { sipNames[record.remoteNumber] = it }
                            }
                        }
                        distinct += contacted.lineId to contacted.remoteNumber
                    }
                }
                val builtInByKey = mutableMapOf<BuiltInNumberNameKey, String>()
                val ctx = builtInNames.snapshot()
                val seq = distinct.asSequence().map { (lineId, number) -> number to lineId }
                for (entry in ctx.resolveAll(seq)) {
                    if (gen != refreshGeneration.get()) return@withLock
                    builtInByKey[entry.key] = entry.value
                }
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
                        ) == PackageManager.PERMISSION_GRANTED && RoleConsentStore.contactsAccess(appContext),
                        resolveName = resolve@{ rec ->
                            var contacted = withContact(rec)
                            sipNames[contacted.remoteNumber]
                                ?.takeIf { contacted.transportType == CallTransportType.SIP }
                                ?.let { contacted = contacted.copy(remoteName = it, nameSource = CallerNameSource.CONTACT) }
                            if (contacted.nameSource == CallerNameSource.CONTACT) return@resolve contacted
                            // A failed contacts read leaves the row as it was (#1489).
                            val ruled = if (contactLookup == null) contacted else applySentNameRule(contacted)
                            val wording = builtInByKey[builtInNumberNameKey(ruled.lineId, ruled.remoteNumber)]
                                ?: builtInByKey[builtInNumberNameKey(null, ruled.remoteNumber)]
                                ?: return@resolve ruled
                            applyBuiltInName(
                                ruled,
                                mapOf(
                                    builtInNumberNameKey(ruled.lineId, ruled.remoteNumber) to wording,
                                    builtInNumberNameKey(null, ruled.remoteNumber) to wording,
                                )
                            )
                        }
                    )
                    // #1296: publish the truncation hint with the rows. A failed
                    // local SIP read keeps the previous flag, exactly like the
                    // rows it would have replaced.
                    if (sipLogs != null) {
                        _callLogsTruncated.value = sipTruncated == true || cellularTruncated
                    }
                    // #1521: this publication landed, so the read is no longer
                    // in flight; a failed local SIP read retains the previous
                    // rows (warm) but is never an authoritative empty. The
                    // technical reason is filtered before it can reach Recents.
                    _callLogsReadError.value =
                        if (sipLogs == null) sanitisedReadError(readError) else null
                    _callLogsReadState.value =
                        if (sipLogs == null) RecentsReadState.FAILED else RecentsReadState.LOADED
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
        // #834: transcript that is ready after the end-of-call caption drain,
        // which can take several seconds. The call row does not wait for it:
        // the transcript is attached in its own transaction when it is done.
        // Rejected/missed calls pass none.
        transcriptFuture: CompletableFuture<ClosedTranscript?>? = null,
        blockReason: RejectReason? = null,
        // #833 cause carry: failure-snapshot JSON for this SIP history row.
        // Additive defaulted param LAST so all existing callers are unchanged
        // compile-wise; null stores NULL (legacy decode exactly as before).
        causeJson: String? = null,
        quality: CallQualitySummary? = null,
    ) {
        ioScope.launch {
            var rowId = -1L
            historyWriteMutex.withLock {
                if (!store.isReady) return@withLock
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
                    put("cause", causeJson)
                }
                db.beginTransaction()
                try {
                    rowId = db.insert("sip_call_logs", null, values)
                    check(rowId != -1L) { "sip_call_logs insert failed" }
                    // Neither may the quality figures cost the call its row.
                    quality?.let {
                        runCatching {
                            db.execSQL(
                                "INSERT INTO call_quality (call_id, summary) VALUES (?, ?)",
                                arrayOf<Any?>(rowId, it.encode()),
                            )
                        }
                    }
                    // A reason that cannot be stored must not cost the call its row.
                    blockReason?.let {
                        runCatching { insertScreenedCall(db, CallTransportType.SIP, timestampMs, it) }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            refreshAll()
            if (rowId == -1L) return@launch
            transcriptFuture?.thenAccept { transcript ->
                if (transcript != null) attachTranscript(rowId, transcript)
            }
        }
    }

    /**
     * #834: adds the finished transcript to a call row that is already there.
     * Deleted or cleared in the meantime means no transcript either: ids are
     * AUTOINCREMENT, so [callId] can never belong to a later call. The epoch is
     * not compared across the drain: deleting another call in those seconds
     * must not cost this one its transcript.
     */
    private fun attachTranscript(callId: Long, transcript: ClosedTranscript) {
        ioScope.launch {
            historyWriteMutex.withLock {
                if (!store.isReady) return@withLock
                if (transcriptWriteGuard.mayWrite(callId, transcriptWriteGuard.currentEpoch())) {
                    transcripts.attach(callId, transcript)
                }
            }
            refreshAll()
        }
    }

    /**
     * #834: idempotent lazy-create guard for a database opened before these
     * tables existed (kept as a no-op safety net; schema v1 creates both).
     */
    private fun ensureTranscriptTables(db: SQLiteDatabase) {
        db.execSQL(CallHistorySchema.TRANSCRIPT_META)
        db.execSQL(CallHistorySchema.TRANSCRIPT_SEGMENTS)
    }

    /**
     * #834: persisted transcript of one call, or null when it has none. A
     * synchronous SQLite read: callers must stay off the main thread (same
     * contract as [labelFor]).
     */
    fun transcriptForCall(callId: Long): ClosedTranscript? {
        if (!store.isReady) return null
        return runCatching { transcripts.read(callId) }.getOrNull()
    }

    /** Quality of one saved call, null when none was measured. Reads the database: not on the main thread. */
    fun qualityForCall(callId: Long): CallQualitySummary? {
        if (!store.isReady) return null
        return runCatching {
            readableDatabase.rawQuery(
                "SELECT summary FROM call_quality WHERE call_id = ?", arrayOf(callId.toString()),
            ).use { if (it.moveToFirst()) CallQualitySummary.decode(it.getString(0)) else null }
        }.getOrNull()
    }

    private fun publishNearWriteUps() {
        runCatching { transcripts.states() }.onSuccess { _nearWriteUps.value = it }
    }

    /**
     * #834/#1280: the queue of own sides an older version saved. Blocking: not
     * for the main thread. Every change is published in [nearWriteUps].
     */
    val nearWriteUpQueue: NearWriteUpQueue = object : NearWriteUpQueue {
        override fun pending(): List<PendingNearAudio>? = when {
            // The history was set aside: no call row can own saved audio any more.
            store.state == CallHistoryStore.State.QUARANTINED -> emptyList()
            !store.isReady -> null
            else -> runCatching { transcripts.pending() }.getOrNull()
        }

        override fun giveUp(callId: Long) = write(Unit, transcriptChanged = true) { it.giveUp(callId) }

        private fun <T> write(refused: T, transcriptChanged: Boolean = false, block: (CallTranscriptTables) -> T): T =
            runBlocking {
                historyWriteMutex.withLock {
                    if (!store.isReady) return@withLock refused
                    block(transcripts).also {
                        if (transcriptChanged) readTranscriptCallIds()?.let { ids -> _transcriptCallIds.value = ids }
                        publishNearWriteUps()
                    }
                }
            }
    }

    /** [CallTranscriptTables] on the encrypted store. */
    private inner class StoreSql : HistorySql {
        override fun exec(sql: String, vararg args: Any?) = writableDatabase.execSQL(sql, args)

        override fun <T> query(sql: String, vararg args: Any, row: (HistoryRow) -> T): List<T> =
            readableDatabase.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { cursor ->
                val current = object : HistoryRow {
                    override fun text(column: Int): String? = cursor.getString(column)
                    override fun long(column: Int): Long? =
                        if (cursor.isNull(column)) null else cursor.getLong(column)
                }
                buildList { while (cursor.moveToNext()) add(row(current)) }
            }

        override fun <T> transaction(block: () -> T): T {
            val db = writableDatabase
            db.beginTransaction()
            try {
                return block().also { db.setTransactionSuccessful() }
            } finally {
                db.endTransaction()
            }
        }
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
                if (!store.isReady) return@withLock
                val db = writableDatabase
                db.beginTransaction()
                try {
                    ensureTranscriptTables(db)
                    // Explicit transcript deletes are primary; FK cascade is
                    // the backstop (DESIGN-C 3.3).
                    db.delete("sip_call_transcript_segments", null, null)
                    db.delete("sip_call_transcript_meta", null, null)
                    db.delete("near_write_up", null, null)
                    db.delete("call_quality", null, null)
                    // Telemetry 2 (#851): a cleared history must not keep in-flight traces.
                    db.delete("sip_call_trace", null, null)
                    db.delete("sip_call_logs", null, null)
                    db.delete("screened_calls", "transport = ?", arrayOf(CallTransportType.SIP.name))
                    // #609 merged seq: a history wipe drops its seq rows too, so a
                    // repopulated history reseeds instead of inheriting stale seqs.
                    db.delete(
                        "merged_call_seq",
                        "source = ?",
                        arrayOf(MergedSeqOrdering.SOURCE_SIP_CALL),
                    )
                    store.onCallHistoryCleared(db)
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            refreshAll()
        }
    }

    // ------------------------------------------------------------------
    // Telemetry 2 (#851): in-flight SIP call trace
    // ------------------------------------------------------------------

    /** #851 Telemetry 2: stamps the in-flight trace row; fire-and-forget, INSERT OR REPLACE per callId. */
    fun traceSipCallConnect(
        callId: String,
        remoteNumber: String,
        remoteName: String,
        accountId: String,
        accountLabel: String,
        direction: CallDirection,
        nameSource: CallerNameSource,
        isIncoming: Boolean,
        connectedAtMs: Long,
    ) {
        ioScope.launch {
            historyWriteMutex.withLock {
                if (!store.isReady) return@withLock
                runCatching {
                    val bootCount = runCatching {
                        Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
                    }.getOrDefault(-1)
                    writableDatabase.insertWithOnConflict(
                        "sip_call_trace", null, ContentValues().apply {
                            put("call_id", callId)
                            put("connected_at_ms", connectedAtMs)
                            put("boot_count", bootCount)
                            put("version_code", BuildConfig.VERSION_CODE)
                            put("version_name", BuildConfig.VERSION_NAME)
                            put("remote_number", remoteNumber)
                            put("remote_name", remoteName)
                            put("account_id", accountId)
                            put("account_label", accountLabel)
                            put("direction", direction.name)
                            put("name_source", nameSource.name)
                            put("is_incoming", if (isIncoming) 1 else 0)
                        },
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                }
            }
        }
    }

    /** #851 Telemetry 2: the traced call ended normally; its trace row is spent. */
    fun clearSipCallTrace(callId: String) {
        ioScope.launch {
            historyWriteMutex.withLock {
                if (!store.isReady) return@withLock
                runCatching {
                    writableDatabase.delete("sip_call_trace", "call_id = ?", arrayOf(callId))
                }
            }
        }
    }

    /** #851 Telemetry 2: once per process, reconciles surviving traces; blocking, failure-safe. */
    fun reconcileTraceRows(crashDir: File = CrashCapture.crashDir(appContext)) {
        if (!traceReconciled.compareAndSet(false, true)) return
        runBlocking {
            historyWriteMutex.withLock {
                if (!store.isReady) return@withLock
                runCatching { reconcileTraces(crashDir) }
            }
        }
    }

    private fun reconcileTraces(crashDir: File) {
        val db = writableDatabase
        val rows = readTraceRows()
        if (rows.isEmpty()) return
        val bootCount = runCatching {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        val versionCode = BuildConfig.VERSION_CODE
        val nowMs = System.currentTimeMillis()
        val optedIn = CrashReportingOptIn.isEnabled(appContext)
        val deaths = readTraceDeaths(crashDir, optedIn)
        db.beginTransaction()
        try {
            for (row in rows) reconcileTraceRow(db, row, bootCount, versionCode, deaths, nowMs)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refreshAll()
    }

    private fun reconcileTraceRow(
        db: SQLiteDatabase,
        row: TraceRow,
        bootCount: Int,
        versionCode: Int,
        deaths: List<TraceDeath>,
        nowMs: Long,
    ) {
        when (traceEndDecision(row.bootCount, bootCount, row.versionCode, versionCode)) {
            TraceEnd.DISCARD_UPDATE_DURING_CALL -> db.delete(
                "sip_call_trace", "call_id = ?", arrayOf(row.callId)
            )

            TraceEnd.RECORD_PHONE_RESTARTED -> recordStoppedCall(db, row, REASON_PHONE_RESTARTED, null, nowMs)
            TraceEnd.RECORD_APP_STOPPED -> {
                val enriched = traceEnrichment(deaths, row.connectedAtMs, nowMs)
                recordStoppedCall(db, row, REASON_APP_STOPPED, enriched, nowMs)
            }
        }
    }

    /** Inserts the stopped call's history row plus its end reason, then spends the trace. */
    private fun recordStoppedCall(db: SQLiteDatabase, row: TraceRow, reason: String, enriched: String?, nowMs: Long) {
        val values = ContentValues().apply {
            put("remote_number", row.remoteNumber)
            put("remote_name", row.remoteName)
            put("account_id", row.accountId)
            put("account_label", row.accountLabel)
            put("direction", stoppedCallDirection(row).name)
            put("timestamp_ms", row.connectedAtMs)
            put("duration_sec", 0L)
            put("name_source", row.nameSource)
        }
        val rowId = db.insert("sip_call_logs", null, values)
        if (rowId == -1L) return
        db.insert("call_end_reason", null, ContentValues().apply {
            put("call_id", rowId)
            put("reason", reason)
            enriched?.let { put("enriched", it) }
        })
        db.delete("sip_call_trace", "call_id = ?", arrayOf(row.callId))
    }

    /**
     * #851 Telemetry 2: calls that were stopped during a call, newest first, for
     * the problem report's stopped-calls section. Only rows with an end reason
     * join; the cap keeps the section short.
     */
    fun readStoppedCallsForReport(limit: Int = STOPPED_CALLS_REPORT_LIMIT): List<StoppedCall> = runCatching {
        readableDatabase.rawQuery(
            "SELECT l.remote_number, r.reason FROM sip_call_logs l" +
                " JOIN call_end_reason r ON r.call_id = l.id ORDER BY l.id DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(StoppedCall(cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty()))
            }
        }
    }.getOrDefault(emptyList())

    private fun readTraceRows(): List<TraceRow> = runCatching {
        readableDatabase.rawQuery(
            "SELECT call_id, connected_at_ms, boot_count, version_code, remote_number, remote_name," +
                " account_id, account_label, direction, name_source, is_incoming FROM sip_call_trace",
            null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(
                    TraceRow(
                        callId = cursor.getString(0),
                        connectedAtMs = cursor.getLong(1),
                        bootCount = cursor.getInt(2),
                        versionCode = cursor.getInt(3),
                        remoteNumber = cursor.getString(4).orEmpty(),
                        remoteName = cursor.getString(5).orEmpty(),
                        accountId = cursor.getString(6).orEmpty(),
                        accountLabel = cursor.getString(7).orEmpty(),
                        direction = cursor.getString(8).orEmpty(),
                        nameSource = cursor.getString(9).orEmpty(),
                        isIncoming = cursor.getInt(10),
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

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
                if (!store.isReady) return@withLock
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
                            db.delete("near_write_up", "call_id IN ($placeholders)", args)
                            db.delete("call_quality", "call_id IN ($placeholders)", args)
                            db.delete("sip_call_logs", "id IN ($placeholders)", args)
                            // #609: the row is gone for good (AUTOINCREMENT ids are
                            // never reused), so its merged-order key is dead weight;
                            // without this it lingers until the >5000 prune.
                            db.delete(
                                "merged_call_seq",
                                "source = ? AND source_id IN ($placeholders)",
                                arrayOf<Any?>(MergedSeqOrdering.SOURCE_SIP_CALL, *args),
                            )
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
            if (!store.isReady) return@launch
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
            if (!store.isReady) return@launch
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
            if (!store.isReady) return@launch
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
            if (!store.isReady) return@launch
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
            publishLabels()
            refreshAll()
        }
    }

    fun clearLabel(number: String) {
        val key = callerLabelKey(number)
        if (key.isEmpty()) return
        ioScope.launch {
            if (!store.isReady) return@launch
            writableDatabase.delete("caller_labels", "number_key = ?", arrayOf(key))
            publishLabels()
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
        if (!store.isReady) return null
        return runCatching {
            readableDatabase.rawQuery(
                "SELECT label FROM caller_labels WHERE number_key = ? LIMIT 1",
                arrayOf(key)
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /** Null when contacts cannot be read: no permission, no consent, or a failed query. */
    private fun buildContactNameLookup(regions: Set<String?>): Map<String?, Map<String, String>>? {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        // Play submission: consent-gated reads nothing, whatever the permission.
        if (!RoleConsentStore.contactsAccess(appContext)) return null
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
                val rows = buildList {
                    while (cursor.moveToNext()) {
                        add(cursor.getString(0).orEmpty() to cursor.getString(1).orEmpty())
                    }
                }
                contactNamesByRegion(rows, regions)
            }
        }.getOrNull()
    }

    /**
     * Null means the local read itself failed — distinct from "no SIP rows",
     * so publication never treats it as an authoritative empty history
     * (#34 step 4). One unreadable row is skipped without discarding the
     * rows already read. Rows are read unconditionally (no account or
     * permission filter): a row whose account was deleted keeps its stored
     * label and stays visible.
     */
    private fun readLocalSipLogs(): Pair<List<UnifiedCallRecord>?, String?> {
        val list = mutableListOf<UnifiedCallRecord>()
        try {
            readableDatabase.rawQuery(
                "SELECT id, remote_number, remote_name, account_id, account_label, direction, timestamp_ms, duration_sec, name_source, cause " +
                    // #609 follow-up: id (AUTOINCREMENT, persisted at insert) is
                    // PRIMARY so the LIMIT-2000 cap is arrival-newest: a backward
                    // clock jump must not let wall-newest-2000 drop just-arrived
                    // older-stamped rows. timestamp_ms stays display-only
                    // secondary; with id unique it never reorders (equal-wall
                    // rows are already id DESC).
                    "FROM sip_call_logs ORDER BY id DESC, timestamp_ms DESC LIMIT $RECENTS_HISTORY_CAP",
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
                                }.getOrDefault(CallerNameSource.UNKNOWN),
                                // #833 cause carry: column added after
                                // name_source (index 9); NULL legacy rows pass
                                // null through and decode exactly as before.
                                cause = cursor.getString(9)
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
            // #1521: keep only the failure-kind class name so Recents can offer
            // it behind See more info; exception messages are prose and are
            // never captured here, and sanitisedReadError shows known-safe
            // kinds only.
            return null to e.javaClass.simpleName
        }
        return list to null
    }

    private fun readSystemCellularLogs(gen: Long): List<UnifiedCallRecord> {
        if (!DefaultDialerHelper.hasCallLogAccess(appContext)) return emptyList()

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
            // backup/restore or vendor resets) is PRIMARY so the count<2000 cap
            // is arrival-newest: a backward clock jump must not let
            // wall-newest-2000 drop just-arrived older-DATE rows. DATE stays
            // display-only secondary.
            appContext.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls._ID} DESC, ${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                var count = 0
                while (gen == refreshGeneration.get() && count < RECENTS_HISTORY_CAP && cursor.moveToNext()) {
                    val sysId = cursor.getLong(0)
                    val number = cursor.getString(1).orEmpty()
                    // Play submission: consent-gated never surfaces Android's
                    // cached contact name, whatever the permission.
                    val cachedName = if (RoleConsentStore.contactsAccess(appContext)) cursor.getString(2).orEmpty() else ""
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
        return annotateOutgoingFailureJoins(list)
    }

    // ------------------------------------------------------------------
    // #833 honest call-failure reporting: the FAILED join
    // ------------------------------------------------------------------

    /**
     * #833 cellular failure persistence (b-fix3 defect 4 carry): stores the
     * captured cause chain as captured so readSystemCellularLogs can annotate
     * the matching outgoing system row. Annotation only: no refreshAll here
     * (a refresh would re-read and re-annotate; the join is read-side only).
     */
    fun noteCallFailure(chain: org.evensteven.phone.sip.CauseChain) {
        // B4 repair: only a real failed OUTGOING call is persisted for the
        // Recents FAILED join. Normal answered hangups and incoming ends
        // (which CellularCallManager also publishes) are never stored, so
        // the join can never relabel a successful call FAILED.
        if (!isFailureClass(chain)) return
        ioScope.launch {
            if (!store.isReady) return@launch
            writableDatabase.insert(
                "call_failures",
                null,
                ContentValues().apply {
                    put("ended_at_ms", chain.endedAtMs)
                    put("chain_json", chainJson(chain))
                    // transport keeps its CELLULAR default.
                }
            )
            writableDatabase.execSQL(CallHistorySchema.CALL_FAILURES_TRIM)
        }
    }

    /** Encodes the captured chain as compact JSON, nulls omitted, v=1. */
    private fun chainJson(chain: org.evensteven.phone.sip.CauseChain): String = org.json.JSONObject().apply {
        put("v", 1)
        put("telecomCode", chain.telecomCode)
        chain.telecomLabel?.let { put("telecomLabel", it) }
        chain.telecomDescription?.let { put("telecomDescription", it) }
        chain.telecomReason?.let { put("telecomReason", it) }
        chain.telephonyCause?.let { put("telephonyCause", it) }
        put("telephonyCauseDefaulted", chain.telephonyCauseDefaulted)
        chain.preciseCause?.let { put("preciseCause", it) }
        put("preciseCauseDefaulted", chain.preciseCauseDefaulted)
        chain.imsCode?.let { put("imsCode", it) }
        chain.imsExtra?.let { put("imsExtra", it) }
        chain.imsExtraText?.let { put("imsExtraText", it) }
        put("imsAbsent", chain.imsAbsent)
        chain.sipStatus?.let { put("sipStatus", it) }
        chain.sipReasonProtocol?.let { put("sipReasonProtocol", it) }
        chain.sipReasonCause?.let { put("sipReasonCause", it) }
        chain.sipReasonText?.let { put("sipReasonText", it) }
        put("provisionalOnly", chain.provisionalOnly)
        chain.classKey?.let { put("classKey", it) }
        put("endedAtMs", chain.endedAtMs)
        chain.lastProvisionalCodes?.let { put("lastProvisionalCodes", org.json.JSONArray(it)) }
        put("waitDurationMs", chain.waitDurationMs)
        chain.retryAdvice?.let { put("retryAdvice", it) }
        chain.blame?.let { put("blame", it) }
        put("isIncoming", chain.isIncoming)
        put("neverConnected", chain.neverConnected)
    }.toString()

    /**
     * True when a decoded stored snapshot is itself a real failed outgoing
     * call, by reconstructing the gate's [CauseChain] from the mirrored
     * [CallFailureFields] (sipPhrase/retryAdvice/blame do not drive the
     * gate and are not reconstructed).
     */
    private fun snapshotIsFailureClass(fields: CallFailureFields): Boolean = isFailureClass(
        CauseChain(
            telecomCode = fields.telecomCode,
            telecomLabel = fields.telecomLabel,
            telecomDescription = fields.telecomDescription,
            telecomReason = fields.telecomReason,
            telephonyCause = fields.telephonyCause,
            telephonyCauseDefaulted = fields.telephonyCauseDefaulted,
            preciseCause = fields.preciseCause,
            preciseCauseDefaulted = fields.preciseCauseDefaulted,
            imsCode = fields.imsCode,
            imsExtra = fields.imsExtra,
            imsExtraText = fields.imsExtraText,
            imsAbsent = fields.imsAbsent,
            sipStatus = fields.sipStatus,
            sipReasonProtocol = fields.sipReasonProtocol,
            sipReasonCause = fields.sipReasonCause,
            sipReasonText = fields.sipReasonText,
            provisionalOnly = fields.provisionalOnly,
            classKey = fields.classKey,
            endedAtMs = fields.endedAtMs,
            isIncoming = fields.isIncoming,
            neverConnected = fields.neverConnected,
        )
    )

    /**
     * Annotates outgoing CELLULAR rows whose call end matches a stored
     * call_failures row inside the join window around the row's expected
     * end (DATE + duration; see CallFailureJoin). Only stored captures
     * that are themselves failure-class annotate (see the filter below).
     * Never-connected (durationSec == 0) outgoing rows claim failure rows
     * first; each system row annotates at most the single nearest failure
     * row, and a failure row claimed by an earlier (never-connected) row
     * is not reused. INCOMING/MISSED/REJECTED and every other provider
     * type are never annotated; legacy rows without a matching failure
     * stay exactly today (no copy).
     */
    private fun annotateOutgoingFailureJoins(rows: List<UnifiedCallRecord>): List<UnifiedCallRecord> {
        // B4 repair: defense in depth at the join - a stored capture only
        // annotates when it is itself a real failed outgoing call under
        // the same gate the dialog uses. This also neutralizes non-failure
        // captures stored before the noteCallFailure gate existed.
        val failures = readCallFailures().filter { stored ->
            CallFailureJoin.decodeFailureSnapshot(stored.chainJson)
                ?.let { snapshotIsFailureClass(it.fields) } == true
        }
        if (failures.isEmpty()) return rows
        val outgoing = rows.indices.filter { joinableOutgoing(rows[it]) }
        if (outgoing.isEmpty()) return rows
        val offered = outgoing.map { CallFailureJoin.OutgoingRow(rows[it].timestampMs, rows[it].durationSec) }
        val claims = CallFailureJoin.claimFailureJoins(offered, failures)
        if (claims.isEmpty()) return rows
        val byId = failures.associateBy { it.id }
        val result = rows.toMutableList()
        for ((pos, failureId) in claims) {
            val rowIdx = outgoing[pos]
            val stored = byId[failureId] ?: continue
            val snapshot = checkNotNull(CallFailureJoin.decodeFailureSnapshot(stored.chainJson))
            val row = rows[rowIdx]
            result[rowIdx] = row.copy(
                // FAILED replaces OUTGOING on the row UI (row shows FAILED state).
                direction = CallDirection.FAILED,
                outcome = CallOutcome.FAILED,
                failureFields = snapshot.fields,
                failureVerbatim = CallFailureDisplay.verbatimRowText(snapshot.fields, CallTransportType.CELLULAR)
            )
        }
        return result
    }

    private fun joinableOutgoing(row: UnifiedCallRecord): Boolean =
        row.transportType == CallTransportType.CELLULAR &&
            row.systemCallLogId != null &&
            row.direction == CallDirection.OUTGOING

    /** Stored cellular failure captures, oldest id first; empty when unreadable. */
    private fun readCallFailures(): List<CallFailureJoin.StoredCallFailure> = runCatching {
        readableDatabase.rawQuery(
            "SELECT id, ended_at_ms, chain_json FROM call_failures WHERE transport = 'CELLULAR' ORDER BY id ASC",
            null
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        CallFailureJoin.StoredCallFailure(
                            id = cursor.getLong(0),
                            endedAtMs = cursor.getLong(1),
                            chainJson = cursor.getString(2).orEmpty()
                        )
                    )
                }
            }
        }
    }.getOrDefault(emptyList())


    /**
     * #609 merged-seq adapter (call-log DB): one AUTOINCREMENT seq per
     * (source, source_id) in `merged_call_seq`; newly seen pairs insert in
     * [MergedSeqOrdering.newKeysInAssignOrder] order, known pairs never
     * update, authoritative seqs are read back, and past the prune bound
     * non-visible rows are deleted. Refresh IO scope only, never main.
     *
     * #1328: ONE-TIME repair renumbers every listed call by its wall time
     * (marker written in the same transaction); afterwards new calls keep
     * #609 arrival order. Exception (#1334): a new row more than one day
     * older than the phone clock NOW did not just arrive — place it by
     * time, renumber again by time when that happens; after a clock jump
     * new calls are close to now and stay on top.
     */
    private fun assignMergedCallSeqs(encounter: List<UnifiedCallRecord>): Map<MergedSeqKey, Long> {
        try {
            return assignMergedCallSeqsChecked(encounter)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed renumber must leave a trace: the refresh falls back to
            // time order, and without this line the broken table would stay
            // silently broken. Fixed text only: no numbers, no names.
            Log.w(TAG, "merged call seq assignment failed; recents falls back to time order")
            throw e
        }
    }

    private fun assignMergedCallSeqsChecked(
        encounter: List<UnifiedCallRecord>,
        nowMs: Long = System.currentTimeMillis(),
    ): Map<MergedSeqKey, Long> {
        val encounterKeys = encounter.mapNotNull { it.mergedSeqKey() }
        val db = writableDatabase
        // Idempotent guards; schema v1 creates the tables.
        db.execSQL(CallHistorySchema.MERGED_CALL_SEQ)
        db.execSQL(CallHistorySchema.MERGED_CALL_SEQ_FIX)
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
        // #1328 repair: highest seq ever used in this table — max of the
        // table's own MAX(seq) and sqlite_sequence (deleted rows included) —
        // so the renumber starts ABOVE it: no number another row still has is
        // handed out (seq INTEGER PRIMARY KEY) and none is ever reused.
        val tableMax = db.compileStatement(
            "SELECT COALESCE(MAX(seq), 0) FROM merged_call_seq"
        ).use { it.simpleQueryForLong() }
        val sequenceMax = runCatching {
            db.compileStatement(
                "SELECT COALESCE(MAX(seq), 0) FROM sqlite_sequence WHERE name = 'merged_call_seq'"
            ).use { it.simpleQueryForLong() }
        }.getOrDefault(0L)
        val highWater = maxOf(tableMax, sequenceMax)
        val encounterWalls = encounter.mapNotNull { row ->
            row.mergedSeqKey()?.let { key -> key to row.timestampMs }
        }
        // #1328 ONE-TIME repair: the marker remembers it ran, written in the
        // same transaction as the renumber below, so an abort rolls both back
        // and the next start retries. While absent every listed call renumbers
        // by wall time; once set new calls keep #609 arrival order unless the
        // #1334 exception fires (a new row older than one day than the phone
        // clock NOW did not just arrive: renumber again by time).
        val repaired = mergedCallSeqFixDone(db)
        val plan = when {
            !repaired -> MergedSeqOrdering.renumberByWallTimePlan(seqs, encounterWalls, highWater)
            MergedSeqOrdering.hasOldArrival(newKeys.toSet(), encounterWalls, nowMs) ->
                MergedSeqOrdering.renumberByWallTimePlan(seqs, encounterWalls, highWater)
            // #1328/#1321 self-heal: a key inserted earlier but never placed by
            // wall time (missed decision / renumber did not follow the insert)
            // is no longer "new", so hasOldArrival cannot catch it again. Detect
            // an old-vs-now misplaced row by its persisted seq vs wall time.
            MergedSeqOrdering.hasMisplacedOldArrival(seqs, encounterWalls, nowMs) ->
                MergedSeqOrdering.renumberByWallTimePlan(seqs, encounterWalls, highWater)
            else -> emptyMap()
        }
        if (plan.isNotEmpty() || !repaired) {
            db.beginTransaction()
            try {
                for ((key, newSeq) in plan) {
                    db.update(
                        "merged_call_seq",
                        ContentValues().apply { put("seq", newSeq) },
                        "source = ? AND source_id = ?",
                        arrayOf(key.source, key.sourceId),
                    )
                }
                // The marker lands in the SAME transaction: a rolled-back
                // renumber forgets the repair and the next start retries it.
                if (!repaired) markMergedCallSeqFix(db)
                // Every new number sits above the highest seq ever used, so
                // AUTOINCREMENT follows on its own: the next handed-out seq is
                // above every renumbered row and one is never re-issued; the
                // AUTOINCREMENT bookkeeping is left untouched.
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            seqs = seqs + plan
        }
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

    /** True when the ONE-TIME #1328 renumber marker row is present. */
    private fun mergedCallSeqFixDone(db: SQLiteDatabase): Boolean {
        db.execSQL(CallHistorySchema.MERGED_CALL_SEQ_FIX) // idempotent guard for old stores
        return db.rawQuery(
            "SELECT flag FROM merged_call_seq_fix WHERE flag = ?",
            arrayOf(CallHistorySchema.MERGED_CALL_SEQ_FIX_FLAG),
        ).use { cursor -> cursor.moveToNext() }
    }

    /** Writes the ONE-TIME #1328 renumber marker; caller owns the transaction. */
    private fun markMergedCallSeqFix(db: SQLiteDatabase) {
        db.insertWithOnConflict(
            "merged_call_seq_fix", null,
            ContentValues().apply { put("flag", CallHistorySchema.MERGED_CALL_SEQ_FIX_FLAG) },
            SQLiteDatabase.CONFLICT_IGNORE,
        )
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
    fun wasRecentlyDialled(
        number: String,
        nowMs: Long = System.currentTimeMillis(),
        region: String? = null,
    ): Boolean {
        val since = (nowMs - RecentlyDialled.WINDOW_MS).toString()
        return dialledLately(
            number,
            sipNumbers = { sipNumbersDialledSince(since) },
            simNumbers = { simNumbersDialledSince(since) },
            simHistoryAllowed = DefaultDialerHelper.hasCallLogAccess(appContext),
            region = region,
            appSimNumbers = { DialledSimNumbers.recent(appContext, nowMs) },
        )
    }

    private fun sipNumbersDialledSince(sinceMs: String): List<String> =
        readableDatabase.rawQuery(
            // FAILED is an outgoing call that did not get through (#833): still dialled.
            "SELECT remote_number FROM sip_call_logs WHERE direction IN (?, ?) AND timestamp_ms >= ?",
            arrayOf(CallDirection.OUTGOING.name, CallDirection.FAILED.name, sinceMs)
        ).use { c -> buildList { while (c.moveToNext()) SipCaller.dialledNumber(c.getString(0))?.let(::add) } }

    private fun simNumbersDialledSince(sinceMs: String): List<DialledNumber> {
        val lines = simRepository.inventory.value.lines
        val cursor = appContext.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME, CallLog.Calls.PHONE_ACCOUNT_ID),
            "${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.DATE} >= ?",
            arrayOf(CallLog.Calls.OUTGOING_TYPE.toString(), sinceMs),
            null
        )
        // A null cursor means the provider died, which is not an empty history.
        return checkNotNull(cursor) { "call log not readable" }
            .use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val number = c.getString(0) ?: continue
                        val (line, _) = simRepository.resolveBySystemLogIds(c.getString(1), c.getString(2))
                        add(DialledNumber(number, lines.singleOrNull { it.id == line }?.homeCountry))
                    }
                }
            }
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

    /** Read and publish as one step, so an older read never replaces a newer one. */
    @Synchronized
    private fun publishLabels() = PersonalLabels.publish(readCallerLabels())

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
        private const val TAG = "UnifiedCallLog"

        private const val MAX_SCREENED_CALLS = 500

        /** #1296: how many newest rows Recents keeps per history source. */
        private const val RECENTS_HISTORY_CAP = 2000

        /** One call can change several log columns in a row; one refresh is enough. */
        private const val CALL_LOG_CHANGE_DELAY_MS = 180L

        // Telemetry 2 (#851) end reasons, stored verbatim in call_end_reason.
        private const val REASON_PHONE_RESTARTED = "phone restarted"
        private const val REASON_APP_STOPPED = "app stopped"

        /** Newest stopped calls in the report section; the section stays short. */
        private const val STOPPED_CALLS_REPORT_LIMIT = 5
    }
}

/** Deaths within a minute before connect are blamed on the stopped call. */
private const val DEATH_WINDOW_MS = 60_000L

/**
 * #1296 truncated-hint decision: one source read exactly [cap] rows, so it
 * stopped at its cap and older rows of that source are not published. Below
 * the cap nothing was hidden, so the hint stays off.
 */
internal fun hitRecentsCap(rowsRead: Int, cap: Int): Boolean = rowsRead == cap

/** #851 Telemetry 2: one surviving in-flight trace row. */
internal data class TraceRow(
    val callId: String,
    val connectedAtMs: Long,
    val bootCount: Int,
    val versionCode: Int,
    val remoteNumber: String,
    val remoteName: String,
    val accountId: String,
    val accountLabel: String,
    val direction: String,
    val nameSource: String,
    val isIncoming: Int,
)

/** #851 Telemetry 2: what the next start does with a traced call that never ended. */
internal enum class TraceEnd {
    DISCARD_UPDATE_DURING_CALL,
    RECORD_PHONE_RESTARTED,
    RECORD_APP_STOPPED,
}

/** #851 Telemetry 2: restart vs update-during-call vs app stop, per surviving trace row. */
internal fun traceEndDecision(
    storedBoot: Int,
    currentBoot: Int,
    storedVersionCode: Int,
    currentVersionCode: Int,
): TraceEnd = when {
    storedBoot != -1 && currentBoot != -1 && storedBoot != currentBoot -> TraceEnd.RECORD_PHONE_RESTARTED
    storedVersionCode != -1 && currentVersionCode != -1 &&
        storedVersionCode != currentVersionCode -> TraceEnd.DISCARD_UPDATE_DURING_CALL
    else -> TraceEnd.RECORD_APP_STOPPED
}

/** #851 Telemetry 2: an outgoing call that never reached a normal end logs FAILED. */
internal fun stoppedCallDirection(row: TraceRow): CallDirection =
    if (row.isIncoming == 1) CallDirection.INCOMING else CallDirection.FAILED

/** #851 Telemetry 2: one recorded death, category name only. */
internal data class TraceDeath(val atMs: Long, val category: String)

/**
 * #851 Telemetry 2: the first death inside [connectedAtMs - DEATH_WINDOW_MS,
 * nowMs] blames the stopped call; only its category name is kept.
 */
internal fun traceEnrichment(deaths: List<TraceDeath>, connectedAtMs: Long, nowMs: Long): String? =
    deaths.firstOrNull { it.atMs in (connectedAtMs - DEATH_WINDOW_MS)..nowMs }?.category

/**
 * #851 Telemetry 2: death candidates for enrichment. Pure reads only while
 * opted in - the unseen-exit consumer ([ProcessExitReader.readUnseen]) is
 * never called here, so nothing is consumed or re-watermarked.
 */
internal fun readTraceDeaths(crashDir: File, optedIn: Boolean): List<TraceDeath> {
    if (!optedIn) return emptyList()
    return buildList {
        ProcessExitReader.readLastExit(crashDir)?.let { add(TraceDeath(it.timestampMs, it.category.name)) }
        CrashCapture.readLastRecord(crashDir)?.let { add(TraceDeath(it.timestampMs, it.errorClassSimpleName)) }
    }
}
