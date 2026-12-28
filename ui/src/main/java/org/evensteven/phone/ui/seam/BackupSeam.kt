package org.evensteven.phone.ui.seam

import android.content.Context

/**
 * #20 slice 6 settings-family seam: settings backup/restore behind the backup
 * UI. Return types are adapted to pure primitives/mirrors (kotlin Result with
 * pure carriers; failure exceptions stay erased inside Result so the screen's
 * existing BackupException casts keep working app-side). restartServices wraps
 * SettingsBackupManager.restartServices app-side; sipAccountsPresent and
 * typedSpamListsPresent narrow the two instance reads. App-side impl reads
 * EvenStevenApp.instance inside the impl; :ui stays free of app couplings.
 */
interface BackupSeam {
    suspend fun createBackup(passphrase: CharArray?, selection: SeamBackupSelection = SeamBackupSelection()): ByteArray
    fun needsPassphrase(file: ByteArray): Boolean
    fun inspectRestore(file: ByteArray, passphrase: CharArray?): Result<SeamBackupInspection>
    suspend fun restore(file: ByteArray, passphrase: CharArray?, selection: SeamBackupSelection = SeamBackupSelection(favourites = true, callHistory = true)): Result<SeamRestoreSummary>
    fun restartServices(context: Context, restartTailscale: Boolean = true)
    fun sipAccountsPresent(): Boolean
    fun typedSpamListsPresent(): Boolean
}
