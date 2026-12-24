package org.evensteven.phone.data.backup

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.ConversationNameRepository
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.network.EmbeddedTailscaleManager
import org.evensteven.phone.network.NodeStateWriteException
import org.evensteven.phone.network.TailscaleNodeState
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.spamlist.SpamListRefreshJob
import org.evensteven.phone.spamlist.SpamListStore
import org.evensteven.phone.spamlist.SubscribedSpamList
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import kotlin.concurrent.thread

/** What a restore brought back, shown to the user afterwards. */
data class RestoreSummary(
    val lines: Int,
    val tailscaleSettings: Boolean,
    val tailscaleSignIn: Boolean,
    val preferences: Int,
    val credentialsIncluded: Boolean,
    /** The restored Tailscale node sign-in itself (same device), as opposed to only its auth key. */
    val tailscaleNodeStateIncluded: Boolean = false,
    /** Null when there is nothing to say about spam lists. */
    val spamLists: SpamRestoreResult? = null,
    /** Number of restored group conversation names; 0 when the file carried none. */
    val conversationNames: Int = 0,
)

/** The spam lists on this phone after a restore. */
data class SpamRestoreResult(
    val lists: Int,
    val blocking: Int,
    /** The file was plain, so the lists it added do not block. */
    val addedWithoutBlocking: Boolean,
)

internal fun spamRestoreResult(
    urlsBefore: Set<String>,
    after: List<SubscribedSpamList>,
    withPrivate: Boolean,
): SpamRestoreResult? = if (urlsBefore.isEmpty() && after.isEmpty()) null else SpamRestoreResult(
    lists = after.size,
    blocking = after.count { it.block },
    addedWithoutBlocking = !withPrivate && after.any { it.offer.url !in urlsBefore },
)

/** The spam list part of a backup, null in an older one; throws [BackupException] when damaged. */
internal fun spamListsPart(payload: JSONObject, canRestore: (JSONArray) -> Boolean): JSONArray? {
    val part = payload.optJSONArray("spamLists")
    if (payload.has("spamLists") && part?.let(canRestore) != true) throw BackupException(BackupFailure.DAMAGED)
    return part
}

/** The conversation names part of a backup, null in an older one; throws [BackupException] when damaged. */
internal fun conversationNamesPart(payload: JSONObject, canRestore: (JSONObject) -> Boolean): JSONObject? {
    val part = payload.optJSONObject("conversationNames")
    if (payload.has("conversationNames") && part?.let(canRestore) != true) throw BackupException(BackupFailure.DAMAGED)
    return part
}

/** What one file would restore, checked before anything is applied (clash warning, #783). */
data class RestoreInspection(
    val lines: Int,
    val tailscaleNodeState: Boolean,
)

/**
 * Settings backup and restore (issue #783). One file: all preferences, every SIP line and the
 * Built-in Tailscale settings and each line's ring settings; with a passphrase also every credential (line passwords,
 * Tailscale auth key, tokens) and — only when this install really signed in — the Tailscale
 * node state, so the restored phone comes back as the same Tailscale device with no new
 * sign-in. Without a passphrase the file is plain: no credentials and no node state.
 * Credentials are re-encrypted under this install's Keystore key on restore.
 */
