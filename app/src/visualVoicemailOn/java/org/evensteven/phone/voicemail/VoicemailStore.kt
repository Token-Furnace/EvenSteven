package org.evensteven.phone.voicemail

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.data.PhoneBlockKeyStore
import org.evensteven.voicemail.omtp.ActivationReply
import org.json.JSONArray
import org.json.JSONObject

/** One message kept on this phone. The audio stays in the app's private, never backed-up folder. */
data class SavedVoicemail(
    val uid: Long,
    val caller: String?,
    val receivedAtMs: Long,
    val durationSeconds: Int,
    val heard: Boolean,
    /** Heard here, but the carrier has not confirmed it yet. */
    val heardNotSent: Boolean,
    val audioFile: String?,
    /** The message's own Message-ID, the same on every server of the carrier; null when it has none. */
    val messageId: String? = null,
    /** Given by the store; see [key]. */
    val ownKey: String? = null,
) {
    /**
     * Names this message on this phone for as long as it is saved, and no other: [uid] changes when the
     * mailbox moves to another server, and two messages can carry the same Message-ID.
     */
    val key: String get() = ownKey ?: messageId ?: "uid $uid"

    /**
     * Only on this phone: the mailbox moved and the new server has no verified copy (yet). The number is
     * made up and negative (RFC 3501 section 2.3.1.1: a server's UIDs are never), so it is never sent.
     */
    val onlyHere: Boolean get() = uid < 0
}

enum class VoicemailPhase { OFF, WAITING_FOR_CARRIER, READY }

enum class VoicemailProblem {
    NOT_DEFAULT_DIALER, SIM_NOT_FOUND, TEXT_NOT_SENT, NOT_SUBSCRIBED, BLOCKED, CLIENT_NOT_ACCEPTED,
    MAILBOX_NOT_SET_UP, CARRIER_ERROR, INCOMPLETE_REPLY, NO_MOBILE_NETWORK, CONNECTION, LOGIN_REFUSED,
    /** The server offers no encryption and the user has not agreed to go on without it. */
    NOT_ENCRYPTED,
}

data class VoicemailState(
    val phase: VoicemailPhase = VoicemailPhase.OFF,
    val subscriptionId: Int = -1,
    /** The mailbox namespace the saved messages, pending deletes and marks belong to. */
    val mailboxRef: MailboxRef? = null,
    val requestedAtMs: Long = 0,
    val mobileDataOnly: Boolean = false,
    /** The user read the warning and agreed to a connection without encryption. */
    val unencryptedAccepted: Boolean = false,
    val syncing: Boolean = false,
    val lastSyncAtMs: Long = 0,
    val problem: VoicemailProblem? = null,
    val messages: List<SavedVoicemail> = emptyList(),
    /** Deleted here, not yet at the carrier: hidden from the list and kept until the server agrees. */
    val pendingDelete: Set<Long> = emptySet(),
    /** Messages in the carrier's mailbox and how many fit; 0 when the server does not say. */
    val mailboxUsed: Int = 0,
    val mailboxLimit: Int = 0,
    /** Only the queue survives process death. A restored request has no active Undo timer. */
    val undoWindows: Map<Long, DeleteWindow> = emptyMap(),
) {
    val dueDeletes: Set<Long> get() = pendingDelete - undoWindows.keys
}

/** Saved state, message list, audio files and the encrypted mailbox login. */
class VoicemailStore(context: Context) {
    private val prefs = context.getSharedPreferences("visual_voicemail", Context.MODE_PRIVATE)
    private val audioDir = File(context.noBackupFilesDir, "voicemail")
    private val sharedDir = VoicemailShare.folder(context)

    // Same Android Keystore encryption as the other secrets, with its own key.
    private val loginBlob = LoginBlob(prefs)
    private val login = PhoneBlockKeyStore(
        blobStore = loginBlob,
        cipher = PhoneBlockKeyStore.KeystoreSecretCipher("evensteven_visual_voicemail"),
    )

    private val mutable = MutableStateFlow(load())
    val state: StateFlow<VoicemailState> = mutable.asStateFlow()

    var uidValidity: Long
        get() = prefs.getLong("uid_validity", 0)
        set(value) = prefs.edit().putLong("uid_validity", value).apply()

    /** A provisioning verification in flight, remembered across process recreation. */
    var verificationPending: Boolean
        get() = prefs.getBoolean("verification_pending", false)
        @Synchronized
        set(value) {
            check(prefs.edit().putBoolean("verification_pending", value).commit()) {
                "Provisioning verification state could not be saved"
            }
        }

