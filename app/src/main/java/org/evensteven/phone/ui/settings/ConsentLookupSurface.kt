package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.ScreeningActions

/**
 * Consent controls for the ScamCallCheck caller-number lookup (ES-PEI23).
 *
 * Surface per the binding design: the all-lines row plus one row per line with
 * "Set per line", a line selector inside the per-line editor, and
 * "Same as all lines" as the reset that inherits again. The choice is OFF
 * (never send) or WARN (opt-in send, warning only - the model caps a lookup at
 * WARN per ScamCallCheck's terms). An unset per-line cell reverts to the
 * inherited all-lines default; unknown or malformed line keys get no control
 * at all (the engine fails closed for them regardless).
 *
 * Every write goes through the callbacks onto the persisted
 * [ScreeningActions] (replace-all seam); this composable never builds a config.
 */
@Composable
internal fun ConsentLookupSurface(
    actions: ScreeningActions,
    masterScreeningEnabled: Boolean,
    lines: List<ConsentLookupLine>,
    onAllLinesChoice: (CallAction) -> Unit,
    onLineChoice: (String, CallAction?) -> Unit
) {
    var editing by remember { mutableStateOf<ConsentLookupLine?>(null) }

    Column {
        Spacer(Modifier.height(16.dp))
        HorizontalDivider()
        Spacer(Modifier.height(14.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Rounded.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            SettingsSectionHeader(title = stringResource(R.string.consent_lookup_title))
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.consent_lookup_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = stringResource(R.string.consent_lookup_terms),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!masterScreeningEnabled) {
            Text(
                text = stringResource(R.string.consent_master_off_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        if (masterScreeningEnabled) {
            Spacer(Modifier.height(10.dp))
            // All lines row: the choice every line inherits while it has no own cell.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.consent_all_lines),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium
                )
                RadioButton(
                    selected = allLinesLookupChoice(actions) != CallAction.WARN,
                    onClick = { onAllLinesChoice(CallAction.OFF) },
                    modifier = Modifier.testTag("consent_all_off")
                )
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.consent_choice_off), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.width(12.dp))
                RadioButton(
                    selected = allLinesLookupChoice(actions) == CallAction.WARN,
                    onClick = { onAllLinesChoice(CallAction.WARN) },
                    modifier = Modifier.testTag("consent_all_warn")
                )
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.consent_choice_warn), style = MaterialTheme.typography.bodyMedium)
            }

            lines.forEach { line ->
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = line.label,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1
                        )
                        Text(
                            text = stringResource(lineLookupSummary(actions, line.key).res()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = { editing = line },
                        modifier = Modifier.testTag("consent_set_per_line")
                    ) {
                        Text(stringResource(R.string.consent_set_per_line))
                    }
                }
            }
        }
    }

    editing?.let { target ->
        LineConsentEditorDialog(
            line = target,
            lines = lines,
            actions = actions,
            onLineChoice = onLineChoice,
            onSelectLine = { editing = it },
            onDismiss = { editing = null }
        )
    }
}

/**
 * Per-line editor: the line selector moves between the lines without closing,
 * and "Same as all lines" is the reset that unsets the cell so the line
 * inherits the all-lines default again. A choice applies on tap, exactly like
 * the rest of the settings sheet.
 */
@Composable
private fun LineConsentEditorDialog(
    line: ConsentLookupLine,
    lines: List<ConsentLookupLine>,
    actions: ScreeningActions,
    onLineChoice: (String, CallAction?) -> Unit,
    onSelectLine: (ConsentLookupLine) -> Unit,
    onDismiss: () -> Unit
) {
    val index = lines.indexOf(line).takeIf { it >= 0 } ?: 0
    val choice = editorChoiceFor(actions, line.key)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.consent_line_dialog_title, line.label)) },
        text = {
            Column {
                EditorChoiceOff(
                    selected = choice is LineLookupEditorChoice.Off,
                    onClick = { onLineChoice(line.key, CallAction.OFF) }
                )
                EditorChoiceWarn(
                    selected = choice is LineLookupEditorChoice.Warn,
                    onClick = { onLineChoice(line.key, CallAction.WARN) }
                )
                EditorChoiceInherit(
                    selected = choice is LineLookupEditorChoice.SameAsAllLines,
                    onClick = { onLineChoice(line.key, null) }
                )
                Spacer(Modifier.height(8.dp))
                Row {
                    TextButton(
                        onClick = {
                            val prev = if (index > 0) lines[index - 1] else lines.last()
                            onSelectLine(prev)
                        },
                        modifier = Modifier.testTag("consent_line_prev")
                    ) {
                        Text(stringResource(R.string.consent_line_prev))
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = {
                            val next = if (index < lines.lastIndex) lines[index + 1] else lines.first()
                            onSelectLine(next)
                        },
                        modifier = Modifier.testTag("consent_line_next")
                    ) {
                        Text(stringResource(R.string.consent_line_next))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("consent_line_close")) {
                Text(stringResource(R.string.close))
            }
        }
    )
}

@Composable
private fun EditorChoiceOff(selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val offCd = stringResource(R.string.consent_choice_off)
        RadioButton(
            selected = selected,
            onClick = onClick,
            modifier = Modifier
                .testTag("consent_line_off")
                .semantics { contentDescription = offCd }
        )
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.consent_choice_off), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun EditorChoiceWarn(selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val warnCd = stringResource(R.string.consent_choice_warn)
        RadioButton(
            selected = selected,
            onClick = onClick,
            modifier = Modifier
                .testTag("consent_line_warn")
                .semantics { contentDescription = warnCd }
        )
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.consent_choice_warn), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun EditorChoiceInherit(selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val inheritCd = stringResource(R.string.consent_same_as_all)
        RadioButton(
            selected = selected,
            onClick = onClick,
            modifier = Modifier
                .testTag("consent_line_inherit")
                .semantics { contentDescription = inheritCd }
        )
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.consent_same_as_all), style = MaterialTheme.typography.bodyMedium)
    }
}
