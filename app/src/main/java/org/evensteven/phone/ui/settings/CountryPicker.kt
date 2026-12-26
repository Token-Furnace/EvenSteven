package org.evensteven.phone.ui.settings

import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale
import org.evensteven.phone.R
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CountryGroup
import org.evensteven.phone.screening.OneRingScamCodes

/** What the picker edits. [countries] always holds ticked countries, so "everywhere" is all of them. */
data class CountryChoice(
    val countries: Set<String>,
    val blockScamCodes: Boolean,
    val scamCodeExceptions: Set<String>,
) {
    /** As saved: empty means everywhere, so countries added in a later version ring too. */
    val storedCountries: Set<String>
        get() = if (countries.containsAll(CallerCountry.all)) emptySet() else countries

    companion object {
        fun fromStored(allowed: Set<String>, blockScamCodes: Boolean, exceptions: Set<String>) =
            CountryChoice(allowed.ifEmpty { CallerCountry.all }, blockScamCodes, exceptions)
    }
}

/** Keeps unsaved ticks when Android recreates the screen. */
@Suppress("UNCHECKED_CAST")
private val countryChoiceSaver = listSaver<CountryChoice, Any>(
    save = { listOf(ArrayList(it.countries), it.blockScamCodes, ArrayList(it.scamCodeExceptions)) },
    restore = {
        CountryChoice((it[0] as List<String>).toSet(), it[1] as Boolean, (it[2] as List<String>).toSet())
    },
)

private val countryGroupsSaver = listSaver<Set<CountryGroup>, String>(
    save = { groups -> groups.map { it.name } },
    restore = { names -> names.map(CountryGroup::valueOf).toSet() },
)

internal val CANADA_AND_US = setOf("CA", "US")

/** Ready-made choices, in display order. Outside Canada and the US, "my country" comes along too. */
internal fun countryPresets(homeCountry: String?): List<Set<String>> = listOfNotNull(
    CallerCountry.all,
    homeCountry?.takeIf { it in CallerCountry.all && it !in CANADA_AND_US }?.let(::setOf),
    CANADA_AND_US,
    CountryGroup.NORTH_AMERICA.countries,
)

internal fun groupState(group: CountryGroup, ticked: Set<String>): ToggleableState {
    val count = group.countries.count { it in ticked }
    return when (count) {
        0 -> ToggleableState.Off
        group.countries.size -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }
}

/** Android's own translated name for an ISO country or a UN M49 area such as 029, Caribbean. */
internal fun regionName(code: String): String = Locale("", code).displayCountry

@Composable
internal fun countryChoiceSummary(allowed: Set<String>): String = when {
    allowed.isEmpty() -> stringResource(R.string.screening_countries_everywhere)
    allowed.size <= 2 -> allowed.map(::regionName).sorted().joinToString(" + ")
    allowed == CountryGroup.NORTH_AMERICA.countries -> regionName(CountryGroup.NORTH_AMERICA.unM49)
    else -> stringResource(R.string.screening_countries_count, allowed.size, CallerCountry.all.size)
}

