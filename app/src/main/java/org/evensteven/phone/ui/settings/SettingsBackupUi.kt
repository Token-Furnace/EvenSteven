package org.evensteven.phone.ui.settings

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.R
import org.evensteven.phone.data.backup.BackupException
import org.evensteven.phone.data.backup.BackupFailure
import org.evensteven.phone.data.backup.SettingsBackupCodec
import org.evensteven.phone.ui.seam.BackupSeam
import org.evensteven.phone.ui.seam.SeamBackupPart
import org.evensteven.phone.ui.seam.SeamBackupSelection
import org.evensteven.phone.ui.seam.SeamRestoreSummary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Test tags for the backup and restore flows (issue #783). */
object BackupTags {
    const val BACKUP_ROW = "backup_row"
    const val RESTORE_ROW = "restore_row"
    const val PASSPHRASE = "backup_passphrase"
    const val PASSPHRASE_CONFIRM = "backup_passphrase_confirm"
    const val SAVE = "backup_save"
    const val SAVE_WITHOUT = "backup_save_without_passwords"
    const val RESTORE_PASSPHRASE = "restore_passphrase"
    const val RESTORE_GO = "restore_go"
    const val RESTORE_ANYWAY = "restore_anyway"
    const val DONE = "backup_done"
    const val CANCEL = "backup_cancel"
    const val RESULT = "backup_result"
    const val ERROR = "backup_error"
    const val OFFER_YES = "restore_offer_yes"
    const val OFFER_NO = "restore_offer_no"
    const val CONTENTS = "backup_contents"
    const val CONTENTS_NEXT = "backup_contents_next"
    const val CONTENTS_FAVOURITES = "backup_contents_favourites"
    const val CONTENTS_CALL_HISTORY = "backup_contents_call_history"
    const val CONTENTS_SETTINGS = "backup_contents_settings"
    const val CONTENTS_ACCOUNTS = "backup_contents_accounts"
    const val CONTENTS_SECRETS = "backup_contents_secrets"
    const val CONTENTS_TEXTS = "backup_contents_texts"
    const val CONTENTS_PICTURES = "backup_contents_pictures"
    const val CONTENTS_RING = "backup_contents_ring"
    const val CONTENTS_SPAM = "backup_contents_spam"
    const val CONTENTS_SIM_NAMES = "backup_contents_sim_names"
    const val CONTENTS_TAILSCALE = "backup_contents_tailscale"
    const val RESTORE_CONTENTS = "restore_contents"
    const val RESTORE_CONTENTS_GO = "restore_contents_go"
    const val RESTORE_CONTENTS_SETTINGS = "restore_contents_settings"
    const val RESTORE_CONTENTS_LINES = "restore_contents_lines"
    const val RESTORE_CONTENTS_SECRETS = "restore_contents_secrets"
    const val RESTORE_CONTENTS_TEXTS = "restore_contents_texts"
    const val RESTORE_CONTENTS_PICTURES = "restore_contents_pictures"
    const val RESTORE_CONTENTS_RING = "restore_contents_ring"
    const val RESTORE_CONTENTS_SPAM = "restore_contents_spam"
    const val RESTORE_CONTENTS_SIM_NAMES = "restore_contents_sim_names"
    const val RESTORE_CONTENTS_TAILSCALE = "restore_contents_tailscale"
    const val RESTORE_CONTENTS_FAVOURITES = "restore_contents_favourites"
    const val RESTORE_CONTENTS_CALL_HISTORY = "restore_contents_call_history"
}

enum class PassphraseStrength { TOO_SHORT, OK, STRONG }

internal fun shouldWarnMissingLinePasswords(lines: Int?, linePasswordsInFile: Boolean): Boolean =
    lines != null && lines > 0 && !linePasswordsInFile

internal fun tailscaleRestoreMessage(summary: SeamRestoreSummary): Int? = when {
    !summary.tailscaleSettings -> null
    summary.tailscaleNodeStateIncluded -> R.string.restore_done_tailscale_same_device
    summary.tailscaleSignIn -> R.string.restore_done_tailscale_signin
    else -> R.string.restore_done_tailscale_settings
}

/** Plain strength hint: length first, then character variety. Not a security gate beyond the 8-character minimum. */
fun passphraseStrength(p: CharSequence): PassphraseStrength {
    if (p.length < SettingsBackupCodec.MIN_PASSPHRASE_CHARS) return PassphraseStrength.TOO_SHORT
    val classes = listOf(
        p.any { it.isLowerCase() }, p.any { it.isUpperCase() },
        p.any { it.isDigit() }, p.any { !it.isLetterOrDigit() },
    ).count { it }
    return if (p.length >= 16 || (p.length >= 12 && classes >= 3)) PassphraseStrength.STRONG else PassphraseStrength.OK
}

private sealed interface Stage {
    data object Idle : Stage
    data object AskBackup : Stage
    /** Issue #1518: the popup asking WHAT goes in the backup, before the passphrase. */
    data object AskContents : Stage
    /** Reading, checking or applying a file. No buttons, so nothing can be cancelled halfway or run twice. */
    data object Working : Stage
    data class Saved(val selection: SeamBackupSelection, val protected: Boolean, val withPasswords: Boolean) : Stage
    class AskRestorePassphrase(val file: ByteArray, val wrong: Boolean) : Stage
    /** The file carries a Tailscale sign-in: warn about the identity clash before applying. */
    class ConfirmNodeState(val file: ByteArray) : Stage
    /** This phone already has lines: ask before they are replaced. */
    class ConfirmReplace(val file: ByteArray) : Stage
    /** Issue #1518: the popup listing what the file actually contains; pick what to restore. */
    class AskRestoreContents(val file: ByteArray, val pass: CharArray?, val parts: List<SeamBackupPart>) : Stage
    data class Restored(val summary: SeamRestoreSummary) : Stage
    data class Failed(val messageRes: Int) : Stage
    /** Backup save failure shown with the two-button wording dialog (#1522): cause captured. */
    class SaveFailed(val largeFile: Boolean, val errorText: String?, val writtenBytes: Int?) : Stage
}

/** What went wrong saving a backup (#1522): null fields mean "not known", not "zero". */
private data class SaveOutcome(val largeFile: Boolean, val errorText: String?, val writtenBytes: Int? = null)

/** Drives both flows. [Dialogs] must be composed once where the flows are used. */
class BackupRestoreController internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val launchSave: (String) -> Unit,
    private val launchOpen: () -> Unit,
    private val backup: BackupSeam,
) {
    private var stage by mutableStateOf<Stage>(Stage.Idle)
    private var pendingPassphrase: CharArray? = null
    /** Passphrase held between the clash warning and the confirmed restore; wiped on any exit. */
    private var pendingRestorePassphrase: CharArray? = null
    /** The inspected file's parts, held for the restore popup (issue #1518). */
    private var pendingRestoreParts: List<SeamBackupPart> = emptyList()
    private var saveRequested = false
    /** Issue #1518: what the user chose to go into the backup. */
    private var contents by mutableStateOf(SeamBackupSelection())
    /** The working copy while the popup is open; confirmed on Next. */
    private var contentsDraft by mutableStateOf<SeamBackupSelection?>(null)

    fun startBackup() { contentsDraft = SeamBackupSelection(); stage = Stage.AskContents }
    fun startRestore() { stage = Stage.Idle; launchOpen() }

    internal fun onSaveTarget(uri: Uri?) {
        val pass = pendingPassphrase
        val requested = saveRequested
        pendingPassphrase = null
        saveRequested = false
        if (uri == null) { stage = Stage.Idle; return }
        // Snapshot BEFORE any write begins (#1522): an older document the user chose to
        // overwrite must survive a failed save; only a file this backup created may be cleaned up.
        val overwriteTarget = documentHasContent(uri)
        // The screen was rebuilt while the file picker was open: the passphrase is gone.
        // Fail visibly instead of quietly writing a file without the passwords.
        if (!requested) {
            deleteFailedSave(uri, overwriteTarget)
            stage = Stage.SaveFailed(largeFile = false, errorText = null, writtenBytes = null)
            return
        }
        stage = Stage.Working
        workScope.launch {
            val outcome = withContext(Dispatchers.IO) { runSave(uri, pass, contents) }
            pass?.fill('\u0000')
            if (outcome == null) {
                stage = Stage.Saved(
                    selection = contents,
                    protected = pass != null && pass.isNotEmpty(),
                    withPasswords = pass != null && pass.isNotEmpty() && contents.accounts && contents.secrets,
                )
            } else {
                deleteFailedSave(uri, overwriteTarget)
                stage = Stage.SaveFailed(outcome.largeFile, outcome.errorText, outcome.writtenBytes)
            }
        }
    }

    /**
     * The save itself, on IO. Returns null on success, or the failure split the wording dialog needs:
     * [SaveOutcome.largeFile] Condition A (over the limit or out of memory while making the backup),
     * [SaveOutcome.errorText] the exact error class+message, null when none was captured.
     */
    private suspend fun runSave(uri: Uri, pass: CharArray?, selection: SeamBackupSelection): SaveOutcome? {
        val bytes: ByteArray
        try {
            bytes = backup.createBackup(pass, selection)
        } catch (e: IllegalStateException) {
            return SaveOutcome(largeFile = e.message == "backup too large", errorText = e.toString())
        } catch (e: OutOfMemoryError) {
            return SaveOutcome(largeFile = true, errorText = e.toString())
        } catch (e: Throwable) {
            return SaveOutcome(largeFile = false, errorText = e.toString())
        }
        // Finished backup over the limit even though it came back without throwing.
        if (bytes.size > SettingsBackupCodec.MAX_FILE_BYTES) {
            return SaveOutcome(largeFile = true, errorText = null)
        }
        var written = 0
        try {
            context.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                var off = 0
                while (off < bytes.size) {
                    val n = minOf(WRITE_CHUNK, bytes.size - off)
                    out.write(bytes, off, n)
                    written += n
                    off += n
                }
            }
        } catch (e: Throwable) {
            return SaveOutcome(largeFile = false, errorText = e.toString(), writtenBytes = written.takeIf { it > 0 })
        }
        return null
    }

    /** Best-effort cleanup of the empty or partial file a failed backup leaves behind. */
    private fun deleteFailedSave(uri: Uri, overwriteTarget: Boolean) {
        if (overwriteTarget) return // an older document the user chose to overwrite stays
        runCatching {
            // SAF documents delete through DocumentsContract; plain contentResolver.delete
            // returns 0 silently on document uris (observed leftover on the emulator run).
            try {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            } catch (_: Exception) {
                context.contentResolver.delete(uri, null, null)
            }
        }
    }

    /** True when the picked uri already holds a document with content: an overwrite target. */
    private fun documentHasContent(uri: Uri): Boolean {
        val bySize = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                cursor.moveToFirst() && cursor.getColumnIndex(OpenableColumns.SIZE).let { index ->
                    index >= 0 && cursor.getLong(index) > 0L
                }
            }
        }.getOrNull()
        if (bySize == true) return true
        val byRead = runCatching { context.contentResolver.openInputStream(uri)?.use { it.read() >= 0 } }.getOrNull()
        return byRead == true
    }

    internal fun onOpenSource(uri: Uri?) {
        if (uri == null) return
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)!!.use { it.readBounded(MAX_READ) }
                }.getOrNull()
            }
            if (bytes == null) { stage = Stage.Failed(R.string.restore_damaged); return@launch }
            val needs = runCatching { backup.needsPassphrase(bytes) }
            val failure = (needs.exceptionOrNull() as? BackupException)?.failure
            when {
                failure != null -> stage = Stage.Failed(failureMessage(failure))
                needs.getOrNull() == true -> stage = Stage.AskRestorePassphrase(bytes, wrong = false)
                else -> doRestore(bytes, null)
            }
        }
    }

    /**
     * Step 1: check the file (and passphrase) without applying anything. A file carrying a
     * Tailscale sign-in stops at the clash warning; any other asks when lines would be replaced.
     */
    private fun doRestore(file: ByteArray, pass: CharArray?) {
        stage = Stage.Working
        workScope.launch {
            val inspection = withContext(Dispatchers.IO) {
                backup.inspectRestore(file, pass)
            }
            val failure = (inspection.exceptionOrNull() as? BackupException)?.failure
            when {
                failure == BackupFailure.WRONG_PASSPHRASE -> {
                    pass?.fill('\u0000')
                    stage = Stage.AskRestorePassphrase(file, wrong = true)
                }
                failure != null -> {
                    pass?.fill('\u0000')
                    stage = Stage.Failed(failureMessage(failure))
                }
                inspection.isFailure -> {
                    pass?.fill('\u0000')
                    stage = Stage.Failed(R.string.restore_damaged)
                }
                inspection.getOrThrow().tailscaleNodeState -> {
                    pendingRestorePassphrase = pass
                    pendingRestoreParts = inspection.getOrThrow().partsInFile
                    stage = Stage.ConfirmNodeState(file)
                }
                backup.sipAccountsPresent() && inspection.getOrThrow().linesInFile -> {
                    pendingRestorePassphrase = pass
                    pendingRestoreParts = inspection.getOrThrow().partsInFile
                    stage = Stage.ConfirmReplace(file)
                }
                else -> showRestoreContents(file, pass, inspection.getOrThrow().partsInFile)
            }
        }
    }

    /** Step 2: apply the inspected file, picking only [selection] parts (issue #1518). */
    private fun applyRestore(file: ByteArray, pass: CharArray?, selection: SeamBackupSelection = SeamBackupSelection()) {
        stage = Stage.Working
        workScope.launch {
            val result = withContext(Dispatchers.IO) {
                backup.restore(file, pass, selection)
            }
            pass?.fill('\u0000')
            val failure = (result.exceptionOrNull() as? BackupException)?.failure
            stage = when {
                result.isSuccess -> {
                    val summary = result.getOrThrow()
                    backup.restartServices(
                        context,
                        restartTailscale = !summary.tailscaleNodeStateIncluded,
                    )
                    Stage.Restored(summary)
                }
                failure == BackupFailure.WRONG_PASSPHRASE -> Stage.AskRestorePassphrase(file, wrong = true)
                else -> Stage.Failed(failureMessage(failure ?: BackupFailure.DAMAGED))
            }
        }
    }

    private fun failureMessage(f: BackupFailure): Int = when (f) {
        BackupFailure.NOT_A_BACKUP -> R.string.restore_not_backup
        BackupFailure.NEWER_VERSION -> R.string.restore_newer
        BackupFailure.WRONG_PASSPHRASE, BackupFailure.PASSPHRASE_REQUIRED -> R.string.restore_wrong_passphrase
        BackupFailure.DAMAGED -> R.string.restore_damaged
        BackupFailure.WRITE_FAILED -> R.string.restore_write_failed
    }

    @Composable
    fun Dialogs() {
        when (val s = stage) {
            Stage.Idle -> Unit
            Stage.Working -> WorkingDialog()
            Stage.AskContents -> BackupContentsDialog(
                selection = contentsDraft ?: SeamBackupSelection(),
                onCancel = { stage = Stage.Idle; contentsDraft = null },
                onNext = { draft ->
                    contents = draft
                    contentsDraft = null
                    stage = Stage.AskBackup
                },
            )
            Stage.AskBackup -> BackupPassphraseDialog(
                selection = contents,
                hasTypedSpamLists = backup.typedSpamListsPresent(),
                onCancel = { stage = Stage.Idle },
                onSave = { pass ->
                    pendingPassphrase = pass
                    saveRequested = true; launchSave(suggestedName())
                },
                onSaveWithoutPasswords = {
                    pendingPassphrase = null
                    saveRequested = true; launchSave(suggestedName())
                },
            )
            is Stage.Saved -> MessageDialog(
                title = stringResource(R.string.backup_saved_title),
                lines = buildList {
                    if (s.selection.settings) {
                        add(stringResource(if (s.withPasswords) R.string.backup_saved_with_passwords else R.string.backup_saved_without_passwords))
                    }
                    if (!s.protected && s.selection.tailscaleSignIn) add(stringResource(R.string.backup_plain_no_tailscale))
                    if (!s.protected && s.selection.texts && s.selection.pictures) add(stringResource(R.string.backup_plain_no_messages))
                    if (!s.protected && s.selection.spamLists && backup.typedSpamListsPresent()) add(stringResource(R.string.backup_plain_no_typed_lists))
                },
                onDone = { stage = Stage.Idle },
            )
            is Stage.AskRestorePassphrase -> RestorePassphraseDialog(
                wrong = s.wrong,
                onCancel = { stage = Stage.Idle },
                onRestore = { pass -> doRestore(s.file, pass) },
            )
            is Stage.ConfirmNodeState -> RestoreConfirmDialog(
                title = stringResource(R.string.restore_clash_title),
                body = stringResource(R.string.restore_clash_body),
                onCancel = ::cancelConfirm,
                onConfirm = { confirmRestore(s.file) },
            )
            is Stage.ConfirmReplace -> RestoreConfirmDialog(
                title = stringResource(R.string.restore_dialog_title),
                body = stringResource(R.string.restore_replace_body),
                onCancel = ::cancelConfirm,
                onConfirm = { confirmRestore(s.file) },
            )
            is Stage.AskRestoreContents -> RestoreContentsDialog(
                parts = s.parts,
                onCancel = { cancelRestoreContents(s) },
                onRestore = { draft -> applyRestore(s.file, s.pass, draft) },
            )
            is Stage.Restored -> MessageDialog(
                title = stringResource(R.string.restore_done_title),
                lines = restoredLines(s.summary),
                onDone = { stage = Stage.Idle },
            )
            is Stage.Failed -> MessageDialog(
                title = stringResource(R.string.backup_problem_title),
                lines = listOf(stringResource(s.messageRes)),
                onDone = { stage = Stage.Idle },
                tag = BackupTags.ERROR,
            )
            is Stage.SaveFailed -> SaveFailureDialog(
                largeFile = s.largeFile,
                errorText = s.errorText,
                writtenBytes = s.writtenBytes,
                onClose = { stage = Stage.Idle },
            )
        }
    }

    private fun cancelConfirm() {
        pendingRestorePassphrase?.fill('\u0000')
        pendingRestorePassphrase = null
        pendingRestoreParts = emptyList()
        stage = Stage.Idle
    }

    private fun confirmRestore(file: ByteArray) {
        val pass = pendingRestorePassphrase
        pendingRestorePassphrase = null
        showRestoreContents(file, pass, pendingRestoreParts)
    }

    /** Issue #1518: the popup listing what the file actually contains; pick what to restore. */
    private fun showRestoreContents(file: ByteArray, pass: CharArray?, parts: List<SeamBackupPart>) {
        pendingRestoreParts = parts
        stage = Stage.AskRestoreContents(file, pass, parts)
    }

    private fun cancelRestoreContents(s: Stage.AskRestoreContents) {
        s.pass?.fill('\u0000')
        pendingRestoreParts = emptyList()
        stage = Stage.Idle
    }

    @Composable
    private fun restoredLines(s: SeamRestoreSummary): List<String> = buildList {
        s.lines?.let { add(stringResource(R.string.restore_done_lines, it)) }
        tailscaleRestoreMessage(s)?.let { add(stringResource(it)) }
        s.preferences?.let { add(stringResource(R.string.restore_done_prefs, it)) }
        s.spamLists?.let {
            add(stringResource(R.string.restore_done_spam_lists, it.lists, it.blocking))
            if (it.addedWithoutBlocking) add(stringResource(R.string.restore_done_spam_unblocked))
        }
        s.textsShown?.let { add(stringResource(R.string.restore_done_texts, it)) }
        s.picturesShown?.let { add(stringResource(R.string.restore_done_pictures, it)) }
        if (s.historyFailed) add(stringResource(R.string.restore_history_failed))
        if (shouldWarnMissingLinePasswords(s.lines, s.linePasswordsInFile)) add(stringResource(R.string.restore_done_no_passwords))
    }

    private fun suggestedName(): String =
        "EvenSteven-backup-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".evensteven-backup"

    companion object {
        private const val MAX_READ = 32 * 1024 * 1024
        private const val WRITE_CHUNK = 8192

        /** Outlives the settings sheet: a started restore always finishes and restarts the services. */
        private val workScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}

