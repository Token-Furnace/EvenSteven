package org.evensteven.phone.data.backup

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.data.SettingsValueEncoder
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.messaging.ProviderMediaStore
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.network.EmbeddedTailscaleManager
import org.evensteven.phone.network.NodeStateWriteException
import org.evensteven.phone.network.TailscaleNodeState
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.spamlist.SpamListRefreshJob
import org.evensteven.phone.spamlist.SpamListStore
import org.evensteven.phone.spamlist.SubscribedSpamList
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import kotlin.concurrent.thread

/** What a restore brought back, shown to the user afterwards. */
data class RestoreSummary(
    /** Restored phone lines; null when the backup carried no lines part at all (issue #1518). */
    val lines: Int? = null,
    val tailscaleSettings: Boolean,
    val tailscaleSignIn: Boolean,
    val preferences: Int? = null,
    val credentialsIncluded: Boolean,
    /** The restored Tailscale node sign-in itself (same device), as opposed to only its auth key. */
    val tailscaleNodeStateIncluded: Boolean = false,
    /** Null when there is nothing to say about spam lists. */
    val spamLists: SpamRestoreResult? = null,
    /** Restored texts, null when the file carries none (issue #987). */
    val texts: Int? = null,
    /** Restored pictures, null when the file carries none (issue #987). */
    val pictures: Int? = null,
    /** True when the file carries texts or pictures but they could not be written back. */
    val historyFailed: Boolean = false,
    /** A line-password warning is appropriate only when lines were restored and the file had none. */
    val linePasswordsInFile: Boolean = false,
) {
    /** Counts are shown only when they really came back; a failure hides them (repair D3). */
    val textsShown: Int? get() = if (historyFailed) null else texts
    val picturesShown: Int? get() = if (historyFailed) null else pictures
}

/** The spam lists on this phone after a restore. */
data class SpamRestoreResult(
    val lists: Int,
    val blocking: Int,
    /** The file was plain, so the lists it added do not block. */
    val addedWithoutBlocking: Boolean,
)

/** A lines part without its credentials envelope and without row-level secret fields. */
private fun stripRowCredentials(snap: JSONObject): JSONObject {
    val out = JSONObject(snap.toString())
    out.remove("credentials")
    val rows = out.optJSONArray("sipAccounts") ?: return out
    val secretFields = listOf("password", "signalingProxyPassword", "turnRelayPassword")
    for (i in 0 until rows.length()) {
        val row = rows.optJSONObject(i) ?: continue
        secretFields.forEach { if (row.has(it)) row.put(it, "") }
    }
    return out
}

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

/** Restored endpoint-bound credentials must not be paired with a different server URL. */
internal data class EndpointRestorePlan(
    val sipPart: JSONObject?,
    val prefs: JSONObject?,
    val tailscaleCredentialMatchesEndpoint: Boolean,
    val ntfyCredentialMatchesEndpoint: Boolean,
)

/** Keep local secrets with their original endpoints; accept backup secrets only for that endpoint. */
internal fun guardEndpointCredentials(
    sipPart: JSONObject?,
    prefs: JSONObject?,
    restoreSettings: Boolean,
    currentTailscaleUrl: String,
    currentNtfyUrl: String,
    currentTailscaleKey: String,
    currentNtfyToken: String,
): EndpointRestorePlan {
    val safeSip = sipPart?.let { JSONObject(it.toString()) }
    val safePrefs = prefs?.let { JSONObject(it.toString()) }
    val settings = safePrefs?.optJSONObject("settings")
    val credentials = safeSip?.optJSONObject("credentials")

    fun backupUrl(key: String): String? {
        val entry = settings?.optJSONObject(key) ?: return null
        if (entry.optString("t") != "s") return null
        return entry.optString("v")
    }

    fun guard(endpointKey: String, credentialKey: String, currentUrl: String, currentSecret: String): Boolean {
        val sourceUrl = backupUrl(endpointKey)
        val destinationUrl = if (restoreSettings) sourceUrl ?: currentUrl else currentUrl
        val keepLocalPair = currentSecret.isNotBlank() && (sourceUrl.isNullOrBlank() || sourceUrl != currentUrl)
        if (!keepLocalPair && !sourceUrl.isNullOrBlank() && sourceUrl == destinationUrl) return true

        // The source endpoint cannot be confirmed as the destination. Keep the existing secret
        // (or blank the incoming one) rather than moving a credential to another server.
        credentials?.put(credentialKey, currentSecret)
        if (restoreSettings && currentSecret.isNotBlank() && sourceUrl != currentUrl) {
            // Retaining a local token while importing a different URL would send it there later.
            settings?.put(endpointKey, JSONObject().put("t", "s").put("v", currentUrl))
        }
        return false
    }

    val tailscaleMatches = guard(
        SettingsValueEncoder.KEY_EMBEDDED_TS_CONTROL_URL, "tailscaleAuthKey",
        currentTailscaleUrl, currentTailscaleKey,
    )
    val ntfyMatches = guard(
        SettingsValueEncoder.KEY_PUSH_NTFY_SERVER_URL, "ntfyAuthToken",
        currentNtfyUrl, currentNtfyToken,
    )
    return EndpointRestorePlan(safeSip, safePrefs, tailscaleMatches, ntfyMatches)
}

