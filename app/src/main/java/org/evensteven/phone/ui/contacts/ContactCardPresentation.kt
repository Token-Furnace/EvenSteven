package org.evensteven.phone.ui.contacts

import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.CallIdentityMatcher
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.sip.VideoButtonEligibility
import org.evensteven.phone.sip.VideoButtonState
import org.evensteven.phone.sip.videoButtonEligibility

/** Whether the card edits an existing contact or would create a new one. */
enum class ContactEditMode { EDIT_EXISTING, ADD_NEW }

/** Transport kind of a line option shown on the contact card. */
enum class ContactLineKind { SIM, SIP }

/**
 * Presentation-ready line option. Built from model types only.
 *
 * SIM: [subtitle] is the SIM phone number when not blank, else null;
 * [registrationState] and [sipAddress] are null.
 * SIP: [subtitle] is null; [sipAddress] is `username@domain` built exactly
 * from the raw parts, even when a part is blank.
 */
data class ContactLineOption(
    val lineId: CallLineId,
    val kind: ContactLineKind,
    val title: String,
    val subtitle: String?,
    val registrationState: RegistrationState? = null,
    val sipAddress: String? = null,
    // Issue #750 Part B slice 5: per-account video permission (SIP only;
    // SIM options always false).
    val videoEnabled: Boolean = false
)

/** A history record with its legacy display flag: [showDuration] = `record.durationSec > 0`. */
data class ContactHistoryEntry(
    val record: UnifiedCallRecord,
    val showDuration: Boolean
)

/**
 * Everything [ContactCardSheet] needs to render, derived without Android/Compose.
 *
 * Boundaries are preserved exactly: [displayName] is `contact.name` with no
 * fallback. History uses the transport-aware [CallIdentityMatcher] on
 * [displayNumber] (main #113); [ContactHistoryLookup] is retained as the
 * legacy digits-only lookup.
 */
data class ContactCardUiState(
    val displayName: String,
    val displayNumber: String,
    val initialChar: String,
    val hasPhotoUri: Boolean,
    val editMode: ContactEditMode,
    val lineOptions: List<ContactLineOption>,
    val showLineSection: Boolean,
    val history: List<ContactHistoryEntry>
)

/**
 * Legacy recent-history lookup, preserved exactly.
 *
 * Uses [contactDigitsOnly] AS GIVEN (stale values are not recomputed):
 * below 4 chars there is no history; otherwise the last 9 chars must be a
 * suffix of each record's search digits. Order and duplicates are preserved.
 */
object ContactHistoryLookup {
    fun historyFor(
        contactDigitsOnly: String,
        recentHistory: List<UnifiedCallRecord>,
        limit: Int = 3
    ): List<UnifiedCallRecord> {
        if (contactDigitsOnly.length < 4) return emptyList()
        val suffix = contactDigitsOnly.takeLast(9)
        return recentHistory
            .filter { rec -> DeviceContact.searchDigits(rec.remoteNumber).endsWith(suffix) }
            .take(limit)
    }
}

/** Builds [ContactCardUiState] and line options from model types only. */
object ContactCardPresentation {

    fun from(
        contact: DeviceContact,
        lines: AvailableLinesSnapshot,
        recentHistory: List<UnifiedCallRecord>
    ): ContactCardUiState {
        val options = lineOptionsFor(lines)
        return ContactCardUiState(
            displayName = contact.name,
            displayNumber = contact.number,
            initialChar = contact.initialChar,
            hasPhotoUri = !contact.photoUri.isNullOrBlank(),
            editMode = if (contact.contactId != null) {
                ContactEditMode.EDIT_EXISTING
            } else {
                ContactEditMode.ADD_NEW
            },
            lineOptions = options,
            showLineSection = lines.sims.isNotEmpty() || lines.enabledSips.isNotEmpty(),
            // Landed on main (#113): transport-aware identity matching, no
            // suffix joins. ContactHistoryLookup above remains the legacy pure
            // lookup; the card itself now uses the same matcher as recents.
            history = CallIdentityMatcher.historyFor(
                contactNumber = contact.number,
                calls = recentHistory,
                limit = 3,
                source = contact.sourceCall
            ).map { rec ->
                ContactHistoryEntry(record = rec, showDuration = rec.durationSec > 0)
            }
        )
    }

    /**
     * SIMs in order, then enabled SIPs in order. Duplicates are preserved;
     * disabled SIPs are excluded.
     */
    fun lineOptionsFor(lines: AvailableLinesSnapshot): List<ContactLineOption> {
        val simOptions = lines.sims.map { sim ->
            ContactLineOption(
                lineId = sim.id,
                kind = ContactLineKind.SIM,
                title = sim.effectiveLabel,
                subtitle = if (sim.phoneNumber.isNotBlank()) sim.phoneNumber else null,
                registrationState = null,
                sipAddress = null
            )
        }
        val sipOptions = lines.enabledSips.map { sip ->
            ContactLineOption(
                lineId = sip.id,
                kind = ContactLineKind.SIP,
                title = sip.effectiveLabel,
                subtitle = null,
                registrationState = sip.registrationState,
                sipAddress = sip.username + '@' + sip.domain,
                videoEnabled = sip.videoEnabled
            )
        }
        return simOptions + sipOptions
    }

    /**
     * Issue #750 Part B slice 5: video-button eligibility for one contact
     * line option. SIM options never show a video button; SIP options
     * follow the shared predicate with this line as the selected account.
     */
    fun contactVideoEligibility(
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
