package org.evensteven.phone.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R

/** #1503 Shri approved wording (comment 8132493966). Shows after Set default returns without the role. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoleRefusedCard(
    context: Context,
    returnedResult: String,
    onDismiss: () -> Unit = {},
    moreInfoInitiallyOpen: Boolean = false,
    titleRes: Int = R.string.role_refused_title,
) {
    val moreInfoOpen = remember { mutableStateOf(moreInfoInitiallyOpen) }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = stringResource(titleRes),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (moreInfoOpen.value) {
                Text(
                    text = stringResource(R.string.role_refused_more_info),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                )
                Text(
                    text = stringResource(R.string.role_refused_more_info_result, returnedResult),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                )
            }
            // Wraps: with large text a single row left no room for Close.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = { moreInfoOpen.value = roleRefusedMoreInfoNextState(moreInfoOpen.value) },
                    modifier = Modifier.testTag("role_refused_more_info_button")
                ) {
                    Text(stringResource(R.string.role_refused_action_more_info))
                }
                TextButton(
                    onClick = {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse(roleRefusedAppInfoUri(context.packageName))
                        }
                        context.startActivity(intent)
                    },
                    modifier = Modifier.testTag("role_refused_app_info_button")
                ) {
                    Text(stringResource(R.string.role_refused_action_app_info))
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp).testTag("role_refused_dismiss_button")
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.close))
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
}

/** The More info button toggles the guidance and actual returned result line. */
internal fun roleRefusedMoreInfoNextState(open: Boolean): Boolean = !open

/** The URI launched by Open App info; separated for fake-only JVM coverage. */
internal fun roleRefusedAppInfoUri(packageName: String): String = "package:$packageName"
