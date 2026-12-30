package org.evensteven.phone.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import org.evensteven.phone.R
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.ui.ring.RingAccountKeys

/** The online caller lookup (#958): each unsaved caller's number goes to ScamCallCheck. */
internal val LOOKUP_RULE = CallRule.lookup("scamcallcheck")

/** The main switch: the choice for all lines. */
internal fun ScreeningActions.lookupOnAllLines(): Boolean =
    actionFor(ScreeningActions.ALL_LINES, LOOKUP_RULE) == CallAction.WARN

/**
 * The main switch starts afresh both ways: on looks up every line, off stops it on every
 * line. Either way no line keeps its own "Don't look up".
 */
internal fun ScreeningActions.withLookup(on: Boolean): ScreeningActions =
    if (on) withoutLookups().with(ScreeningActions.ALL_LINES, LOOKUP_RULE, CallAction.WARN) else withoutLookups()

/**
 * "Actions per line" has the lookup only to leave single lines out, while the main
 * switch is on. A SIM known only by its slot never sends a number.
 */
internal fun lookupRowShown(line: String, actions: ScreeningActions): Boolean =
    actions.lookupOnAllLines() && line != ScreeningActions.ALL_LINES &&
        !line.startsWith(RingAccountKeys.SIM_SLOT_PREFIX)

/** Two or more lines that can look up. A SIM known only by its slot never does. */
internal fun severalLookupLines(lineKeys: List<String>): Boolean =
    lineKeys.count { !it.startsWith(RingAccountKeys.SIM_SLOT_PREFIX) } >= 2

@Composable
internal fun ScreeningLookupConsentDialog(severalLines: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("screening_lookup_consent"),
        title = { Text(stringResource(R.string.screening_lookup_consent_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.screening_lookup_consent_when))
                Column {
                    LookupDisclosureItem(stringResource(R.string.screening_lookup_consent_ip))
                    LookupDisclosureItem(stringResource(R.string.screening_lookup_consent_time))
                    LookupDisclosureItem(stringResource(R.string.screening_lookup_consent_app))
                }
                Text(stringResource(R.string.screening_lookup_consent_retention))
                if (severalLines) Text(stringResource(R.string.screening_lookup_consent_lines))
                Text(stringResource(R.string.screening_lookup_consent_warns))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("screening_lookup_confirm")) {
                Text(stringResource(R.string.screening_lookup_turn_on))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("screening_lookup_cancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun LookupDisclosureItem(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.display_separator_bullet).trim(), modifier = Modifier.clearAndSetSemantics {})
        Text(text)
    }
}
