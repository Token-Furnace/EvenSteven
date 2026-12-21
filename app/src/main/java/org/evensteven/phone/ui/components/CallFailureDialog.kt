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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay

import org.evensteven.phone.calls.FailureBlame
import org.evensteven.phone.calls.FailureVerdict
import org.evensteven.phone.calls.RetryAdvice
import org.evensteven.phone.R

/**
 * Few-seconds auto-dismiss duration for the call-failure dialog, pinned in ONE
 * constant (configurable for tests via [CallFailureDialog.autoDismissMillis]).
 */
const val CALL_FAILURE_AUTO_DISMISS_MILLIS: Long = 5_000L

/**
 * #833 slice b: call-failure dialog extending the StrictRouteErrorDialog shape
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
 * Title remote-vs-local (#816): blame-driven labels, not invented wording -
 * remote decline shows the received phrase verbatim, never local-block
 * wording unless the block is actually local strict-routing (phone/app keep
 * R.string.route_error_title wording). Never tell the user the phone blocked
 * a call the far end declined.
 *
 * Retry (acceptance 1/6): neutral user-initiated Retry affordance with the
 * existing neutral retry_button copy "Retry", NO advisory copy, offered only
 * where retryAdvice is retryNow/retry-later (canRetry gating pattern,
 * MessagesState.kt:127: definitive retryable advice only, uncertain never
 * exposes Retry), close otherwise. NEVER auto-redial/auto-retry: auto-dismiss
 * and Close/back invoke onDismiss only, never onRetry. Presence/copy pending
 * Shri ruling.
 *
 * Wording strings PENDING-SHRI-RULING: consume Shri rulings before PR wording
 * finalizes; plumbing/contract/code-exact display stay working.
 */
@Composable
fun CallFailureDialog(
    verdict: FailureVerdict,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    autoDismissMillis: Long = CALL_FAILURE_AUTO_DISMISS_MILLIS
) {
    var dismissed by remember { mutableStateOf(false) }

    // Auto-dismiss few seconds; skipped when already dismissed; Retry/Close stay tappable while shown.
    LaunchedEffect(autoDismissMillis) {
        if (dismissed) return@LaunchedEffect
        delay(autoDismissMillis)
        if (!dismissed) {
            dismissed = true
            onDismiss()
        }
    }

    val retryAllowed = verdict.retryAdvice == RetryAdvice.retryNow ||
        verdict.retryAdvice == RetryAdvice.retryLater

    val dismissOnce: () -> Unit = {
        dismissed = true
        onDismiss()
    }
    val retryOnce: () -> Unit = {
        dismissed = true
        onRetry()
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = dismissOnce,
        icon = {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
        },
        title = {
            // #816 blame-driven title: remote class shows the received phrase
            // verbatim, never local-block wording; local strict-routing blocks
            // (phone/app) keep the strict-routing wording; none keeps the
            // never-empty neutral fallback (interim PENDING-SHRI-RULING).
            when (verdict.blame) {
                FailureBlame.farEnd, FailureBlame.network ->
                    Text(verdict.plainMessage, style = MaterialTheme.typography.titleMedium)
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
            if (retryAllowed) {
                TextButton(onClick = retryOnce) {
                    Text(stringResource(R.string.retry_button))
                }
            } else {
                TextButton(onClick = dismissOnce) {
                    Text(stringResource(R.string.close))
                }
            }
        },
        dismissButton = {
            if (retryAllowed) {
                TextButton(onClick = dismissOnce) {
                    Text(stringResource(R.string.close))
                }
            }
        }
    )
}


