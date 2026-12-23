package org.evensteven.phone.ui.incall

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.evensteven.phone.R
import org.evensteven.phone.model.UnifiedCallInfo

/**
 * ES-PEI23 compact-landscape accessible warning: text equivalent of the
 * ScamCallCheck chip lines, carried as one contentDescription so TalkBack
 * still announces the warning while the visual chip is skipped; zero-size
 * bounds never displace the answer/decline controls.
 */
@Composable
internal fun scamCheckWarningContentDescription(call: UnifiedCallInfo): String {
    val verdict = call.scamVerdict
    val headline = stringResource(R.string.scam_call_check_headline)
    val count = verdict?.reportCount
    val reports = if (count != null && count > 0) {
        pluralStringResource(R.plurals.scam_call_check_reports, count, count)
    } else {
        null
    }
    val attribution = stringResource(R.string.scam_call_check_attribution)
    return listOfNotNull(headline, reports, attribution).joinToString("\n")
}
