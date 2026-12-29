package org.evensteven.phone.appseam

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.backup.BackupPart
import org.evensteven.phone.data.backup.BackupSelection
import org.evensteven.phone.data.backup.RestoreSummary
import org.evensteven.phone.data.backup.SettingsBackupManager
import org.evensteven.phone.data.backup.SpamRestoreResult
import org.evensteven.phone.spamlist.SpamListStore
import org.evensteven.phone.ui.seam.BackupSeam
import org.evensteven.phone.ui.seam.SeamBackupInspection
import org.evensteven.phone.ui.seam.SeamBackupPart
import org.evensteven.phone.ui.seam.SeamBackupSelection
import org.evensteven.phone.ui.seam.SeamRestoreSummary
import org.evensteven.phone.ui.seam.SeamSpamRestoreResult

/** Pure field-by-field mirror of the manager's restore summary onto the seam carrier. */
fun mirrorRestoreSummary(s: RestoreSummary): SeamRestoreSummary = SeamRestoreSummary(
    lines = s.lines,
    tailscaleSettings = s.tailscaleSettings,
    tailscaleSignIn = s.tailscaleSignIn,
    preferences = s.preferences,
    credentialsIncluded = s.credentialsIncluded,
    tailscaleNodeStateIncluded = s.tailscaleNodeStateIncluded,
    spamLists = s.spamLists?.let { mirrorSpamRestoreResult(it) },
    texts = s.texts,
    pictures = s.pictures,
    historyFailed = s.historyFailed,
    linePasswordsInFile = s.linePasswordsInFile,
)

/** Pure field-by-field mirror of the spam-list restore part. */
fun mirrorSpamRestoreResult(r: SpamRestoreResult): SeamSpamRestoreResult =
    SeamSpamRestoreResult(r.lists, r.blocking, r.addedWithoutBlocking)

/**
 * App-side impl of the backup seam (#20 slice 6): wraps
 * SettingsBackupManager.forApp(EvenStevenApp.instance) members and
 * restartServices with identical arguments; return types adapted to pure
 * carriers (failures stay erased inside kotlin.Result so the screen's existing
 * BackupException casts keep working app-side).
 */
object AppSeamBackup : BackupSeam {

    private val manager get() = SettingsBackupManager.forApp(EvenStevenApp.instance)

    override suspend fun createBackup(passphrase: CharArray?, selection: SeamBackupSelection): ByteArray =
        manager.createBackup(passphrase, selection.toBackupSelection())

    override fun needsPassphrase(file: ByteArray): Boolean = manager.needsPassphrase(file)

    override fun inspectRestore(file: ByteArray, passphrase: CharArray?): Result<SeamBackupInspection> =
        runCatching {
            val i = manager.inspectRestore(file, passphrase)
            SeamBackupInspection(i.tailscaleNodeState, i.linesInFile, i.parts.map { it.toSeam() })
        }

    override suspend fun restore(file: ByteArray, passphrase: CharArray?, selection: SeamBackupSelection): Result<SeamRestoreSummary> =
        runCatching { mirrorRestoreSummary(manager.restore(file, passphrase, selection.toBackupSelection())) }

    override fun restartServices(context: Context, restartTailscale: Boolean) {
        SettingsBackupManager.restartServices(context, EvenStevenApp.instance, restartTailscale)
    }

    override fun sipAccountsPresent(): Boolean =
        EvenStevenApp.instance.sipAccountRepository.getAccounts().isNotEmpty()

    override fun typedSpamListsPresent(): Boolean =
        EvenStevenApp.instance.spamLists.lists.value.any { SpamListStore.isPrivate(it.offer.url) }
}

/** Field-by-field mirror onto the manager's selection (issue #1518). */
fun SeamBackupSelection.toBackupSelection(): BackupSelection = BackupSelection(
    favourites = favourites,
    callHistory = callHistory,
    settings = settings,
    accounts = accounts,
    secrets = secrets,
    texts = texts,
    pictures = pictures,
    ring = ring,
    spamLists = spamLists,
    simNames = simNames,
    tailscaleSignIn = tailscaleSignIn,
)

/** Part mirror onto the seam carrier (issue #1518 restore popup). */
fun BackupPart.toSeam(): SeamBackupPart = SeamBackupPart.valueOf(name)