    @Synchronized
    fun update(
        rebuiltValidity: Long? = null,
        rebuiltRef: MailboxRef? = null,
        change: (VoicemailState) -> VoicemailState,
    ) {
        val next = change(mutable.value).let { it.copyWithKeys() ?: it }
        if (next === mutable.value && rebuiltValidity == null && rebuiltRef == null) return
        val messages = JSONArray()
        next.messages.forEach { m ->
            messages.put(
                JSONObject().put("uid", m.uid).put("caller", m.caller).put("at", m.receivedAtMs)
                    .put("secs", m.durationSeconds).put("heard", m.heard)
                    .put("heardNotSent", m.heardNotSent).put("file", m.audioFile)
                    .put("messageId", m.messageId).put("key", m.ownKey),
            )
        }
        val editor = prefs.edit()
            .putString("phase", next.phase.name)
            .putInt("sub_id", next.subscriptionId)
            .putLong("requested_at", next.requestedAtMs)
            .putBoolean("mobile_data_only", next.mobileDataOnly)
            .putBoolean("unencrypted_ok", next.unencryptedAccepted)
            .putLong("last_sync", next.lastSyncAtMs)
            .putString("problem", next.problem?.name)
            .putString("messages", messages.toString())
            .putString("pending_delete", next.pendingDelete.joinToString(","))
            .putInt("mailbox_used", next.mailboxUsed)
            .putInt("mailbox_limit", next.mailboxLimit)
            .putString("mailbox_ref", next.mailboxRef?.serialize())
        if (rebuiltValidity == null && rebuiltRef == null) {
            editor.apply()
        } else {
            // Persist the list, its UID namespace and its mailbox namespace together before retiring
            // the old audio; a message is never identified by its number alone.
            val editor2 = if (rebuiltRef != null) editor.putString("mailbox_ref", rebuiltRef.serialize()) else editor
            val saved =
                if (rebuiltValidity != null) editor2.putLong("uid_validity", rebuiltValidity).commit()
                else editor2.commit()
            if (!saved) throw java.io.IOException("Mailbox replacement could not be saved")
        }
        mutable.value = next
    }

    /** "Off" is on disk before anything else happens, so a restart cannot turn it back on. */
    fun markOff() {
        update { it.copy(phase = VoicemailPhase.OFF, undoWindows = emptyMap()) }
        prefs.edit().putString("phase", VoicemailPhase.OFF.name).commit()
    }

    fun saveLogin(reply: ActivationReply.Ready): Boolean = login.write(
        JSONObject().put("host", reply.host).put("port", reply.port)
            .put("user", reply.userName).put("password", reply.password).toString(),
    )

    /** Save a Ready STATUS and its read-only verification binding in one durable preferences edit. */
    @Synchronized
    fun saveProvisioning(reply: ActivationReply.Ready, resetConsent: Boolean): Boolean {
        val json = JSONObject().put("host", reply.host).put("port", reply.port)
            .put("user", reply.userName).put("password", reply.password).toString()
        loginBlob.extras = { editor ->
            editor.putString("phase", VoicemailPhase.READY.name)
                .putString("problem", null)
                .putBoolean("verification_pending", true)
            if (resetConsent) editor.putBoolean("unencrypted_ok", false)
        }
        val saved = try {
            login.write(json)
        } finally {
            loginBlob.extras = null
        }
        if (saved) {
            mutable.value = mutable.value.copy(
                phase = VoicemailPhase.READY,
                problem = null,
                unencryptedAccepted = if (resetConsent) false else mutable.value.unencryptedAccepted,
            )
        }
        return saved
    }

    /** Persist cleartext consent and the read-only retry binding together. */
    @Synchronized
    fun acceptUnencryptedForVerification() {
        check(
            prefs.edit().putBoolean("unencrypted_ok", true)
                .putBoolean("verification_pending", true).commit(),
        ) { "Mailbox security choice could not be saved" }
        mutable.value = mutable.value.copy(unencryptedAccepted = true)
    }

    fun readLogin(): ActivationReply.Ready? = login.read()?.let { text ->
        runCatching {
            JSONObject(text).run {
                ActivationReply.Ready(getString("host"), getInt("port"), getString("user"), getString("password"))
            }
        }.getOrNull()
    }

    /** Every message that has no key yet, or one that another message has, gets a new one; null when none did. */
    private fun VoicemailState.copyWithKeys(): VoicemailState? {
        val used = mutableSetOf<String>()
        if (messages.all { it.ownKey != null && used.add(it.ownKey) }) return null
        used.clear()
        return copy(
            messages = messages.map { m ->
                if (m.ownKey != null && used.add(m.ownKey)) m else m.copy(ownKey = UUID.randomUUID().toString())
            },
        )
    }

    /** A second file of a recording that only this phone has, under a name no server's message can get. */
    fun keepHere(message: SavedVoicemail): String {
        val from = checkNotNull(audio(message))
        return from.copyTo(File(audioDir, "here-${UUID.randomUUID()}.${from.extension}")).name
    }

    fun audio(message: SavedVoicemail): File? =
        message.audioFile?.let { File(audioDir, it) }?.takeIf { it.isFile }

