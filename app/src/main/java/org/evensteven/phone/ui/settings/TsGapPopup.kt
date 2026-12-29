package org.evensteven.phone.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import org.evensteven.phone.R

/**
 * Known security gap before built-in Tailscale turns on. The relay listens on
 * localhost, and a connection attached to an already received incoming request
 * is not asked for the relay token; a peer whose owner cannot be verified is
 * the remaining exposure. Remove this dialog (and its gate in
 * LinesAndSettingsSheet) together with the local-relay token fix; while the
 * issue is open every turn-on shows it.
 */
object TsGapIssue {
    /** False once the local-relay token fix is merged; the popup then never shows. */
    const val OPEN = true

    const val ISSUE_URL = "https://github.com/Token-Furnace/EvenSteven/issues/1587"
}

/** Opens the tracking issue behind [TsGapIssue.ISSUE_URL]. */
fun Context.openTsGapIssue() {
    runCatching {
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse(TsGapIssue.ISSUE_URL)
        ).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        startActivity(intent)
    }
}

@Composable
fun TsGapPopupDialog(
    onView: () -> Unit,
    onCancel: () -> Unit,
    onTurnOn: () -> Unit
) {
    Dialog(onDismissRequest = onCancel) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            tonalElevation = 8.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp)
            ) {
                Text(
                    text = stringResource(R.string.ts_gap_popup_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.ts_gap_popup_message),
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(20.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onView,
                        modifier = Modifier.testTag("ts_gap_view")
                    ) {
                        Text(stringResource(R.string.ts_gap_popup_view))
                    }
                    Spacer(Modifier.width(4.dp))
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("ts_gap_cancel")
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = onTurnOn,
                        modifier = Modifier.testTag("ts_gap_turn_on")
                    ) {
                        Text(stringResource(R.string.ts_gap_popup_turn_on))
                    }
                }
            }
        }
    }
}