/** What a search leaves on screen; Select all and Clear all change only these. */
internal fun shownCountries(names: Map<String, String>, query: String): Set<String> =
    names.filterValues { it.contains(query.trim(), ignoreCase = true) }.keys

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun CountryPickerDialog(
    initial: CountryChoice,
    homeCountry: String?,
    onSave: (CountryChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    var choice by rememberSaveable(stateSaver = countryChoiceSaver) { mutableStateOf(initial) }
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable(stateSaver = countryGroupsSaver) { mutableStateOf(emptySet<CountryGroup>()) }
    val names = remember { CallerCountry.all.associateWith(::regionName) }
    val shown = shownCountries(names, query)
    fun tick(codes: Set<String>, on: Boolean) {
        choice = choice.copy(countries = if (on) choice.countries + codes else choice.countries - codes)
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            modifier = Modifier.fillMaxSize().testTag("country_picker"),
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.screening_countries_title)) },
                    navigationIcon = {
                        IconButton(onClick = onDismiss, modifier = Modifier.testTag("country_picker_close")) {
                            Icon(Icons.Rounded.Close, stringResource(R.string.cancel))
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = { onSave(choice) },
                            enabled = choice.countries.isNotEmpty(),
                            modifier = Modifier.testTag("country_picker_save"),
                        ) { Text(stringResource(R.string.save)) }
                    },
                )
            },
        ) { padding ->
            LazyColumn(
                Modifier.padding(padding).fillMaxSize().testTag("country_picker_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                item(key = "presets") {
                    val presets = countryPresets(homeCountry)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        presets.forEachIndexed { index, preset ->
                            FilterChip(
                                modifier = Modifier.testTag("country_picker_preset_$index"),
                                selected = choice.countries == preset,
                                onClick = { choice = choice.copy(countries = preset) },
                                label = {
                                    Text(countryChoiceSummary(if (preset == CallerCountry.all) emptySet() else preset))
                                },
                            )
                        }
                        // Shows that the ticks below are the user's own; tapping it opens a place to start.
                        FilterChip(
                            modifier = Modifier.testTag("country_picker_preset_custom"),
                            selected = choice.countries !in presets,
                            onClick = {
                                query = ""
                                expanded = expanded + (CountryGroup.entries.firstOrNull { homeCountry in it.countries }
                                    ?: CountryGroup.NORTH_AMERICA)
                            },
                            label = { Text(stringResource(R.string.screening_countries_custom)) },
                        )
                    }
                    Text(
                        stringResource(
                            if (choice.countries.isEmpty()) R.string.screening_countries_pick_one
                            else R.string.screening_countries_note
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item(key = "tools") {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text(stringResource(R.string.screening_countries_search)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("country_picker_search"),
                    )
                    Row {
                        TextButton(
                            onClick = { tick(shown, true) },
                            enabled = shown.isNotEmpty(),
                            modifier = Modifier.testTag("country_picker_select_all"),
                        ) {
                            Text(stringResource(R.string.screening_countries_select_all))
                        }
                        TextButton(
                            onClick = { tick(shown, false) },
                            enabled = shown.isNotEmpty(),
                            modifier = Modifier.testTag("country_picker_clear_all"),
                        ) {
                            Text(stringResource(R.string.screening_countries_clear_all))
                        }
                    }
                }
                if (query.isNotBlank()) {
                    if (shown.isEmpty()) {
                        item(key = "none") {
                            Text(
                                stringResource(R.string.screening_countries_none),
                                Modifier.padding(12.dp).testTag("country_picker_none"),
                            )
                        }
                    }
                    items(shown.sortedBy { names[it] }, key = { "found_$it" }) { iso ->
                        TickRow(names.getValue(iso), iso in choice.countries, "country_picker_$iso") { tick(setOf(iso), it) }
                    }
                } else {
                    CountryGroup.entries.forEach { group ->
                        val open = group in expanded
                        item(key = group.name) {
                            GroupRow(
                                group = group,
                                ticked = choice.countries,
                                open = open,
                                onTick = { on -> tick(group.countries, on) },
                                onToggleOpen = { expanded = if (open) expanded - group else expanded + group },
                            )
                        }
                        if (open) {
                            items(group.countries.sortedBy { names[it] }, key = { "country_$it" }) { iso ->
                                TickRow(names.getValue(iso), iso in choice.countries, "country_picker_$iso", indent = true) {
                                    tick(setOf(iso), it)
                                }
                            }
                        }
                    }
                }
                item(key = "scam") {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    SettingsSwitchRow(
                        title = stringResource(R.string.screening_scam_title),
                        subtitle = stringResource(R.string.screening_scam_subtitle),
                        checked = choice.blockScamCodes,
                        onCheckedChange = { choice = choice.copy(blockScamCodes = it) },
                        testTag = "country_picker_scam_switch",
                    )
                }
                if (choice.blockScamCodes) {
                    items(OneRingScamCodes.all, key = { "scam_$it" }) { code ->
                        TickRow("+1 $code", code !in choice.scamCodeExceptions, "country_picker_scam_$code", indent = true) { on ->
                            choice = choice.copy(
                                scamCodeExceptions =
                                    if (on) choice.scamCodeExceptions - code else choice.scamCodeExceptions + code
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupRow(
    group: CountryGroup,
    ticked: Set<String>,
    open: Boolean,
    onTick: (Boolean) -> Unit,
    onToggleOpen: () -> Unit,
) {
    val state = groupState(group, ticked)
    val name = regionName(group.unM49)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).testTag("country_picker_group_${group.name.lowercase()}").triStateToggleable(state, role = Role.Checkbox) { onTick(state != ToggleableState.On) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TriStateCheckbox(state, onClick = null, Modifier.padding(12.dp))
            Column {
                Text(name)
                Text(
                    stringResource(
                        R.string.screening_countries_count,
                        group.countries.count { it in ticked },
                        group.countries.size,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = onToggleOpen, modifier = Modifier.testTag("country_picker_open_${group.name.lowercase()}")) {
            Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = stringResource(
                if (open) R.string.screening_countries_hide else R.string.screening_countries_show,
                name,
            ))
        }
    }
}

@Composable
private fun TickRow(label: String, checked: Boolean, tag: String, indent: Boolean = false, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)
            .toggleable(checked, role = Role.Checkbox, onValueChange = onChange)
            .padding(start = if (indent) 32.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null, Modifier.padding(12.dp).testTag("country_picker_tick_box"))
        Text(label)
    }
}
