package org.evensteven.phone.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.text.style.TextAlign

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
 * No fixed title: "Call failed" above the reason made three lines. The reason is
 * never replaced by a claim that the phone blocked the call (#750, #816).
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
        // Two lines only (Shri): the reason is the title, the code is under it.
        title = { Text(verdict.plainMessage, style = MaterialTheme.typography.titleMedium) },
        text = verdict.exactCode.takeIf { it.isNotBlank() }?.let { code ->
            {
                // Centred like the title above it.
                Text(
                    code,
                    style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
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

private const val LINE_REASON_MAX = 40

/** The same two lines for a toast or banner. Both show two lines at most, so a long reason is cut, never the code. */
fun callFailureLine(verdict: FailureVerdict): String {
    val reason = verdict.plainMessage
    val shown = if (reason.length <= LINE_REASON_MAX) reason else reason.take(LINE_REASON_MAX - 1).trimEnd() + "…"
    return listOf(shown, verdict.exactCode).filter { it.isNotBlank() }.joinToString("\n")
}