@Composable
fun rememberBackupRestoreController(backupSeam: BackupSeam): BackupRestoreController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var holder by remember { mutableStateOf<BackupRestoreController?>(null) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { holder?.onSaveTarget(it) }
    val opener = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { holder?.onOpenSource(it) }
    return remember(backupSeam) {
        BackupRestoreController(context, scope, { saver.launch(it) }, { opener.launch(arrayOf("*/*")) }, backupSeam).also { holder = it }
    }
}

/** The "Back up and restore" block of the settings sheet. */
@Composable
fun SettingsBackupSection(backupSeam: BackupSeam) {
    val controller = rememberBackupRestoreController(backupSeam)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingsSectionHeader(title = stringResource(R.string.backup_section_title))
        BackupActionRow(R.string.backup_action_title, R.string.backup_action_subtitle, BackupTags.BACKUP_ROW) { controller.startBackup() }
        BackupActionRow(R.string.restore_action_title, R.string.restore_action_subtitle, BackupTags.RESTORE_ROW) { controller.startRestore() }
    }
    controller.Dialogs()
}

@Composable
private fun BackupActionRow(title: Int, subtitle: Int, tag: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag(tag)) {
        Column(Modifier.fillMaxWidth()) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(subtitle), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** First launch of a fresh install: offer to restore. Dismissal is remembered. */
@Composable
fun RestoreOfferDialog(controller: BackupRestoreController, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.restore_offer_title)) },
        text = { Text(stringResource(R.string.restore_offer_body)) },
        confirmButton = {
            TextButton(onClick = { onDismiss(); controller.startRestore() }, modifier = Modifier.testTag(BackupTags.OFFER_YES)) {
                Text(stringResource(R.string.restore_offer_yes))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(BackupTags.OFFER_NO)) { Text(stringResource(R.string.restore_offer_no)) }
        },
    )
}

