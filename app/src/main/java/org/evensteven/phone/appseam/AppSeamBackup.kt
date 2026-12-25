package org.evensteven.phone.appseam

import kotlinx.coroutines.CancellationException

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.backup.RestoreSummary
import org.evensteven.phone.data.backup.SettingsBackupManager
import org.evensteven.phone.data.backup.SpamRestoreResult
import org.evensteven.phone.spamlist.SpamListStore
import org.evensteven.phone.ui.seam.BackupSeam
import org.evensteven.phone.ui.seam.SeamBackupInspection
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

    override suspend fun createBackup(passphrase: CharArray?): ByteArray = manager.createBackup(passphrase)

    override fun needsPassphrase(file: ByteArray): Boolean = manager.needsPassphrase(file)

    override fun inspectRestore(file: ByteArray, passphrase: CharArray?): Result<SeamBackupInspection> =
        runCatching { SeamBackupInspection(manager.inspectRestore(file, passphrase).tailscaleNodeState) }

    override suspend fun restore(file: ByteArray, passphrase: CharArray?): Result<SeamRestoreSummary> =
        try {
            Result.success(mirrorRestoreSummary(manager.restore(file, passphrase)))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }

    override fun restartServices(context: Context, restartTailscale: Boolean) {
        SettingsBackupManager.restartServices(context, EvenStevenApp.instance, restartTailscale)
    }

    override fun sipAccountsPresent(): Boolean =
        EvenStevenApp.instance.sipAccountRepository.getAccounts().isNotEmpty()

    override fun typedSpamListsPresent(): Boolean =
        EvenStevenApp.instance.spamLists.lists.value.any { SpamListStore.isPrivate(it.offer.url) }
}
