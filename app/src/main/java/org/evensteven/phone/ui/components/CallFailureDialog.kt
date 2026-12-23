package org.evensteven.phone.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
 * Retry button on the first fix. NEVER auto-redial/auto-retry: Close/back invoke
 * onDismiss only.
 *
 * "Call again" (second step, approved by Shri and Steve 2026-12-23): shown only
 * when [onCallAgain] is given, see offersCallAgain. It acts only when tapped.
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
    onCallAgain: (() -> Unit)? = null
) {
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
            }
        },
        confirmButton = {
            if (onCallAgain != null) {
                TextButton(
                    onClick = onCallAgain,
                    modifier = Modifier.testTag("call_failure_call_again")
                ) {
                    Text(stringResource(R.string.call_again))
                }
            } else {
                CloseButton(onDismiss)
            }
        },
        dismissButton = onCallAgain?.let { { CloseButton(onDismiss) } }
    )
}

@Composable
private fun CloseButton(onDismiss: () -> Unit) {
    TextButton(
        onClick = onDismiss,
        modifier = Modifier.testTag("call_failure_close")
    ) {
        Text(stringResource(R.string.close))
    }
}

/** The same message in one line, for a toast or banner. The code goes before the reason, so it is never cut off. */
fun callFailureLine(context: android.content.Context, verdict: FailureVerdict): String {
    val code = verdict.exactCode.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
    return context.getString(R.string.call_fail_title_failed) + code + ": " + verdict.plainMessage
}