/** True once the user has answered the first-launch offer or any line exists. */
object RestoreOffer {
    private const val PREFS = "evensteven_restore_offer"
    fun shouldOffer(context: Context, hasLines: Boolean): Boolean =
        !hasLines && !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("answered", false)

    fun markAnswered(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("answered", true).apply()
    }
}

@Composable
private fun BackupPassphraseDialog(
    selection: SeamBackupSelection,
    onCancel: () -> Unit,
    onSave: (CharArray) -> Unit,
    onSaveWithoutPasswords: () -> Unit,
    hasTypedSpamLists: Boolean = false,
) {
    var pass by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val strength = passphraseStrength(pass)
    val matches = pass == again
    val canSave = strength != PassphraseStrength.TOO_SHORT && matches
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.backup_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.backup_dialog_explain), style = MaterialTheme.typography.bodyMedium)
                if (selection.tailscaleSignIn) Text(stringResource(R.string.backup_tailscale_note), style = MaterialTheme.typography.bodyMedium)
                if (selection.texts && selection.pictures) Text(stringResource(R.string.backup_passphrase_messages_note), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it }, singleLine = true,
                    label = { Text(stringResource(R.string.backup_passphrase_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth().testTag(BackupTags.PASSPHRASE),
                )
                if (pass.isNotEmpty()) {
                    Text(
                        stringResource(
                            when (strength) {
                                PassphraseStrength.TOO_SHORT -> R.string.backup_strength_short
                                PassphraseStrength.OK -> R.string.backup_strength_ok
                                PassphraseStrength.STRONG -> R.string.backup_strength_strong
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedTextField(
                    value = again, onValueChange = { again = it }, singleLine = true,
                    label = { Text(stringResource(R.string.backup_passphrase_confirm_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth().testTag(BackupTags.PASSPHRASE_CONFIRM),
                )
                if (again.isNotEmpty() && !matches) {
                    Text(stringResource(R.string.backup_mismatch), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = onSaveWithoutPasswords, modifier = Modifier.testTag(BackupTags.SAVE_WITHOUT)) {
                    Text(stringResource(R.string.backup_without_passwords))
                }
                Text(stringResource(R.string.backup_plain_no_tailscale), style = MaterialTheme.typography.bodySmall)
                if (hasTypedSpamLists) {
                    Text(stringResource(R.string.backup_plain_no_typed_lists), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(pass.toCharArray()) }, enabled = canSave, modifier = Modifier.testTag(BackupTags.SAVE)) {
                Text(stringResource(R.string.backup_save))
            }
        },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.testTag(BackupTags.CANCEL)) { Text(stringResource(R.string.backup_cancel)) } },
    )
}

@Composable
private fun RestorePassphraseDialog(wrong: Boolean, onCancel: () -> Unit, onRestore: (CharArray) -> Unit) {
    var pass by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.restore_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.restore_passphrase_explain), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = pass, onValueChange = { pass = it }, singleLine = true,
                    label = { Text(stringResource(R.string.backup_passphrase_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth().testTag(BackupTags.RESTORE_PASSPHRASE),
                )
                if (wrong) {
                    Text(
                        stringResource(R.string.restore_wrong_passphrase), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag(BackupTags.ERROR),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onRestore(pass.toCharArray()) }, enabled = pass.isNotEmpty(), modifier = Modifier.testTag(BackupTags.RESTORE_GO)) {
                Text(stringResource(R.string.restore_button))
            }
        },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.testTag(BackupTags.CANCEL)) { Text(stringResource(R.string.backup_cancel)) } },
    )
}

@Composable
private fun RestoreContentsDialog(
    parts: List<SeamBackupPart>,
    onCancel: () -> Unit,
    onRestore: (SeamBackupSelection) -> Unit,
) {
    var draft by remember { mutableStateOf(SeamBackupSelection()) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.restore_contents_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag(BackupTags.RESTORE_CONTENTS)) {
                Text(stringResource(R.string.restore_contents_explain), style = MaterialTheme.typography.bodyMedium)
                parts.forEach { part ->
                    // Line passwords ride the lines part: the secrets row is disabled while lines
                    // are off, mirroring the backup popup (issue #1518 repair).
                    val secretsLocked = part == SeamBackupPart.SECRETS && !draft.accounts
                    val unsupported = part == SeamBackupPart.FAVOURITES || part == SeamBackupPart.CALL_HISTORY
                    restoreRow(part, part.partChecked(draft), enabled = !secretsLocked && !unsupported) { draft = draft.togglePart(part) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onRestore(draft) }, modifier = Modifier.testTag(BackupTags.RESTORE_CONTENTS_GO)) {
                Text(stringResource(R.string.restore_button))
            }
        },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.testTag(BackupTags.CANCEL)) { Text(stringResource(R.string.backup_cancel)) } },
    )
}

