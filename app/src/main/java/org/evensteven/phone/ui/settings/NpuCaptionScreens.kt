package org.evensteven.phone.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.service.npucaption.NpuModelPack

/**
 * The NVIDIA terms screen shown before the EN pack downloads (licence-B.md
 * section 3, changed per #834): no mention of another engine, sizes from the
 * pack, second button "No thanks", the box starts unticked and Agree stays off
 * until ticked. Decline, Back or closing the app count as no: nothing is
 * downloaded or saved, and the previous engine stays selected.
 */
@Composable
internal fun NpuLicenceScreen(
    pack: NpuModelPack,
    licenceText: String,
    onAgree: () -> Unit,
    onNoThanks: () -> Unit,
) {
    var agreed by rememberSaveable { mutableStateOf(false) }
    var showSummary by rememberSaveable { mutableStateOf(false) }
    var showLicence by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onNoThanks,
        modifier = Modifier.testTag("settings_npu_licence_screen"),
        title = { Text(stringResource(R.string.npu_licence_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.npu_licence_intro))
                Text(
                    stringResource(R.string.npu_licence_indemnity_heading),
                    modifier = Modifier.padding(top = 12.dp),
                )
                Text(stringResource(R.string.npu_licence_indemnity_body))
                Text(
                    stringResource(R.string.npu_licence_between_heading),
                    modifier = Modifier.padding(top = 12.dp),
                )
                Text(stringResource(R.string.npu_licence_between_body))
                Text(
                    stringResource(R.string.npu_licence_download, pack.downloadMb, pack.url),
                    modifier = Modifier.padding(top = 12.dp),
                )
                Text(
                    stringResource(R.string.npu_licence_english_only),
                    modifier = Modifier.padding(top = 4.dp),
                )
                Row(Modifier.padding(top = 12.dp)) {
                    TextButton(
                        onClick = { showSummary = true },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_npu_licence_summary_link"),
                    ) { Text(stringResource(R.string.npu_licence_read_summary)) }
                    TextButton(
                        onClick = { showLicence = true },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_npu_licence_full_link"),
                    ) { Text(stringResource(R.string.npu_licence_read_full)) }
                }
                val boxLabel = stringResource(R.string.npu_licence_box_label)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                        .testTag("settings_npu_licence_box_row"),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = agreed,
                        onCheckedChange = { agreed = it },
                        modifier = Modifier
                            .testTag("settings_npu_licence_box")
                            .semantics { contentDescription = boxLabel },
                    )
                    Text(
                        boxLabel,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .clickable { agreed = !agreed }
                            .semantics { contentDescription = boxLabel }
                            .testTag("settings_npu_licence_box_label_toggle"),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onAgree,
                enabled = agreed,
                modifier = Modifier.testTag("settings_npu_licence_agree"),
            ) { Text(stringResource(R.string.npu_licence_agree)) }
        },
        dismissButton = {
            TextButton(
                onClick = onNoThanks,
                modifier = Modifier.testTag("settings_npu_licence_no_thanks"),
            ) { Text(stringResource(R.string.npu_licence_no_thanks)) }
        },
    )
    if (showSummary) {
        NpuSummaryDialog(onDismiss = { showSummary = false })
    }
    if (showLicence) {
        NpuLicenceViewer(name = pack.licence.id, text = licenceText, onDismiss = { showLicence = false })
    }
}
