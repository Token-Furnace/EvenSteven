package org.evensteven.phone.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.evensteven.phone.eventlog.LostKeyWatch
import org.evensteven.phone.eventlog.accounts.AccountsKeyManager
import org.evensteven.phone.eventlog.accounts.MessageRelayRecord
import org.evensteven.phone.eventlog.accounts.SipAccountsStore
import org.evensteven.phone.messaging.MessageRelayConfig
import org.evensteven.phone.model.PathKind
import org.evensteven.phone.model.PathProfile
import org.evensteven.phone.model.PathProfiles
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.push.WebPushCrypto

/** Whether the saved lines can be used, and what the user can do about it. */
enum class LineStoreState {
    OK,

    /** Possibly temporary: retry, or restart the phone. */
    UNAVAILABLE,

    /** The key or the file is gone: starting fresh is offered. */
    LOST,
}

/**
 * Local-only SIP-accounts repository (#851 step 3, store C).
 *
 * The storage moved from a Keystore-encrypted SharedPreferences blob to the
 * app's encrypted foundation: [SipAccountsStore] (Room + SQLCipher, separate
 * database file and separate AndroidKeyStore alias). This class keeps the
 * synchronous public API the engine sync, settings editors and push adapters
 * already use, and adds no second storage.
 *
 * An update imports the old encrypted preferences once
 * ([LegacySipAccountImport]); the old file and alias are never changed.
 *
 * Store safety (issue #591, preserved): one bad row never drops the good ones;
 * if the store cannot be decrypted at all, [isStoreUnreadable] is set and every
 * write is refused - no fallback to an empty store that a later save could
 * persist over intact data. All failure logs use constant tokens: no account
 * ids, names, passwords or tokens are ever interpolated.
 */
class SipAccountRepository(context: Context) {

    private val app = context.applicationContext

    /** The key of the old preferences, apart from the key of the new store. */
    private val oldKey = LostKeyWatch(
        app,
        app.getSharedPreferences(AccountsKeyManager.PREFS_NAME, Context.MODE_PRIVATE),
        PREF_OLD_KEY_MISSING,
    )

    /** The new store opened, but the old lines could not be brought over. */
    private var oldImportFailed = false

    @Volatile
    private var store = open()
    private val _storeState = MutableStateFlow(stateOf(store))
    val storeState: StateFlow<LineStoreState> = _storeState.asStateFlow()
    private val _paths = MutableStateFlow(PathProfiles())
    val paths: StateFlow<PathProfiles> = _paths.asStateFlow()
    private val _accounts = MutableStateFlow(emptyList<SipAccount>())
    val accounts: StateFlow<List<SipAccount>> = _accounts.asStateFlow()

    init {
        refresh()
    }

    /** Packed Web Push keys held in memory only when persistence was refused. */
    private var ephemeralWebPushKeys: WebPushCrypto.Keys? = null

    /**
     * True while the encrypted store is quarantined (key lost or unreadable).
     * Writes refuse; set-aside files are kept; only an explicit reset clears it.
     */
    val isStoreUnreadable: Boolean get() = store.isQuarantined

    /** Value-free descriptions of quarantined lines; kept across saves. */
    val quarantinedRowTexts: List<String>
        @Synchronized get() = store.quarantinedRowTexts

    fun getAccounts(): List<SipAccount> = _accounts.value

    fun getAccount(id: String): SipAccount? = _accounts.value.firstOrNull { it.id == id }

    /** False when the write was refused (unreadable store or failed transaction). */
    @Synchronized
    fun saveAccount(account: SipAccount): Boolean {
        // As before: a line under policy review is never rewritten.
        if (account.requiresPolicyReview) return store.saveAccount(account)
        val current = store.readAccounts() ?: return false
        val paths = readPaths() ?: return false
        val (next, bound) = paths.bind(account) ?: return false
        // Two lines with one address on two paths would take turns at the server.
        // Lines that were already like that may still be edited.
        val attached = attach(current, paths)
        val before = attached.firstOrNull { it.id == bound.id }
        if (PathProfiles.conflict(bound, attached) != null &&
            (before == null || PathProfiles.conflict(before, attached) == null)
        ) return false
        val lines = if (current.any { it.id == bound.id }) {
            current.map { if (it.id == bound.id) bound else it }
        } else {
            current + bound
        }
        return write(lines, next)
    }