/** One checkbox row per part the file actually carries; starts checked (propose all on). */
@Composable
private fun restoreRow(part: SeamBackupPart, checked: Boolean, enabled: Boolean = true, toggle: () -> Unit) {
    Row(
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(enabled) { toggle() }.testTag(part.testTag()),
    ) {
        Checkbox(checked = checked, onCheckedChange = if (enabled) { { toggle() } } else null, enabled = enabled)
        Text(stringResource(part.backupContentStringRes()), style = MaterialTheme.typography.bodyMedium)
    }
}

private fun SeamBackupPart.testTag(): String = when (this) {
    SeamBackupPart.SETTINGS -> BackupTags.RESTORE_CONTENTS_SETTINGS
    SeamBackupPart.LINES -> BackupTags.RESTORE_CONTENTS_LINES
    SeamBackupPart.SECRETS -> BackupTags.RESTORE_CONTENTS_SECRETS
    SeamBackupPart.TEXTS -> BackupTags.RESTORE_CONTENTS_TEXTS
    SeamBackupPart.PICTURES -> BackupTags.RESTORE_CONTENTS_PICTURES
    SeamBackupPart.RING -> BackupTags.RESTORE_CONTENTS_RING
    SeamBackupPart.SPAM_LISTS -> BackupTags.RESTORE_CONTENTS_SPAM
    SeamBackupPart.SIM_NAMES -> BackupTags.RESTORE_CONTENTS_SIM_NAMES
    SeamBackupPart.TAILSCALE_SIGNIN -> BackupTags.RESTORE_CONTENTS_TAILSCALE
    SeamBackupPart.FAVOURITES -> BackupTags.RESTORE_CONTENTS_FAVOURITES
    SeamBackupPart.CALL_HISTORY -> BackupTags.RESTORE_CONTENTS_CALL_HISTORY
}

