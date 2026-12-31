package org.evensteven.phone.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.R
import org.evensteven.phone.report.CrashCapture
import org.evensteven.phone.report.CrashReportingOptIn
import org.evensteven.phone.report.LastFailure
import org.evensteven.phone.report.ReportAttempt
import org.evensteven.phone.report.ReportDelivery
import org.evensteven.phone.report.ReportDraft
import org.evensteven.phone.report.ReportDraftStore
import org.evensteven.phone.report.ReportEmail
import org.evensteven.phone.report.ReportInput
import org.evensteven.phone.report.ReportIntake
import org.evensteven.phone.report.ReportOutcome
import org.evensteven.phone.report.ReportSending
import org.evensteven.phone.report.MessageStateReport
import org.evensteven.phone.report.ReportText
import org.evensteven.phone.ui.reportEnvironment
import org.evensteven.phone.report.StoppedCall

/** Long enough to describe a problem, short enough for a mail or an issue. */
private const val MAX_FIELD_LENGTH = 1_000

/** Never keeps half an emoji: half a character cannot be sent as it is shown. */
private fun limited(typed: String) =
    typed.take(MAX_FIELD_LENGTH).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }

/**
 * Issue #828: write a report, review its exact text, then send it to us or hand
 * it to an app of the user's choice. Sending is only possible from the review step.
 */
