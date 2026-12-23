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

import org.evensteven.phone.calls.FailureBlame
import org.evensteven.phone.calls.FailureVerdict
import org.evensteven.phone.R

/**
 * #833 slice b-fix3: call-failure dialog extending the StrictRouteErrorDialog shape
 * (LinePickerDialog.kt:271) with the failure verdict.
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
 * Title remote-vs-local (#816, b-fix3 s20 retest defect 1): blame-driven
 * labels, never invented wording - the title must NOT duplicate the main
 * line; remote class (farEnd/network) keeps the never-empty neutral fallback
 * wording (accurate remote class, never local strict-routing wording) unless
 * the block is actually local strict-routing (phone/app keep
 * R.string.route_error_title wording per #784). Never tell the user the phone
 * blocked a call the far end declined; never assert invalid/blocked or
 * carrier-said attribution in the refused case.
 *
 * Wording strings PENDING-SHRI-RULING: consume Shri rulings before PR wording
 * finalizes; plumbing/contract/code-exact display stay working.
 */
@Composable
fun CallFailureDialog(
    verdict: FailureVerdict,
    onDismiss: () -> Unit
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
            // #816 blame-driven title (b-fix3 s20 retest defect 1): the title
            // must NOT duplicate the main line. Remote class (farEnd/network)
            // keeps the never-empty neutral fallback wording - accurate remote
            // class, never local strict-routing wording unless the block is
            // actually local (phone/app keep the strict-routing wording per
            // #784 coordination note); none keeps the neutral fallback. Never
            // assert invalid/blocked or carrier-said attribution (refused-case).
            when (verdict.blame) {
                FailureBlame.farEnd, FailureBlame.network ->
                    Text(
                        stringResource(R.string.call_fail_title_failed),
                        style = MaterialTheme.typography.titleMedium
                    )
                FailureBlame.phone, FailureBlame.app ->
                    Text(stringResource(R.string.route_error_title))
                FailureBlame.none ->
                    Text(stringResource(R.string.call_fail_title_failed))
            }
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
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("call_failure_close")
            ) {
                Text(stringResource(R.string.close))
            }
        }
    )
}
