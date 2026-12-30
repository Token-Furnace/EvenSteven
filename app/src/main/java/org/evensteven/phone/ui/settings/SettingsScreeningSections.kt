package org.evensteven.phone.ui.settings

import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningConfig
import org.evensteven.phone.screening.ScreeningRules
import org.evensteven.phone.screening.CountryPhoneReader

/**
 * Immutable inputs for the call-screening settings block (#36). Mirrors the
 * persisted screening config fields this UI edits; foreignPrefixes stay
 * storage/logic-only and are never shown here.
 */
internal data class ScreeningSectionState(
    val enabled: Boolean,
    val rejectUnknown: Boolean,
    val rejectWithheld: Boolean,
    val explicitDeny: Set<String>,
    val explicitAllow: Set<String>,
    val allowedCountries: Set<String> = emptySet(),
    val rejectScamCodes: Boolean = false,
    val scamCodeExceptions: Set<String> = emptySet(),
    /** The online lookup is on for all lines. */
    val lookupOn: Boolean = false,
    val severalLines: Boolean = false
)

/** The position of a block switch: on when [rule] refuses calls on all lines. */
internal fun ScreeningActions.rejectsOnAllLines(rule: CallRule): Boolean =
    actionFor(ScreeningActions.ALL_LINES, rule) == CallAction.REJECT

/** Moves a block switch. A switch that already stands there keeps a milder action the user chose. */
internal fun ScreeningConfig.rejectingOnAllLines(rule: CallRule, on: Boolean): ScreeningConfig =
    if (actions.rejectsOnAllLines(rule) == on) {
        this
    } else {
        copy(actions = actions.with(ScreeningActions.ALL_LINES, rule, if (on) CallAction.REJECT else CallAction.OFF))
    }

/**
 * Saves the country picker. Countries only start to refuse, or stop, when the rule
 * itself starts or stops; changing the list keeps the action the user chose for it.
 */
internal fun ScreeningConfig.withCountries(choice: CountryChoice): ScreeningConfig {
    val changed = copy(allowedCountries = choice.storedCountries, scamCodeExceptions = choice.scamCodeExceptions)
        .rejectingOnAllLines(CallRule.SCAM_CODE, choice.blockScamCodes)
    return if (allowedCountries.isEmpty() == choice.storedCountries.isEmpty()) {
        changed
    } else {
        changed.rejectingOnAllLines(CallRule.COUNTRY, choice.storedCountries.isNotEmpty())
    }
}

/**
 * Canonical identity for mutual exclusion, using the same rule as the
 * screening matcher: `ScreeningRules.normalize()` (ASCII digits only,
 * so Unicode digits never match caller digits) followed by
 * `ScreeningRules.canonicalNumber()` (NANP country-code folding, so
 * `1-519-555-1234`, `+15195551234`, and `5195551234` are one entry).
 * When [regionIso] is known the match is country aware through the shared
 * [CountryPhoneReader] (national <-> +CC forms equate per country, both
 * directions, never cross-country folded); without a region the legacy
 * NANP fold is preserved and ambiguous national numbers stay separate.
 */
internal fun screeningNumberKey(entry: String, regionIso: String? = null): String =
    CountryPhoneReader.phoneText(entry)?.let { ScreeningRules.canonicalNumber(it, regionIso) }.orEmpty()

/** Only phone numbers can be screened. Names and SIP addresses are refused, even
 * with digits in them: `alice2` read as a number would block extension 2.
 */
internal fun canScreenNumber(entry: String): Boolean =
    CountryPhoneReader.phoneText(entry.replace(",", "")) != null

internal fun isNumberBlocked(deny: Set<String>, number: String, regionIso: String? = null): Boolean =
    canScreenNumber(number) && deny.any { screeningNumberKey(it, regionIso) == screeningNumberKey(number, regionIso) }

/**
 * The deny and allow lists after blocking or allowing [text], or null when it
 * cannot be screened. The number leaves the other list. Entries are stored as
 * typed, without commas, because the saved form is comma-joined. Comparison is
 * country aware when [regionIso] is known, matching call screening.
 */
internal fun withScreenedNumber(
    deny: Set<String>,
    allow: Set<String>,
    text: String,
    block: Boolean,
    regionIso: String? = null,
): Pair<Set<String>, Set<String>>? {
    if (!canScreenNumber(text)) return null
    val entry = text.trim().replace(",", "")
    val key = screeningNumberKey(entry, regionIso)
    fun Set<String>.without() = filterNot { screeningNumberKey(it, regionIso) == key }.toSet()
    return if (block) deny.without() + entry to allow.without() else deny.without() to allow.without() + entry
}