@Composable
fun ReportProblemDialog(
    startWithReview: Boolean = false,
    stoppedCallsProvider: () -> List<StoppedCall> = { emptyList() },
    heldTextDetails: String? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember { ReportDraftStore.of(context) }
    var crash by remember { mutableStateOf(LastFailure.read(CrashCapture.crashDir(context))) }
    var optedIn by remember { mutableStateOf(CrashReportingOptIn.isEnabled(context)) }
    var drafts by remember { mutableStateOf(store.list()) }

    var draftId by rememberSaveable { mutableStateOf("") }
    var description by rememberSaveable { mutableStateOf("") }
    var steps by rememberSaveable { mutableStateOf("") }
    var expected by rememberSaveable { mutableStateOf("") }
    var includeCrash by rememberSaveable { mutableStateOf(true) }
    var reviewing by rememberSaveable { mutableStateOf(startWithReview) }
    // The last report sent, in case Android ends the app's process before the answer is seen.
    var sentText by rememberSaveable { mutableStateOf("") }
    var sentEmail by rememberSaveable { mutableStateOf<String?>(null) }
    // #851 Telemetry 2: stopped calls ride along; read off the main thread.
    var stoppedCalls by remember { mutableStateOf(emptyList<StoppedCall>()) }
    LaunchedEffect(Unit) {
        stoppedCalls = withContext(Dispatchers.IO) {
            runCatching { stoppedCallsProvider() }
                .getOrDefault(emptyList())
        }
    }

    // #1509: message loading state, taken afresh for each review. The store
    // counts come second: a store that does not answer must not hide the rest.
    var messageState by remember { mutableStateOf<String?>(null) }
    var storeCounts by remember { mutableStateOf("Store: not answered") }
    LaunchedEffect(reviewing) {
        if (!reviewing) return@LaunchedEffect
        messageState = withContext(Dispatchers.IO) { MessageStateReport.state(context) }
        storeCounts = withContext(Dispatchers.IO) { MessageStateReport.storeCounts(context) }
    }

    fun fill(draft: ReportDraft?) {
        draftId = draft?.id.orEmpty()
        description = draft?.description.orEmpty()
        steps = draft?.steps.orEmpty()
        expected = draft?.expected.orEmpty()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            // Own scroll position per step: the review must open at its privacy
            // warnings, not as far down as the button that was tapped.
            val scroll = key(reviewing) { rememberScrollState() }
            Column(
                modifier = Modifier.verticalScroll(scroll).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.report_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { heading() },
                )
                if (reviewing) {
                    BackHandler { reviewing = false }
                    ReviewStep(
                        report = ReportText.build(
                            ReportInput(description, steps, expected),
                            reportEnvironment(),
                            crash.takeIf { includeCrash },
                            stoppedCalls,
                            messageState?.let { "$it\n$storeCounts" },
                            heldTextDetails,
                        ),
                        // After a lost process nobody knows how the attempt ended.
                        restored = ReportAttempt(
                            sentText,
                            ReportOutcome.Unknown(ReportOutcome.Reason.NO_CONNECTION),
                            sentEmail,
                        ).takeIf { sentText.isNotEmpty() },
                        onSent = { sentText = it.text; sentEmail = it.email },
                        onEdit = { reviewing = false },
                        onClose = onDismiss,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.report_intro),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Loading replaces the fields, so it is offered only when that loses nothing.
                    val typed = Triple(description, steps, expected)
                    val nothingToLose = typed == Triple("", "", "") ||
                        drafts.any { Triple(it.description, it.steps, it.expected) == typed }
                    if (drafts.isNotEmpty() && nothingToLose) {
                        Text(text = stringResource(R.string.report_drafts_title))
                        drafts.forEach { draft ->
                            TextButton(
                                onClick = { fill(draft) },
                                modifier = Modifier.testTag("settings_report_load_draft"),
                            ) {
                                Text(
                                    draft.description.lineSequence().first().take(40)
                                        .ifBlank { stringResource(R.string.report_load_draft) },
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = limited(it) },
                        label = { Text(stringResource(R.string.report_desc_label)) },
                        modifier = Modifier.fillMaxWidth().testTag("settings_report_field_description"),
                    )
                    OutlinedTextField(
                        value = steps,
                        onValueChange = { steps = limited(it) },
                        label = { Text(stringResource(R.string.report_steps_label)) },
                        modifier = Modifier.fillMaxWidth().testTag("settings_report_field_steps"),
                    )
                    OutlinedTextField(
                        value = expected,
                        onValueChange = { expected = limited(it) },
                        label = { Text(stringResource(R.string.report_expected_label)) },
                        modifier = Modifier.fillMaxWidth().testTag("settings_report_field_expected"),
                    )
                    if (crash != null) {
                        ToggleRow(
                            checked = includeCrash,
                            onChange = { includeCrash = it },
                            role = Role.Checkbox,
                            tag = "settings_report_include_crash",
                            title = stringResource(R.string.report_include_crash),
                        ) { Checkbox(includeCrash, null, Modifier.testTag("settings_report_include_crash_box")) }
                    }
                    ToggleRow(
                        checked = optedIn,
                        onChange = {
                            CrashReportingOptIn.setEnabled(context, it)
                            optedIn = it
                            crash = LastFailure.read(CrashCapture.crashDir(context))
                        },
                        role = Role.Switch,
                        tag = "settings_report_crash_opt_in",
                        title = stringResource(R.string.report_opt_in_title),
                        body = stringResource(R.string.report_opt_in_body),
                    ) { Switch(optedIn, null, Modifier.testTag("settings_report_crash_opt_in_switch")) }

                    Button(
                        onClick = { reviewing = true },
                        modifier = Modifier.fillMaxWidth().testTag("settings_report_review"),
                    ) { Text(stringResource(R.string.report_review)) }
                    TextButton(
                        onClick = {
                            draftId = store.save(
                                ReportDraft(draftId, System.currentTimeMillis(), description, steps, expected),
                            ).id
                            drafts = store.list()
                        },
                        modifier = Modifier.fillMaxWidth().testTag("settings_report_save_draft"),
                    ) { Text(stringResource(R.string.report_save_draft)) }
                    if (draftId.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                store.delete(draftId)
                                fill(null)
                                drafts = store.list()
                            },
                            modifier = Modifier.fillMaxWidth().testTag("settings_report_delete_draft"),
                        ) { Text(stringResource(R.string.report_delete_draft)) }
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth().testTag("settings_report_close"),
                    ) { Text(stringResource(R.string.close)) }
                }
            }
        }
    }
}

/** How the user wants the report to reach us: public on GitHub, or privately. */
private enum class ReportPath { GITHUB, PRIVATE }

