package org.evensteven.phone.ui.settings

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.evensteven.phone.R
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.evensteven.phone.screening.ScreeningRules

/** A line the user can set apart; [key] is its ring-settings key. */
internal data class ScreeningLine(val key: String, val label: String)

/** A spam list the user added, by the name shown. */
internal data class ScreeningList(val rule: CallRule, val name: String)

/** The rows of the screen, in display order. */
internal fun perLineRules(spamLists: List<ScreeningList>): List<CallRule> =
    listOf(CallRule.HIDDEN, CallRule.SCAM_CODE, CallRule.COUNTRY, CallRule.NOT_CONTACT) +
        spamLists.map { it.rule } + LOOKUP_RULE

/** One entry of the action list. [action] null means "same as all lines". */
internal data class ActionOption(val action: CallAction?, val selected: Boolean)

/** "Not in contacts" for all lines leaves SIP lines alone, so such a line has nothing to follow. */
private fun followsAllLines(line: String, rule: CallRule): Boolean =
    line != ScreeningActions.ALL_LINES && !(rule == CallRule.NOT_CONTACT && RingAccountKeys.isSip(line))

/** What the user can choose for [rule] on [line]. Before Android 10 a SIM call cannot be silenced. */
internal fun actionOptions(
    line: String,
    rule: CallRule,
    actions: ScreeningActions,
    sdk: Int = Build.VERSION.SDK_INT,
): List<ActionOption> {
    val follows = followsAllLines(line, rule)
    val own = actions.choices[line]?.get(rule)
    // actionOn is what really applies: a stored choice that a lookup cannot have counts as off.
    val chosen = if (follows && own == null) null else ScreeningRules.actionOn(line, rule, actions)
    val possible = CallAction.entries.filter { action ->
        // Only "don't look up" next to "same as all lines": the main switch turns the lookup on.
        if (rule.isLookup) return@filter action == CallAction.OFF
        !action.isSilent || !RingAccountKeys.isSim(line) || sdk >= Build.VERSION_CODES.Q || action == chosen
    }
    return (if (follows) listOf<CallAction?>(null) else emptyList<CallAction?>()).plus(possible)
        .map { ActionOption(it, it == chosen) }
}

@get:StringRes
internal val CallAction.label: Int
    get() = when (this) {
        CallAction.OFF -> R.string.screening_action_off
        CallAction.WARN -> R.string.screening_action_warn
        CallAction.TONE -> R.string.screening_action_tone
        CallAction.SILENT_NOTIFY -> R.string.screening_action_silent_notify
        CallAction.SILENT -> R.string.screening_action_silent
        CallAction.REJECT -> R.string.screening_action_reject
    }

@Composable
private fun ruleTitle(rule: CallRule, spamLists: List<ScreeningList>): String = when (rule) {
    CallRule.HIDDEN -> stringResource(R.string.screening_rule_hidden)
    CallRule.SCAM_CODE -> stringResource(R.string.screening_rule_scam)
    CallRule.COUNTRY -> stringResource(R.string.screening_rule_country)
    CallRule.NOT_CONTACT -> stringResource(R.string.screening_rule_not_contact)
    LOOKUP_RULE -> stringResource(R.string.screening_lookup_title)
    else -> spamLists.firstOrNull { it.rule == rule }?.name.orEmpty()
}

@Composable
private fun optionLabel(action: CallAction?, rule: CallRule, actions: ScreeningActions): String =
    // A lookup has two choices: to follow all lines, which look up while the row shows, or to stay out.
    if (rule.isLookup) {
        stringResource(
            if (action == CallAction.OFF) R.string.screening_lookup_action_off
            else R.string.screening_lookup_action_warn
        )
    } else if (action != null) {
        stringResource(action.label)
    } else {
        stringResource(
            R.string.screening_same_as_all,
            stringResource(actions.actionFor(ScreeningActions.ALL_LINES, rule).label),
        )
    }

