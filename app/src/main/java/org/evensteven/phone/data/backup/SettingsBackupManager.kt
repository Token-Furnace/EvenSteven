package org.evensteven.phone.data.backup

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.RingSettingsRepository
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
    val lines: Int,
    val tailscaleSettings: Boolean,
    val tailscaleSignIn: Boolean,
    val preferences: Int,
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

/** What one file would restore, checked before anything is applied (clash warning, #783). */
data class RestoreInspection(
    val lines: Int,
    val tailscaleNodeState: Boolean,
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

/**
 * Settings backup and restore (issue #783). One file: all preferences, every SIP line and the
 * Built-in Tailscale settings and each line's ring settings; with a passphrase also every credential (line passwords,
 * Tailscale auth key, tokens) and — only when this install really signed in — the Tailscale
 * node state, so the restored phone comes back as the same Tailscale device with no new
 * sign-in. Without a passphrase the file is plain: no credentials and no node state.
 * With a passphrase the file also carries the texts and pictures (issue #987); without one they
 * are left out, because a plain file must not hold personal messages.
 * Credentials are re-encrypted under this install's Keystore key on restore.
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
     * texts and pictures are left out.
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
        if (withCredentials) {
            payload.put("simNames", sims.exportCustomNames())
            // ES-SMS23 restore-split B conservative: the subscription identity a restore may trust
            // is the line identity (carrier/subscriber-agnostic storage key), never the
            // subscription integer alone. Protected files only: the key can hold a SIM handle id,
            // so it must never leave in a plaintext backup (plain() refuses it).
            payload.put(SIM_LINES_FIELD, JSONObject(sims.inventory.value.bindings
                .mapNotNull { b ->
                    b.subscriptionId?.takeIf { it >= 0 && it != Int.MAX_VALUE }
                        ?.let { it.toString() to b.descriptor.id.storageKey }
                }.toMap()))
        }
        var nodeState: ByteArray? = null
        try {
            if (withCredentials) {
                nodeState = tailscale.readNodeStateForBackup()
                nodeState?.let {
                    payload.put(SettingsBackupCodec.NODE_STATE_FIELD, Base64.getEncoder().encodeToString(it))
                }
                // Issue #987: texts and pictures ride the passphrase-protected file only; a plain
                // backup leaves them out (the codec refuses them in plain files).
                val (rows, seqs) = messages.exportMessagesHistory()
                payload.put(SettingsBackupCodec.MESSAGES_FIELD, MessagesHistoryBackup.encode(rows, seqs))
                payload.put(SettingsBackupCodec.PICTURES_FIELD, media.exportPictures())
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
        val spamPart: JSONArray?,
        /** The file phone's subscription ids with the line identity (storage key) each had. */
        val simLines: JSONObject?,
        /** Decoded node state when the payload carries one; caller wipes it. */
        val nodeState: ByteArray?,
        /** Issue #987 texts part, null in older backups and in files without a passphrase. */
        val messagesPart: JSONObject?,
        /** Issue #987 pictures part, null in older backups and in files without a passphrase. */
        val picturesPart: JSONObject?,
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
            val simLines = payload.optJSONObject(SIM_LINES_FIELD)?.takeIf { part ->
                part.keys().asSequence().all { k ->
                    val v = part.opt(k)
                    k.toIntOrNull() != null && v is String && v.isNotEmpty()
                }
            }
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
            return ValidatedParts(prefs, sipPart, ringPart, simNames, spamPart, simLines, nodeState, messagesPart, picturesPart)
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
            // ES958 repair: the trusted subscription proof for every
            // per-line setting the file carries (screening choices and
            // per-list actions name SIMs by subscription integer, which
            // restorePrefs/restoreBackup write verbatim). Computed from
            // the file's simLines proof and this phone's inventory
            // before any write; a plain file carries no proof, so its
            // SIM rows all drop in the remap steps below.
            val withPrivateRestore = parts.sipPart.optJSONObject("credentials") != null
            val (trustedSameSubs, subRemapRestore) = trustedSubscriptionMap(
                simLinesOf(parts.simLines),
                sims.inventory.value.bindings.map { it.descriptor.id.storageKey to it.subscriptionId },
            )
            val hereSimHandles = sims.inventory.value.bindings
                .mapNotNull { it.descriptor.id.handleId?.takeIf(String::isNotBlank) }.toSet()
            // ES958 repair review: only rows the file actually carried
            // may be remapped. Local choices the file never mentioned
            // (kept handles, merged local-only lists) pass through
            // untouched, and a file without a part remaps nothing.
            val importedScreeningLines = (
                parts.prefs.optJSONObject("settings")
                    ?.optJSONObject(org.evensteven.phone.data.ScreeningConfigCodec.KEY_ACTIONS)
                    ?.opt("v") as? String
                )?.let { org.evensteven.phone.screening.ScreeningActions.decode(it).choices.keys }
                ?: emptySet()
            val importedRingKeys = parts.ringPart?.keys()?.asSequence()?.toSet() ?: emptySet()
            val applySettings = {
                RestoreTransaction.run(listOfNotNull(
                    RestoreTransaction.Step(sip::checkpoint) { sip.restoreSnapshot(parts.sipPart) },
                    RestoreTransaction.Step(settings::checkpoint) { restorePrefs(parts) },
                    parts.ringPart?.let { RestoreTransaction.Step(ring::checkpoint) {
                        ring.restoreBackup(it, keepSimEntries = parts.sipPart.optJSONObject("credentials") == null)
                    } },
                    parts.simNames?.let { RestoreTransaction.Step(sims::checkpoint) { sims.restoreCustomNames(it) } },
                    parts.spamPart?.let { RestoreTransaction.Step(spamLists::checkpoint) {
                        spamUrlsBefore = spamLists.lists.value.mapTo(HashSet()) { list -> list.offer.url }
                        spamLists.restoreBackup(it, withPrivate = parts.sipPart.optJSONObject("credentials") != null)
                    } },
                    // ES-SMS23 restore-split B: only once the spam-list part succeeded may the
                    // restored ids be read, and the Texts prefs follow their lists to the ids
                    // they have here before anything is summarized. The step runs even without a
                    // spam-list part: without one no list was restored, there is no id map to
                    // trust, and the Texts choices the restore left are preserved as they are.
                    RestoreTransaction.Step(settings::checkpoint) { alignTextsAfterSpamRestore(parts, spamUrlsBefore) },
                    // ES958 repair: screening choices and per-list actions
                    // follow the same trusted proof as the Texts keys.
                    // Both run even without a spam-list part (a plain
                    // file's screening rows still need the drop), and
                    // each is its own checkpointed step so a failed
                    // write undoes the whole restore.
                    RestoreTransaction.Step(settings::checkpoint) {
                        settings.remapScreeningAfterRestore(
                            trustedSameSubs, subRemapRestore, hereSimHandles, withPrivateRestore,
                            importedScreeningLines,
                        )
                    },
                    // No spam part in the file: no imported lists exist,
                    // so no list actions are rewritten at all (local
                    // subscriptions keep their choices byte-identical).
                    parts.spamPart?.let {
                        RestoreTransaction.Step(spamLists::checkpoint) {
                            spamLists.remapSimActionsAfterRestore(
                                trustedSameSubs, subRemapRestore, hereSimHandles, withPrivateRestore,
                                spamLists.restoredFromFileIds,
                                spamLists.restoredFileActionLines,
                            )
                        }
                    },
                    RestoreTransaction.Step(ring::checkpoint) {
                        ring.remapSimKeysAfterRestore(
                            trustedSameSubs, subRemapRestore, hereSimHandles, withPrivateRestore,
                            importedRingKeys,
                        )
                    },
                ))
            }
            val spamIdsBeforeRestore = spamLists.lists.value.map { it.id }.toSet()
            if (parts.nodeState == null) {
                applySettings()
            } else {
                try {
                    tailscale.replaceNodeState(parts.nodeState, applySettings)
                } catch (_: NodeStateWriteException) {
                    throw BackupException(BackupFailure.WRITE_FAILED)
                }
            }
            // ES958 repair review: a protected restore can remove lists
            // this phone had (they are not in the file). Their Texts
            // keys go with them, exactly as on the UI removal path;
            // on a rolled-back restore this point is never reached.
            spamIdsBeforeRestore.minus(spamLists.lists.value.map { it.id }.toSet())
                .forEach { settings.removeTextsChoicesForList(it) }
            val cred = parts.sipPart.optJSONObject("credentials")
            val s = settings.current
            val history = restoreHistory(parts)
            return RestoreSummary(
                lines = parts.sipPart.optJSONArray("sipAccounts")?.length() ?: 0,
                tailscaleSettings = s.embeddedTailscaleEnabled || s.embeddedTailscaleControlUrl.isNotBlank() ||
                    parts.prefs.optJSONObject("settings")?.has("embedded_ts_hostname") == true,
                tailscaleSignIn = cred?.optString("tailscaleAuthKey").orEmpty().isNotEmpty(),
                preferences = (parts.prefs.optJSONObject("settings")?.length() ?: 0) + (parts.prefs.optJSONObject("smsScreening")?.length() ?: 0),
                credentialsIncluded = cred != null,
                tailscaleNodeStateIncluded = parts.nodeState != null,
                spamLists = parts.spamPart?.let { spamRestoreResult(spamUrlsBefore, spamLists.lists.value, cred != null) },
                texts = history.first,
                pictures = history.second,
                historyFailed = history.third,
            )
        } finally {
            parts.nodeState?.fill(0)
        }
    }

    /**
     * ES-SMS23 restore-split B: the Texts prefs the file brought back name lists by the ids they
     * had on the phone that made the file. Only now, with the spam-list part restored, may the
     * restored ids be read ([SpamListStore.restoredIds]); the Texts keys follow their lists to the
     * ids they have here before anything is summarized, so display and delivery can never keep a
     * choice under an id no list carries. False when the write failed; the transaction undoes the
     * restore then.
     *
     * Conservative subscription identity: the file's subscription integers are trusted only where
     * the line identity (the carrier/subscriber-agnostic storage key both phones carry) proves the
     * same SIM line; a subscription the file cannot prove unmapped drops fail-closed.
     */
    private fun alignTextsAfterSpamRestore(parts: ValidatedParts, urlsBeforeRestore: Set<String>): Boolean {
        val restoredIds = spamLists.restoredIds
        val listsHere = spamLists.lists.value.associate { it.offer.url to it.id }
        if (parts.spamPart == null) {
            // No list was restored, so there is no id map to trust: the Texts choices stay as the
            // restore left them (preserve, never clear-then-adopt a MOVE with nothing to remap).
            return settings.alignTextsKeysAfterSpamRestore(emptyMap(), emptySet(), listsHere, null)
        }
        val hereLines = sims.inventory.value.bindings.map { it.descriptor.id.storageKey to it.subscriptionId }
        val (trustedSame, subRemap) = trustedSubscriptionMap(simLinesOf(parts.simLines), hereLines)
        // A file without credentials is not authenticated: its Texts choices may never activate
        // filtering silently, so only a protected restore follows them (through this remap path).
        val withPrivate = parts.sipPart.optJSONObject("credentials") != null
        val fileTexts = if (withPrivate) fileTextsOf(parts.prefs.optJSONObject("settings")) else emptyMap()
        // A list the plain file just brought in never activates Texts filtering under the local
        // all-line default: it stays safe OFF.
        val plainNew = if (withPrivate) emptySet() else listsHere.keys.filter { it !in urlsBeforeRestore }.toSet()
        return settings.alignTextsKeysAfterSpamRestore(
            restoredIds, trustedSame, listsHere, parts.spamPart, subRemap, fileTexts,
            replaceAll = withPrivate, plainNewUrls = plainNew)
    }

    /** The file's own Texts keys by raw stored value (typed entries {"t","v"} -> v). */
    private fun fileTextsOf(settings: JSONObject?): Map<String, Any?> {
        val out = mutableMapOf<String, Any?>()
        if (settings == null) return out
        for (k in settings.keys()) {
            if (!k.startsWith("sms_texts_")) continue
            out[k] = settings.optJSONObject(k)?.opt("v")
        }
        return out
    }

    /** The file phone's subscription ids with the line identity each had, or empty when absent. */
    private fun simLinesOf(simLines: JSONObject?): Map<Int, String> {
        val out = mutableMapOf<Int, String>()
        if (simLines == null) return out
        for (k in simLines.keys()) {
            val sub = k.toIntOrNull() ?: continue
            val line = simLines.optString(k).takeIf { it.isNotEmpty() } ?: continue
            out[sub] = line
        }
        return out
    }

    /**
     * Issue #987: writes the texts and pictures of the file back, after the settings transaction
     * succeeded. A failure here never undoes the settings (they are already applied); the summary
     * carries [RestoreSummary.historyFailed] so the UI can say the texts did not come back instead
     * of silently losing them again.
     */
    private fun restoreHistory(parts: ValidatedParts): Triple<Int?, Int?, Boolean> {
        if (parts.messagesPart == null && parts.picturesPart == null) return Triple(null, null, false)
        val textsPlanned = parts.messagesPart?.let { MessagesHistoryBackup.rows(it).size }
        val picturesPlanned = parts.picturesPart?.let(::countPictureFiles)
        // Each part is attempted on its own: a quarantined message store must not keep the
        // pictures from coming back too (#987 repair D5). Counts are reported only for the
        // parts that actually came back, so a failure never prints "restored" (D3).
        val textsOk = parts.messagesPart == null || runCatching {
            val mp = parts.messagesPart!!
            check(
                messages.restoreMessagesHistory(
                    MessagesHistoryBackup.rows(mp), MessagesHistoryBackup.seqs(mp), MessagesHistoryBackup.backupAnnounced(mp),
                )
            )
        }.isSuccess
        val picturesOk = parts.picturesPart == null || runCatching { media.restorePictures(parts.picturesPart) }.isSuccess
        val failed = (parts.messagesPart != null && !textsOk) || (parts.picturesPart != null && !picturesOk)
        return Triple(if (textsOk) textsPlanned else null, if (picturesOk) picturesPlanned else null, failed)
    }

    private fun countPictureFiles(part: JSONObject): Int {
        var files = 0
        part.keys().forEach { name -> files += part.getJSONObject(name).getJSONObject("files").length() }
        return files
    }

    /**
     * A file without credentials is not authenticated: when it brings another server address,
     * the secret stored for the old server is dropped instead of being sent to the new one.
     */
    private fun restorePrefs(parts: ValidatedParts): Boolean {
        val before = settings.current
        val withCredentials = parts.sipPart.optJSONObject("credentials") != null
        if (!settings.restorePrefs(parts.prefs, keepSimHandles = !withCredentials, listsInFile = (parts.spamPart?.length() ?: 0) > 0)) return false
        if (withCredentials) return true
        val after = settings.current
        if (after.embeddedTailscaleControlUrl != before.embeddedTailscaleControlUrl) sip.setTailscaleAuthKey("")
        if (after.pushNtfyServerUrl != before.pushNtfyServerUrl) sip.setNtfyAuthToken("")
        return true
    }

    companion object {
        fun forApp(app: EvenStevenApp) = SettingsBackupManager(
            app.settingsRepository, app.sipAccountRepository, app.ringSettingsRepository, app.simRepository,
            app.embeddedTailscaleManager, app.spamLists, app.voipMessageRepository,
            ProviderMediaStore(File(app.filesDir, "provider_media")))

        /** Payload field: the file phone's subscription ids with the line identity each had. */
        const val SIM_LINES_FIELD = "simLines"

        /**
         * Conservative subscription identity for the restore remap (ES-SMS23 restore-split B): the
         * file's subscription integers are never trusted alone. [fileSimLines] maps the file
         * phone's subscription id to the line identity (carrier/subscriber-agnostic storage key)
         * it had there, [bindings] the SIM lines here with theirs. Returns the file subscription
         * ids whose line identity proves the same SIM line under the same integer here, and the
         * moves of a file subscription to the subscription its SIM line has here when the integer
         * changed. A file subscription whose line identity is absent, ambiguous or unmatched is
         * left out of both: unmapped, it drops fail-closed.
         */
        internal fun trustedSubscriptionMap(
            fileSimLines: Map<Int, String>,
            hereLines: List<Pair<String, Int?>>,
        ): Pair<Set<Int>, Map<Int, Int>> {
            val hereByLine = mutableMapOf<String, Int>()
            val ambiguous = mutableSetOf<String>()
            for ((line, sub) in hereLines) {
                val s = sub ?: continue
                if (s < 0 || s == Int.MAX_VALUE) continue
                val previous = hereByLine.put(line, s)
                if (previous != null && previous != s) ambiguous += line
            }
            ambiguous.forEach { hereByLine.remove(it) }
            val trustedSame = mutableSetOf<Int>()
            val moves = mutableMapOf<Int, Int>()
            for ((fileSub, line) in fileSimLines) {
                val hereSub = hereByLine[line] ?: continue
                if (hereSub == fileSub) trustedSame += fileSub else moves[fileSub] = hereSub
            }
            return trustedSame to moves
        }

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
