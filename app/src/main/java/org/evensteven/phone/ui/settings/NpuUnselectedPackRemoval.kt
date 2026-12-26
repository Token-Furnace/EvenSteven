package org.evensteven.phone.ui.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R
import org.evensteven.phone.service.npucaption.NpuModelPack

/** Files of a pack no longer selected are offered for removal, never for download. */
@Composable
internal fun NpuUnselectedPackRemoval(pack: NpuModelPack, onRemove: () -> Unit) {
    TextButton(
        onClick = onRemove,
        modifier = Modifier.testTag("settings_npu_delete_unselected"),
    ) { Text(stringResource(R.string.npu_delete_unselected, pack.displayName)) }
}
