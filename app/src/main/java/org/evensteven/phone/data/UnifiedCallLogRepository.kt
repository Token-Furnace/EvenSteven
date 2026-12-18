package org.evensteven.phone.data

import org.evensteven.phone.telecom.DefaultDialerHelper
import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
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
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.FavoriteContact
import org.evensteven.phone.model.UnifiedCallRecord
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

    private val _callLogs = MutableStateFlow<List<UnifiedCallRecord>>(emptyList())
    val callLogs: StateFlow<List<UnifiedCallRecord>> = _callLogs.asStateFlow()

    private val favoritesGeneration = AtomicLong(0L)
    private val _favorites = MutableStateFlow<List<FavoriteContact>>(emptyList())
    val favorites: StateFlow<List<FavoriteContact>> = _favorites.asStateFlow()

    init {
        refreshAll()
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
                name_source TEXT NOT NULL DEFAULT 'UNKNOWN'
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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // SQLiteOpenHelper owns the transaction and updates user_version on success.
        migrateCallLog(oldVersion, newVersion, CALL_LOG_MIGRATIONS) { db.execSQL(it) }
    }

    fun refreshAll() {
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
                val sipLogs = readLocalSipLogs()
                    ?.sortedByDescending { it.timestampMs }?.take(300)
                val merged = if (sipLogs == null) {
                    emptyList()
                } else {
                    (sipLogs + readSystemCellularLogs(gen))
                        .sortedByDescending { it.timestampMs }
                        .take(300)
                }
                // Personal labels are local data, so they are applied to both the
                // resolved and the raw publication paths: contacts permission gates
                // contact names, never a label the user set on this device.
                val labeledSip = sipLogs?.map { applyPersonalLabel(it, callerLabels) }
                val labeledMerged = merged.map { applyPersonalLabel(it, callerLabels) }
                withContext(Dispatchers.Main.immediate) {
                    if (gen != refreshGeneration.get()) return@withContext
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
        nameSource: CallerNameSource = CallerNameSource.UNKNOWN
    ) {
        ioScope.launch {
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
            writableDatabase.insert("sip_call_logs", null, values)
            refreshAll()
        }
    }

    fun clearSipCallLogs() {
        ioScope.launch {
            writableDatabase.delete("sip_call_logs", null, null)
            refreshAll()
        }
    }

    fun deleteCallRecord(record: UnifiedCallRecord) {
        deleteCallRecords(listOf(record))
    }

    fun deleteCallRecords(records: List<UnifiedCallRecord>) {
        if (records.isEmpty()) return
        ioScope.launch {
            val localIds = records.mapNotNull { it.localDbId }
            localIds.chunked(200).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                writableDatabase.delete(
                    "sip_call_logs",
                    "id IN ($placeholders)",
                    chunk.map { it.toString() }.toTypedArray()
                )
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
        val map = HashMap<String, String>()
        runCatching {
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
                while (cursor.moveToNext()) {
                    val number = cursor.getString(0)?.trim().orEmpty()
                    val name = cursor.getString(1)?.trim().orEmpty()
                    if (number.isBlank() || name.isBlank()) continue
                    val key = canonicalFavoriteNumber(number)
                    if (key.isNotEmpty()) {
                        map.putIfAbsent(key, name)
                    }
                    val digits = number.filter { it in '0'..'9' }
                    if (digits.length >= 7) {
                        map.putIfAbsent("s:${digits.takeLast(9)}", name)
                    }
                }
            }
        }
        return map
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
                    "FROM sip_call_logs ORDER BY timestamp_ms DESC LIMIT 200",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    runCatching {
                        val id = cursor.getLong(0)
                        val number = cursor.getString(1).orEmpty()
                        val name = cursor.getString(2).orEmpty()
                        val accountId = cursor.getString(3).orEmpty()
                        val storedLabel = cursor.getString(4).orEmpty()
                        val liveLabel = sipAccountRepository.getAccount(accountId)?.effectiveLabel
                            ?: storedLabel.ifBlank { "SIP" }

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
                            lineLabel = liveLabel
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
            appContext.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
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
                            )
                        )
                    )
                    count++
                }
            }
        }
        return list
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
        private const val DB_VERSION = 3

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

        /**
         * Each key upgrades that version to the next: 1 -> 2 creates the
         * caller-label table (version 1 is the original schema, so that step
         * is keyed at 1, never 2), and 2 -> 3 adds sip_call_logs.name_source.
         */
        internal val CALL_LOG_MIGRATIONS: Map<Int, List<String>> = mapOf(
            1 to listOf(CALLER_LABELS_SCHEMA),
            2 to listOf(SIP_NAME_SOURCE_ALTER)
        )

        /**
         * Normalizes a phone number or SIP URI for favorite deduplication and contact name lookup.
         */
        fun canonicalFavoriteNumber(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val lower = trimmed.lowercase()
            if (lower.startsWith("sip:") || lower.startsWith("sips:") || lower.contains('@')) {
                return lower.removePrefix("sip:").removePrefix("sips:").trim()
            }
            val digits = trimmed.filter { it in '0'..'9' }
            return if (digits.isNotEmpty()) digits else lower
        }

        /**
         * Key used to store and join personal caller labels.
         *
         * Decision: this deliberately reuses [canonicalFavoriteNumber] instead
         * of adding a transport prefix. Favorites already key phone numbers by
         * bare digits and SIP addresses by the bare lowercased address (the
         * '@' stays), and no existing favorite key carries a transport prefix.
         * One key space means a label set from a favorite or contact surface
         * matches the same call rows.
         *
         * Known trade-off: CallIdentityMatcher distinguishes a SIP identity
         * from a cellular number, while this key can collide for a bare SIP
         * extension ("200") and the cellular number "200". That collision
         * already exists in favorites deduplication; labels are presentation
         * only and must never drive identity or authorization decisions.
         */
        internal fun callerLabelKey(raw: String): String = canonicalFavoriteNumber(raw)

        /**
         * Attaches the user's own label without touching [UnifiedCallRecord.remoteName]
         * or [UnifiedCallRecord.nameSource]: a personal label annotates a row, it
         * never becomes the row's name or provenance.
         *
         * Eligibility is an eligible visible number
         * ([SystemCallLogMapper.isEligibleLabelNumber]): system rows already
         * have withheld/sentinel numbers blanked by the mapper's
         * presentation-aware projection, and the sentinel check here keeps
         * any other producer's withheld rows out of the label join too.
         */
        internal fun applyPersonalLabel(
            record: UnifiedCallRecord,
            callerLabels: Map<String, String>
        ): UnifiedCallRecord {
            if (callerLabels.isEmpty() ||
                !SystemCallLogMapper.isEligibleLabelNumber(record.remoteNumber)
            ) return record
            val label = callerLabels[callerLabelKey(record.remoteNumber)]
            return if (!label.isNullOrBlank()) record.copy(personalLabel = label) else record
        }

        /**
         * Contact-name upgrade for a history row (issue #37 step 1).
         *
         * A non-blank contact hit always upgrades the source to CONTACT, even
         * when the contact name equals the cached/stored name: the name string
         * is unchanged in that case, but the provenance is now verified
         * against the user's contacts instead of merely system-cached.
         */
        internal fun applyContactName(
            record: UnifiedCallRecord,
            contactLookup: Map<String, String>
        ): UnifiedCallRecord {
            if (contactLookup.isEmpty() || record.remoteNumber.isBlank()) return record
            val exactKey = canonicalFavoriteNumber(record.remoteNumber)
            val digits = record.remoteNumber.filter { it in '0'..'9' }
            val resolved = contactLookup[exactKey]
                ?: if (digits.length >= 7) contactLookup["s:${digits.takeLast(9)}"] else null
            return if (!resolved.isNullOrBlank()) {
                record.copy(remoteName = resolved, nameSource = CallerNameSource.CONTACT)
            } else {
                record
            }
        }
    }
}

internal fun cellularCallDirection(type: Int): CallDirection =
    SystemCallLogMapper.directionFor(type)