private fun SeamBackupPart.backupContentStringRes(): Int = when (this) {
    SeamBackupPart.SETTINGS -> R.string.backup_contents_settings
    SeamBackupPart.LINES -> R.string.backup_contents_accounts
    SeamBackupPart.SECRETS -> R.string.backup_contents_secrets
    SeamBackupPart.TEXTS -> R.string.backup_contents_texts
    SeamBackupPart.PICTURES -> R.string.backup_contents_pictures
    SeamBackupPart.RING -> R.string.backup_contents_ring
    SeamBackupPart.SPAM_LISTS -> R.string.backup_contents_spam
    SeamBackupPart.SIM_NAMES -> R.string.backup_contents_sim_names
    SeamBackupPart.TAILSCALE_SIGNIN -> R.string.backup_contents_tailscale
    SeamBackupPart.FAVOURITES -> R.string.backup_contents_favourites
    SeamBackupPart.CALL_HISTORY -> R.string.backup_contents_call_history
}

private fun SeamBackupPart.partChecked(draft: SeamBackupSelection): Boolean = when (this) {
    SeamBackupPart.SETTINGS -> draft.settings
    SeamBackupPart.LINES -> draft.accounts
    SeamBackupPart.SECRETS -> draft.secrets
    SeamBackupPart.TEXTS -> draft.texts
    SeamBackupPart.PICTURES -> draft.pictures
    SeamBackupPart.RING -> draft.ring
    SeamBackupPart.SPAM_LISTS -> draft.spamLists
    SeamBackupPart.SIM_NAMES -> draft.simNames
    SeamBackupPart.TAILSCALE_SIGNIN -> draft.tailscaleSignIn
    SeamBackupPart.FAVOURITES -> draft.favourites
    SeamBackupPart.CALL_HISTORY -> draft.callHistory
}