    /** Adds or changes a SOCKS+TURN profile and gives its lines the new settings, in one transaction. */
    @Synchronized
    fun savePathProfile(profile: PathProfile): Boolean {
        if (profile.kind != PathKind.SOCKS_TURN || profile.isBuiltIn || !profile.isComplete) return false
        val current = store.readAccounts() ?: return false
        val paths = readPaths() ?: return false
        if (!paths.isNameFree(profile.name, exceptId = profile.id)) return false
        // Only a line from an older version may have audio outside the path, never a new profile.
        if (profile.directAudio && paths.byId(profile.id)?.directAudio != true) return false
        val clean = profile.copy(name = profile.name.trim())
        val saved = if (paths.byId(clean.id) == null) paths.saved + clean
        else paths.saved.map { if (it.id == clean.id) clean else it }
        val users = paths.usersOf(clean.id)
        return write(current.map { if (it.id in users) clean.applyTo(it) else it }, paths.copy(saved = saved))
    }

    /** False when a line still uses it, or when the write was refused. */
    @Synchronized
    fun deletePathProfile(profileId: String): Boolean {
        val paths = readPaths() ?: return false
        if (!paths.canDelete(profileId)) return false
        val written = store.setValue(
            KEY_PATHS,
            PathProfileRecords.encode(paths.copy(saved = paths.saved.filterNot { it.id == profileId })),
        )
        if (written) refresh()
        return written
    }

    /** Null when the stored profiles cannot be read. */
    private fun readPaths(): PathProfiles? = runCatching {
        // readAll throws on a failed read; getValue would look like "no profiles yet".
        store.readAll().values[KEY_PATHS]?.let(PathProfileRecords::decode) ?: PathProfiles()
    }.getOrNull()

    private fun attach(lines: List<SipAccount>, paths: PathProfiles) =
        lines.map { it.copy(pathProfileId = paths.of(it.id)?.id.orEmpty()) }

    private fun write(lines: List<SipAccount>, paths: PathProfiles): Boolean {
        val live = lines.mapTo(HashSet()) { it.id }
        val kept = paths.copy(bindings = paths.bindings.filterKeys { it in live })
        val written = store.replace(lines, null, null, null, mapOf(KEY_PATHS to PathProfileRecords.encode(kept)))
        if (written) refresh()
        return written
    }

    /**
     * Lines of an older version have no profile yet: bind them once (owner decision 2026-12-18).
     * When that cannot be stored they keep their own settings, which never open a direct way.
     */
    private fun bindNewLines(lines: List<SipAccount>, paths: PathProfiles): Pair<PathProfiles, List<SipAccount>> {
        if (lines.all { it.requiresPolicyReview || paths.of(it.id) != null }) return paths to lines
        var next = paths
        val bound = lines.map { line ->
            if (line.requiresPolicyReview || next.of(line.id) != null) return@map line
            val (after, changed) = next.bind(line.copy(pathProfileId = "")) ?: return@map line
            next = after
            changed
        }
        val stored = store.replace(bound, null, null, null, mapOf(KEY_PATHS to PathProfileRecords.encode(next)))
        return if (stored) next to bound else paths to lines
    }

    /** False when the write was refused; the line, its aux rows and its mailbox address are one transaction. */
    @Synchronized
    fun deleteAccount(accountId: String): Boolean {
        val deleted = store.deleteAccount(accountId, listOf(KEY_NTFY_TOPIC_URL + accountId))
        if (deleted) refresh()
        return deleted
    }

    /** Opens the store again after a failure and imports old lines that still wait. Not on the main thread. */
    @Synchronized
    fun retry(): Boolean {
        if (store.isQuarantined) {
            val restored = store.restoreSetAside()
            use(open())
            // Files that an interrupted Start fresh had set aside only show up with this open.
            if (!restored && store.restoreSetAside()) use(open())
        }
        return !store.isQuarantined
    }

