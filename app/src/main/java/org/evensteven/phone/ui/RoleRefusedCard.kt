package org.evensteven.phone.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import org.evensteven.phone.telecom.DefaultDialerHelper

private const val PLAY_STORE_PACKAGE = "com.android.vending"

/**
 * Android 13+ restricts settings only for apps installed outside an app store, so a
 * Google Play install must not be sent looking for "Allow restricted settings".
 * An unknown installer counts as not Play.
 */
internal fun restrictedSettingsStepsApply(sdkInt: Int, installingPackageName: String?): Boolean =
    sdkInt >= Build.VERSION_CODES.TIRAMISU && installingPackageName != PLAY_STORE_PACKAGE

private fun installingPackageName(context: Context): String? = runCatching {
    context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
}.getOrNull()

private fun openAppInfo(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", context.packageName, null)
    }
    context.startActivity(intent)
}

private fun openDefaultApps(context: Context) {
    try {
        context.startActivity(DefaultDialerHelper.createDefaultAppsSettingsIntent())
    } catch (_: ActivityNotFoundException) {
        openAppInfo(context)
    } catch (_: SecurityException) {
        openAppInfo(context)
    }
}

/** #1503 Shri approved wording (comment 8132493966). Shows after Set default returns without the role. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoleRefusedCard(
    context: Context,
    returnedResult: String,
    onDismiss: () -> Unit = {},
    moreInfoInitiallyOpen: Boolean = false
) {
    val moreInfoOpen = remember { mutableStateOf(moreInfoInitiallyOpen) }
    val restrictedSteps = remember {
        restrictedSettingsStepsApply(Build.VERSION.SDK_INT, installingPackageName(context))
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = stringResource(R.string.role_refused_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (!restrictedSteps) {
                Text(
                    text = stringResource(R.string.role_refused_try_again),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            if (moreInfoOpen.value) {
                if (restrictedSteps) {
                    Text(
                        text = stringResource(R.string.role_refused_more_info),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                    )
                }
                Text(
                    text = stringResource(R.string.role_refused_more_info_result, returnedResult),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Wraps on narrow screens and large fonts so the close button keeps its place.
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = { moreInfoOpen.value = !moreInfoOpen.value },
                        modifier = Modifier.testTag("role_refused_more_info_button")
                    ) {
                        Text(stringResource(R.string.role_refused_action_more_info))
                    }
                    if (restrictedSteps) {
                        TextButton(
                            onClick = { openAppInfo(context) },
                            modifier = Modifier.testTag("role_refused_app_info_button")
                        ) {
                            Text(stringResource(R.string.role_refused_action_app_info))
                        }
                    } else {
                        TextButton(
                            onClick = { openDefaultApps(context) },
                            modifier = Modifier.testTag("role_refused_default_apps_button")
                        ) {
                            Text(stringResource(R.string.role_refused_action_default_apps))
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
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