internal fun hasLinePasswords(sipPart: JSONObject?): Boolean {
    val rows = sipPart?.optJSONArray("sipAccounts") ?: return false
    val fields = listOf("password", "signalingProxyPassword", "turnRelayPassword")
    return (0 until rows.length()).any { index ->
        val row = rows.optJSONObject(index) ?: return@any false
        fields.any { row.optString(it).isNotEmpty() }
    }
}

internal data class OpenedBackup(val payload: JSONObject, val protectedFile: Boolean)

/** The protection bit is taken from the authenticated envelope after decryption succeeded. */
internal fun openBackup(file: ByteArray, passphrase: CharArray?): OpenedBackup {
    val payload = SettingsBackupCodec.decrypt(file, passphrase)
    return OpenedBackup(payload, SettingsBackupCodec.isEncrypted(file))
}

internal fun tailscaleSettingsWereRestored(
    selected: Boolean,
    prefs: JSONObject?,
    endpointMatches: Boolean = true,
): Boolean {
    if (!selected || prefs == null || !endpointMatches) return false
    val restored = prefs.optJSONObject("settings") ?: return false
    return restored.has(SettingsValueEncoder.KEY_EMBEDDED_TS_ENABLED) ||
        restored.has(SettingsValueEncoder.KEY_EMBEDDED_TS_HOSTNAME) ||
        restored.has(SettingsValueEncoder.KEY_EMBEDDED_TS_CONTROL_URL)
}

/** What one file would restore, checked before anything is applied (clash warning, #783). */
data class RestoreInspection(
    val lines: Int,
    val tailscaleNodeState: Boolean,
    /** The file carries a lines part at all (issue #1518 subsets). */
    val linesInFile: Boolean = false,
    /** Every part the file actually carries, for the restore popup (issue #1518). */
    val parts: List<BackupPart> = emptyList(),
)

/** A part field that must be well formed when present; null when the file predates it. */
private fun partOrDamaged(
    payload: JSONObject,
    field: String,
    wellFormed: (JSONObject) -> Boolean,
): JSONObject? {
    if (!payload.has(field)) return null
    val part = payload.optJSONObject(field) ?: throw BackupException(BackupFailure.DAMAGED)
    if (!wellFormed(part)) throw BackupException(BackupFailure.DAMAGED)
    return part
}

/** What the user chose to go into one backup file (issue #1518: a popup asks WHAT goes in the backup). */
data class BackupSelection(
    /** Speed-dial favourites: includable, left out of backups today (issue #1520). */
    val favourites: Boolean = false,
    /** SIP call history: includable, left out of backups today (issue #1520). */
    val callHistory: Boolean = false,
    /** Settings and preferences. */
    val settings: Boolean = true,
    /** Phone lines: SIP accounts and their voip.ms DIDs. */
    val accounts: Boolean = true,
    /** Line passwords and account secrets, passphrase-protected files only. */
    val secrets: Boolean = true,
    /** Texts, passphrase-protected files only. */
    val texts: Boolean = true,
    /** Pictures, passphrase-protected files only. */
    val pictures: Boolean = true,
    /** Per-line ring settings. */
    val ring: Boolean = true,
    /** Spam lists. */
    val spamLists: Boolean = true,
    /** Custom SIM names, passphrase-protected files only. */
    val simNames: Boolean = true,
    /** The Built-in Tailscale sign-in, passphrase-protected files only. */
    val tailscaleSignIn: Boolean = true,
)