/**
 * Call-screening policy block (#36). All writes go through the sheet
 * callbacks, which copy them onto the current persisted config
 * (replace-all); this composable never builds a config itself. Per-number
 * allow/block lists are mutually exclusive: adding an entry removes any
 * digits-equal entry from the other list. Sub-toggles are shown only while
 * screening is enabled. The number lists always show, because blocked
 * numbers are blocked even while it is off.
 */
@Composable
internal fun ScreeningSettingsSection(
    state: ScreeningSectionState,
    onSetScreeningEnabled: (Boolean) -> Unit,
    onSetScreeningRejectUnknown: (Boolean) -> Unit,
    onSetScreeningRejectWithheld: (Boolean) -> Unit,
    onSetScreeningRules: (deny: Set<String>, allow: Set<String>) -> Unit,
    onPickCountries: () -> Unit,
    onSetPerLine: () -> Unit,
    onSetScreeningLookup: (Boolean) -> Unit,
    roleMissing: Boolean = false,
    onRequestScreeningRole: () -> Unit = {},
    /** ISO country of this phone, to read numbers without a `+` (country aware block/allow). */
    regionIso: String? = null,
) {
    var numberText by remember { mutableStateOf("") }
    var askingLookup by rememberSaveable { mutableStateOf(false) }

    fun submit(block: Boolean) {
        val (deny, allow) = withScreenedNumber(state.explicitDeny, state.explicitAllow, numberText, block, regionIso) ?: return
        // Positional: named arguments are prohibited for function types.
        onSetScreeningRules(deny, allow)
        numberText = ""
    }

    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(Modifier.height(14.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Rounded.Security,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        SettingsSectionHeader(title = stringResource(R.string.screening_section_title))
    }
    Spacer(Modifier.height(8.dp))

    SettingsSwitchRow(
        title = stringResource(R.string.screening_enable_title),
        subtitle = stringResource(R.string.screening_enable_subtitle),
        checked = state.enabled,
        onCheckedChange = onSetScreeningEnabled
    )

    // Said next to the switch: the role card is far up the sheet (#957).
    if ((state.enabled || state.explicitDeny.isNotEmpty()) && roleMissing) {
        Text(
            text = stringResource(R.string.screening_role_missing),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
        )
        TextButton(onClick = onRequestScreeningRole, modifier = Modifier.testTag("screening_role_missing_action")) {
            Text(stringResource(R.string.screening_role_action))
        }
    }

    Text(
        text = stringResource(R.string.screening_disclaimer),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    if (state.enabled) {
        Spacer(Modifier.height(6.dp))
        SettingsSwitchRow(
            title = stringResource(R.string.screening_contacts_only_title),
            subtitle = stringResource(R.string.screening_contacts_only_subtitle),
            checked = state.rejectUnknown,
            onCheckedChange = onSetScreeningRejectUnknown
        )
        SettingsSwitchRow(
            title = stringResource(R.string.screening_reject_withheld_title),
            subtitle = stringResource(R.string.screening_reject_withheld_subtitle),
            checked = state.rejectWithheld,
            onCheckedChange = onSetScreeningRejectWithheld
        )
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onPickCountries)
                .testTag("screening_countries_row")
                .padding(vertical = 10.dp)
        ) {
            Text(stringResource(R.string.screening_countries_title), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = countryChoiceSummary(state.allowedCountries),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onSetPerLine)
                .testTag("screening_per_line_row")
                .padding(vertical = 10.dp)
        ) {
            Text(stringResource(R.string.screening_per_line_title), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = stringResource(R.string.screening_per_line_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        SettingsSwitchRow(
            title = stringResource(R.string.screening_lookup_title),
            subtitle = stringResource(R.string.screening_lookup_subtitle),
            checked = state.lookupOn,
            // Turning it off needs no question.
            onCheckedChange = { on -> if (on) askingLookup = true else onSetScreeningLookup(false) },
            testTag = "screening_lookup_row"
        )
    }
    if (askingLookup && state.enabled) {
        ScreeningLookupConsentDialog(
            severalLines = state.severalLines,
            onConfirm = {
                onSetScreeningLookup(true)
                askingLookup = false
            },
            onDismiss = { askingLookup = false }
        )
    }

    Spacer(Modifier.height(10.dp))
    OutlinedTextField(
        value = numberText,
        onValueChange = { numberText = it },
        label = { Text(stringResource(R.string.screening_number_hint)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(8.dp))
    // Enabled exactly when submit() would accept the entry (no dead clicks).
    val canSubmitNumber = canScreenNumber(numberText)
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(
            onClick = { submit(block = true) },
            enabled = canSubmitNumber
        ) {
            Text(stringResource(R.string.screening_block_number))
        }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(
            onClick = { submit(block = false) },
            enabled = canSubmitNumber
        ) {
            Text(stringResource(R.string.screening_allow_number))
        }
    }

    ScreeningNumberList(
        title = stringResource(R.string.screening_blocked_title),
        entries = state.explicitDeny.sorted(),
        onRemove = { entry ->
            onSetScreeningRules(state.explicitDeny - entry, state.explicitAllow)
        }
    )
    ScreeningNumberList(
        title = stringResource(R.string.screening_allowed_title),
        entries = state.explicitAllow.sorted(),
        onRemove = { entry ->
            onSetScreeningRules(state.explicitDeny, state.explicitAllow - entry)
        }
    )
}

/**
 * Immutable inputs for the SMS-screening settings block (#448). Mirrors
 * [ScreeningSectionState] minus the per-number lists: SMS blocked/allowed
 * numbers are shared with call screening (read-time union), so there is no
 * SMS number editor — the call section edits the shared lists.
 */
internal data class SmsScreeningSectionState(
    val enabled: Boolean,
    val rejectUnknown: Boolean,
    val rejectWithheld: Boolean,
    val savedSendersOnly: Boolean,
)

/**
 * SMS-screening policy block (#448). All writes go through the sheet
 * callbacks, which copy them onto the current persisted config
 * (replace-all); this composable never builds a config itself. The
 * rejectUnknown/rejectWithheld toggles show only while SMS screening is
 * enabled; the disclaimer and the saved-senders-only alert switch always
 * show (the alert preference is independent of screening). There is no
 * SMS number editor: blocked/allowed numbers are shared with call
 * screening — the hint says to edit them in the Call screening section.
 */
@Composable
internal fun SmsScreeningSettingsSection(
    state: SmsScreeningSectionState,
    onSetSmsScreeningEnabled: (Boolean) -> Unit,
    onSetSmsScreeningRejectUnknown: (Boolean) -> Unit,
    onSetSmsScreeningRejectWithheld: (Boolean) -> Unit,
    onSetSmsSavedSendersOnly: (Boolean) -> Unit,
) {
    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(Modifier.height(14.dp))

    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Rounded.Security,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        SettingsSectionHeader(title = stringResource(R.string.sms_screening_section_title))
    }
    Spacer(Modifier.height(8.dp))

    SettingsSwitchRow(
        title = stringResource(R.string.sms_screening_enable_title),
        subtitle = stringResource(R.string.sms_screening_enable_subtitle),
        checked = state.enabled,
        onCheckedChange = onSetSmsScreeningEnabled
    )

    Text(
        text = stringResource(R.string.sms_screening_disclaimer),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    SettingsSwitchRow(
        title = stringResource(R.string.sms_saved_senders_only_title),
        subtitle = stringResource(R.string.sms_saved_senders_only_subtitle),
        checked = state.savedSendersOnly,
        onCheckedChange = onSetSmsSavedSendersOnly
    )

    if (state.enabled) {
        Spacer(Modifier.height(6.dp))
        SettingsSwitchRow(
            title = stringResource(R.string.sms_screening_reject_unknown_title),
            subtitle = stringResource(R.string.sms_screening_reject_unknown_subtitle),
            checked = state.rejectUnknown,
            onCheckedChange = onSetSmsScreeningRejectUnknown
        )
        SettingsSwitchRow(
            title = stringResource(R.string.sms_screening_reject_withheld_title),
            subtitle = stringResource(R.string.sms_screening_reject_withheld_subtitle),
            checked = state.rejectWithheld,
            onCheckedChange = onSetSmsScreeningRejectWithheld
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.sms_screening_shared_lists_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ScreeningNumberList(title: String, entries: List<String>, onRemove: (String) -> Unit) {
    if (entries.isEmpty()) return
    Spacer(Modifier.height(12.dp))
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Medium
    )
    Spacer(Modifier.height(4.dp))
    Column {
        entries.forEach { entry ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = entry,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { onRemove(entry) }) {
                    Text(stringResource(R.string.remove))
                }
            }
        }
    }
}