private fun SeamBackupSelection.togglePart(part: SeamBackupPart): SeamBackupSelection = when (part) {
    SeamBackupPart.SETTINGS -> copy(settings = !settings)
    SeamBackupPart.LINES -> copy(accounts = !accounts)
    SeamBackupPart.SECRETS -> copy(secrets = !secrets)
    SeamBackupPart.TEXTS -> copy(texts = !texts)
    SeamBackupPart.PICTURES -> copy(pictures = !pictures)
    SeamBackupPart.RING -> copy(ring = !ring)
    SeamBackupPart.SPAM_LISTS -> copy(spamLists = !spamLists)
    SeamBackupPart.SIM_NAMES -> copy(simNames = !simNames)
    SeamBackupPart.TAILSCALE_SIGNIN -> copy(tailscaleSignIn = !tailscaleSignIn)
    SeamBackupPart.FAVOURITES -> copy(favourites = !favourites)
    SeamBackupPart.CALL_HISTORY -> copy(callHistory = !callHistory)
}

@Composable
private fun BackupContentsDialog(
    selection: SeamBackupSelection,
    onCancel: () -> Unit,
    onNext: (SeamBackupSelection) -> Unit,
) {
    var draft by remember { mutableStateOf(selection) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.backup_contents_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag(BackupTags.CONTENTS)) {
                Text(stringResource(R.string.backup_contents_explain), style = MaterialTheme.typography.bodyMedium)
                contentsRows(draft) { draft = it }
                Text(stringResource(R.string.backup_contents_left_out), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            TextButton(onClick = { onNext(draft) }, modifier = Modifier.testTag(BackupTags.CONTENTS_NEXT)) {
                Text(stringResource(R.string.backup_contents_next))
            }
        },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.testTag(BackupTags.CANCEL)) { Text(stringResource(R.string.backup_cancel)) } },
    )
}

