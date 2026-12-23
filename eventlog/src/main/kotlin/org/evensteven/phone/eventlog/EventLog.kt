package org.evensteven.phone.eventlog

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors

/** Lifecycle of the encrypted store. */
enum class EventLogState {
    OK,

    /** Key material is unusable: reads are empty, writes are refused. */
    QUARANTINED,
}

/** Outcome of one enqueue attempt; a write never blocks or throws. */
enum class WriteResult {
    ACCEPTED,
    DROPPED_OVERFLOW,
    QUARANTINED,
    CLOSED,
}

/**
 * Public #851 event-log API. Foundation slice only: storage, retention,
 * export and lookup. No call/account producer is wired here yet (slice 2);
 * the only event path is the internal [writeSelfTest].
 *
 * Typical use (later slices):
 * ```
 * val eventLog = EventLog.open(context, detailTierEnabled = BuildConfig.DEBUG)
 * eventLog.write(EventLogEvent(kind = EventKind.CALL, callId = callId, outcome = "FAILED", sipCode = 486))
 * ```
 */
class EventLog private constructor(
    private val context: Context,
    private val keyManager: EventLogKeyManager,
    private val detailTierEnabled: Boolean,
    private val nowWallMs: () -> Long,
    private val nowElapsedMs: () -> Long,
    private val diag: (String) -> Unit,
    private var runtime: Runtime?,
    initialState: EventLogState,
) {
    /** Database, writer and their single writer thread; replaced by an explicit reset. */
    private class Runtime(
        val database: EventLogDatabase,
        val writer: EventLogWriter,
        val dispatcher: ExecutorCoroutineDispatcher,
        val scope: CoroutineScope,
    ) {
        fun close() {
            writer.close()
            scope.cancel()
            dispatcher.close()
            database.close()
        }
    }

    private val stateFlow = MutableStateFlow(initialState)
    private val noOverflow = MutableStateFlow(0L)
    private val noOverflowView = noOverflow.asStateFlow()

    /** Guards [runtime] between reset and close; never held across a suspension. */
    private val runtimeLock = Any()

    val state: StateFlow<EventLogState> = stateFlow.asStateFlow()

    /** Dropped-event count (queue overflow); zero while the store is unavailable. */
    val overflowCount: StateFlow<Long>
        get() = runtime?.writer?.overflowCount ?: noOverflowView

    /**
     * Enqueues one event. Suspending only for API shape: the implementation
     * does a non-blocking channel offer, so a call path is never delayed.
     */
    suspend fun write(event: EventLogEvent): WriteResult {
        val current = runtime
            ?: return if (stateFlow.value == EventLogState.QUARANTINED) {
                WriteResult.QUARANTINED
            } else {
                WriteResult.CLOSED
            }
        val row = event.toRow(nowWallMs(), nowElapsedMs(), detailTierEnabled)
        return if (current.writer.offer(row)) WriteResult.ACCEPTED else WriteResult.DROPPED_OVERFLOW
    }

    /** Internal self-test event path (no producer wiring in this slice). */
    suspend fun writeSelfTest(): WriteResult = write(EventLogEvent.selfTest())

    /** Single-event lookup by call id (Recents card #846 / #833 surfaces). */
    suspend fun latestForCall(callId: String): EventLogRow? =
        runtime?.database?.eventLogDao()?.latestForCall(callId)

    /** Masked text export; empty (header only) while quarantined. */
    suspend fun exportMasked(): String =
        EventLogExport.export(runtime?.database?.eventLogDao()?.all() ?: emptyList())

    /**
     * Explicit destructive reset of a QUARANTINED store (future "Clear event
     * log" user action): drops the old key material and set-aside files and
     * starts a new empty database. Returns false when not quarantined or on
     * failure - never silently wipes. A failed reset stays quarantined.
     */
    suspend fun resetQuarantined(): Boolean {
        if (stateFlow.value != EventLogState.QUARANTINED) return false
        return synchronized(runtimeLock) {
            if (stateFlow.value != EventLogState.QUARANTINED) {
                false
            } else {
                try {
                    // reset() clears the marker and the set-aside copies.
                    val passphrase = keyManager.reset()
                    runtime = createRuntime(
                        context, passphrase, nowWallMs, nowElapsedMs, diag,
                    )
                    stateFlow.value = EventLogState.OK
                    true
                } catch (e: Exception) {
                    // The old data is gone at this point; the marker keeps the
                    // next launch from treating it as a first run.
                    keyManager.markQuarantined()
                    diag("eventlog: reset failed (${e.javaClass.simpleName})")
                    false
                }
            }
        }
    }

    /**
     * Stops the writer and releases the database. Events still queued at this
     * moment are dropped (diagnostics degrade by dropping; nothing on a call
     * path waits for them), and the overflow counter of a future reset starts
     * from zero. Call at app shutdown or in tests.
     */
    fun close() {
        synchronized(runtimeLock) {
            runtime?.close()
            runtime = null
        }
    }

    companion object {
        private const val TAG = "EventLog"

        /**
         * Opens the log. [detailTierEnabled] should be the build's debug flag:
         * when false, debug-tier `detail` text is not stored (codes/outcome are).
         *
         * Call off the main thread on first use: Keystore unwrap and the first
         * database open do real file/crypto work (milliseconds, not seconds).
         * Once open, [write] only enqueues and is safe on a call path.
         */
        fun open(
            context: Context,
            detailTierEnabled: Boolean = false,
            nowWallMs: () -> Long = System::currentTimeMillis,
            nowElapsedMs: () -> Long = SystemClock::elapsedRealtime,
            diag: (String) -> Unit = { message -> Log.d(TAG, message) },
        ): EventLog {
            val appContext = context.applicationContext
            val keyManager = EventLogKeyManager(appContext)
            return try {
                when (val load = keyManager.load()) {
                    is KeyLoad.Ready -> EventLog(
                        appContext, keyManager, detailTierEnabled, nowWallMs, nowElapsedMs, diag,
                        runtime = createRuntime(
                            appContext, load.passphrase, nowWallMs, nowElapsedMs, diag,
                        ),
                        initialState = EventLogState.OK,
                    )

                    is KeyLoad.Quarantined -> {
                        // Marker FIRST: even if a rename fails, the next launch
                        // must not treat the state as fresh (#865 review finding).
                        keyManager.markQuarantined()
                        val moved = EventLogQuarantine.setAside(appContext, nowWallMs())
                        Log.w(
                            TAG,
                            "event log quarantined: ${load.reason}; set aside ${moved.size} file(s); " +
                                "writes refused until resetQuarantined()",
                        )
                        EventLog(
                            appContext, keyManager, detailTierEnabled, nowWallMs, nowElapsedMs, diag,
                            runtime = null,
                            initialState = EventLogState.QUARANTINED,
                        )
                    }
                }
            } catch (e: Exception) {
                // Keystore or native-library failure: degrade honestly (no DB,
                // no writes) instead of crashing the app on startup. The marker
                // and the set-aside keep it quarantined on the next launch even
                // though the key itself may still unwrap (#865 review finding).
                Log.w(TAG, "event log unavailable (${e.javaClass.simpleName}); writes refused")
                keyManager.markQuarantined()
                runCatching { EventLogQuarantine.setAside(appContext, nowWallMs()) }
                EventLog(
                    appContext, keyManager, detailTierEnabled, nowWallMs, nowElapsedMs, diag,
                    runtime = null,
                    initialState = EventLogState.QUARANTINED,
                )
            }
        }

        private fun createRuntime(
            context: Context,
            passphrase: ByteArray,
            nowWallMs: () -> Long,
            nowElapsedMs: () -> Long,
            diag: (String) -> Unit,
        ): Runtime {
            val database = EventLogDatabase.open(context, passphrase)
            val executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "eventlog-writer").apply { isDaemon = true }
            }
            val dispatcher = executor.asCoroutineDispatcher()
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val dao = database.eventLogDao()
            val retention = RetentionPruner(
                store = object : RetentionStore {
                    override suspend fun deleteOlderThan(cutoffMs: Long, batch: Int): Int =
                        dao.deleteOlderThan(cutoffMs, batch)

                    override suspend fun deleteOldest(batch: Int): Int = dao.deleteOldest(batch)
                },
                fileBytes = { databaseFileBytes(context) },
                checkpoint = { checkpoint(database, diag) },
                diag = diag,
            )
            val writer = EventLogWriter(dao, retention, scope, nowWallMs, diag)
            return Runtime(database, writer, dispatcher, scope)
        }

        /** 20 MB budget basis: database file + WAL file (Steve's decision). */
        internal fun databaseFileBytes(context: Context): Long {
            val database = EventLogDatabase.databaseFile(context)
            return database.length() + File(database.path + "-wal").length()
        }

        /**
         * Truncates the WAL and returns freed pages to the file system
         * (auto_vacuum=INCREMENTAL is set in [EventLogDatabase]) so the size
         * budget measures real disk use after a prune.
         */
        private suspend fun checkpoint(database: EventLogDatabase, diag: (String) -> Unit) {
            // (busy, log, checkpointed): a busy result means a reader held the
            // WAL and the file size did not drop - reported, not hidden.
            database.query("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                if (cursor.moveToFirst() && cursor.getInt(0) != 0) {
                    diag("eventlog: wal checkpoint busy; size may not shrink yet")
                }
            }
            database.query("PRAGMA incremental_vacuum", null).use { it.moveToFirst() }
        }
    }
}