    fun writeAudio(
        uid: Long,
        extension: String,
        bytes: ByteArray,
        ref: MailboxRef? = null,
        uidValidity: Long = this.uidValidity,
    ): String {
        audioDir.mkdirs()
        // UIDs can be reused when the mailbox is rebuilt or the mailbox moved to another server, so
        // the name carries the whole namespace: server, mailbox, UIDVALIDITY and the UID - never the
        // number alone.
        val name =
            if (ref != null) {
                "${ref.host.replace(Regex("[^A-Za-z0-9._-]"), "_")}_${ref.port}_${ref.mailbox.replace(Regex("[^A-Za-z0-9._-]"), "_")}_${ref.uidValidity}-$uid.$extension"
            } else {
                "$uidValidity-$uid.$extension"
            }
        val partial = File(audioDir, "$name.part")
        try {
            partial.writeBytes(bytes)
            check(partial.renameTo(File(audioDir, name))) { "voicemail file not saved" }
        } finally {
            partial.delete()
        }
        return name
    }

    internal val texts = TranscriptCache(audioDir)

    /** Saved, so that a restart announces nothing twice. */
    internal var notice: NoticeMemory
        get() = NoticeMemory(
            if (prefs.contains("notice_known")) prefs.getStringSet("notice_known", null).orEmpty().toSet() else null,
            prefs.getStringSet("notice_showing", null).orEmpty().toSet(),
        )
        set(value) {
            val edit = prefs.edit().putStringSet("notice_showing", value.showing)
            (if (value.known == null) edit.remove("notice_known") else edit.putStringSet("notice_known", value.known)).apply()
        }

    /** The recording and the text made from it go together. */
    fun deleteAudio(message: SavedVoicemail) {
        message.audioFile?.let(texts::delete)
    }

    /** True when the app ended after voicemail was turned off and before [clear]. */
    fun hasLeftovers(): Boolean = state.value.phase == VoicemailPhase.OFF &&
        (state.value.messages.isNotEmpty() || readLogin() != null || listOf(audioDir, sharedDir).any { !it.list().isNullOrEmpty() })

    /** Removes the login, the list and every audio file. */
    fun clear() {
        login.clear()
        audioDir.deleteRecursively()
        sharedDir.deleteRecursively()
        uidValidity = 0
        prefs.edit().remove("mailbox_ref").commit()
        update { VoicemailState() }
    }

    private fun load(): VoicemailState {
        val saved = runCatching { JSONArray(prefs.getString("messages", "[]")) }.getOrDefault(JSONArray())
        val messages = (0 until saved.length()).map { i ->
            saved.getJSONObject(i).run {
                SavedVoicemail(
                    uid = getLong("uid"),
                    caller = optString("caller").ifEmpty { null },
                    receivedAtMs = getLong("at"),
                    durationSeconds = getInt("secs"),
                    heard = getBoolean("heard"),
                    heardNotSent = optBoolean("heardNotSent"),
                    audioFile = optString("file").ifEmpty { null },
                    messageId = optString("messageId").ifEmpty { null },
                    ownKey = optString("key").ifEmpty { null },
                )
            }
        }.let { list ->
            // Saved before messages had a key: the first keeps the name its notice knows.
            val used = list.mapNotNullTo(mutableSetOf()) { it.ownKey }
            list.map { m ->
                if (m.ownKey != null) m else m.copy(ownKey = m.key.takeIf(used::add) ?: "${m.key} ${m.audioFile} ${m.uid}")
            }
        }
        return VoicemailState(
            phase = enumOrNull<VoicemailPhase>(prefs.getString("phase", null)) ?: VoicemailPhase.OFF,
            subscriptionId = prefs.getInt("sub_id", -1),
            requestedAtMs = prefs.getLong("requested_at", 0),
            mobileDataOnly = prefs.getBoolean("mobile_data_only", false),
            unencryptedAccepted = prefs.getBoolean("unencrypted_ok", false),
            lastSyncAtMs = prefs.getLong("last_sync", 0),
            problem = enumOrNull<VoicemailProblem>(prefs.getString("problem", null)),
            messages = messages,
            pendingDelete = prefs.getString("pending_delete", "").orEmpty()
                .split(',').mapNotNull { it.toLongOrNull() }.toSet(),
            mailboxUsed = prefs.getInt("mailbox_used", 0),
            mailboxLimit = prefs.getInt("mailbox_limit", 0),
            mailboxRef = MailboxRef.parse(prefs.getString("mailbox_ref", null)),
        )
    }

    private class LoginBlob(private val prefs: SharedPreferences) : PhoneBlockKeyStore.BlobStore {
        var extras: ((SharedPreferences.Editor) -> Unit)? = null
        override fun read(): String? = prefs.getString("login", null)

        @Suppress("ApplySharedPref") // The login must be on disk before the first connection.
        override fun write(value: String?): Boolean {
            val editor = prefs.edit().putString("login", value)
            extras?.invoke(editor)
            return editor.commit()
        }
    }
}

private inline fun <reified T : Enum<T>> enumOrNull(name: String?): T? =
    enumValues<T>().firstOrNull { it.name == name }
