package org.evensteven.phone.messaging

import android.content.Context
import android.database.SQLException
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.counterjoin.counterOf
import org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.data.MergedSeqKey
import org.evensteven.phone.data.MergedSeqOrdering
import org.evensteven.phone.eventlog.KeyLoad
import org.evensteven.phone.eventlog.messages.ConversationSeqRow
import org.evensteven.phone.eventlog.messages.LegacyMessagesImport
import org.evensteven.phone.eventlog.messages.ThreadAddressRow
import org.evensteven.phone.eventlog.messages.VoipMessageDao
import org.evensteven.phone.eventlog.messages.VoipMessageRow
import org.evensteven.phone.eventlog.messages.VoipMessagesDatabase
import org.evensteven.phone.eventlog.messages.VoipMessagesKeyManager
import org.evensteven.phone.eventlog.messages.VoipMessagesQuarantine
import org.evensteven.phone.eventlog.messages.isDamagedDatabase
import org.evensteven.phone.eventlog.messages.MessagesOpenResult
import org.evensteven.phone.eventlog.messages.openMessagesStore
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.evensteven.phone.service.JoinNotificationPolicy
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Lifecycle of the encrypted VoIP message store. */
enum class VoipMessageStoreState {
    OK,

    /** Key material is unusable: reads are empty, writes are refused, files are set aside. */
    QUARANTINED,

    /** Keystore or library failure: writes refused until the next launch, nothing moved. */
    UNAVAILABLE,
}

/** Where a SIP text that arrived is now: in the database, in an encrypted file, or nowhere on disk. */
enum class SipTextKept { STORED, HELD, MEMORY_ONLY }

/**
 * :app adapter for [VoipMessageStore] (#18), now backed by the encrypted
 * Room/SQLCipher foundation in :eventlog (#851 Store B). SQLite persistence
 * plus the StateFlow surface the UI already consumes. Conversation policy
 * (thread keys, record construction, row mapping) lives transport-free in
 * :core-messaging; this class stores rows, keeps the #842 status-honesty
 * rules and publishes snapshots. Local-only, 100% offline.
 *
 * Storage: [VoipMessagesDatabase] - whole-database SQLCipher with a random
 * key wrapped by the Android Keystore ([VoipMessagesKeyManager]). On key loss
 * the database is set aside (quarantine), never silently reset: reads return
 * empty, writes are refused with a category log, and [storeState] reports it.
 *
 * An update imports the old plaintext database once ([LegacyMessagesImport],
 * Steve's #851 decision of 22 December 2026). Pictures and provider cursors
 * stay as they are, because message ids do not change.
 */