/** Shows [report] word for word; the buttons pass on exactly that text. */
@Composable
private fun ColumnScope.ReviewStep(
    report: ReportText,
    restored: ReportAttempt?,
    onSent: (ReportAttempt) -> Unit,
    onEdit: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val intake = remember { ReportIntake.of(context) }
    // null = nothing opened yet, true = handed to another app, false = no app.
    var opened by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var copied by rememberSaveable { mutableStateOf(false) }
    var clipboardMissing by rememberSaveable { mutableStateOf(false) }
    // Issue #828: nobody is pushed into a path; both are offered until one is picked.
    var path by rememberSaveable { mutableStateOf<ReportPath?>(null) }
    var email by rememberSaveable { mutableStateOf("") }
    val githubUrl = remember(report.text) { ReportDelivery.githubUrl(report.text) }

    PathRow(
        checked = path == ReportPath.GITHUB,
        label = stringResource(R.string.report_path_github),
        tag = "settings_report_path_github",
        onSelect = { path = ReportPath.GITHUB; opened = null },
    ) {
        RadioButton(
            selected = path == ReportPath.GITHUB,
            onClick = null,
            Modifier.testTag("settings_report_path_github_box"),
        )
    }
    PathRow(
        checked = path == ReportPath.PRIVATE,
        label = stringResource(R.string.report_path_private),
        tag = "settings_report_path_email",
        onSelect = { path = ReportPath.PRIVATE; opened = null },
    ) {
        RadioButton(
            selected = path == ReportPath.PRIVATE,
            onClick = null,
            Modifier.testTag("settings_report_path_email_box"),
        )
    }
    if (path == ReportPath.GITHUB) {
        Text(
            text = stringResource(R.string.report_github_public_warning),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Text(
        text = stringResource(R.string.report_preview_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { heading() },
    )
    if (report.removedPrivateDetails) {
        Text(
            text = stringResource(R.string.report_sanitized_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    Text(
        text = stringResource(R.string.report_names_warning),
        style = MaterialTheme.typography.bodySmall,
    )
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            SelectionContainer {
                Text(
                    text = report.text,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(12.dp).testTag("settings_report_text"),
                )
            }
            // The reviewed block carries the contact address only on the private path.
            if (path == ReportPath.PRIVATE && email.isNotBlank() && ReportEmail.isValid(email)) {
                Text(
                    text = stringResource(R.string.report_review_email_line, email),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
    }
    if (path == ReportPath.GITHUB) {
        val pasteBody = stringResource(R.string.report_github_paste_body)
        OutlinedButton(
            onClick = {
                copied = false
                clipboardMissing = false
                val url = githubUrl
                if (url != null) {
                    opened = ReportDelivery.github(context, url)
                } else if (ReportDelivery.copy(context, report.text)) {
                    copied = true
                    opened = ReportDelivery.github(context, ReportDelivery.githubPasteUrl(pasteBody))
                } else {
                    clipboardMissing = true
                }
            },
            modifier = Modifier.fillMaxWidth().testTag("settings_report_github"),
        ) {
            Text(
                stringResource(
                    if (githubUrl != null) R.string.report_github else R.string.report_github_copy,
                ),
            )
        }
        Text(
            text = stringResource(
                when {
                    githubUrl != null -> R.string.report_github_note
                    copied -> R.string.report_github_copy_note
                    else -> R.string.report_github_clipboard_error
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = if (githubUrl == null && !copied) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (path == ReportPath.PRIVATE) {
        if (intake != null) {
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                label = { Text(stringResource(R.string.report_email_label)) },
                singleLine = true,
                isError = email.isNotBlank() && !ReportEmail.isValid(email),
                supportingText = {
                    if (email.isNotBlank() && !ReportEmail.isValid(email)) {
                        Text(stringResource(R.string.report_email_error))
                    }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth().testTag("settings_report_email_field"),
            )
            SendStep(intake, report.text, email, restored, onSent)
        } else {
            Text(
                text = stringResource(R.string.report_private_unavailable),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // The filled button is the main action: Send where the build has it, otherwise Share.
        Button(
            onClick = { opened = ReportDelivery.share(context, report.text) },
            colors = if (intake == null) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
            modifier = Modifier.fillMaxWidth().testTag("settings_report_share"),
        ) { Text(stringResource(R.string.report_share)) }
    }
    opened?.let {
        Text(
            text = stringResource(if (it) R.string.report_handed_over else R.string.report_no_app),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .testTag("settings_report_result")
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    TextButton(
        onClick = onEdit,
        modifier = Modifier.fillMaxWidth().testTag("settings_report_edit"),
    ) { Text(stringResource(R.string.edit)) }
    TextButton(
        onClick = onClose,
        modifier = Modifier.fillMaxWidth().testTag("settings_report_review_close"),
    ) { Text(stringResource(R.string.close)) }
}

/** One radio row of the path choice; the whole row picks it, the box shows the state. */
@Composable
private fun PathRow(
    checked: Boolean,
    label: String,
    tag: String,
    onSelect: () -> Unit,
    control: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.RadioButton, onValueChange = { onSelect() })
            .testTag(tag)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        control()
        Spacer(Modifier.width(12.dp))
        Text(text = label)
    }
}

/** Sends [text], the text shown above, to our own server and says what is known about it. */
@Composable
private fun ColumnScope.SendStep(
    intake: ReportIntake,
    text: String,
    email: String,
    restored: ReportAttempt?,
    onSent: (ReportAttempt) -> Unit,
) {
    val context = LocalContext.current
    val sending = ReportSending.shared
    val last by sending.attempt.collectAsState()
    // Changing the e-mail counts as a new report, so it is compared like the text.
    val address = email.takeIf { it.isNotBlank() && ReportEmail.isValid(it) }
    val attempt = (last ?: restored)?.takeIf { it.text == text && it.email == address }
    val outcome = attempt?.outcome
    // Empty is fine; anything else must be an address the intake accepts.
    val sendable = email.isBlank() || ReportEmail.isValid(email)

    if (!ReportIntake.fits(text, address)) {
        Text(
            text = stringResource(R.string.report_send_too_long),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("settings_report_send_too_long"),
        )
        return
    }
    Text(
        text = stringResource(R.string.report_send_note, ReportIntake.HOST),
        style = MaterialTheme.typography.bodySmall,
    )
    if (outcome !is ReportOutcome.Accepted) {
        Button(
            onClick = {
                sending.send(text, address, attempt) { t, e -> intake.send(t, e) }
                sending.attempt.value?.let(onSent)
            },
            // One report at a time, also when the text was changed meanwhile; an
            // address that is neither empty nor valid is never sent.
            enabled = (last == null || last?.outcome != null) && sendable,
            modifier = Modifier.fillMaxWidth().testTag("settings_report_send"),
        ) { Text(stringResource(if (outcome == null) R.string.report_send else R.string.retry_button)) }
    }
    if (attempt != null) {
        Text(
            text = sendStatus(outcome),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .testTag("settings_report_send_result")
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (outcome is ReportOutcome.Accepted) {
        TextButton(
            onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText(outcome.receipt, outcome.receipt))
            },
            modifier = Modifier.fillMaxWidth().testTag("settings_report_copy_receipt"),
        ) { Text(stringResource(R.string.report_copy_receipt)) }
    }
}

@Composable
private fun sendStatus(outcome: ReportOutcome?): String = when (outcome) {
    null -> stringResource(R.string.report_sending)
    is ReportOutcome.Accepted -> stringResource(R.string.report_send_received, outcome.receipt)
    is ReportOutcome.Failed -> stringResource(R.string.report_send_failed) + " " + sendAdvice(outcome.reason)
    is ReportOutcome.Unknown -> stringResource(R.string.report_send_unknown) + " " + sendAdvice(outcome.reason)
}

@Composable
private fun sendAdvice(reason: ReportOutcome.Reason): String = stringResource(
    when (reason) {
        ReportOutcome.Reason.NO_CONNECTION -> R.string.report_send_no_connection
        ReportOutcome.Reason.REFUSED -> R.string.report_send_refused
        ReportOutcome.Reason.TOO_LONG -> R.string.report_send_too_long
    },
)

@Composable
private fun ToggleRow(
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    role: Role,
    tag: String,
    title: String,
    body: String? = null,
    control: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .toggleable(value = checked, role = role, onValueChange = onChange)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(text = title)
            if (body != null) {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        control()
    }
}

/** Model and Android version only; nothing that identifies this one phone. */