class SettingsBackupManager internal constructor(
    private val settings: SettingsRepository,
    private val sip: SipAccountRepository,
    private val ring: RingSettingsRepository,
    private val sims: SimRepository,
    private val conversationNames: ConversationNameRepository,
    private val tailscale: EmbeddedTailscaleManager,
    private val spamLists: SpamListStore,
) {
    /**
     * Builds the file bytes. A non-empty [passphrase] encrypts everything including credentials
     * and (when signed in) the Tailscale node state; otherwise credentials and node state are
     * left out.
     */
    suspend fun createBackup(passphrase: CharArray?): ByteArray {
        // A file without the lines that this phone cannot read right now would look like a good backup.
        check(!sip.isStoreUnreadable) { "line store unreadable" }
        val withCredentials = passphrase != null && passphrase.isNotEmpty()
        val payload = JSONObject()
            .put("createdAt", System.currentTimeMillis())
            .put("prefs", settings.exportPrefs(includeSimHandles = withCredentials))
            .put("sip", sip.exportSnapshot(includeCredentials = withCredentials))
            .put("ring", ring.exportBackup(includeSimHandles = withCredentials))
            .put("spamLists", spamLists.exportBackup(includePrivate = withCredentials))
            .put("conversationNames", conversationNames.exportBackup())
        if (withCredentials) payload.put("simNames", sims.exportCustomNames())
        var nodeState: ByteArray? = null
        try {
            if (withCredentials) {
                nodeState = tailscale.readNodeStateForBackup()
                nodeState?.let {
                    payload.put(SettingsBackupCodec.NODE_STATE_FIELD, Base64.getEncoder().encodeToString(it))
                }
            }
            return if (withCredentials) SettingsBackupCodec.encrypt(payload, passphrase!!) else SettingsBackupCodec.plain(payload)
        } finally {
            nodeState?.fill(0)
        }
    }

    fun needsPassphrase(file: ByteArray): Boolean = SettingsBackupCodec.isEncrypted(file)

    private class ValidatedParts(
        val prefs: JSONObject,
        val sipPart: JSONObject,
        val ringPart: JSONObject?,
        val simNames: JSONObject?,
        val conversationNames: JSONObject?,
        val spamPart: JSONArray?,
        /** Decoded node state when the payload carries one; caller wipes it. */
        val nodeState: ByteArray?,
    )

    /**
     * Decrypts and validates [file] without writing anything (throws [BackupException]).
     * The node-state bytes of a rejected file are wiped before throwing.
     */
    private fun decryptAndValidate(file: ByteArray, passphrase: CharArray?): ValidatedParts {
        val payload = SettingsBackupCodec.decrypt(file, passphrase)
        val nodeState = if (payload.has(SettingsBackupCodec.NODE_STATE_FIELD)) {
            val bytes = try {
                Base64.getDecoder().decode(payload.optString(SettingsBackupCodec.NODE_STATE_FIELD))
            } catch (_: IllegalArgumentException) {
                throw BackupException(BackupFailure.DAMAGED)
            }
            if (!TailscaleNodeState.isSignedInState(bytes)) {
                bytes.fill(0)
                throw BackupException(BackupFailure.DAMAGED)
            }
            bytes
        } else {
            null
        }
        try {
            val prefs = payload.optJSONObject("prefs")
            val sipPart = payload.optJSONObject("sip")
            if (prefs == null || sipPart == null || !settings.canRestorePrefs(prefs) || !sip.canRestoreSnapshot(sipPart)) {
                throw BackupException(BackupFailure.DAMAGED)
            }
            // Optional parts: absent in older backups and (SIM names) in files without a passphrase.
            val ringPart = payload.optJSONObject("ring")
            val simNames = payload.optJSONObject("simNames")
            if (ringPart?.let(ring::canRestoreBackup) == false || simNames?.let(sims::canRestoreCustomNames) == false) {
                throw BackupException(BackupFailure.DAMAGED)
            }
            val spamPart = spamListsPart(payload, spamLists::canRestoreBackup)
            val namesPart = conversationNamesPart(payload, conversationNames::canRestoreBackup)
            return ValidatedParts(prefs, sipPart, ringPart, simNames, namesPart, spamPart, nodeState)
        } catch (e: Exception) {
            nodeState?.fill(0)
            throw e
        }
    }

    /** Everything [restore] would apply, without applying it. Throws [BackupException]. */
    fun inspectRestore(file: ByteArray, passphrase: CharArray?): RestoreInspection {
        val parts = decryptAndValidate(file, passphrase)
        return try {
            RestoreInspection(
                lines = parts.sipPart.optJSONArray("sipAccounts")?.length() ?: 0,
                tailscaleNodeState = parts.nodeState != null,
            )
        } finally {
            parts.nodeState?.fill(0)
        }
    }

    /**
     * Decrypts and applies [file]. Everything is decrypted and validated before the first
     * write, so a wrong passphrase or damaged file changes nothing (throws [BackupException]).
     * A carried Tailscale node state and the settings are applied together while the node is
     * stopped; without one, the sign-in already on this phone stays as it is. When any store
     * cannot be written, all of them are put back ([RestoreTransaction]).
     */
    suspend fun restore(file: ByteArray, passphrase: CharArray?): RestoreSummary {
        val parts = decryptAndValidate(file, passphrase)
        try {
            var spamUrlsBefore = emptySet<String>()
            val applySettings = {
                RestoreTransaction.run(listOfNotNull(
                    RestoreTransaction.Step(sip::checkpoint) { sip.restoreSnapshot(parts.sipPart) },
                    RestoreTransaction.Step(settings::checkpoint) { restorePrefs(parts) },
                    parts.ringPart?.let { RestoreTransaction.Step(ring::checkpoint) {
                        ring.restoreBackup(it, keepSimEntries = parts.sipPart.optJSONObject("credentials") == null)
                    } },
                    parts.simNames?.let { RestoreTransaction.Step(sims::checkpoint) { sims.restoreCustomNames(it) } },
                    parts.conversationNames?.let { RestoreTransaction.Step(conversationNames::checkpoint) {
                        conversationNames.restoreBackup(it)
                    } },
                    parts.spamPart?.let { RestoreTransaction.Step(spamLists::checkpoint) {
                        spamUrlsBefore = spamLists.lists.value.mapTo(HashSet()) { list -> list.offer.url }
                        spamLists.restoreBackup(it, withPrivate = parts.sipPart.optJSONObject("credentials") != null)
                    } },
                ))
            }
            if (parts.nodeState == null) {
                applySettings()
            } else {
                try {
                    tailscale.replaceNodeState(parts.nodeState, applySettings)
                } catch (_: NodeStateWriteException) {
                    throw BackupException(BackupFailure.WRITE_FAILED)
                }
            }
            val cred = parts.sipPart.optJSONObject("credentials")
            val s = settings.current
            return RestoreSummary(
                lines = parts.sipPart.optJSONArray("sipAccounts")?.length() ?: 0,
                tailscaleSettings = s.embeddedTailscaleEnabled || s.embeddedTailscaleControlUrl.isNotBlank() ||
                    parts.prefs.optJSONObject("settings")?.has("embedded_ts_hostname") == true,
                tailscaleSignIn = cred?.optString("tailscaleAuthKey").orEmpty().isNotEmpty(),
                preferences = (parts.prefs.optJSONObject("settings")?.length() ?: 0) + (parts.prefs.optJSONObject("smsScreening")?.length() ?: 0),
                credentialsIncluded = cred != null,
                tailscaleNodeStateIncluded = parts.nodeState != null,
                spamLists = parts.spamPart?.let { spamRestoreResult(spamUrlsBefore, spamLists.lists.value, cred != null) },
                conversationNames = parts.conversationNames?.length() ?: 0,
            )
        } finally {
            parts.nodeState?.fill(0)
        }
    }

    /**
     * A file without credentials is not authenticated: when it brings another server address,
     * the secret stored for the old server is dropped instead of being sent to the new one.
     */
    private fun restorePrefs(parts: ValidatedParts): Boolean {
        val before = settings.current
        val withCredentials = parts.sipPart.optJSONObject("credentials") != null
        if (!settings.restorePrefs(parts.prefs, keepSimHandles = !withCredentials)) return false
        if (withCredentials) return true
        val after = settings.current
        if (after.embeddedTailscaleControlUrl != before.embeddedTailscaleControlUrl) sip.setTailscaleAuthKey("")
        if (after.pushNtfyServerUrl != before.pushNtfyServerUrl) sip.setNtfyAuthToken("")
        return true
    }

    companion object {
        fun forApp(app: EvenStevenApp) = SettingsBackupManager(
            app.settingsRepository, app.sipAccountRepository, app.ringSettingsRepository, app.simRepository,
            app.conversationNameRepository, app.embeddedTailscaleManager, app.spamLists)

        /**
         * Restarts SIP registration, message sources and Built-in Tailscale from the restored state.
         * [restartTailscale] is false when a node state was just applied: applying it
         * already restarted the bridge, and restarting again would only flap it.
         */
        fun restartServices(context: Context, app: EvenStevenApp, restartTailscale: Boolean = true) {
            val accounts = app.sipAccountRepository.getAccounts()
            if (accounts.any { it.enabled } || app.settingsRepository.current.embeddedTailscaleEnabled) {
                SipForegroundService.start(context)
            }
            if (restartTailscale) app.embeddedTailscaleManager.restartIfEnabled()
            app.callCoordinator.syncSipAccounts(accounts)
            // Else the lines keep the tokens, relays, numbers and mailboxes from before the restore until the app restarts.
            app.providerMessages.sourcesChanged(accounts.map { it.id })
            SpamListRefreshJob.schedule(context, app.spamLists.lists.value.isNotEmpty())
            // Restored lists carry no numbers.
            thread(name = "spam-list-restore") { app.spamLists.refreshMissing() }
        }
    }
}