class VoipMessageRepository(
    context: Context,
    private val screenIncoming: (String, String) -> ScreeningOutcome =
        { address, body -> screenIncomingInternetText(context.applicationContext, address, body) },
) : VoipMessageStore {

    private val appContext = context.applicationContext
    private val openedSends by lazy {
        OpenedSends(appContext.getSharedPreferences("evensteven_messages_seen", Context.MODE_PRIVATE))
    }
    private val providerPrefs = appContext.getSharedPreferences("provider_messages", Context.MODE_PRIVATE)
    // Lazy: KeyStore access can throw and must not escape Application.onCreate (#946).
    private val keyManager by lazy { VoipMessagesKeyManager(appContext) }

    /** Null while quarantined (or after [close]); every accessor below handles it. */
    @Volatile
    private var database: VoipMessagesDatabase? = null

    @Volatile
    private var dao: VoipMessageDao? = null

    private val _storeState = MutableStateFlow(VoipMessageStoreState.OK)
    val storeState: StateFlow<VoipMessageStoreState> = _storeState.asStateFlow()

    private val _conversations = MutableStateFlow<List<VoipConversation>>(emptyList())
    val conversations: StateFlow<List<VoipConversation>> = _conversations.asStateFlow()

    private val _totalUnreadCount = MutableStateFlow(0)
    val totalUnreadCount: StateFlow<Int> = _totalUnreadCount.asStateFlow()

    /** Monotonic revision counter incremented on any DB change so open chat threads refresh immediately. */
    private val _messagesVersion = MutableStateFlow(0L)
    val messagesVersion: StateFlow<Long> = _messagesVersion.asStateFlow()

    /**
     * NETLOSS-5: engine callbacks and the row insert race (the engine can
     * emit a terminal state before the coordinator has persisted the row).
     * A status for an unknown id is held here and applied when the row
     * arrives; [statusLock] makes "query then hold" atomic with
     * "insert then consume".
     */
    private val statusLock = ReentrantLock()
    private val pendingStatusUpdates = HashMap<String, Pair<VoipMessageStatus, String>>()

    /**
     * What a full disk refused, written as soon as it can be: SIP texts that arrived, by row id, and
     * SIP outcomes. Only in memory, so the notification of such a text says that it is not saved.
     * Both are guarded by [statusLock].
     */
    private val unsavedTexts = LinkedHashMap<String, VoipMessage>()
    private val unsavedStatuses = LinkedHashMap<String, Pair<VoipMessageStatus, String>>()
    private var unsavedRetryPlanned = false

    /** Row id by the id the SIP engine gave the send. Engine ids mean nothing after this process. */
    private val rowIdByEngineId: MutableMap<String, String> =
        Collections.synchronizedMap(object : LinkedHashMap<String, String>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > MAX_ENGINE_IDS
        })

    private val _legacyImportPending = MutableStateFlow(false)

    /** True while old texts wait in the old database because their import failed. */
    val legacyImportPending: StateFlow<Boolean> = _legacyImportPending.asStateFlow()

    private val _keyLost = MutableStateFlow(false)

    /** True when the key is still missing after the phone was restarted: [resetQuarantined] may then start fresh. */
    val keyLost: StateFlow<Boolean> = _keyLost.asStateFlow()

    /** Copied, but the check did not finish: only a full import may open the store again. */
    private var importUnchecked = false
    private var lastAutomaticRetryMs = 0L

    /** True while [retry] or [resetQuarantined] holds [statusLock] for an import, which can take seconds. */
    @Volatile
    private var importRunning = false
    private val background by lazy { Executors.newSingleThreadExecutor() }
    private val sipSpool = SipTextSpool(File(appContext.noBackupFilesDir, "sip_spool"))
    private val queued = AtomicInteger()

    /** Held texts, by row id, that look like a second copy: announced only if they turn out to be new. */
    private val unannounced = ConcurrentHashMap<String, (VoipMessage, SipTextKept) -> Unit>()

    /**
     * #950: texts whose notice already went out while they had no row yet (HELD/MEMORY_ONLY).
     * Their row must not be announced again when it is stored later; the preference is the
     * crash-safe copy of the same fact.
     */
    private val heldAnnounced = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val heldAnnouncePrefs = appContext.getSharedPreferences("sip_announce_held", Context.MODE_PRIVATE)

    /** #1624: tells the person about a text that was not sent while its conversation is closed. */
    @Volatile
    var unsentNotices: UnsentTextNotices? = null

    /** #950: where an announce intent that survived a crash is delivered; null defers the sweep. */
    @Volatile
    var pendingAnnounceSink: ((VoipMessage) -> Unit)? = null

    /**
     * #950: announce a held text that a later start stores. The caller's announce
     * ([receiveSipText]) died with the process that spooled the text, so the start
     * that drains the spool has nobody to tell; the app wires this to its notice.
     * Buffered while the drain runs before the app could wire it (the repository
     * is constructed before the coordinator): [flushPendingHeldAnnounces] delivers.
     */
    var onHeldTextAnnounce: ((VoipMessage, SipTextKept) -> Unit)? = null

    private val pendingHeldAnnounces = mutableListOf<Pair<VoipMessage, SipTextKept>>()

    /** Opens when the first copy of the old texts has ended, whether it worked or not. */
    private val firstImport = CountDownLatch(1)
    private val startedAtMs = System.currentTimeMillis()
    private val onMainThread: Boolean get() = Looper.myLooper() == Looper.getMainLooper()

    /**
     * Runs [block] now. Only the main thread never waits for another holder of [statusLock]:
     * then [block], and every later one until the queue is empty, runs in call order on a
     * background thread. If the process dies first the change is lost, as if it had waited.
     * There a failed write (full disk) is logged, because nobody could catch it and the app
     * would stop; other threads get the exception.
     */
    fun withoutFreezing(block: () -> Unit) {
        if (!onMainThread) {
            block()
        } else if (queued.get() == 0 && statusLock.tryLock()) {
            try {
                logFailedWrite(block)
            } finally {
                statusLock.unlock()
            }
        } else {
            queued.incrementAndGet()
            background.execute {
                try {
                    // As above: what [block] looks up first must not be read in the middle of an import.
                    statusLock.withLock { logFailedWrite(block) }
                } finally {
                    queued.decrementAndGet()
                }
            }
        }
    }

    /** True when [write] went through. A full disk or a damaged file is logged; the caller holds [statusLock]. */
    private inline fun logFailedWrite(write: () -> Unit): Boolean = try {
        write()
        true
    } catch (e: Exception) {
        val damaged = isDamagedDatabase(e)
        if (e !is SQLException && !damaged) throw e
        Log.w(TAG, "message store write failed type=${e.javaClass.simpleName}")
        if (damaged && dao != null) quarantine("write_failed type=${e.javaClass.simpleName}")
        false
    }

    /** The caller holds [statusLock]. */
    private inline fun whileImporting(block: () -> Unit) {
        importRunning = true
        try {
            block()
        } finally {
            importRunning = false
        }
    }

    init {
        // This runs in Application.onCreate. A long history takes many seconds to copy (20,000 texts:
        // 7 to 15 s on emulators), so it is copied after the start, with the notice shown until then.
        val old = LegacyMessagesImport.oldFile(appContext)
        val large = old.length() + File(old.path + "-wal").length() > LARGE_OLD_STORE_BYTES
        // A large history is copied first: held SIP texts are stored after it.
        start(withImport = !large, storeHeld = !large)
        if (!large) {
            firstImport.countDown()
        } else {
            background.execute {
                try {
                    retry()
                } finally {
                    firstImport.countDown()
                }
            }
        }
    }

    /**
     * Waits until the first copy of the old texts has ended; not on the main thread. A provider
     * sync before that would not find the old conversation of a new text, and would drop the
     * delivery report of an old one. A failed copy does not hold new texts back.
     */
    fun awaitFirstImport() = firstImport.await()

    private fun start(withImport: Boolean, storeHeld: Boolean = true) {
        openStore()
        if (withImport) {
            importLegacyStore()
        } else {
            _legacyImportPending.value = LegacyMessagesImport.oldFile(appContext).exists()
        }
        try {
            reconcileInterruptedSipSends()
            refreshConversations()
            if (storeHeld) statusLock.withLock { storeHeldSipTexts(fromStart = true) }
        } catch (e: Exception) {
            // Opening reads no message page, so damage can surface here. This runs in
            // Application.onCreate: refuse the store instead of crashing every launch.
            if (isDamagedDatabase(e)) quarantine("read_failed type=${e.javaClass.simpleName}") else disable(e)
        }
        // #950: texts stored but never announced (crash between the two) get their notice at startup.
        announcePendingAnnounces()
    }

    /** User action: opens the store again and brings waiting old texts over. Not on the main thread. */
    fun retry() {
        statusLock.withLock {
            whileImporting {
                if (_storeState.value != VoipMessageStoreState.OK) {
                    openAgain()
                } else if (dao != null) {
                    importLegacyStore()
                    runCatching {
                        // The old texts were not there yet when start() did this.
                        reconcileInterruptedSipSends(sentBeforeMs = startedAtMs)
                        refreshConversations()
                        storeHeldSipTexts(fromStart = true)
                    }.onFailure(::disable)
                }
            }
            // #950: held texts stored by this retry may carry an announce intent that never went out.
            announcePendingAnnounces()
        }
    }

    /** Opens the store as it is, and with its set-aside files put back when their key works again. */
    private fun openAgain() {
        if (_storeState.value == VoipMessageStoreState.UNAVAILABLE) start(withImport = true)
        if (_storeState.value == VoipMessageStoreState.QUARANTINED && keyManager.restoreQuarantined()) {
            start(withImport = true)
        }
    }

    /**
     * Opens the store again after a temporary Keystore or disk failure, so that one
     * bad moment at launch does not cost every text until the next launch. Callers may
     * be on the main thread: at most one try in five seconds, and never the import.
     */
    private fun reopen(): Boolean {
        // An import may have just started: the main thread does not wait for it.
        if (!onMainThread) statusLock.lock() else if (!statusLock.tryLock()) return dao != null
        try {
            return reopenLocked()
        } finally {
            statusLock.unlock()
        }
    }

    private fun reopenLocked(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val due = lastAutomaticRetryMs == 0L || now - lastAutomaticRetryMs >= AUTOMATIC_RETRY_MS
        if (dao == null && due && !importUnchecked && _storeState.value == VoipMessageStoreState.UNAVAILABLE) {
            lastAutomaticRetryMs = now
            start(withImport = false)
        }
        return dao != null
    }

    /**
     * Brings the texts of the old plaintext database over, then removes that file.
     * It is removed only after the encrypted store was opened a second time with the
     * stored key and compared. After any failure the old file stays, this store works
     * without the old texts, and the next start or the user tries again.
     */
    private fun importLegacyStore() {
        val store = database ?: return
        val old = LegacyMessagesImport.oldFile(appContext)
        try {
            LegacyMessagesImport.removeRetired(old)
            if (!old.exists()) {
                keyManager.markLegacySettled()
                _legacyImportPending.value = false
                return
            }
            _legacyImportPending.value = true
            // Checked before, only the removal failed: a second copy would bring back texts deleted since.
            if (keyManager.checkedLegacyFile != LegacyMessagesImport.stamp(old)) copyLegacyStore(old, store)
            check(LegacyMessagesImport.retire(old)) { "old database could not be renamed" }
            keyManager.markLegacySettled()
            _legacyImportPending.value = false
            Log.i(TAG, "old message store imported")
        } catch (e: Exception) {
            Log.w(TAG, "old message store kept, import retries later type=${e.javaClass.simpleName}")
            // Copied but not checked: a text deleted now would come back with the next
            // import, so the store stays closed until a retry gets through.
            if (importUnchecked) disable(e)
        }
    }

    private fun copyLegacyStore(old: File, store: VoipMessagesDatabase) {
        val added = LegacyMessagesImport.copy(old, store, append = keyManager.isLegacySettled)
        importUnchecked = true
        LegacyMessagesImport.flush(store)
        // A second connection with the key as stored: this is what the next launch will see.
        val key = checkNotNull(keyManager.load() as? KeyLoad.Ready) { "stored key does not load" }
        val second = VoipMessagesDatabase.open(appContext, key.passphrase)
        try {
            LegacyMessagesImport.verify(old, second, added)
        } finally {
            second.close()
        }
        keyManager.markLegacyChecked(LegacyMessagesImport.stamp(old))
        importUnchecked = false
    }

    /**
     * Loads the Keystore-wrapped key and opens the encrypted database. Lost key
     * material or an unreadable file quarantines (files set aside, never deleted);
     * a Keystore or library failure only refuses writes until the next launch.
     */
    private fun openStore() {
        val result = openMessagesStore(
            loadKey = { keyManager.load() },
            openDatabase = { VoipMessagesDatabase.open(appContext, it) },
        )
        when (result) {
            is MessagesOpenResult.Ready -> {
                keyManager.markOpened()
                database = result.database
                dao = result.database.voipMessageDao()
                _keyLost.value = false
                _storeState.value = VoipMessageStoreState.OK
            }
            is MessagesOpenResult.Quarantined -> quarantine(result.reason)
            is MessagesOpenResult.Unavailable -> disable(result.cause)
        }
    }

    /**
     * Refuses the store until a retry; files stay where they are. The database object is
     * not closed, because another thread may be in the middle of a query on it.
     */
    private fun disable(cause: Throwable) {
        database = null
        dao = null
        _keyLost.value = runCatching { keyManager.lostKey.isLost }.getOrDefault(false)
        _storeState.value = VoipMessageStoreState.UNAVAILABLE
        Log.w(TAG, "message store unavailable type=${cause.javaClass.simpleName}")
    }

    private fun quarantine(reason: String) {
        // The marker is written FIRST: even if the files cannot be renamed, the
        // next launch must not treat the still-valid key as a fresh start.
        keyManager.markQuarantined()
        val moved = VoipMessagesQuarantine.setAside(appContext, System.currentTimeMillis())
        database = null
        dao = null
        _storeState.value = VoipMessageStoreState.QUARANTINED
        Log.w(TAG, "message store quarantined category=$reason moved=${moved.size}")
    }

    /**
     * False while the store is quarantined, unavailable or closed: nothing new can be kept.
     * Also false on the main thread during an import, so that a send is refused, not stuck.
     */
    val isWritable: Boolean get() = !(importRunning && onMainThread) && (dao != null || reopen())

    /**
     * The DAO for a mutating operation, or null with a category-only refusal log
     * while the store is quarantined/closed. Never logs content.
     */
    private fun writableDao(op: String): VoipMessageDao? {
        if (dao == null) reopen()
        val current = dao
        if (current == null) Log.w(TAG, "message store write refused category=quarantined op=$op")
        return current
    }

    /**
     * Explicit reset of a store that cannot be opened any more: it is quarantined, or its key is
     * still missing after a phone restart ([keyLost]). Starts a fresh empty database with a new
     * key under a new alias, and keeps the old files, wrapped key and alias. Only an explicit
     * user action may call this (the notice on the Messages tab).
     */
    fun resetQuarantined() {
        statusLock.withLock { whileImporting(::resetLocked) }
        Log.i(TAG, "message store reset category=explicit state=${_storeState.value}")
    }

    private fun resetLocked() {
        // The key may have come back since the notice was shown: then nothing is reset.
        if (_storeState.value == VoipMessageStoreState.QUARANTINED || _keyLost.value) openAgain()
        val lost = _storeState.value == VoipMessageStoreState.UNAVAILABLE && _keyLost.value
        if (_storeState.value != VoipMessageStoreState.QUARANTINED && !lost) {
            Log.w(TAG, "message store reset ignored category=not_quarantined")
            return
        }
        database?.close()
        database = null
        dao = null
        pendingStatusUpdates.clear()
        pendingHeldAnnounces.clear()
        try {
            keyManager.reset()
        } catch (e: Exception) {
            Log.w(TAG, "message store reset failed type=${e.javaClass.simpleName}")
            return
        }
        // The message list starts empty, as the warning says (#1003). The provider cursors stay, or the
        // next sync would bring back every text the relay still has, also those deleted here. Texts that
        // arrived while the store was closed still come: the sync does not run then.
        // An old plaintext file that was never brought over is not lost, so its texts do come.
        _storeState.value = VoipMessageStoreState.OK
        start(withImport = true)
    }

    /** Closes the database (tests and process teardown); a later call reopens nothing. */
    fun close() {
        statusLock.withLock {
            database?.close()
            database = null
            dao = null
            pendingStatusUpdates.clear()
            unannounced.clear()
            unsavedTexts.clear()
            unsavedStatuses.clear()
            heldAnnounced.clear()
            pendingHeldAnnounces.clear()
        }
    }

    override fun recordIncoming(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        transport: VoipMessageTransport,
        externalId: String,
        timestampMs: Long?,
        isRead: Boolean
    ): VoipMessage {
        val msg = VoipMessageFactory.incoming(
            accountId = accountId,
            remoteAddress = remoteAddress,
            remoteDisplayName = remoteDisplayName,
            body = body,
            transport = transport,
            externalId = externalId,
            timestampMs = timestampMs ?: System.currentTimeMillis(),
            isRead = isRead,
            newId = { UUID.randomUUID().toString() }
        )
        if (transport == VoipMessageTransport.VOIP_SMS_GATEWAY && shouldMoveToBlocked(msg)) {
            // Provider pictures and mailbox deduplication keep using the original row id.
            val blocked = msg.copy(threadKey = BLOCKED_THREAD_KEY, isRead = true)
            if (statusLock.withLock { storeNow(blocked) }) return blocked
        }
        withoutFreezing {
            insertOrReplace(msg)
            refreshConversations()
        }
        return msg
    }

    /**
     * "Is it the second copy" and the insert are one step: SIP and mailbox run on different threads.
     * Held SIP texts are stored first, so that [block] finds them. Not on the main thread.
     */
    fun <T> oneCopyAtATime(block: () -> T): T = statusLock.withLock {
        storeTextsFromMemory()
        storeHeldSipTexts(fromStart = true)
        block()
    }

    /**
     * See [SmsCopies]; call inside [oneCopyAtATime] together with the insert. False while the store is
     * closed. With [record] false it only asks, and then needs no lock.
     */
    fun isSecondCopy(
        accountId: String,
        way: SmsCopies.Way,
        id: String,
        peer: String,
        text: String,
        timeMs: Long,
        record: Boolean = true,
    ): Boolean {
        val rows = CopyRows(dao ?: return false)
        return SmsCopies(rows).isSecondCopy(accountId, way, id, peer, text, timeMs, record)
    }

    /**
     * This mailbox text is a short one: its SIP copy may still come. The text is stored already, so a
     * failure here must not stop its notification; then the SIP copy is shown too.
     */
    fun expectSipCopy(messageId: String) {
        statusLock.withLock { logFailedWrite { writableDao("copy_id")?.setCopyId(messageId, VoipMessageRow.COPY_EXPECTED) } }
    }

    /** True when this message is stored, also when only its other copy is. */
    fun isStored(accountId: String, messageId: String): Boolean =
        getMessage(messageId) != null || dao?.pairedWith(accountId, messageId) != null

    private class CopyRows(private val dao: VoipMessageDao) : SmsCopies.Rows {
        override fun unpaired(accountId: String, way: SmsCopies.Way, fromMs: Long, toMs: Long) = when (way) {
            SmsCopies.Way.SIP -> dao.unpairedSip(accountId, fromMs, toMs)
            SmsCopies.Way.MAILBOX -> dao.unpairedMailbox(accountId, fromMs, toMs)
        }.asReversed().map(::copyRow)

        override fun pairedWith(accountId: String, copyId: String) = dao.pairedWith(accountId, copyId)?.let(::copyRow)

        override fun pair(rowId: String, copyId: String) = dao.setCopyId(rowId, copyId)

        private fun copyRow(row: VoipMessageRow) = SmsCopies.Row(row.id, row.remoteAddress, row.body, row.timestampMs)
    }

    override fun recordOutgoing(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        status: VoipMessageStatus,
        transport: VoipMessageTransport,
        externalId: String,
        errorDetail: String,
        timestampMs: Long?
    ): VoipMessage {
        val msg = VoipMessageFactory.outgoing(
            accountId = accountId,
            remoteAddress = remoteAddress,
            remoteDisplayName = remoteDisplayName,
            body = body,
            status = status,
            transport = transport,
            externalId = externalId,
            errorDetail = errorDetail,
            timestampMs = timestampMs ?: System.currentTimeMillis(),
            newId = { UUID.randomUUID().toString() }
        )
        withoutFreezing {
            insertOrReplace(msg)
            refreshConversations()
        }
        return msg
    }

    /**
     * Takes a SIP text that arrived and calls [announce] for it, at once; not for a repeat.
     * Before this returns, the text is in the database or in [SipTextSpool] on the disk:
     * the main thread does not wait for a busy store, it holds the text on the disk and
     * stores it after what runs now. A full disk or a closed store holds it too.
     * A text that the line's mailbox already brought ([SmsCopies]) is neither stored nor announced.
     */
    fun receiveSipText(text: IncomingSipText, announce: (VoipMessage, SipTextKept) -> Unit) {
        val rowId = SipMessageIntake.rowId(text.accountId, text.messageId)
        // Held on the disk means announced before.
        if (sipSpool.has(rowId)) return
        val screened = text.copy(moveToBlocked = screenIncoming(text.remoteAddress, text.body) is ScreeningOutcome.Reject)
        if (!onMainThread) {
            statusLock.lock()
        } else if (queued.get() != 0 || !statusLock.tryLock()) {
            // Reads do not wait for the writer. An old text that is not copied yet is not found here.
            val known = runCatching {
                SipMessageIntake.newRowId(text.accountId, text.messageId) { getMessage(it) } == null
            }.getOrDefault(false)
            if (known) return
            if (screened.moveToBlocked) {
                // The lock holder may be storing the other copy. Keep the arrival decision
                // on disk now and settle deduplication, folder and notification together.
                unannounced[rowId] = announce
                sipSpool.put(rowId, screened)
                withoutFreezing {
                    statusLock.withLock {
                        val callback = unannounced.remove(rowId) ?: return@withLock
                        val result = keepSipTextLocked(screened)
                        if (result != null) {
                            callback(result.first, result.second)
                            noteAnnounceFired(rowId, result.second)
                        }
                    }
                }
                return
            }
            val remote = NanpNumber.sameContact(text.remoteAddress, remoteAddresses(text.accountId))
            // The mailbox may be storing this very text now: the store decides first. Only an import takes too long.
            val maybeCopy = !importRunning || runCatching { isSecondSipCopy(text, rowId, record = false) }.getOrDefault(false)
            // Set first: another thread may store the text as soon as it is on the disk.
            if (maybeCopy) unannounced[rowId] = announce
            val held = sipSpool.put(rowId, text)
            if (maybeCopy && held) {
                withoutFreezing {
                    statusLock.withLock {
                        storeHeldSipTexts()
                        // Still undecided, the store does not work: one notice too many is better than none.
                        val fired = unannounced.remove(rowId)?.invoke(sipMessage(text, rowId, remote), SipTextKept.HELD)
                        // #950: the notice went out for a text without a row; remember it so the row is never announced again.
                        if (fired != null) noteAnnounceFired(rowId, SipTextKept.HELD)
                    }
                }
                return
            }
            unannounced.remove(rowId)
            // Queued first: what [announce] queues (read, when the thread is open) comes after it.
            withoutFreezing {
                statusLock.withLock { if (held) storeHeldSipTexts() else keepSipTextLocked(text) }
            }
            announce(sipMessage(text, rowId, remote), if (held) SipTextKept.HELD else SipTextKept.MEMORY_ONLY)
            // #950: the notice went out; spend the announce intent (a rowless text is remembered for when its row lands).
            noteAnnounceFired(rowId, if (held) SipTextKept.HELD else SipTextKept.MEMORY_ONLY)
            return
        }
        val result = try {
            keepSipTextLocked(screened)
        } finally {
            statusLock.unlock()
        }
        result?.let { announce(it.first, it.second) }
        // #950: the notice went out (STORED) or waits for its row (HELD/MEMORY_ONLY); either way the intent is spent here.
        result?.let { noteAnnounceFired(it.first.id, it.second) }
    }

    private fun shouldMoveToBlocked(message: VoipMessage): Boolean =
        screenIncoming(message.remoteAddress, message.body) is ScreeningOutcome.Reject

    private fun isSecondSipCopy(text: IncomingSipText, rowId: String, record: Boolean) =
        isSecondCopy(text.accountId, SmsCopies.Way.SIP, rowId, text.remoteAddress, text.body, text.receivedAtMs, record)

    private fun sipMessage(text: IncomingSipText, rowId: String, remoteAddress: String) = VoipMessageFactory.incoming(
        accountId = text.accountId,
        remoteAddress = remoteAddress,
        remoteDisplayName = text.remoteDisplayName,
        body = text.body,
        transport = VoipMessageTransport.SIP_SIMPLE,
        externalId = rowId,
        timestampMs = text.receivedAtMs,
        isRead = false,
        newId = { rowId },
    )

    /**
     * Stores [text], or keeps it on the disk or at last in memory. Null for a repeat of a
     * text that is already stored, by SIP or from the mailbox. The caller holds [statusLock].
     */
    private fun keepSipTextLocked(text: IncomingSipText): Pair<VoipMessage, SipTextKept>? {
        val rowId = SipMessageIntake.rowId(text.accountId, text.messageId)
        var repeat = false
        var remote = text.remoteAddress
        // A store that cannot be read must not stop the text from being kept.
        logFailedWrite {
            repeat = SipMessageIntake.newRowId(text.accountId, text.messageId) { getMessage(it) } == null ||
                isSecondSipCopy(text, rowId, record = true)
            remote = NanpNumber.sameContact(remote, remoteAddresses(text.accountId))
        }
        if (repeat) {
            sipSpool.remove(rowId)
            return null
        }
        val msg = sipMessage(text, rowId, remote)
        if (text.moveToBlocked && storeNow(msg.copy(threadKey = BLOCKED_THREAD_KEY, isRead = true))) {
            sipSpool.remove(rowId)
            unsavedTexts.remove(rowId)
            return null
        }
        if (storeNow(msg)) {
            sipSpool.remove(rowId)
            unsavedTexts.remove(rowId)
            settleHeldAnnounce(rowId)
            return msg to SipTextKept.STORED
        }
        planUnsavedRetry()
        // Once a Blocked write has failed, replay follows ordinary delivery too.
        val held = if (text.moveToBlocked) sipSpool.put(rowId, text.copy(moveToBlocked = false))
            else sipSpool.has(rowId) || sipSpool.put(rowId, text)
        if (held) return msg to SipTextKept.HELD
        if (unsavedTexts.size < MAX_UNSAVED) unsavedTexts[rowId] = msg
        return msg to SipTextKept.MEMORY_ONLY
    }

    /** Brings held texts into the store; a file goes only when its row is there. Caller holds [statusLock]. */
    private fun storeHeldSipTexts(fromStart: Boolean = false) {
        if (dao == null) return
        for (text in sipSpool.all()) {
            val result = keepSipTextLocked(text)
            val rowId = SipMessageIntake.rowId(text.accountId, text.messageId)
            val announce = unannounced.remove(rowId)
            if (result == null) continue
            val caller = announce ?: heldAnnounceFor(text, fromStart)
            if (caller != null) {
                caller.invoke(result.first, result.second)
                // #950 durable intent: spend it for this notice (live-held and restart-held paths alike).
                noteAnnounceFired(rowId, result.second)
                settleHeldAnnounce(rowId)
            } else if (fromStart && text.receivedAtMs < startedAtMs) {
                pendingHeldAnnounces.add(result.first to result.second)
            }
            if (result.second != SipTextKept.STORED) break
        }
    }

    /** #950: the restart's own announce for a text that predates this process, or null while it lives here. */
    private fun heldAnnounceFor(text: IncomingSipText, fromStart: Boolean): ((VoipMessage, SipTextKept) -> Unit)? =
        if (fromStart && text.receivedAtMs < startedAtMs) onHeldTextAnnounce else null

    /** #950: delivers the held texts a start stored before [onHeldTextAnnounce] was wired; keeps them while unwired. */
    fun flushPendingHeldAnnounces() {
        statusLock.withLock {
            val hook = onHeldTextAnnounce ?: return@withLock
            val batch = pendingHeldAnnounces.toList()
            pendingHeldAnnounces.clear()
            for ((message, kept) in batch) {
                hook.invoke(message, kept)
                // #950 durable intent: spend it so the sweep never re-announces this held text.
                noteAnnounceFired(message.id, kept)
                settleHeldAnnounce(message.id)
            }
        }
    }

    /**
     * #950: the notice for [rowId] went out while its row was not there yet (HELD/MEMORY_ONLY).
     * Remembered in memory and on disk; when the row is stored it is marked announced at once.
     */
    private fun rememberHeldAnnounce(rowId: String) {
        heldAnnounced += rowId
        heldAnnouncePrefs.edit().putBoolean("held:$rowId", true).commit()
    }

    /** #950: the row of a remembered notice is stored: spend the intent now, never announce it again. */
    private fun settleHeldAnnounce(rowId: String) {
        if (rowId !in heldAnnounced && !heldAnnouncePrefs.getBoolean("held:$rowId", false)) return
        // Checker #2: while the row does not exist yet the settle must not erase the
        // suppression - the pref is what stops the sweep re-announcing this notice
        // when the row lands later. Erase only once the row is really there.
        if (dao?.byId(rowId) == null) return
        heldAnnounced -= rowId
        heldAnnouncePrefs.edit().remove("held:$rowId").commit()
        writableDao("announced")?.markAnnounced(rowId)
    }

    /** #950: [announce] ran for [rowId]; the intent is spent unless a crash between the two loses it to the sweep. */
    private fun noteAnnounceFired(rowId: String, kept: SipTextKept) {
        if (kept == SipTextKept.STORED || dao?.byId(rowId) != null) {
            writableDao("announced")?.markAnnounced(rowId)
            heldAnnouncePrefs.edit().remove("held:$rowId").commit()
        } else {
            rememberHeldAnnounce(rowId)
        }
    }

    /**
     * #950: announces every incoming SIP text whose notice never went out — the crash between
     * storing it and announcing it. Exactly once per text: the row's [announced] flag is the intent,
     * spent by the live intake as soon as its notice went out, by this sweep as soon as it delivered.
     * A text whose thread is on screen follows the decide path like any live arrival.
     */
    fun announcePendingAnnounces() {
        val sink = pendingAnnounceSink ?: return // not wired yet: the flag keeps the intent until it is
        if (dao == null) return // store closed: #936 reopen retries and the sweep with it
        // Checker #4: query/mark go through logFailedWrite like every other store
        // write, so a damaged DB quarantines instead of crashing startup. Checker
        // #1: drain in batches until a short page - a batch that marks nothing
        // (decide path throwing, or marks failing) stops the loop for this sweep.
        while (true) {
            val rows = statusLock.withLock {
                var fetched: List<org.evensteven.phone.eventlog.messages.VoipMessageRow> = emptyList()
                logFailedWrite { fetched = dao?.unannouncedIncomingSip(200).orEmpty() }
                fetched
            }
            if (rows.isEmpty()) return
            var marked = 0
            for (row in rows) {
                val message = VoipMessageRowMapper.fromRow(row) ?: continue
                val delivered = runCatching { sink(message) }.isSuccess
                if (!delivered) continue // the decide path threw: leave the intent, the next sweep retries it
                val ok = statusLock.withLock { logFailedWrite { dao?.markAnnounced(row.id) } }
                if (ok) marked++
            }
            if (rows.size < 200 || marked == 0) return
        }
    }

    /**
     * Stores a text before it leaves the phone; null when it could not be stored, then it must not
     * leave. Unlike [recordOutgoing] this never puts the write off, so the answer is final. Null also
     * when another thread keeps the store busy (an import), so that the main thread does not freeze.
     */
    fun recordBeforeSending(
        accountId: String,
        remoteAddress: String,
        remoteDisplayName: String,
        body: String,
        transport: VoipMessageTransport,
        externalId: String = "",
        status: VoipMessageStatus = VoipMessageStatus.SENDING,
        errorDetail: String = "",
    ): VoipMessage? {
        val msg = VoipMessageFactory.outgoing(
            accountId = accountId,
            remoteAddress = remoteAddress,
            remoteDisplayName = remoteDisplayName,
            body = body,
            status = status,
            transport = transport,
            externalId = externalId,
            errorDetail = errorDetail,
            timestampMs = System.currentTimeMillis(),
            newId = { UUID.randomUUID().toString() },
        )
        if (!statusLock.tryLock(BUSY_WAIT_MS, TimeUnit.MILLISECONDS)) return null
        try {
            return msg.takeIf(::storeNow)
        } finally {
            statusLock.unlock()
        }
    }

    /** True when the row is in the database. The caller holds [statusLock]. */
    private fun storeNow(msg: VoipMessage): Boolean {
        var stored = false
        logFailedWrite {
            insertOrReplace(msg)
            stored = dao != null
            refreshConversations()
        }
        return stored
    }

    /** A queued or failed write is not permission to hand an internet text to the engine. */
    fun markPieceSending(rowId: String, count: String): Boolean {
        if (!statusLock.tryLock(BUSY_WAIT_MS, TimeUnit.MILLISECONDS)) return false
        try {
            var written = false
            return logFailedWrite {
                written = writableDao("piece_handoff")?.markPieceSending(rowId, count) == 1
                if (written) refreshConversations()
            } && written
        } finally {
            statusLock.unlock()
        }
    }

    /** Ties the engine's id of a send to its row; an outcome that came first is applied now. */
    fun linkEngineId(engineId: String, rowId: String) = withoutFreezing {
        statusLock.withLock {
            rowIdByEngineId[engineId] = rowId
            pendingStatusUpdates.remove(engineId)?.let { (status, detail) -> settleLocked(rowId, status, detail) }
        }
    }

    /** The row of a send, also by the engine's id. */
    fun rowIdOf(engineOrRowId: String): String = rowIdByEngineId[engineOrRowId] ?: engineOrRowId

    /** Outcome of a SIP send. Never throws: what cannot be stored now is stored later. */
    fun settleSipSend(engineOrRowId: String, status: VoipMessageStatus, errorDetail: String) = withoutFreezing {
        statusLock.withLock { settleLocked(rowIdOf(engineOrRowId), status, errorDetail) }
    }

    private fun settleLocked(rowId: String, status: VoipMessageStatus, errorDetail: String) {
        val waiting = unsavedStatuses[rowId]?.first
        val waitingIsProgress = waiting == VoipMessageStatus.QUEUED || waiting == VoipMessageStatus.SENDING
        if (logFailedWrite { applyStatus(rowId, status, errorDetail) } && dao != null) {
            // Older progress of a long text (#747) must not come after this.
            if (waitingIsProgress) unsavedStatuses.remove(rowId)
            return
        }
        // "Not confirmed" and progress give way to a real answer; a real answer stays.
        if (waiting == null || waitingIsProgress || waiting == VoipMessageStatus.UNKNOWN) {
            unsavedStatuses[rowId] = status to errorDetail
        }
        planUnsavedRetry()
    }

    /** The caller holds [statusLock]. */
    private fun planUnsavedRetry() {
        if (unsavedRetryPlanned) return
        unsavedRetryPlanned = true
        Handler(Looper.getMainLooper()).postDelayed({ background.execute(::writeUnsaved) }, UNSAVED_RETRY_MS)
    }

    /** Not on the main thread. */
    internal fun writeUnsaved() = statusLock.withLock {
        unsavedRetryPlanned = false
        storeTextsFromMemory()
        for ((rowId, outcome) in unsavedStatuses.toMap()) {
            if (dao == null || !logFailedWrite { applyStatus(rowId, outcome.first, outcome.second) }) break
            unsavedStatuses.remove(rowId)
        }
        storeHeldSipTexts(fromStart = true)
        if (unsavedTexts.isNotEmpty() || unsavedStatuses.isNotEmpty() || !sipSpool.isEmpty) planUnsavedRetry()
    }

    /** The caller holds [statusLock]. */
    private fun storeTextsFromMemory() {
        for (msg in unsavedTexts.values.toList()) {
            // It may have come again, or from the mailbox, and be stored, and even read, by now.
            val known = runCatching {
                getMessage(msg.id) != null ||
                    isSecondCopy(msg.accountId, SmsCopies.Way.SIP, msg.id, msg.remoteAddress, msg.body, msg.timestampMs)
            }.getOrDefault(false)
            if (!known && !storeNow(msg)) break
            // #950: a rowless text whose notice already went out must not be announced again now that it is stored.
            settleHeldAnnounce(msg.id)
            unsavedTexts.remove(msg.id)
        }
    }

    override fun updateStatus(messageId: String, status: VoipMessageStatus, errorDetail: String) =
        withoutFreezing { applyStatus(messageId, status, errorDetail) }

    private fun applyStatus(messageId: String, status: VoipMessageStatus, errorDetail: String) {
        // An unavailable store refuses with the right category (writableDao) instead of
        // misdiagnosing the unreadable row as "not inserted yet".
        // read -> decide -> write stays inside one lock: two concurrent
        // terminal callbacks for the same id must not both act on the same
        // pre-write row and let the last write win (first terminal wins).
        val changed = statusLock.withLock {
            if (writableDao("status") == null) return
            val row = getMessage(messageId)
            if (row == null) {
                // A late FAILED (or any status) callback for an untracked id
                // must not vanish silently: hold it for the row insert and
                // record the category. Category/status only - no content.
                // Only terminal values are held (a non-terminal one would just
                // rewrite the SENDING row the insert creates anyway), the
                // first held terminal wins, and the hold is bounded: at the
                // cap newer holds are dropped, never silently.
                if (status == VoipMessageStatus.SENDING ||
                    status == VoipMessageStatus.QUEUED ||
                    status == VoipMessageStatus.RECEIVED
                ) {
                    Log.w(TAG, "message status ignored category=unknown_message status=$status")
                } else if (pendingStatusUpdates.size >= MAX_PENDING_STATUS_UPDATES) {
                    Log.w(TAG, "message status dropped category=unknown_message status=$status")
                } else {
                    pendingStatusUpdates.putIfAbsent(messageId, status to errorDetail)
                    Log.w(TAG, "message status held category=unknown_message status=$status")
                }
                false
            } else {
                val next = nextStatusUpdate(row, status, errorDetail)
                if (next == null) {
                    Log.w(TAG, "message status update ignored current=${row.status} incoming=$status")
                    false
                } else {
                    // A wordless refusal report must not erase the provider's words already
                    // stored for this try (#757): keep them, show the refusal, never Sent.
                    val detail = if (next.first == VoipMessageStatus.REJECTED && next.second.isBlank() && row.errorDetail.isNotEmpty()) {
                        row.errorDetail
                    } else next.second
                    writeStatusLocked(messageId, next.first, detail)
                    unsentNotices?.changed(row, next.first)
                    true
                }
            }
        }
        if (changed) refreshConversations()
    }

    /**
     * The honest next status for [row], or null when the event changes
     * nothing. SIP MESSAGE rows follow [SipMessageOutcomePolicy]: a 2xx is
     * only SENT (server acceptance), a final error is FAILED, no verdict is
     * UNKNOWN, and a settled outcome is never overwritten. Other transports
     * keep their own reconciliation (ProviderMessageSync / carrier reports).
     */
    private fun nextStatusUpdate(
        row: VoipMessage,
        status: VoipMessageStatus,
        errorDetail: String
    ): Pair<VoipMessageStatus, String>? {
        if (row.transport != VoipMessageTransport.SIP_SIMPLE) return status to errorDetail
        // #747: the row of a long text also shows progress ("k of m sent"), not only outcomes.
        if (row.id.startsWith(SipMessageOutcomePolicy.PIECES_ROW_PREFIX)) {
            return SipMessageOutcomePolicy.decidePieces(row.status, status, errorDetail)?.let { it.status to it.errorDetail }
        }
        val outcome = when (status) {
            VoipMessageStatus.SENT, VoipMessageStatus.DELIVERED ->
                SipMessageOutcomePolicy.Outcome.Accepted
            VoipMessageStatus.FAILED ->
                SipMessageOutcomePolicy.Outcome.Failed(errorDetail)
            VoipMessageStatus.REJECTED ->
                SipMessageOutcomePolicy.Outcome.Refused(errorDetail)
            VoipMessageStatus.UNKNOWN ->
                SipMessageOutcomePolicy.Outcome.NotConfirmed
            else -> return null
        }
        val update = SipMessageOutcomePolicy.decide(row.status, outcome) ?: return null
        return update.status to update.errorDetail
    }

    /** Row write; the caller holds [statusLock]. */
    private fun writeStatusLocked(messageId: String, status: VoipMessageStatus, errorDetail: String) {
        val store = writableDao("status") ?: return
        // Provider Retry reuses the ID and can return the very same failure.
        if (status == VoipMessageStatus.SENDING) openedSends.forget(messageId)
        store.updateStatus(messageId, status.name, errorDetail)
    }

    /**
     * NETLOSS-5: a QUEUED/SENDING SIP MESSAGE row at process start can never
     * receive its engine callback - the engine and its listeners died with
     * the previous process. The outcome is unknown (the message may already
     * have reached the server), so it becomes UNKNOWN ("Not confirmed"):
     * never SENT, never FAILED (never offered for resend). Provider
     * transports own their own reconciliation and are untouched.
     * [sentBeforeMs] keeps a send of this process out when it may already run.
     */
    private fun reconcileInterruptedSipSends(sentBeforeMs: Long = Long.MAX_VALUE) {
        val dao = dao ?: return
        val interrupted = mutableListOf<Triple<String, VoipMessageStatus, String>>()
        dao.rowsWithStatus(
            VoipMessageTransport.SIP_SIMPLE.name,
            listOf(VoipMessageStatus.QUEUED.name, VoipMessageStatus.SENDING.name)
        ).filter { it.timestampMs < sentBeforeMs }.forEach { row ->
            val status = runCatching { VoipMessageStatus.valueOf(row.status) }.getOrNull()
            if (status != null) interrupted += Triple(row.id, status, row.errorDetail)
        }
        // Same rule as Outcome.NotConfirmed; only a long text with pieces that
        // never left is FAILED (#747).
        for ((id, status, detail) in interrupted) {
            val update = SipMessageOutcomePolicy.afterRestart(id, status, detail) ?: continue
            dao.updateStatus(id, update.status.name, update.errorDetail)
        }
        if (interrupted.isNotEmpty()) {
            Log.w(TAG, "reconciled interrupted SIP sends count=${interrupted.size}")
        }
    }

    /**
     * Durable "attempt started" mark for a provider send (see SendAttemptLog).
     * Stored values: 0 = no mark, 1 = attempt on a route that must not repeat
     * after no answer, 2 = attempt on a retry-safe route (same reference may
     * repeat there). Marks written before the kind was recorded stay 1 and
     * fail closed. Throws when it cannot be stored, also when the row is not
     * there (yet): then the text must not leave.
     */
    fun markSendAttemptStarted(clientRef: String, retriesNoAnswer: Boolean = false) {
        val marked = statusLock.withLock {
            writableDao("send_attempt")?.setSendAttemptStarted(clientRef, if (retriesNoAnswer) 2 else 1)
        }
        check(marked == 1) { "send attempt could not be recorded" }
    }

    fun isSendAttemptStarted(clientRef: String): Boolean = sendAttemptStartedValue(clientRef) != 0

    /** True when the marked attempt was made on a retry-safe route (value 2). */
    fun sendAttemptStartedOnRetrySafeRoute(clientRef: String): Boolean =
        sendAttemptStartedValue(clientRef) == 2

    /** Throws while the store is closed: an unknown mark must not count as "never sent". */
    private fun sendAttemptStartedValue(clientRef: String): Int =
        checkNotNull(dao) { "send attempts cannot be read" }.sendAttemptStarted(clientRef) ?: 0

    fun clearSendAttemptStarted(clientRef: String) {
        statusLock.withLock { writableDao("send_attempt")?.setSendAttemptStarted(clientRef, 0) }
    }

    override fun markThreadRead(threadKey: String) = withoutFreezing {
        // The lock keeps this out of a running import check, here and in the deletes.
        statusLock.withLock { writableDao("mark_thread_read")?.markThreadRead(threadKey) }
        refreshConversations()
    }

    override fun getMessagesForThread(threadKey: String, limit: Int): List<VoipMessage> =
        dao?.forThread(threadKey, limit)
            ?.mapNotNull(VoipMessageRowMapper::fromRow)
            ?.asReversed()
            ?: emptyList()

    override fun conversationList(): List<VoipConversation> = _conversations.value

    override fun unreadTotal(): Int = _totalUnreadCount.value

    fun getMessage(messageId: String): VoipMessage? =
        dao?.byId(messageId)?.let(VoipMessageRowMapper::fromRow)

    /** Oldest first. */
    fun getMessagesByStatus(accountId: String, status: VoipMessageStatus): List<VoipMessage> =
        dao?.byStatus(accountId, status.name, 200)
            ?.mapNotNull(VoipMessageRowMapper::fromRow)
            ?.asReversed()
            ?: emptyList()

    /** The same over every line, also those whose source is gone. */
    fun getMessagesByStatus(status: VoipMessageStatus): List<VoipMessage> =
        dao?.byStatusOnEveryLine(status.name, 200)
            ?.mapNotNull(VoipMessageRowMapper::fromRow)
            ?.asReversed()
            ?: emptyList()

    /** Addresses already used on this line, latest first. */
    fun remoteAddresses(accountId: String): List<String> =
        _conversations.value.filter { it.accountId == accountId }.map { it.remoteAddress }

    /** How far this line has read its provider's message service ("" = never), per [ProviderMessagePort.cursorScope]. */
    fun providerCursor(accountId: String, scope: String): String =
        providerPrefs.getString(cursorKey(accountId, scope), "").orEmpty()

    fun saveProviderCursor(accountId: String, scope: String, cursor: String) {
        providerPrefs.edit().putString(cursorKey(accountId, scope), cursor).apply()
    }

    /** Where this line is in its mailbox; the cursor is the one of [NtfyMailboxPort.CURSOR_SCOPE]. */
    fun mailboxPlace(accountId: String) = MailboxPlace(
        key = providerPrefs.getString("mailbox-key:$accountId", "").orEmpty(),
        cursor = providerCursor(accountId, NtfyMailboxPort.CURSOR_SCOPE),
        passedOverFor = providerPrefs.getString("mailbox-passed-over:$accountId", null),
        resumeAt = providerPrefs.getString("mailbox-resume:$accountId", "").orEmpty(),
        lastOkMs = providerPrefs.getLong("mailbox-last-ok:$accountId", 0),
        firstPollMs = providerPrefs.getLong("mailbox-first-poll:$accountId", 0),
        gapAtMs = providerPrefs.getLong("mailbox-gap-at:$accountId", 0),
    )

    /** One edit: a new key with an old cursor would skip texts. */
    fun saveMailboxPlace(accountId: String, place: MailboxPlace) = providerPrefs.edit()
        .putString("mailbox-key:$accountId", place.key)
        .putString(cursorKey(accountId, NtfyMailboxPort.CURSOR_SCOPE), place.cursor)
        .putString("mailbox-passed-over:$accountId", place.passedOverFor)
        .putString("mailbox-resume:$accountId", place.resumeAt)
        .putLong("mailbox-last-ok:$accountId", place.lastOkMs)
        .putLong("mailbox-first-poll:$accountId", place.firstPollMs)
        .putLong("mailbox-gap-at:$accountId", place.gapAtMs)
        .apply()

    fun providerHistoryDone(accountId: String): Boolean = providerPrefs.getBoolean("history:$accountId", false)

    fun markProviderHistoryDone(accountId: String) = providerPrefs.edit().putBoolean("history:$accountId", true).apply()

    override fun deleteMessage(messageId: String) = withoutFreezing {
        statusLock.withLock {
            writableDao("delete_message")?.deleteById(messageId)
            openedSends.forget(messageId)
        }
        refreshConversations()
        unsentNotices?.deleted(messageId)
    }

    override fun deleteThread(threadKey: String) = withoutFreezing {
        statusLock.withLock { writableDao("delete_thread")?.deleteThread(threadKey) }
        refreshConversations()
        unsentNotices?.threadDeleted(threadKey)
    }

    /**
     * Merges any legacy split threads (e.g. bare "100" vs "100@pbx.local") into one canonical
     * thread per (accountId, user@domain) so sent and received messages always stay together.
     */
    override fun migrateThreadsForAccountDomain(accountId: String, accountDomain: String) {
        val cleanDomain = VoipMessageThreading.domainWithoutPort(accountDomain.trim().lowercase())
        if (accountId.isBlank() || cleanDomain.isEmpty()) return
        val dao = writableDao("thread_migration") ?: return
        try {
            migrateThreads(dao, accountId, cleanDomain)
        } catch (e: Exception) {
            // Runs in Application.onCreate: a full disk or a damaged page must not stop every launch.
            // The next launch merges again.
            Log.w(TAG, "thread migration failed type=${e.javaClass.simpleName}")
            if (isDamagedDatabase(e)) {
                statusLock.withLock { if (this.dao === dao) quarantine("migration_failed type=${e.javaClass.simpleName}") }
            }
        }
    }

    private fun migrateThreads(dao: VoipMessageDao, accountId: String, cleanDomain: String) {
        val moves = dao.threadAddresses(accountId).mapNotNull { old ->
            if (old.threadKey == BLOCKED_THREAD_KEY) return@mapNotNull null
            val canonical = VoipMessageThreading.canonicalizeRemoteAddress(old.remoteAddress, cleanDomain)
            val new = ThreadAddressRow(canonical, VoipMessageThreading.threadKeyOf(accountId, canonical, cleanDomain))
            if (new == old) null else old to new
        }
        if (moves.isEmpty()) return
        statusLock.withLock { database }?.runInTransaction {
            moves.forEach { (old, new) ->
                dao.updateThreadIdentity(accountId, old.remoteAddress, old.threadKey, new.remoteAddress, new.threadKey)
            }
        }
        refreshConversations()
    }

    /** Snapshot the open thread now. A deferred refresh must not acknowledge a later failure. */
    fun openedConversationSends(threadKey: String) {
        val outcomes = dao?.unresolvedSends(threadKey).orEmpty()
        if (openedSends.recordVisit(outcomes)) withoutFreezing { refreshConversations() }
    }

    fun refreshConversations() {
        val rows = dao?.conversations().orEmpty()
        var unreadTotal = 0
        val list = rows.map { row ->
            unreadTotal += row.unreadCount
            val status = runCatching { VoipMessageStatus.valueOf(row.status) }.getOrDefault(VoipMessageStatus.UNKNOWN)
            val direction = runCatching { VoipMessageDirection.valueOf(row.direction) }.getOrDefault(VoipMessageDirection.INCOMING)
            VoipConversation(
                threadKey = row.threadKey,
                accountId = row.accountId,
                remoteAddress = row.remoteAddress,
                remoteDisplayName = row.remoteDisplayName,
                lastMessagePreview = row.body,
                lastTimestampMs = row.timestampMs,
                unreadCount = row.unreadCount,
                transport = runCatching {
                    VoipMessageTransport.valueOf(row.transport)
                }.getOrDefault(VoipMessageTransport.SIP_SIMPLE),
                lastMessageId = row.id,
                lastMessageStatus = status,
                lastMessageDirection = direction,
                earlierSend = openedSends.earlierProblem(row) {
                    dao?.unresolvedSends(row.threadKey).orEmpty()
                },
            )
        }
        val previewed = list.map { conversation ->
            // #747: the list preview derives from the assembled message when the
            // latest-inserted row is a piece of a completed counter-join set; an
            // incomplete set keeps its individual piece with its counter. Only a
            // row that can be a counter-join piece is looked at; every other
            // conversation keeps the stored latest-row body untouched.
            if (conversation.transport == VoipMessageTransport.SIP_SIMPLE &&
                counterOf(conversation.lastMessagePreview) != null
            ) {
                conversation.copy(
                    lastMessagePreview = counterJoinListPreviewOf(
                        threadKey = conversation.threadKey,
                        latestRowId = conversation.lastMessageId ?: "",
                        fallback = conversation.lastMessagePreview
                    )
                )
            } else {
                conversation
            }
        }
        _conversations.value = previewed
        _totalUnreadCount.value = unreadTotal
        _messagesVersion.value = _messagesVersion.value + 1L
    }

    /**
     * #747 Messages-list preview behind [VoipConversation.lastMessagePreview]: the
     * assembled message when the latest-inserted row is a piece of a completed
     * counter-join set, else that row's body unchanged. The rule is the receive
     * notification's ([JoinNotificationPolicy.notificationBody]), so the list shows
     * what the shade shows; an incomplete set keeps its individual piece with its
     * counter visible. Recomputed from the stored rows on every refresh, so a set
     * that completes later updates the preview without a new row of its own.
     */
    private fun counterJoinListPreviewOf(threadKey: String, latestRowId: String, fallback: String): String {
        if (threadKey == BLOCKED_THREAD_KEY) return fallback
        val latest = dao?.byId(latestRowId)?.let(VoipMessageRowMapper::fromRow) ?: return fallback
        if (latest.transport != VoipMessageTransport.SIP_SIMPLE ||
            latest.direction != VoipMessageDirection.INCOMING ||
            counterOf(latest.body) == null
        ) {
            return fallback
        }
        val threadRows = getMessagesForThread(threadKey)
        return JoinNotificationPolicy.notificationBody(latest, threadRows)
    }

    /**
     * Issue #987 backup: every stored text oldest insertion first, with the merged-conversation
     * seq rows. Throws when the store cannot be read, so a backup never silently misses texts.
     */
    fun exportMessagesHistory(): Pair<List<VoipMessageRow>, List<ConversationSeqRow>> {
        val current = dao ?: throw IllegalStateException("message store unavailable")
        return current.allByRowid() to current.conversationSeqs()
    }

    /**
     * Issue #987 restore: writes the texts back oldest insertion first, then re-publishes the seq
     * rows in seq order. False when the store cannot take them (quarantined or closed); true even
     * when every id already exists, which updates in place and keeps each rowid (#609).
     */
    fun restoreMessagesHistory(
        rows: List<VoipMessageRow>,
        seqs: List<ConversationSeqRow>,
        backupAnnounced: Map<String, Int> = emptyMap(),
    ): Boolean {
        val db = database ?: return false
        val current = dao ?: return false
        // Never wait for a long import on the main thread: refuse instead, the summary says so.
        if (!onMainThread) statusLock.lock() else if (!statusLock.tryLock()) return false
        try {
            db.runInTransaction {
                rows.forEach { row ->
                    val old = current.byId(row.id)
                    when {
                        old == null -> current.upsert(withBackupAnnounced(row, backupAnnounced[row.id]))
                        else -> current.upsert(keepMarks(row, old))
                    }
                }
                seqs.sortedBy { it.seq }.forEach { current.insertConversationSeq(it) }
            }
        } finally {
            statusLock.unlock()
        }
        refreshConversations()
        return true
    }

    /**
     * Same-id redelivery policy as [insertOrReplace] (:1150): the marks that are not part of a
     * message stay too, so restoring an older backup over live rows never resets a fail-closed
     * send-attempt mark or drops a copy pairing (#987 repair D2). #950's `announced` column, when
     * the schema has it, is kept the same way (D4).
     */
    private fun keepMarks(row: VoipMessageRow, old: VoipMessageRow): VoipMessageRow {
        val kept = row.copy(sendAttemptStarted = old.sendAttemptStarted, copyId = old.copyId)
        announcedOf(old)?.let { setAnnounced(kept, it) }
        return kept
    }

    private fun withBackupAnnounced(row: VoipMessageRow, announced: Int?): VoipMessageRow {
        if (announced == null) return row
        setAnnounced(row, announced)
        return row
    }

    /** #950's `announced` column through reflection: absent on this schema, present after #950. */
    private val announcedField by lazy {
        runCatching { VoipMessageRow::class.java.getDeclaredField("announced").apply { isAccessible = true } }.getOrNull()
    }

    private fun announcedOf(row: VoipMessageRow): Int? = announcedField?.get(row) as? Int
    private fun setAnnounced(row: VoipMessageRow, value: Int) {
        announcedField?.set(row, value)
    }

    /**
     * #609 merged-seq adapter (VoIP messages DB, parallel to the call-log
     * DB's `merged_call_seq`): one AUTOINCREMENT seq per conversation
     * last-message identity in `merged_conv_seq`, assigned in encounter
     * order (VoIP, carrier, blocked folder) per [MergedSeqOrdering]; a
     * changed last message is a new key and bubbles up. Off-main only.
     */
    fun assignMergedConversationSeqs(
        encounterOrder: List<MergedSeqKey>,
    ): Map<MergedSeqKey, Long> {
        val dao = writableDao("merged_seq") ?: return emptyMap()
        var seqs = readMergedConversationSeqs(dao)
        val newKeys = MergedSeqOrdering.newKeysInAssignOrder(seqs.keys, encounterOrder)
        if (newKeys.isNotEmpty()) {
            database?.runInTransaction {
                for (key in newKeys) {
                    dao.insertConversationSeq(ConversationSeqRow(source = key.source, sourceId = key.sourceId))
                }
            }
        }
        seqs = readMergedConversationSeqs(dao)
        if (MergedSeqOrdering.shouldPrune(seqs.size)) {
            val visible = encounterOrder.toSet()
            val stale = seqs.keys - visible
            if (stale.isNotEmpty()) {
                database?.runInTransaction {
                    for (key in stale) {
                        dao.deleteConversationSeq(key.source, key.sourceId)
                    }
                }
                seqs = seqs.filterKeys { it in visible }
            }
        }
        return seqs
    }

    private fun readMergedConversationSeqs(dao: VoipMessageDao): Map<MergedSeqKey, Long> {
        val seqs = LinkedHashMap<MergedSeqKey, Long>()
        dao.conversationSeqs().forEach { row ->
            seqs[MergedSeqKey(row.source, row.sourceId)] = row.seq
        }
        return seqs
    }

    private fun insertOrReplace(msg: VoipMessage) {
        val mapped = VoipMessageRowMapper.toRow(msg)
        // There is no pending notification to replay after a restart for this row.
        val row = if (msg.threadKey == BLOCKED_THREAD_KEY) mapped.copy(announced = 1) else mapped
        // NETLOSS-5: consume a status held before the row existed, in the
        // same lock that updateStatus uses for "query then hold", so a
        // terminal engine event can never be stranded between the two.
        val held = statusLock.withLock {
            // #609: the insert-order tiebreak sorts by rowid, so a same-id
            // redelivery must keep the row's original rowid. Room @Upsert
            // updates the existing row in place (ON CONFLICT DO UPDATE) and
            // only inserts when the id is absent.
            // The marks that are not part of a message stay too.
            writableDao("insert")?.let { dao ->
                val old = dao.byId(row.id)
                dao.upsert(
                    if (old == null) row else row.copy(
                        sendAttemptStarted = old.sendAttemptStarted,
                        copyId = old.copyId,
                        announced = old.announced,
                    )
                )
            }
            unsentNotices?.stored(msg)
            pendingStatusUpdates.remove(msg.id)
        }
        if (held != null) updateStatus(msg.id, held.first, held.second)
    }

    companion object {
        private const val TAG = "EvenStevenMessages"

        internal fun cursorKey(accountId: String, scope: String): String =
            if (scope.isEmpty()) "cursor:$accountId" else "cursor:$scope:$accountId"

        /** Early engine callbacks held for a row insert; bounded on purpose. */
        private const val MAX_PENDING_STATUS_UPDATES = 64
        private const val AUTOMATIC_RETRY_MS = 5_000L

        private const val MAX_UNSAVED = 500
        private const val MAX_ENGINE_IDS = 1_000
        private const val UNSAVED_RETRY_MS = 30_000L
        private const val BUSY_WAIT_MS = 1_000L
        private const val LARGE_OLD_STORE_BYTES = 512 * 1024L

        // Threading policy lives in :core-messaging (#18); these wrappers keep
        // existing callers and the stored thread-key format unchanged.
        fun normalizeRemoteAddress(raw: String): String =
            VoipMessageThreading.normalizeRemoteAddress(raw)

        fun canonicalizeRemoteAddress(raw: String, defaultDomain: String = ""): String =
            VoipMessageThreading.canonicalizeRemoteAddress(raw, defaultDomain)

        fun threadKeyOf(accountId: String, remoteAddress: String, defaultDomain: String = ""): String =
            VoipMessageThreading.threadKeyOf(accountId, remoteAddress, defaultDomain)

        fun isValidSipMessageTarget(raw: String): Boolean =
            VoipMessageThreading.isValidSipMessageTarget(raw)
    }
}