/** One checkbox row per backup part; favourites and call history are left out today (issue #1520). */
@Composable
private fun contentsRows(draft: SeamBackupSelection, toggle: (SeamBackupSelection) -> Unit) {
    Column {
        row(draft.favourites, false, R.string.backup_contents_favourites, BackupTags.CONTENTS_FAVOURITES)
        row(draft.callHistory, false, R.string.backup_contents_call_history, BackupTags.CONTENTS_CALL_HISTORY)
        row(draft.settings, true, R.string.backup_contents_settings, BackupTags.CONTENTS_SETTINGS) { toggle(draft.copy(settings = !draft.settings)) }
        row(draft.accounts, true, R.string.backup_contents_accounts, BackupTags.CONTENTS_ACCOUNTS) { toggle(draft.copy(accounts = !draft.accounts)) }
        row(draft.secrets, draft.accounts, R.string.backup_contents_secrets, BackupTags.CONTENTS_SECRETS) { toggle(draft.copy(secrets = !draft.secrets)) }
        row(draft.texts, true, R.string.backup_contents_texts, BackupTags.CONTENTS_TEXTS) { toggle(draft.copy(texts = !draft.texts)) }
        row(draft.pictures, true, R.string.backup_contents_pictures, BackupTags.CONTENTS_PICTURES) { toggle(draft.copy(pictures = !draft.pictures)) }
        row(draft.ring, true, R.string.backup_contents_ring, BackupTags.CONTENTS_RING) { toggle(draft.copy(ring = !draft.ring)) }
        row(draft.spamLists, true, R.string.backup_contents_spam, BackupTags.CONTENTS_SPAM) { toggle(draft.copy(spamLists = !draft.spamLists)) }
        row(draft.simNames, true, R.string.backup_contents_sim_names, BackupTags.CONTENTS_SIM_NAMES) { toggle(draft.copy(simNames = !draft.simNames)) }
        row(draft.tailscaleSignIn, true, R.string.backup_contents_tailscale, BackupTags.CONTENTS_TAILSCALE) { toggle(draft.copy(tailscaleSignIn = !draft.tailscaleSignIn)) }
    }
}

