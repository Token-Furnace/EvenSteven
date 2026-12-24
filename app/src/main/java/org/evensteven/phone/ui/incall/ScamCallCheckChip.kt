package org.evensteven.phone.ui.incall

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
 */
@Composable
internal fun ScamCallCheckChip(call: UnifiedCallInfo) {
    val browser = LocalUriHandler.current
    val verdict = call.scamVerdict
    val canonical = ScamCallCheckSurface.validatedCanonical(verdict?.canonicalUrl)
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
                            runCatching { browser.openUri(canonical) }
                        }
                        // Semantics after clickable so label+role land on the
                        // clickable node itself; contentDescription exactly once,
                        // single Role.Button here, no duplicate spoken label.
                        .semantics { contentDescription = attribution; role = Role.Button }
                )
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
