package org.evensteven.phone.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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

import org.evensteven.phone.calls.FailureVerdict
import org.evensteven.phone.R

/**
 * #833 slice b-fix3: call-failure dialog showing the failure verdict.
 *
 * Agreed Steve+Shri layout (apply now, confirm in slice result): main line =
 * reason text EXACTLY as reported (verbatim main line from the capture chain);
 * small line under it = the code (SIP <code> plus Q.850 cause when the Reason
 * header is present; SIM: Android label main + Telecom/Telephony code small
 * line per Shri catalogue class - interim main=OS label/description, small code
 * family format PENDING-SHRI-RULING). No suggestions anywhere; app reports,
 * user decides.
 *
 * b-fix3 s20 retest defect 3: the message STAYS until the user closes it
 * (Close/back) INCLUDING 486 - every auto-dismiss path for the failure dialog
 * is killed; the earlier few-seconds acceptance is superseded by this retest.
 *
 * Shri recorded disposition (board a0f3468f, supersedes neutral-Retry): NO
 * Retry button on the first fix - "Call again" is a later step, pending Shri
 * ruling; Close only. NEVER auto-redial/auto-retry: Close/back invoke onDismiss
 * only.
 *
 * Title (#816, b-fix3 s20 retest defect 1): one neutral title for every
 * blame. It never duplicates the main line and never says that the phone
 * blocked a call the far end declined (#750 removed the strict-routing title).
 *
 * Wording strings PENDING-SHRI-RULING: consume Shri rulings before PR wording
 * finalizes; plumbing/contract/code-exact display stay working.
 */
@Composable
fun CallFailureDialog(
    verdict: FailureVerdict,
    onDismiss: () -> Unit,
    providerRefusal: ProviderIssue? = null,
    providerRefusalFill: ProviderIssueFill? = null,
    onSheetDismiss: () -> Unit = {}
) {
    val refusal = providerRefusal?.takeIf {
        it.exactWords.isNotEmpty() && it.exactWords.all { word -> verdict.plainMessage.contains(word) }
    }
    var showProviderSheet by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
        },
        title = {
            // #816: neutral, so it never blames the phone for a remote decline.
            Text(
                stringResource(R.string.call_fail_title_failed),
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column {
                // Main line: reason text EXACTLY as reported (verbatim).
                Text(
                    verdict.plainMessage,
                    style = MaterialTheme.typography.bodyMedium
                )
                // Small line under it: the code (never-empty fallback unchanged).
                if (verdict.exactCode.isNotBlank()) {
                    Text(
                        verdict.exactCode,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                refusal?.let {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Spacer(Modifier.weight(1f))
                        ProviderIssueInfoButton(
                            onClick = { showProviderSheet = true },
                            contentDescription = stringResource(R.string.provider_issue_info),
                            testTag = "provider_issue_info_call_failure"
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("call_failure_close")
            ) {
                Text(stringResource(R.string.close))
            }
        }
    )
    if (showProviderSheet && refusal != null) {
        ProviderIssueSheet(
            issue = refusal,
            fill = providerRefusalFill ?: ProviderIssueFill(),
            onDismiss = { showProviderSheet = false; onSheetDismiss() }
        )
    }
}

/** The same message in one line, for a toast or banner. The code goes before the reason, so it is never cut off. */
fun callFailureLine(context: android.content.Context, verdict: FailureVerdict): String {
    val code = verdict.exactCode.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
    return context.getString(R.string.call_fail_title_failed) + code + ": " + verdict.plainMessage
}
