package org.evensteven.phone.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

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
    providerRefusal: ProviderIssue? = null,
    providerRefusalFill: ProviderIssueFill? = null,
    onSheetDismiss: () -> Unit = {},
    onCallAgain: (() -> Unit)? = null
) {
    val refusal = providerRefusal?.takeIf {
        refusalWordsShown(it, "${verdict.exactCode} ${verdict.plainMessage}")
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
        // Two lines (Shri): the reason is the title, the code is under it. Any other
        // received text is one tap away, never left out (Shri and Steve, 24 December 2026).
        title = { Text(verdict.plainMessage, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center) },
        // #833 audit fix: the text block must exist whenever there is more
        // info to show, not only when a code line is present -- gating the
        // whole block on a non-blank exactCode made "More info" unreachable
        // exactly when no code was reported but received text was left out.
        text = verdict.exactCode.takeIf { it.isNotBlank() }?.let { code ->
            {
                // Centred like the title above it.
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(code, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
                    if (verdict.hasMoreInfo) MoreInfo(verdict)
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
        } ?: if (verdict.hasMoreInfo) {
            {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    MoreInfo(verdict)
                }
            }
        } else {
            null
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
    if (showProviderSheet && refusal != null) {
        ProviderIssueSheet(
            issue = refusal,
            fill = providerRefusalFill ?: ProviderIssueFill(),
            onDismiss = { showProviderSheet = false; onSheetDismiss() }
        )
    }
}

/** "More info", replaced on tap by what was received and [FailureVerdict.details]. */
@Composable
private fun MoreInfo(verdict: FailureVerdict) {
    var shown by rememberSaveable(verdict) { mutableStateOf(false) }
    if (!shown) {
        TextButton(
            onClick = { shown = true },
            modifier = Modifier.testTag("call_failure_more_info")
        ) {
            Text(stringResource(R.string.call_failure_more_info))
        }
        return
    }
    Column(
        Modifier.padding(top = 12.dp).testTag("call_failure_said"),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        listOfNotNull(
            verdict.networkSaid?.let { stringResource(R.string.call_failure_network_said, it) },
            verdict.androidSaid?.let { stringResource(R.string.call_failure_android_said, it) },
            // One source on a SIP call: its words aren't repeated when they are already above.
            verdict.serverSaid?.takeIf { it !in verdict.plainMessage && it !in verdict.exactCode }
                ?.let { stringResource(R.string.call_failure_server_said, it) }
        ).plus(verdict.details).forEach { Text(it, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }
    }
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
