package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.sip.VideoButtonEligibility
import org.evensteven.phone.sip.VideoButtonState
import org.evensteven.phone.sip.videoButtonEligibility

/**
 * Issue #750 Part B slice 5: video-button eligibility for one contact card
 * line option, kept app-side because the ui module cannot see sip-api.
 */
object ContactCardVideoEligibility {
    fun forLineOption(
        option: ContactLineOption,
        lines: AvailableLinesSnapshot
    ): VideoButtonEligibility {
        if (option.kind != ContactLineKind.SIP) {
            return VideoButtonEligibility(state = VideoButtonState.HIDDEN)
        }
        return videoButtonEligibility(
            hasVideoEnabledAccount = lines.sips.any { it.enabled && it.videoEnabled },
            selectedAccountOnline = option.registrationState == RegistrationState.REGISTERED,
            selectedAccountVideoCapable = option.videoEnabled,
        )
    }
}
