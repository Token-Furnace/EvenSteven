package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.service.npucaption.NpuModelPack

/** "Remove Nemotron?" confirmation (licence-B.md section 5). */
@Composable
internal fun NpuRemoveConfirm(
    pack: NpuModelPack,
    inUse: Boolean,
    otherEngine: String?,
    onRemove: () -> Unit,
    onKeep: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onKeep,
        modifier = Modifier.testTag("settings_npu_remove_confirm"),
        title = { Text(stringResource(R.string.npu_remove_title, pack.displayName)) },
        text = {
            Column {
                Text(
                    if (!pack.licence.needsAcceptance) {
                        stringResource(R.string.npu_remove_body_open, pack.totalMb)
                    } else if (otherEngine == null) {
                        stringResource(R.string.npu_remove_body_off, pack.totalMb, pack.displayName)
                    } else {
                        stringResource(R.string.npu_remove_body, pack.totalMb, otherEngine, pack.displayName)
                    }
                )
                if (inUse) {
                    Text(
                        stringResource(R.string.npu_remove_in_call),
                        modifier = Modifier.padding(top = 8.dp).testTag("settings_npu_remove_in_call"),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onRemove,
                enabled = !inUse,
                modifier = Modifier.testTag("settings_npu_remove_confirm_remove"),
            ) { Text(stringResource(R.string.delete)) }
        },
        dismissButton = {
            TextButton(
                onClick = onKeep,
                modifier = Modifier.testTag("settings_npu_remove_confirm_keep"),
            ) { Text(stringResource(R.string.npu_remove_keep)) }
        },
    )
}