/**
 * What each kind of unwanted caller does, for all lines or for one SIM or SIP line
 * (#957). Every choice is saved at once through [onChoose].
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ScreeningPerLineDialog(
    lines: List<ScreeningLine>,
    actions: ScreeningActions,
    spamLists: List<ScreeningList>,
    allowedCountries: Set<String>,
    isDefaultDialer: Boolean,
    toneSummary: String,
    onChoose: (line: String, rule: CallRule, action: CallAction?) -> Unit,
    onPickTone: () -> Unit,
    onDismiss: () -> Unit,
) {
    var chosenLine by rememberSaveable { mutableStateOf(ScreeningActions.ALL_LINES) }
    val rules = perLineRules(spamLists)
    var editingKey by rememberSaveable { mutableStateOf<String?>(null) }
    // A SIM can be taken out, or an account deleted, while this is open.
    val line = chosenLine.takeIf { key -> lines.any { it.key == key } } ?: ScreeningActions.ALL_LINES

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            modifier = Modifier.fillMaxSize().testTag("screening_per_line"),
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.screening_per_line_title)) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss, modifier = Modifier.testTag("screening_per_line_close")) {
                            Icon(Icons.Rounded.Close, stringResource(R.string.close))
                        }
                    },
                )
            },
        ) { padding ->
            LazyColumn(
                Modifier.padding(padding).fillMaxSize().testTag("screening_per_line_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                item(key = "lines") {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val all = ScreeningLine(ScreeningActions.ALL_LINES, stringResource(R.string.screening_all_lines))
                        (listOf(all) + lines).forEach { choice ->
                            FilterChip(
                                modifier = Modifier.testTag("screening_line_${choice.key}"),
                                selected = line == choice.key,
                                onClick = { chosenLine = choice.key },
                                label = { Text(choice.label) },
                            )
                        }
                    }
                    if (RingAccountKeys.isSim(line) && !isDefaultDialer) {
                        Text(
                            stringResource(R.string.screening_per_line_sim_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(rules.filter { !it.isLookup || lookupRowShown(line, actions) }, key = { it.key }) { rule ->
                    val chosen = actionOptions(line, rule, actions).firstOrNull { it.selected }?.action
                    val note = when {
                        rule == CallRule.COUNTRY && allowedCountries.isEmpty() ->
                            stringResource(R.string.screening_per_line_country_note)
                        rule == CallRule.NOT_CONTACT && line == ScreeningActions.ALL_LINES ->
                            stringResource(R.string.screening_per_line_contacts_note)
                        rule.isSpamList -> stringResource(R.string.spam_lists_title)
                        else -> null
                    }
                    PerLineChoiceRow(
                        Modifier
                            .fillMaxWidth()
                            .clickable { editingKey = rule.key }
                            .testTag("screening_rule_${rule.key}")
                            .padding(vertical = 10.dp)
                    ) {
                        Text(ruleTitle(rule, spamLists), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            optionLabel(chosen, rule, actions),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        note?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                item(key = "tone") {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    PerLineChoiceRow(
                        Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onPickTone)
                            .testTag("screening_tone_row")
                            .padding(vertical = 10.dp)
                    ) {
                        Text(stringResource(R.string.screening_tone_title), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            toneSummary,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }

    rules.firstOrNull { it.key == editingKey && (!it.isLookup || lookupRowShown(line, actions)) }?.let { rule ->
        AlertDialog(
            onDismissRequest = { editingKey = null },
            title = { Text(ruleTitle(rule, spamLists)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    actionOptions(line, rule, actions).forEach { option ->
                        val optionKey = option.action?.key ?: "same"
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("screening_action_$optionKey")
                                .selectable(option.selected, role = Role.RadioButton) {
                                    onChoose(line, rule, option.action)
                                    editingKey = null
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                option.selected,
                                onClick = null,
                                Modifier.padding(12.dp).testTag("screening_action_radio"),
                            )
                            Text(optionLabel(option.action, rule, actions))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { editingKey = null }, modifier = Modifier.testTag("screening_action_cancel")) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun PerLineChoiceRow(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), content = content)
        Icon(Icons.Rounded.ArrowDropDown, contentDescription = null)
    }
}
