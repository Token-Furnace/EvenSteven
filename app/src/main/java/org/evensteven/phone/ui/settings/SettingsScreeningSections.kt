package org.evensteven.phone.ui.settings

import org.evensteven.phone.telecom.homeCountry
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.screening.ScreeningRules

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
    val scamCodeExceptions: Set<String> = emptySet()
)

/**
 * Canonical identity for mutual exclusion, using the same rule as the
 * screening matcher: `ScreeningRules.normalize()` (ASCII digits only,
 * so Unicode digits never match caller digits) followed by
 * `ScreeningRules.canonicalNumber()` (NANP country-code folding, so
 * `1-519-555-1234`, `+15195551234`, and `5195551234` are one entry).
 */
internal fun screeningNumberKey(entry: String): String =
    ScreeningRules.canonicalNumber(ScreeningRules.normalize(entry))

/**
 * Call-screening policy block (#36). All writes go through the sheet
 * callbacks, which copy them onto the current persisted config
 * (replace-all); this composable never builds a config itself. Per-number
 * allow/block lists are mutually exclusive: adding an entry removes any
 * digits-equal entry from the other list. Sub-toggles and the editor are
 * shown only while screening is enabled; the disclaimer always shows.
 */
@Composable
internal fun ScreeningSettingsSection(
    state: ScreeningSectionState,
    onSetScreeningEnabled: (Boolean) -> Unit,
    onSetScreeningRejectUnknown: (Boolean) -> Unit,
    onSetScreeningRejectWithheld: (Boolean) -> Unit,
    onSetScreeningRules: (deny: Set<String>, allow: Set<String>) -> Unit,
    onSetScreeningCountries: (CountryChoice) -> Unit
) {
    var numberText by remember { mutableStateOf("") }

    fun submit(block: Boolean) {
        // Entries are stored trimmed as entered; commas are dropped because
        // the persisted form is comma-joined. Entries without ASCII digits
        // can never match a caller, so they are ignored; SIP-shaped text
        // ('@') is ignored too — this editor is for cellular numbers, and
        // collapsing a URI to digits would silently block the wrong number.
        val entry = numberText.trim().replace(",", "")
        val key = screeningNumberKey(entry)
        if (key.isEmpty() || entry.contains('@')) return
        if (block) {
            // Positional: named arguments are prohibited for function types.
            onSetScreeningRules(
                state.explicitDeny + entry,
                state.explicitAllow.filterNot { screeningNumberKey(it) == key }.toSet()
            )
        } else {
            onSetScreeningRules(
                state.explicitDeny.filterNot { screeningNumberKey(it) == key }.toSet(),
                state.explicitAllow + entry
            )
        }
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
        var pickingCountries by remember { mutableStateOf(false) }
        Column(
            Modifier
                .fillMaxWidth()
                .clickable { pickingCountries = true }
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
        if (pickingCountries) {
            val context = LocalContext.current
            CountryPickerDialog(
                initial = CountryChoice.fromStored(
                    state.allowedCountries, state.rejectScamCodes, state.scamCodeExceptions
                ),
                homeCountry = remember(context) { homeCountry(context) },
                onSave = {
                    onSetScreeningCountries(it)
                    pickingCountries = false
                },
                onDismiss = { pickingCountries = false }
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
        val canSubmitNumber = screeningNumberKey(numberText.replace(",", "")).isNotEmpty() &&
            !numberText.contains('@')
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