    /**
     * Explicit user action, only in [LineStoreState.LOST]: starts without any lines, also without
     * those an older version left in its preferences (#1003): they may be long out of date. The
     * files, keys and preferences all stay on the phone, untouched.
     * Not on the main thread. True when the store works afterwards.
     */
    @Synchronized
    fun startFresh(): Boolean {
        // The key may have come back since the notice was shown: then nothing is given up.
        if (retry()) return true
        if (_storeState.value != LineStoreState.LOST) return false
        if (oldImportFailed) {
            // The new store works, only the old preferences cannot be read.
            use(open(leaveOldOut = true))
        } else {
            if (!store.startFresh(LegacySipAccountImport.fingerprint(app))) return false
            use(open())
        }
        return !store.isQuarantined
    }

    private fun open(leaveOldOut: Boolean = false): SipAccountsStore {
        val opened = SipAccountsStore.open(app)
        oldImportFailed = false
        if (opened.isQuarantined) {
            LegacySipAccountImport.checkKey(app, oldKey)
        } else {
            opened.importOnce(LegacySipAccountImport.fingerprint(app), leaveOldOut) {
                LegacySipAccountImport.read(app, oldKey)
            }
            oldImportFailed = opened.isQuarantined
        }
        return opened
    }

    private fun use(opened: SipAccountsStore) {
        store = opened
        _storeState.value = stateOf(opened)
        refresh()
    }

    private fun stateOf(opened: SipAccountsStore): LineStoreState = when {
        !opened.isQuarantined -> LineStoreState.OK
        opened.state == SipAccountsStore.State.QUARANTINED -> LineStoreState.LOST
        opened.isKeyLost || (oldImportFailed && oldKey.isLost) -> LineStoreState.LOST
        else -> LineStoreState.UNAVAILABLE
    }

    // ---- account-adjacent secrets (moved with the accounts store) ------

    fun getTailscaleAuthKey(): String = store.getValue(KEY_TS_AUTH_KEY).orEmpty()

    fun setTailscaleAuthKey(authKey: String) {
        val trimmed = authKey.trim()
        store.setValue(KEY_TS_AUTH_KEY, trimmed.ifEmpty { null })
    }

    fun getNtfyAuthToken(): String = store.getValue(KEY_NTFY_AUTH_TOKEN).orEmpty()

    fun setNtfyAuthToken(token: String) {
        val trimmed = token.trim()
        store.setValue(KEY_NTFY_AUTH_TOKEN, trimmed.ifEmpty { null })
    }

    /** Message relays by account id (issue #42); a relay token opens one number's messages. */
    @Synchronized
    fun getMessageRelays(): Map<String, MessageRelayConfig> =
        store.getMessageRelays().mapValues {
            MessageRelayConfig(it.value.url, it.value.token, it.value.certSha256)
        }

    /** Null removes the relay of [accountId]. */
    @Synchronized
    fun setMessageRelay(accountId: String, relay: MessageRelayConfig?) {
        store.setMessageRelay(
            accountId,
            relay?.let { MessageRelayRecord(it.url, it.token, it.certSha256) },
        )
    }

    /** voip.ms 3CX direct sending tokens by account id. */
    @Synchronized
    fun getVoipMsTokens(): Map<String, String> = store.getVoipMsTokens()

    /** Null removes the token of [accountId]. */
    @Synchronized
    fun setVoipMsToken(accountId: String, token: String?) {
        store.setVoipMsToken(accountId, token)
    }