@Composable
private fun row(checked: Boolean, enabled: Boolean, label: Int, tag: String, onClick: () -> Unit = {}) {
    Row(
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable(enabled) { onClick() }.testTag(tag),
    ) {
        Checkbox(checked = checked, onCheckedChange = if (enabled) { { onClick() } } else null, enabled = enabled)
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun WorkingDialog() {
    AlertDialog(
        onDismissRequest = {},
        text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
        confirmButton = {},
    )
}

/** Shown before anything is applied: lines get replaced, or two phones would share one Tailscale identity. */
@Composable
private fun RestoreConfirmDialog(title: String, body: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag(BackupTags.RESTORE_ANYWAY)) { Text(stringResource(R.string.restore_button)) }
        },
        dismissButton = { TextButton(onClick = onCancel, modifier = Modifier.testTag(BackupTags.CANCEL)) { Text(stringResource(R.string.backup_cancel)) } },
    )
}

@Composable
private fun MessageDialog(title: String, lines: List<String>, onDone: () -> Unit, tag: String = BackupTags.RESULT) {
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(title) },
        text = { Column(Modifier.testTag(tag), verticalArrangement = Arrangement.spacedBy(4.dp)) { lines.forEach { Text(it) } } },
        confirmButton = { TextButton(onClick = onDone, modifier = Modifier.testTag(BackupTags.DONE)) { Text(stringResource(R.string.backup_done)) } },
    )
}

/** #1522 wording dialog for a failed backup save: the message, toggleable More info, Close. */
@Composable
private fun SaveFailureDialog(largeFile: Boolean, errorText: String?, writtenBytes: Int?, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(if (largeFile) R.string.backup_save_not_saved_large else R.string.backup_save_not_saved)) },
        text = { SaveFailureMoreInfo(largeFile, errorText, writtenBytes) },
        confirmButton = {
            TextButton(onClick = onClose, modifier = Modifier.testTag("settings_backup_save_close_button")) { Text(stringResource(R.string.close)) }
        },
    )
}

/** More info button in place, replaced on tap by the captured lines (#1522). */
@Composable
private fun SaveFailureMoreInfo(largeFile: Boolean, errorText: String?, writtenBytes: Int?) {
    var shown by remember { mutableStateOf(false) }
    if (!shown) {
        TextButton(onClick = { shown = true }, modifier = Modifier.testTag("settings_backup_save_more_info_button")) { Text(stringResource(R.string.call_failure_more_info)) }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        buildList {
            if (largeFile) {
                add(stringResource(R.string.backup_save_limit, SettingsBackupCodec.MAX_FILE_BYTES / (1024 * 1024)))
                writtenBytes?.let { add(stringResource(R.string.recordings_size, it)) }
            }
            add(errorText ?: stringResource(R.string.backup_save_no_reason))
        }.forEach { Text(it) }
    }
}

/** Reads at most [max] bytes (InputStream.readNBytes needs API 33; minSdk is 26). Null when the file is larger. */
private fun java.io.InputStream.readBounded(max: Int): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (out.size() < max) {
        val n = read(buf, 0, minOf(buf.size, max - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    if (read(buf, 0, 1) > 0) return null
    return out.toByteArray()
}

