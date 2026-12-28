package org.evensteven.phone.ui.incall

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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.ScamCallCheckVerdict
import org.evensteven.phone.model.UnifiedCallInfo

/** Provider risk.level value the chip acts on; anything else shows nothing. */
const val SCAM_RISK_SUSPICIOUS = "suspicious"

/**
 * ES-PEI23 ScamCallCheck warning chip, shown only while that same call rings
 * with a suspicious verdict (gated by the caller).
 * - headline only for risk.level suspicious;
 * - community reports line from the actual count, plurals; 0/absent omit;
 * - attribution line "Powered by ScamCallCheck" exactly once (plain text,
 *   never auto-opens anything).
 *
 * Verdict liveness: the phase gate clears the chip the moment the call leaves
 * INCOMING (answered, ended, swapped), and the verdict rides the callId-bound
 * call info so the next call starts clean.
 */
@Composable
internal fun ScamCallCheckChip(call: UnifiedCallInfo) {
    val verdict = call.scamVerdict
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
                text = stringResource(R.string.spam_chip_headline),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("scam_check_headline")
            )
            val count = verdict?.reportCount
            if (count != null && count > 0) {
                Text(
                    text = pluralStringResource(R.plurals.spam_chip_reports, count, count),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("scam_check_reports")
                )
            }
            Spacer(Modifier.height(2.dp))
            val attribution = stringResource(R.string.spam_chip_attribution)
            Text(
                text = attribution,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .testTag("scam_check_attribution")
                    .semantics { contentDescription = attribution }
            )
        }
    }
}

/** Chip shows only while that same call rings and risk.level is suspicious. */
internal fun scamChipVisible(verdict: ScamCallCheckVerdict?, phase: CallPhase): Boolean =
    verdict != null && verdict.riskLevel == SCAM_RISK_SUSPICIOUS && phase == CallPhase.INCOMING

/** Count line shows only for a positive actual count; 0/absent omit it. */
internal fun reportCountLineShown(reportCount: Int?): Boolean = reportCount != null && reportCount > 0