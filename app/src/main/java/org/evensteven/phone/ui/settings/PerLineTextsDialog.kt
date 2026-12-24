package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.data.TextsChoice
import org.evensteven.phone.EvenStevenApp

/** Per-SIM-line Texts overrides for one list: live State flows, compact stacked layout, user-meaningful line labels. */
@Composable
internal fun PerLineTextsDialog(
    listId: String,
    textsGate: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val repo = EvenStevenApp.instance.settingsRepository
    val app = EvenStevenApp.instance
    // Observe the same State flows: writes bump textsSignal; inventory changes re-derive lines live.
    val tick by repo.textsSignal.collectAsState()
    @Suppress("UNUSED_VARIABLE") val tickConsumed = tick
    val inventory by app.simRepository.inventory.collectAsState()
    val lines = inventory.bindings
        .filter { it.subscriptionId != null && it.subscriptionId!! >= 0 && it.subscriptionId != Int.MAX_VALUE }
        .distinctBy { it.subscriptionId }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.spam_list_texts_per_line)) },
        text = {
            Column(Modifier_padding().verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.spam_list_texts_apply_note))
                if (lines.isEmpty()) {
                    Text(stringResource(R.string.spam_list_texts_no_lines))
                }
                lines.forEach { binding ->
                    val subId = binding.subscriptionId ?: return@forEach
                    val override = repo.simOverride(subId, listId)
                    // ONE shared resolver: the effective choice the line really delivers,
                    // identical to intake matching (malformed override -> explicit OFF).
                    val effective = repo.effectiveTextsChoiceFor(subId, listId) ?: TextsChoice.OFF
                    Column(Modifier_fill()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(binding.descriptor.effectiveLabel, Modifier.weight(1f))
                            Text(inheritedLabelLive(override, effective))
                        }
                        Row {
                            TextButton(
                                onClick = { repo.setSimOverride(subId, listId, TextsChoice.OFF) },
                                enabled = textsGate,
                                modifier = Modifier.testTag("spam_list_texts_line_off"),
                            ) { Text(stringResource(R.string.spam_list_texts_off)) }
                            Spacer(Modifier.width(8.dp))
                            TextButton(
                                onClick = { repo.setSimOverride(subId, listId, TextsChoice.WARN) },
                                enabled = textsGate,
                                modifier = Modifier.testTag("spam_list_texts_line_warn"),
                            ) { Text(stringResource(R.string.spam_list_texts_warn)) }
                            Spacer(Modifier.width(8.dp))
                            TextButton(
                                onClick = { repo.setSimOverride(subId, listId, TextsChoice.MOVE_TO_BLOCKED) },
                                enabled = textsGate,
                                modifier = Modifier.testTag("spam_list_texts_line_move_to_blocked"),
                            ) { Text(stringResource(R.string.spam_list_texts_move_to_blocked)) }
                        }
                        if (override != null) {
                            TextButton(
                                onClick = { repo.removeSimOverride(subId, listId) },
                                enabled = textsGate,
                                modifier = Modifier.testTag("spam_list_texts_revert"),
                            ) { Text(stringResource(R.string.spam_list_texts_revert)) }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("spam_list_texts_close"),
            ) { Text(stringResource(R.string.spam_list_texts_close)) }
        },
    )
}

@Composable
private fun inheritedLabelLive(override: TextsChoice?, effective: TextsChoice): String =
    if (override == null) stringResource(R.string.spam_list_texts_inherited, textsChoiceNameLive(effective))
    else textsChoiceNameLive(override)

@Composable
private fun textsChoiceNameLive(choice: TextsChoice): String = when (choice) {
    TextsChoice.OFF -> stringResource(R.string.spam_list_texts_off)
    TextsChoice.WARN -> stringResource(R.string.spam_list_texts_warn)
    TextsChoice.MOVE_TO_BLOCKED -> stringResource(R.string.spam_list_texts_move_to_blocked)
}

private fun Modifier_padding() = androidx.compose.ui.Modifier.padding(vertical = 4.dp)
private fun Modifier_fill() = androidx.compose.ui.Modifier.fillMaxWidth()