    /**
     * Settings backup (issue #783). Lines always; with [includeCredentials] also every
     * secret (line passwords, proxy and TURN passwords, Tailscale auth key, ntfy token,
     * relay and voip.ms tokens, mailbox addresses). Without it all secret fields are blanked.
     */
    @Synchronized
    fun exportSnapshot(includeCredentials: Boolean): JSONObject {
        // Throws when the store cannot be read: a backup must not silently miss lines or secrets.
        val stored = store.readAll()
        val rows = JSONArray()
        attach(stored.accounts, _paths.value).forEach { rows.put(backupRow(it)) }
        val out = JSONObject()
        if (!includeCredentials) {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                SECRET_ROW_FIELDS.forEach { if (row.has(it)) row.put(it, "") }
            }
        }
        out.put("sipAccounts", rows)
        out.put(BACKUP_PATHS, PathProfileRecords.encodeProfiles(_paths.value.saved, secrets = includeCredentials))
        val dids = JSONObject()
        stored.voipMsDids.forEach { (id, d) -> dids.put(id, d) }
        out.put("voipmsDids", dids)
        if (includeCredentials) {
            val relays = JSONObject()
            stored.relays.forEach { (id, r) ->
                relays.put(id, JSONObject().put("url", r.url).put("token", r.token).put("cert", r.certSha256))
            }
            val tokens = JSONObject()
            stored.voipMsTokens.forEach { (id, t) -> tokens.put(id, t) }
            out.put(
                "credentials",
                backupCredentials(
                    stored.values[KEY_TS_AUTH_KEY].orEmpty(),
                    stored.values[KEY_NTFY_AUTH_TOKEN].orEmpty(),
                    relays,
                    tokens,
                    stored.values.filterKeys { it.startsWith(KEY_NTFY_TOPIC_URL) }
                        .mapKeys { it.key.removePrefix(KEY_NTFY_TOPIC_URL) },
                )
            )
        }
        return out
    }

    /** A line under policy review stays one: it is written with a transport no version knows. */
    private fun backupRow(line: SipAccount): JSONObject {
        val one = SipAccountRecords.decode("[]").save(line.copy(requiresPolicyReview = false))
        val row = JSONArray(one.encode()).getJSONObject(0)
        if (line.requiresPolicyReview) row.put("transport", "REVIEW").put("enabled", false)
        return row
    }

    /** True when every line of [snapshot] can be read; used to validate before any write. */
    fun canRestoreSnapshot(snapshot: JSONObject): Boolean = runCatching {
        SipAccountRecords.decode(snapshot.getJSONArray("sipAccounts").toString()).quarantinedRowTexts.isEmpty()
    }.getOrDefault(false)

    /**
     * A file without credentials is not authenticated, so a stored secret stays only with the
     * server and user it was entered for: an edited file must not send it somewhere else.
     */
    private fun keepSecrets(row: JSONObject, existing: SipAccount) {
        val restored = SipAccountRecords.decode(JSONArray().put(row).toString()).accounts.singleOrNull() ?: return
        fun keep(field: String, secret: String, target: (SipAccount) -> List<Any?>) {
            if (row.optString(field).isEmpty() && target(restored) == target(existing)) row.put(field, secret)
        }
        keep("password", existing.password) {
            listOf(it.username, it.authUsername, it.domain, it.port, it.outboundProxy, it.transport,
                it.signalingProxyType, it.signalingProxyHost, it.signalingProxyPort, it.signalingProxyTls)
        }
        keep("signalingProxyPassword", existing.signalingProxyPassword) {
            listOf(it.signalingProxyType, it.signalingProxyHost, it.signalingProxyPort, it.signalingProxyUsername, it.signalingProxyTls)
        }
        keep("turnRelayPassword", existing.turnRelayPassword) {
            listOf(it.turnRelayHost, it.turnRelayPort, it.turnRelayUsername, it.turnRelayTransport)
        }
    }

    /** Captures lines and credentials as stored; the returned action puts them back after a failed restore. */
    @Synchronized
    fun checkpoint(): () -> Unit {
        val stored = store.checkpoint()
        return { rollbackTo(stored) }
    }

    @Synchronized
    private fun rollbackTo(stored: SipAccountsStore.Checkpoint) {
        store.rollback(stored)
        refresh()
    }

    /**
     * Replaces lines and (when present in [snapshot]) credentials in one transaction of the
     * encrypted store. Everything is parsed and validated before the write. When the snapshot
     * has no credentials, existing secrets of lines with the same id and the same server are
     * kept. Returns false if the data is unusable or the store refuses or fails the write.
     */
    @Synchronized
    fun restoreSnapshot(snapshot: JSONObject): Boolean {
        if (isStoreUnreadable) return false
        val rows = snapshot.optJSONArray("sipAccounts") ?: return false
        val cred = snapshot.optJSONObject("credentials")
        if (cred == null) {
            val current = store.readAccounts() ?: return false
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val existing = current.firstOrNull { it.id == row.optString("id") } ?: continue
                keepSecrets(row, existing)
            }
        }
        val decoded: SipAccountRecords
        val relays: Map<String, MessageRelayRecord>?
        val tokens: Map<String, String>?
        val dids: Map<String, String>?
        val topics: Map<String, String>?
        try {
            topics = mailboxTopicsIn(cred)
            decoded = SipAccountRecords.decode(rows.toString())
            relays = cred?.getJSONObject("messageRelays")?.let { all ->
                all.keys().asSequence().associateWith { id ->
                    all.getJSONObject(id).let { MessageRelayRecord(it.getString("url"), it.getString("token"), it.optString("cert")) }
                }
            }
            tokens = cred?.getJSONObject("voipmsTokens")?.let { all ->
                all.keys().asSequence().associateWith { id -> all.getString(id) }
            }
            // Absent in backups made before this field existed: leave the stored numbers alone.
            dids = snapshot.optJSONObject("voipmsDids")?.let { all ->
                all.keys().asSequence().associateWith { id -> all.getString(id) }
            }
        } catch (_: Exception) {
            return false
        }
        if (decoded.quarantinedRowTexts.isNotEmpty()) return false
        // The file's profiles replace the phone's. A line whose profile is not in the file is refused
        // as a whole, instead of quietly going direct. Files from before profiles have neither.
        var paths = try {
            val current = readPaths() ?: return false
            val inFile = snapshot.optJSONArray(BACKUP_PATHS)?.let(PathProfileRecords::decodeProfiles)
            PathProfiles(inFile?.let { PathProfileRecords.keepSecrets(it, current.saved) } ?: current.saved)
        } catch (_: Exception) {
            return false
        }
        val lines = decoded.accounts.map { line ->
            if (line.requiresPolicyReview) return@map line
            val (next, bound) = paths.bind(line) ?: return false
            paths = next
            bound
        }
        val values = mapOf<String, String?>(KEY_PATHS to PathProfileRecords.encode(paths)) + cred?.let {
            mapOf(
                KEY_TS_AUTH_KEY to it.optString("tailscaleAuthKey").trim().ifEmpty { null },
                KEY_NTFY_AUTH_TOKEN to it.optString("ntfyAuthToken").trim().ifEmpty { null },
            )
        }.orEmpty()
        // The backup's addresses replace all stored ones; without the field they stay.
        val topicValues = topics.orEmpty().entries
            .associate { (id, url) -> KEY_NTFY_TOPIC_URL + id to url.trim().ifEmpty { null } }
        val replacedPrefix = if (topics != null) KEY_NTFY_TOPIC_URL else null
        if (!store.replace(lines, relays, tokens, dids, values + topicValues, replacedPrefix)) return false
        refresh()
        return true
    }

    /** The line's voip.ms 3CX sending DID by account id; empty when unset. */
    @Synchronized
    fun getVoipMsDids(): Map<String, String> = store.getVoipMsDids()

    /** The line's sending DID, ten digits without formatting, or empty when unset. */
    fun getVoipMsDid(accountId: String): String = getVoipMsDids()[accountId].orEmpty()

    /** Null removes the DID of [accountId]. */
    @Synchronized
    fun setVoipMsDid(accountId: String, did: String?) {
        store.setVoipMsDid(accountId, did)
    }

    /**
     * ntfy topic URLs by account id for the voip.ms webhook mailbox, in the encrypted store:
     * a topic is a secret anyone could post to. Absent per line = mailbox off.
     */
    @Synchronized
    fun getNtfyTopicUrls(): Map<String, String> = store.getValues(KEY_NTFY_TOPIC_URL)

    @Synchronized
    fun getNtfyTopicUrl(accountId: String): String? = store.getValue(KEY_NTFY_TOPIC_URL + accountId)

    /** Null removes the topic URL of [accountId]. False when the write was refused. */
    @Synchronized
    fun setNtfyTopicUrl(accountId: String, url: String?): Boolean =
        store.setValue(KEY_NTFY_TOPIC_URL + accountId, url?.trim()?.ifEmpty { null })

    // ---- Web Push (RFC 8291) device keys --------------------------------

    /**
     * This device's Web Push keys, made on first use and kept encrypted at
     * rest. While the store is quarantined the keys are kept in memory for
     * this process only (constant-token log) instead of silently replacing
     * persisted key material; they are persisted on the first call after an
     * explicit reset.
     */
    @Synchronized
    fun getOrCreateWebPushKeys(): WebPushCrypto.Keys {
        decodeWebPushKeys(store.getValue(KEY_WEBPUSH))?.let { return it }
        ephemeralWebPushKeys?.let { keys ->
            // Retry persistence after a quarantine reset; keep the same
            // in-memory keys while writes are still refused.
            if (store.setValue(KEY_WEBPUSH, encodeWebPushKeys(keys))) ephemeralWebPushKeys = null
            return keys
        }
        val keys = WebPushCrypto.generateKeys()
        if (!store.setValue(KEY_WEBPUSH, encodeWebPushKeys(keys))) {
            Log.w(TAG, "webpush_keys_not_persisted")
            ephemeralWebPushKeys = keys
        }
        return keys
    }

    private fun decodeWebPushKeys(packed: String?): WebPushCrypto.Keys? {
        val parts = packed?.split('.')?.takeIf { it.size == 3 } ?: return null
        return WebPushCrypto.Keys(
            WebPushCrypto.unb64(parts[0]),
            WebPushCrypto.unb64(parts[1]),
            WebPushCrypto.unb64(parts[2]),
        )
    }

    private fun encodeWebPushKeys(keys: WebPushCrypto.Keys): String =
        listOf(keys.privateKeyPkcs8, keys.publicKey, keys.authSecret)
            .joinToString(".") { WebPushCrypto.b64(it) }

    private fun refresh() {
        // A failed read keeps the lines already shown instead of showing none.
        val lines = store.readAccounts() ?: return
        // Unreadable profiles: the lines still carry their settings, so they stay on their own path.
        val (paths, bound) = readPaths()?.let { bindNewLines(lines, it) } ?: (PathProfiles() to lines)
        _paths.value = paths
        _accounts.value = attach(bound, paths)
    }

    companion object {
        private val SECRET_ROW_FIELDS = listOf("password", "signalingProxyPassword", "turnRelayPassword")
        private const val TAG = "EvenStevenSipAccounts"

        internal const val PREF_OLD_KEY_MISSING = "old_key_missing_boot_v1"

        // Logical names inside the encrypted store; never credentials.
        private const val KEY_TS_AUTH_KEY = "ts_auth_key"
        private const val KEY_NTFY_AUTH_TOKEN = "ntfy_auth_token"
        private const val KEY_PATHS = "path_profiles"
        private const val BACKUP_PATHS = "pathProfiles"
        private const val KEY_WEBPUSH = "webpush_keys"

        /** Followed by the account id. */
        private const val KEY_NTFY_TOPIC_URL = "ntfy_topic_url:"
    }
}

/** Settings backup, only inside its "credentials": who knows a mailbox address can read and post texts there. */
internal const val MAILBOX_TOPICS = "mailboxTopics"

/** The part of a settings backup that is written only with a passphrase. */
internal fun backupCredentials(
    tailscaleAuthKey: String,
    ntfyAuthToken: String,
    messageRelays: JSONObject,
    voipmsTokens: JSONObject,
    mailboxTopics: Map<String, String>,
): JSONObject = JSONObject()
    .put("tailscaleAuthKey", tailscaleAuthKey)
    .put("ntfyAuthToken", ntfyAuthToken)
    .put("messageRelays", messageRelays)
    .put("voipmsTokens", voipmsTokens)
    .put(MAILBOX_TOPICS, JSONObject(mailboxTopics))

/** Null = leave the stored addresses alone: a file without credentials, or made before this field existed. Throws on a damaged one. */
internal fun mailboxTopicsIn(credentials: JSONObject?): Map<String, String>? {
    if (credentials == null || !credentials.has(MAILBOX_TOPICS)) return null
    val all = credentials.getJSONObject(MAILBOX_TOPICS)
    return all.keys().asSequence().associateWith { id -> all.getString(id) }
}
