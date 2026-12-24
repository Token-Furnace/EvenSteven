package org.evensteven.phone.ui.incall

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.diagnostics.EvenStevenEvents
import org.evensteven.phone.diagnostics.InCallTags
import org.evensteven.phone.model.ScamCallCheckVerdict
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.scamcheck.ScamCallCheckSurface

/**
 * ES-PEI23 ScamCallCheck warning chip, Steve-approved three lines, shown only
 * while that same call rings with a suspicious verdict (gated by the caller).
 * - headline only for risk.level suspicious;
 * - community reports line from the actual count, plurals; 0/absent omit;
 * - attribution line, tappable only after canonical validation
 *   (https + scamcallcheck.com exactly); http downgrade, lookalike host or
 *   missing field render plain text, never tappable, nothing auto-opens.
 *
 * ES-PEI23 REVIEW obs1 informed handoff: the attribution tap never opens the
 * browser by itself. The tap records the attribution press, freezes the
 * verdict snapshot plus canonical URL AT TAP and opens a confirm dialog
 * disclosing destination scamcallcheck.com, the number digits in the URL and
 * the provider sharing notice (same pattern as the manual-report
 * ReportScamCallCheckDialog). Confirm revalidates the frozen snapshot against
 * the live call and opens the frozen URL in the browser only; verdict
 * withdrawn/changed, call ended or swapped before confirm auto-dismisses the
 * dialog with NO open - a fresh tap per call is required. Cancel or back sends
 * nothing and nothing auto-opens. Dialog state is keyed per call instance so a
 * pending dialog never carries into another call and both layouts (compact
 * overlay, in-flow) bind the same snapshot.
 */
@Composable
internal fun ScamCallCheckChip(call: UnifiedCallInfo) {
    val browser = LocalUriHandler.current
    val verdict = call.scamVerdict
    val canonical = ScamCallCheckSurface.validatedCanonical(verdict?.canonicalUrl)
    // KEYED by the call instance: swapping calls rekeys the state null, so a
    // pending dialog never carries call A into call B.
    var tap by remember(call.callId) { mutableStateOf<HandoffTap?>(null) }
    // Invalidation watches the canonical gate OUTSIDE the non-null branch too:
    // a null-canonical gap (verdict withdrawn, null URL restored) or any verdict/
    // call/phase transition resets the pending handoff state, so the dialog can
    // never reappear without a fresh tap once the attribution is back.
    LaunchedEffect(tap, call.callId, call.scamVerdict, call.phase, canonical) {
        val pending = tap
        if (pending != null && !handoffStillValid(pending, call, canonical)) tap = null
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.18f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("incoming_scam_check_warning")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            Text(
                text = stringResource(R.string.scam_call_check_headline),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("scam_check_headline")
            )
            val count = verdict?.reportCount
            if (count != null && count > 0) {
                Text(
                    text = pluralStringResource(R.plurals.scam_call_check_reports, count, count),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("scam_check_reports")
                )
            }
            Spacer(Modifier.height(2.dp))
            val attribution = stringResource(R.string.scam_call_check_attribution)
            if (canonical != null) {
                Text(
                    text = attribution,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .testTag("scam_check_attribution")
                        .clickable {
                            EvenStevenEvents.press(InCallTags.SCAM_CHECK_ATTRIBUTION)
                            // Freeze the verdict snapshot plus canonical URL AT
                            // TAP: recomposition never substitutes digits at
                            // confirm time.
                            tap = HandoffTap(call.callId, verdict, canonical)
                        }
                        // Semantics after clickable so label+role land on the
                        // clickable node itself; contentDescription exactly once,
                        // single Role.Button here, no duplicate spoken label.
                        .semantics { contentDescription = attribution; role = Role.Button }
                )
                val pending = tap
                if (pending != null && handoffStillValid(pending, call, canonical)) {
                    ScamCallCheckHandoffDialog(
                        canonical = pending.canonical,
                        onConfirm = {
                            EvenStevenEvents.press(InCallTags.SCAM_CHECK_DIALOG_CONFIRM)
                            val frozen = tap
                            if (frozen != null && handoffStillValid(frozen, call, canonical)) {
                                runCatching { browser.openUri(frozen.canonical) }
                            }
                            tap = null
                        },
                        onCancel = {
                            EvenStevenEvents.press(InCallTags.SCAM_CHECK_DIALOG_CANCEL)
                            tap = null
                        },
                        onDismiss = { tap = null }
                    )
                }
            } else {
                Text(
                    text = attribution,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("scam_check_attribution_plain")
                )
            }
        }
    }
}

/**
 * Tap-frozen informed-handoff snapshot (ES-PEI23 REVIEW obs1 integration risk):
 * the verdict instance plus canonical URL captured AT TAP, never substituted by
 * recomposition before confirm.
 */
private class HandoffTap(
    val callId: String,
    val verdict: ScamCallCheckVerdict?,
    val canonical: String,
)

/**
 * Fail-closed revalidation of the frozen snapshot against the live call and the
 * current canonical gate. Any mismatch (verdict withdrawn or changed, null URL
 * restored or canonical transition, call ended, answered or swapped to another
 * call) invalidates the pending handoff: the dialog auto-dismisses and confirm
 * opens nothing - a fresh tap is required.
 */
private fun handoffStillValid(tap: HandoffTap, call: UnifiedCallInfo, canonicalNow: String?): Boolean {
    if (call.callId != tap.callId) return false
    if (canonicalNow == null || canonicalNow != tap.canonical) return false
    val current = call.scamVerdict
    if (current == null || current != tap.verdict) return false
    if (!ScamCallCheckSurface.chipVisible(current, call.phase)) return false
    return true
}

/**
 * ES-PEI23 REVIEW obs1 informed-handoff confirm dialog, same pattern as the
 * manual-report ReportScamCallCheckDialog: destination scamcallcheck.com plus
 * the number digits inside the web address (URL) and the provider sharing
 * notice. Confirm opens the device browser only - nothing untrusted rendered
 * in-app; cancel and back send nothing.
 */
@Composable
private fun ScamCallCheckHandoffDialog(
    canonical: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.scam_call_check_handoff_title)) },
        text = {
            Text(
                text = stringResource(R.string.scam_call_check_handoff_affordance, canonical)
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("scam_check_handoff_open")
            ) {
                Text(stringResource(R.string.scam_call_check_handoff_open))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onCancel,
                modifier = Modifier.testTag("scam_check_handoff_cancel")
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