/**
 * Settings backup and restore (issue #783). One file: all preferences, every SIP line and the
 * Built-in Tailscale settings and each line's ring settings; with a passphrase also every credential (line passwords,
 * Tailscale auth key, tokens) and — only when this install really signed in — the Tailscale
 * node state, so the restored phone comes back as the same Tailscale device with no new
 * sign-in. Without a passphrase the file is plain: no credentials and no node state.
 * With a passphrase the file also carries the texts and pictures (issue #987); without one they
 * are left out, because a plain file must not hold personal messages.
 * Credentials are re-encrypted under this install's Keystore key on restore.
 * The popup (issue #1518) lets the user pick [BackupSelection]; unchecked parts are left out of
 * the file, and restore applies only what the file carries.
 */
class SettingsBackupManager internal constructor(
    private val settings: SettingsRepository,
    private val sip: SipAccountRepository,
    private val ring: RingSettingsRepository,
    private val sims: SimRepository,
    private val tailscale: EmbeddedTailscaleManager,
    private val spamLists: SpamListStore,
    private val messages: VoipMessageRepository,
    private val media: ProviderMediaStore,
) {
    /**
     * Builds the file bytes. A non-empty [passphrase] encrypts everything including credentials,
     * the texts, the pictures and (when signed in) the Tailscale node state; otherwise credentials,
     * texts and pictures are left out. [selection] picks what goes in: unchecked parts are left out
     * of the file, favourites and call history are includable but left out today (issue #1520).
     */
    suspend fun createBackup(passphrase: CharArray?, selection: BackupSelection = BackupSelection()): ByteArray {
        // A file without the lines that this phone cannot read right now would look like a good backup.
        check(!sip.isStoreUnreadable) { "line store unreadable" }
        val withCredentials = passphrase != null && passphrase.isNotEmpty()
        // Account secrets ride the lines part; without lines they are left out too.
        val withSecrets = selection.secrets && selection.accounts && withCredentials
        val payload = JSONObject()
            .put("createdAt", System.currentTimeMillis())
        if (selection.settings) payload.put("prefs", settings.exportPrefs(includeSimHandles = withCredentials))
        if (selection.accounts) payload.put("sip", sip.exportSnapshot(includeCredentials = withSecrets))
        if (selection.ring) payload.put("ring", ring.exportBackup(includeSimHandles = withCredentials))
        if (selection.spamLists) payload.put("spamLists", spamLists.exportBackup(includePrivate = withCredentials))
        if (withCredentials && selection.simNames) payload.put("simNames", sims.exportCustomNames())
        var nodeState: ByteArray? = null
        try {
            if (withCredentials && selection.tailscaleSignIn) {
                nodeState = tailscale.readNodeStateForBackup()
                nodeState?.let {
                    payload.put(SettingsBackupCodec.NODE_STATE_FIELD, Base64.getEncoder().encodeToString(it))
                }
            }
            if (withCredentials && selection.texts) {
                // Issue #987: texts ride the passphrase-protected file only; a plain
                // backup leaves them out (the codec refuses them in plain files).
                val (rows, seqs) = messages.exportMessagesHistory()
                payload.put(SettingsBackupCodec.MESSAGES_FIELD, MessagesHistoryBackup.encode(rows, seqs))
            }
            if (withCredentials && selection.pictures) payload.put(SettingsBackupCodec.PICTURES_FIELD, media.exportPictures())
            return if (withCredentials) SettingsBackupCodec.encrypt(payload, passphrase!!) else SettingsBackupCodec.plain(payload)
        } finally {
            nodeState?.fill(0)
        }
    }

    fun needsPassphrase(file: ByteArray): Boolean = SettingsBackupCodec.isEncrypted(file)

    private class ValidatedParts(
        val prefs: JSONObject?,
        val sipPart: JSONObject?,
        val ringPart: JSONObject?,
        val simNames: JSONObject?,
        val spamPart: JSONArray?,
        /** Decoded node state when the payload carries one; caller wipes it. */
        val nodeState: ByteArray?,
        /** Issue #987 texts part, null in older backups and in files without a passphrase. */
        val messagesPart: JSONObject?,
        /** Issue #987 pictures part, null in older backups and in files without a passphrase. */
        val picturesPart: JSONObject?,
        /** The encrypted envelope was successfully opened using the supplied passphrase. */
        val protectedFile: Boolean,
        /** Every part the file carries, for the restore popup (issue #1518). */
        val parts: List<BackupPart> = emptyList(),
    )

    /**
     * Decrypts and validates [file] without writing anything (throws [BackupException]).
     * The node-state bytes of a rejected file are wiped before throwing.
     */
    private fun decryptAndValidate(file: ByteArray, passphrase: CharArray?): ValidatedParts {
        val opened = openBackup(file, passphrase)
        val payload = opened.payload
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
            // Issue #1518: a subset backup leaves whole parts out; only a part that is present
            // must be well formed, an absent one simply restores nothing.
            if ((prefs != null && !settings.canRestorePrefs(prefs)) || (sipPart != null && !sip.canRestoreSnapshot(sipPart))) {
                throw BackupException(BackupFailure.DAMAGED)
            }
            // Optional parts: absent in older backups and (SIM names) in files without a passphrase.
            val ringPart = payload.optJSONObject("ring")
            val simNames = payload.optJSONObject("simNames")
            if (ringPart?.let(ring::canRestoreBackup) == false || simNames?.let(sims::canRestoreCustomNames) == false) {
                throw BackupException(BackupFailure.DAMAGED)
            }
            val spamPart = spamListsPart(payload, spamLists::canRestoreBackup)
            val messagesPart = partOrDamaged(payload, SettingsBackupCodec.MESSAGES_FIELD) { part ->
                runCatching {
                    MessagesHistoryBackup.rows(part)
                    MessagesHistoryBackup.seqs(part)
                    // R2: the announced values are parsed here too, so a crafted non-int or
                    // out-of-range value fails the whole restore before any write.
                    MessagesHistoryBackup.backupAnnounced(part)
                }.isSuccess
            }
            val picturesPart = partOrDamaged(payload, SettingsBackupCodec.PICTURES_FIELD, media::picturesPartWellFormed)
            return ValidatedParts(
                prefs, sipPart, ringPart, simNames, spamPart, nodeState, messagesPart, picturesPart,
                protectedFile = opened.protectedFile, parts = payloadParts(payload),
            )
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
                lines = parts.sipPart?.optJSONArray("sipAccounts")?.length() ?: 0,
                tailscaleNodeState = parts.nodeState != null,
                linesInFile = parts.sipPart != null,
                parts = parts.parts,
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
    suspend fun restore(file: ByteArray, passphrase: CharArray?, restoreSelection: BackupSelection = BackupSelection()): RestoreSummary {
        val parts = decryptAndValidate(file, passphrase)
        try {
            var spamUrlsBefore = emptySet<String>()
            val before = settings.current
            val endpointPlan = guardEndpointCredentials(
                parts.sipPart, parts.prefs, restoreSelection.settings && parts.prefs != null,
                before.embeddedTailscaleControlUrl, before.pushNtfyServerUrl,
                sip.getTailscaleAuthKey(), sip.getNtfyAuthToken(),
            )
            val safeSipPart = endpointPlan.sipPart
            val safePrefs = endpointPlan.prefs
            val applySettings = {
                val fileTexts = extractTextsKeysFromBackupPrefs(safePrefs)
                // Whether private data may be restored follows successful authenticated decryption,
                // not whether optional line passwords were selected for the file.
                val withPrivate = parts.protectedFile
                // Issue #1518 restore popup: items not picked are left untouched on the phone.
                val sipPart = if (restoreSelection.accounts) safeSipPart else null
                // Line passwords ride the lines part: secrets without lines are never applied (the
                // restore popup disables the secrets row when lines are off, mirroring backup).
                val secretsPart = if (restoreSelection.secrets && restoreSelection.accounts) {
                    safeSipPart
                } else sipPart?.let { snap -> stripRowCredentials(snap) }
                RestoreTransaction.run(listOfNotNull(
                    sipPart?.let { RestoreTransaction.Step(sip::checkpoint) { sip.restoreSnapshot(secretsPart ?: it) } },
                    if (safePrefs != null && restoreSelection.settings) RestoreTransaction.Step(settings::checkpoint) {
                        settings.restorePrefs(safePrefs, keepSimHandles = !parts.protectedFile)
                    } else null,
                    parts.ringPart?.takeIf { restoreSelection.ring }?.let { RestoreTransaction.Step(ring::checkpoint) {
                        ring.restoreBackup(it, keepSimEntries = !parts.protectedFile)
                    } },
                    parts.simNames?.takeIf { restoreSelection.simNames }?.let { RestoreTransaction.Step(sims::checkpoint) { sims.restoreCustomNames(it) } },
                    parts.spamPart?.takeIf { restoreSelection.spamLists }?.let { RestoreTransaction.Step(spamLists::checkpoint) {
                        spamUrlsBefore = spamLists.lists.value.mapTo(HashSet()) { list -> list.offer.url }
                        if (!spamLists.restoreBackup(it, withPrivate = withPrivate)) false
                        else if (!withPrivate) {
                            // Plain (unauthenticated) import: never activate Texts filtering from file.
                            true
                        } else if (fileTexts.isEmpty() || !restoreSelection.texts || !restoreSelection.settings) true
                        else settings.alignTextsKeysAfterSpamRestore(spamLists.restoredIds, fileTexts)
                    } },
                    // No spamLists part: still apply file texts on protected restore (same-device round-trip).
                    if (parts.spamPart == null && withPrivate && fileTexts.isNotEmpty() && restoreSelection.settings && restoreSelection.texts) RestoreTransaction.Step(settings::checkpoint) {
                        settings.alignTextsKeysAfterSpamRestore(emptyMap(), fileTexts)
                    } else null,
                ))
            }
            val nodeState = if (restoreSelection.tailscaleSignIn) parts.nodeState else null
            if (nodeState == null) {
                applySettings()
            } else {
                try {
                    tailscale.replaceNodeState(nodeState, applySettings)
                } catch (_: NodeStateWriteException) {
                    throw BackupException(BackupFailure.WRITE_FAILED)
                }
            }
            val cred = safeSipPart?.optJSONObject("credentials")
            // Issue #1518: the summary reports only what really came back. Credentials are applied
            // only when lines and secrets were both picked; otherwise the applied snapshot stripped
            // them (or never wrote the lines part) and the summary must not claim them.
            val credApplied =
                if (restoreSelection.secrets && restoreSelection.accounts) cred else null
            val history = restoreHistory(parts, restoreSelection)
            return RestoreSummary(
                lines = if (restoreSelection.accounts) parts.sipPart?.optJSONArray("sipAccounts")?.length() else null,
                tailscaleSettings = tailscaleSettingsWereRestored(
                    restoreSelection.settings, safePrefs, endpointPlan.tailscaleCredentialMatchesEndpoint,
                ),
                tailscaleSignIn = credApplied?.optString("tailscaleAuthKey").orEmpty().isNotEmpty() &&
                    endpointPlan.tailscaleCredentialMatchesEndpoint,
                preferences = if (restoreSelection.settings) parts.prefs?.let { p ->
                    (p.optJSONObject("settings")?.length() ?: 0) + (p.optJSONObject("smsScreening")?.length() ?: 0)
                } else null,
                credentialsIncluded = credApplied != null,
                linePasswordsInFile = hasLinePasswords(parts.sipPart),
                tailscaleNodeStateIncluded = parts.nodeState != null && restoreSelection.tailscaleSignIn,
                spamLists = parts.spamPart?.takeIf { restoreSelection.spamLists }?.let { spamRestoreResult(spamUrlsBefore, spamLists.lists.value, parts.protectedFile) },
                texts = history.first,
                pictures = history.second,
                historyFailed = history.third,
            )
        } finally {
            parts.nodeState?.fill(0)
        }
    }

    /**
     * Issue #987: writes the texts and pictures of the file back, after the settings transaction
     * succeeded. A failure here never undoes the settings (they are already applied); the summary
     * carries [RestoreSummary.historyFailed] so the UI can say the texts did not come back instead
     * of silently losing them again.
     */
    private fun restoreHistory(parts: ValidatedParts, restoreSelection: BackupSelection): Triple<Int?, Int?, Boolean> {
        val textsPart = parts.messagesPart?.takeIf { restoreSelection.texts }
        val picturesPart = parts.picturesPart?.takeIf { restoreSelection.pictures }
        if (textsPart == null && picturesPart == null) return Triple(null, null, false)
        val textsPlanned = textsPart?.let { MessagesHistoryBackup.rows(it).size }
        val picturesPlanned = picturesPart?.let(::countPictureFiles)
        // Each part is attempted on its own: a quarantined message store must not keep the
        // pictures from coming back too (#987 repair D5). Counts are reported only for the
        // parts that actually came back, so a failure never prints "restored" (D3).
        val textsOk = textsPart == null || runCatching {
            check(
                messages.restoreMessagesHistory(
                    MessagesHistoryBackup.rows(textsPart!!), MessagesHistoryBackup.seqs(textsPart), MessagesHistoryBackup.backupAnnounced(textsPart),
                )
            )
        }.isSuccess
        val picturesOk = picturesPart == null || runCatching { media.restorePictures(picturesPart) }.isSuccess
        val failed = (textsPart != null && !textsOk) || (picturesPart != null && !picturesOk)
        return Triple(if (textsOk) textsPlanned else null, if (picturesOk) picturesPlanned else null, failed)
    }

    private fun countPictureFiles(part: JSONObject): Int {
        var files = 0
        part.keys().forEach { name -> files += part.getJSONObject(name).getJSONObject("files").length() }
        return files
    }

    /**
     * Extract the file's own texts-choice keys from the backup prefs envelope.
     * This reads only texts keys (all-lines default + per-list cells) so remap never touches
     * unrelated local keys. Values are kept as raw Any? for normalized validation in the store.
     */
    private fun extractTextsKeysFromBackupPrefs(prefsObj: JSONObject?): Map<String, Any?> {
        val settingsObj = prefsObj?.optJSONObject("settings") ?: return emptyMap()
        val out = linkedMapOf<String, Any?>()
        for (k in settingsObj.keys()) {
            if (!org.evensteven.phone.data.isTextsChoiceKey(k)) continue
            val entry = settingsObj.optJSONObject(k) ?: continue
            val t = entry.optString("t")
            val v = entry.opt("v") ?: continue
            // texts choices are stored as strings; tolerate wrong type -> pass through for fail-closed normalization
            out[k] = when (t) {
                "s" -> v as? String ?: v.toString()
                else -> v
            }
        }
        return out
    }

    /** Every part [payload] carries, in popup order (issue #1518 restore popup). */
    private fun payloadParts(payload: JSONObject): List<BackupPart> = buildList {
        if (payload.has("prefs")) add(BackupPart.SETTINGS)
        if (payload.has("sip")) add(BackupPart.LINES)
        if (payload.optJSONObject("sip")?.has("credentials") == true) add(BackupPart.SECRETS)
        if (payload.has(SettingsBackupCodec.MESSAGES_FIELD)) add(BackupPart.TEXTS)
        if (payload.has(SettingsBackupCodec.PICTURES_FIELD)) add(BackupPart.PICTURES)
        if (payload.has("ring")) add(BackupPart.RING)
        if (payload.has("spamLists")) add(BackupPart.SPAM_LISTS)
        if (payload.has("simNames")) add(BackupPart.SIM_NAMES)
        if (payload.has(SettingsBackupCodec.NODE_STATE_FIELD)) add(BackupPart.TAILSCALE_SIGNIN)
        if (payload.has("favourites")) add(BackupPart.FAVOURITES)
        if (payload.has("callHistory")) add(BackupPart.CALL_HISTORY)
    }

    companion object {
        fun forApp(app: EvenStevenApp) = SettingsBackupManager(
            app.settingsRepository, app.sipAccountRepository, app.ringSettingsRepository, app.simRepository,
            app.embeddedTailscaleManager, app.spamLists, app.voipMessageRepository,
            ProviderMediaStore(File(app.filesDir, "provider_media")))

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
