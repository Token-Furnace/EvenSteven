package org.evensteven.phone.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread
import org.evensteven.phone.R
import org.evensteven.phone.data.TextsChoice
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CountryGroup
import org.evensteven.phone.spamlist.ContinentPlacements
import org.evensteven.phone.spamlist.CountryPlacements
import org.evensteven.phone.spamlist.OfferPlacement
import org.evensteven.phone.spamlist.SpamListCatalog
import org.evensteven.phone.spamlist.SpamListOffer
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.spamlist.groupOffers
import org.evensteven.phone.telecom.homeCountry
import org.evensteven.phone.ui.seam.SeamContinentPlacements
import org.evensteven.phone.ui.seam.SeamCountryPlacements
import org.evensteven.phone.ui.seam.SeamOfferPlacement
import org.evensteven.phone.ui.seam.SeamPendingAdd
import org.evensteven.phone.ui.seam.SeamSpamListError
import org.evensteven.phone.ui.seam.SeamSpamListOffer
import org.evensteven.phone.ui.seam.SeamSpamListRefusal
import org.evensteven.phone.ui.seam.SeamSpamListRow
import org.evensteven.phone.ui.seam.SpamListsSeam

/** Pure mapper: app-side catalog offer -> seam carrier, field by field. */
internal fun offerToSeam(o: SpamListOffer): SeamSpamListOffer = SeamSpamListOffer(
    name = o.name, url = o.url, termsUrl = o.termsUrl, license = o.license,
    covers = o.covers, canadianNumbers = o.canadianNumbers, countryCode = o.countryCode,
    scopeCountries = o.scopeCountries, verifiedUpdateMs = o.verifiedUpdateMs,
    licenseSummary = o.licenseSummary,
)

/** Pure mapper: seam carrier -> app-side offer, field by field. */
internal fun seamToOffer(o: SeamSpamListOffer): SpamListOffer = SpamListOffer(
    name = o.name, url = o.url, termsUrl = o.termsUrl, license = o.license,
    covers = o.covers, canadianNumbers = o.canadianNumbers, countryCode = o.countryCode,
    scopeCountries = o.scopeCountries, verifiedUpdateMs = o.verifiedUpdateMs,
    licenseSummary = o.licenseSummary,
)

/** Pure mapper: app-side continent grouping -> seam carrier. */
internal fun continentToSeam(c: ContinentPlacements): SeamContinentPlacements = SeamContinentPlacements(
    groupName = c.group.name,
    groupUnM49 = c.group.unM49,
    listCount = c.listCount,
    countries = c.countries.map(::countryToSeam),
)

/** Pure mapper: app-side country placements -> seam carrier. */
internal fun countryToSeam(c: CountryPlacements): SeamCountryPlacements = SeamCountryPlacements(
    iso = c.iso,
    offers = c.offers.map(::offerPlacementToSeam),
)

/** Pure mapper: app-side offer placement -> seam carrier. */
internal fun offerPlacementToSeam(p: OfferPlacement): SeamOfferPlacement = SeamOfferPlacement(
    offer = offerToSeam(p.offer),
    limitedCanada = p.limitedCanada,
)

/** The three Texts-channel choices shown for the all-lists default and each installed list. */
internal val textsChoices: List<TextsChoice> =
    listOf(TextsChoice.OFF, TextsChoice.WARN, TextsChoice.MOVE_TO_BLOCKED)

/** Pure parser: stored enum name -> choice; absent/malformed falls back to OFF. */
internal fun textsChoiceFromName(name: String?): TextsChoice =
    TextsChoice.entries.firstOrNull { it.name == name } ?: TextsChoice.OFF

@get:StringRes
internal val TextsChoice.label: Int
    get() = when (this) {
        TextsChoice.OFF -> R.string.access_state_off
        TextsChoice.WARN -> R.string.spam_list_texts_warn
        TextsChoice.MOVE_TO_BLOCKED -> R.string.spam_list_texts_move_blocked
    }

/** [SpamListsSection] on the app's own store, through the spam-lists seam. */
@Composable
internal fun SpamListsSettings(canAdd: Boolean, spamLists: SpamListsSeam) {
    val context = LocalContext.current.applicationContext
    val lists by spamLists.lists.collectAsState()
    val allDefaultTexts by spamLists.allLineDefaultTextsChoice.collectAsState()
    val pendingAdd by spamLists.pendingAdd.collectAsState()
    val addError by spamLists.addError.collectAsState()
    val adding by spamLists.adding.collectAsState()
    val addRefusal by spamLists.addRefusal.collectAsState()
    val saveFailed by spamLists.saveFailed.collectAsState()
    // Read again on resume: access may have been given or taken in system settings.
    // Play submission: consent-gated keeps the import blocked row blocked too.
    fun contactsAccess() =
        context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED &&
            org.evensteven.phone.data.RoleConsentStore.contactsAccess(context)
    var canReadContacts by remember { mutableStateOf(contactsAccess()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val stop = onEachResume(lifecycle) { canReadContacts = contactsAccess() }
        onDispose { stop() }
    }
    val homeCode = remember(context) { CallerCountry.callingCode(homeCountry(context)) }
    // A plain thread, so leaving Settings does not stop a download.
    fun background(work: () -> Unit) { thread(name = "spam-list-settings") { work() } }

    // With screening off, saved lists stay visible so their downloads can be stopped.
    if (!canAdd && lists.isEmpty()) return

    SpamListsSection(
        lists = lists,
        canAdd = canAdd,
        // Not a contact must be certain before a list applies (ScreeningRules).
        canReadContacts = canReadContacts,
        saveFailed = saveFailed,
        homeCountryCode = homeCode,
        pendingAdd = pendingAdd,
        addError = addError,
        adding = adding,
        addRefusal = addRefusal,
        onAccept = { offer ->
            background {
                // Installed schedules the refresh; NeedsChoice/Refused/Busy
                // show through the pendingAdd/addError/addRefusal flows.
                if (spamLists.beginAdd(offer)) spamLists.schedule(context)
            }
        },
        onConfirmAdd = { pending ->
            background {
                if (spamLists.confirmAddValid(pending)) spamLists.schedule(context)
            }
        },
        onDismissAdd = { spamLists.dismissPendingAdd() },
        onSetBlock = { id, block -> background { spamLists.setBlock(id, block) } },
        onSetAllDefaultTexts = { choice -> background { spamLists.setAllLineDefaultTextsChoice(choice.name) } },
        onSetTexts = { id, choice -> background { spamLists.setTextsChoice(id, choice.name) } },
        allDefaultTextsChoice = allDefaultTexts,
        onUpdateNow = { id -> background { spamLists.refresh(id, userAsked = true) } },
        onRemove = { id ->
            background {
                spamLists.remove(id)
                spamLists.schedule(context)
            }
        },
        maxLists = { spamLists.maxLists() },
        refusalCheck = { offer -> spamLists.refusal(offer.url, lists.map { it.url }, lists.size) },
    )
}

/** Runs [action] each time [lifecycle] resumes, until the returned function is called. */
internal fun onEachResume(lifecycle: Lifecycle, action: () -> Unit): () -> Unit {
    val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) action() }
    lifecycle.addObserver(observer)
    return { lifecycle.removeObserver(observer) }
}

/** Drill-down level for suggested lists (#958): one level visible at a time. */
private sealed interface Drill {
    data object Root : Drill
    data class Continent(val group: CountryGroup) : Drill
    data class Country(val group: CountryGroup, val iso: String) : Drill
}

private fun encodeDrill(drill: Drill): String = when (drill) {
    Drill.Root -> "root"
    is Drill.Continent -> "continent:${drill.group.name}"
    is Drill.Country -> "country:${drill.group.name}:${drill.iso}"
}

private fun decodeDrill(key: String): Drill {
    val parts = key.split(":")
    return when (parts.firstOrNull()) {
        "continent" -> parts.getOrNull(1)
            ?.let { runCatching { CountryGroup.valueOf(it) }.getOrNull() }
            ?.let { Drill.Continent(it) } ?: Drill.Root
        "country" -> {
            val group = parts.getOrNull(1)?.let { runCatching { CountryGroup.valueOf(it) }.getOrNull() }
            val iso = parts.getOrNull(2)
            if (group != null && !iso.isNullOrEmpty()) Drill.Country(group, iso) else Drill.Root
        }
        else -> Drill.Root
    }
}

/**
 * Spam-number lists the user picked (#958). Installed lists stay directly
 * manageable at the top; suggestions open by drill-down (continent ->
 * country -> providers) so Settings never becomes a long catalogue.
 * Choosing a provider opens the terms step; [onAccept] (validated in the
 * store) is the only way to a download and runs after the attestation.
 */
@Composable
internal fun SpamListsSection(
    lists: List<SeamSpamListRow>,
    homeCountryCode: String?,
    onAccept: (SeamSpamListOffer) -> Unit,
    onSetBlock: (id: String, block: Boolean) -> Unit,
    onSetAllDefaultTexts: (TextsChoice) -> Unit = {},
    onSetTexts: (id: String, choice: TextsChoice) -> Unit = { _, _ -> },
    allDefaultTextsChoice: String = TextsChoice.OFF.name,
    onUpdateNow: (id: String) -> Unit,
    onRemove: (id: String) -> Unit,
    pendingAdd: SeamPendingAdd? = null,
    addError: SeamSpamListError? = null,
    adding: Boolean = false,
    addRefusal: SeamSpamListRefusal? = null,
    onConfirmAdd: (SeamPendingAdd) -> Unit = {},
    onDismissAdd: () -> Unit = {},
    canAdd: Boolean = true,
    canReadContacts: Boolean = true,
    saveFailed: Boolean = false,
    maxLists: () -> Int = { 10 },
    refusalCheck: (SeamSpamListOffer) -> SeamSpamListRefusal? = { null },
) {
    var address by remember { mutableStateOf("") }
    var asking by remember { mutableStateOf<SeamSpamListOffer?>(null) }
    var drillKey by rememberSaveable { mutableStateOf("root") }
    val drill: Drill = decodeDrill(drillKey)
    fun setDrill(next: Drill) {
        drillKey = encodeDrill(next)
    }

    val visibleOffers = remember(lists) {
        SpamListCatalog.offers.filter { offer -> lists.none { it.url == offer.url } }.map(::offerToSeam)
    }
    val grouped = remember(visibleOffers) { groupOffers(visibleOffers.map(::seamToOffer)).map(::continentToSeam) }
    // A drilled-to country whose last offer just got installed falls back a level.
    val current = drill
    val resolved: Drill = when (current) {
        Drill.Root -> Drill.Root
        is Drill.Continent ->
            if (grouped.any { it.groupName == current.group.name }) current else Drill.Root
        is Drill.Country ->
            if (grouped.any { c -> c.groupName == current.group.name && c.countries.any { it.iso == current.iso } }) current
            else if (grouped.any { it.groupName == current.group.name }) Drill.Continent(current.group)
            else Drill.Root
    }
    BackHandler(enabled = resolved != Drill.Root) {
        setDrill(
            when (resolved) {
                is Drill.Country -> Drill.Continent(resolved.group)
                else -> Drill.Root
            }
        )
    }

    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        SettingsSectionHeader(title = stringResource(R.string.spam_lists_title))
        Note(stringResource(R.string.spam_lists_intro))
        // A failed add already says so beside the add controls.
        if (saveFailed && addError != SeamSpamListError.SAVE_FAILED) {
            Text(stringResource(R.string.spam_list_error_save), color = MaterialTheme.colorScheme.error)
        }
        Text(
            stringResource(R.string.spam_list_texts_default),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp),
        )
        TextsChoiceChips(
            selected = textsChoiceFromName(allDefaultTextsChoice),
            tagPrefix = "spam_list_texts_all",
            onSelect = onSetAllDefaultTexts,
        )
        lists.forEach { list ->
            SubscribedList(list, canAdd, canReadContacts, onSetBlock, onUpdateNow, onRemove,
                selectedTexts = textsChoiceFromName(list.textsChoice),
                onSetTexts = { choice -> onSetTexts(list.id, choice) },
            )
        }
        if (canAdd) {
            when (val level = resolved) {
                Drill.Root -> grouped.forEach { continent ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { setDrill(Drill.Continent(CountryGroup.valueOf(continent.groupName))) }
                            .padding(vertical = 14.dp)
                            .testTag("spam_list_continent"),
                    ) {
                        Text(regionName(continent.groupUnM49), Modifier.weight(1f))
                        Note(continent.listCount.toString())
                    }
                }
                is Drill.Continent -> {
                    BackRow { setDrill(Drill.Root) }
                    grouped.first { it.groupName == level.group.name }.countries.forEach { country ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { setDrill(Drill.Country(level.group, country.iso)) }
                                .padding(vertical = 14.dp)
                                .testTag("spam_list_country"),
                        ) {
                            Text(regionName(country.iso), Modifier.weight(1f))
                            Note(country.offers.size.toString())
                        }
                    }
                }
                is Drill.Country -> {
                    BackRow { setDrill(Drill.Continent(level.group)) }
                    val placements = grouped.first { it.groupName == level.group.name }
                        .countries.first { it.iso == level.iso }.offers
                    placements.forEach { placement ->
                        OfferRow(placement) { asking = placement.offer }
                    }
                }
            }
            if (adding) Note(stringResource(R.string.messages_mms_downloading))
            addError?.let { Text(addErrorText(it), color = MaterialTheme.colorScheme.error) }
            addRefusal?.let { Text(refusalText(it, maxLists()), color = MaterialTheme.colorScheme.error) }
            val typed = SpamListCatalog.fromAddress(address, homeCountryCode)?.let(::offerToSeam)
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                label = { Text(stringResource(R.string.spam_list_address)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("spam_list_address"),
            )
            OutlinedButton(onClick = { asking = typed }, enabled = typed != null, modifier = Modifier.testTag("spam_list_add_address")) {
                Text(stringResource(R.string.spam_list_add_address))
            }
        }
    }

    asking?.let { offer ->
        TermsStep(
            offer,
            refusal = refusalCheck(offer),
            busy = adding,
            onDismiss = { asking = null },
            onAccept = {
                asking = null
                address = ""
                onAccept(offer)
            },
            maxLists = maxLists(),
        )
    }
    pendingAdd?.let { pending ->
        ChoiceStep(
            name = pending.name,
            validCount = pending.validCount,
            rejectedCount = pending.rejectedCount,
            duplicateCount = pending.duplicateCount,
            dismissRes = R.string.spam_list_dont_install,
            onConfirm = { onConfirmAdd(pending) },
            onDismiss = onDismissAdd,
        )
    }
}

@Composable
private fun BackRow(onBack: () -> Unit) {
    TextButton(onClick = onBack, modifier = Modifier.testTag("spam_list_back")) {
        Text(stringResource(R.string.spam_list_back))
    }
}

@Composable
private fun OfferRow(placement: SeamOfferPlacement, onAdd: () -> Unit) {
    val offer = placement.offer
    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(offer.name)
            offer.covers?.let { Note(stringResource(it)) }
            if (placement.limitedCanada) Note(stringResource(R.string.spam_list_us_limited_ca))
            offer.canadianNumbers?.let { Note(pluralStringResource(R.plurals.spam_list_canadian, it, it)) }
        }
        TextButton(onClick = onAdd, modifier = Modifier.testTag("spam_list_add")) { Text(stringResource(R.string.spam_list_add)) }
    }
}

/** Validation choice (#958): counts first, then an explicit either/or. */
@Composable
private fun ChoiceStep(
    name: String,
    validCount: Int,
    rejectedCount: Int,
    duplicateCount: Int,
    dismissRes: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.spam_list_choice_title)) },
        text = {
            Column {
                Text(name)
                Text(stringResource(R.string.spam_list_choice_counts, validCount, rejectedCount, duplicateCount))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("spam_list_install_valid")) {
                Text(stringResource(R.string.spam_list_install_valid))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("spam_list_dont_install")) {
                Text(stringResource(dismissRes))
            }
        },
    )
}

@Composable
private fun TermsStep(offer: SeamSpamListOffer, refusal: SeamSpamListRefusal?, busy: Boolean, onDismiss: () -> Unit, onAccept: () -> Unit, maxLists: Int) {
    val browser = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(offer.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                // Suggested lists say who maintains them; a typed address gets the general note.
                Text(stringResource(offer.covers ?: R.string.spam_list_terms_explained))
                offer.licenseSummary?.let { Note(stringResource(it)) }
                    ?: offer.license?.let { Note(stringResource(R.string.spam_list_license, it)) }
                Note(stringResource(R.string.spam_list_terms_govern))
                offer.verifiedUpdateMs?.let { ms ->
                    // A calendar date stored as midnight UTC; local time would show the day before in the Americas.
                    val whenText = DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault())
                        .apply { timeZone = TimeZone.getTimeZone("UTC") }
                        .format(Date(ms))
                    Note(stringResource(R.string.spam_list_freshness, whenText))
                }
                TextButton(onClick = { runCatching { browser.openUri(offer.termsUrl) } }, modifier = Modifier.testTag("spam_list_open_terms")) {
                    Text(stringResource(R.string.spam_list_open_terms))
                }
                refusal?.let { Text(refusalText(it, maxLists), color = MaterialTheme.colorScheme.error) }
                // Self-attestation sits immediately above the confirm button.
                Text(stringResource(R.string.spam_list_terms_attest))
            }
        },
        // One explicit self-attestation action (#958): accepting states that the
        // publisher's terms apply. Opening the terms link above is optional and
        // never gates this button.
        confirmButton = { TextButton(onClick = onAccept, enabled = refusal == null && !busy, modifier = Modifier.testTag("spam_list_accept")) { Text(stringResource(R.string.spam_list_accept)) } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("spam_list_cancel")) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@Composable
private fun SubscribedList(
    list: SeamSpamListRow,
    screeningOn: Boolean,
    canReadContacts: Boolean,
    onSetBlock: (String, Boolean) -> Unit,
    onUpdate: (String) -> Unit,
    onRemove: (String) -> Unit,
    selectedTexts: TextsChoice,
    onSetTexts: (TextsChoice) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        SettingsSwitchRow(
            title = list.name,
            // With call screening off a listed caller just rings, whatever this switch says.
            subtitle = when {
                !screeningOn -> "${stringResource(R.string.screening_section_title)}: ${stringResource(R.string.access_state_off)}"
                !list.hasCopy -> stringResource(R.string.spam_list_not_downloaded)
                !canReadContacts -> stringResource(R.string.spam_list_needs_contacts)
                list.block -> stringResource(R.string.spam_list_blocks)
                list.actionOnAllLines == CallAction.WARN.name -> stringResource(R.string.spam_list_warns)
                else -> stringResource(CallAction.valueOf(list.actionOnAllLines).label)
            },
            checked = list.block,
            onCheckedChange = { onSetBlock(list.id, it) },
            testTag = "spam_list_block",
        )
        // A range stands for many numbers, so say how many before the user turns blocking on.
        if (list.coveredCount > list.count) {
            Note(stringResource(R.string.spam_list_ranges, NumberFormat.getIntegerInstance().format(list.coveredCount)))
        }
        Text(
            stringResource(R.string.spam_list_texts_list),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 6.dp),
        )
        TextsChoiceChips(
            selected = selectedTexts,
            tagPrefix = "spam_list_texts_${list.id}",
            onSelect = onSetTexts,
        )
        Note(list.url)
        if (list.hasCopy && list.updatedMs > 0) {
            val checked = DateUtils.getRelativeTimeSpanString(list.updatedMs).toString()
            Note(pluralStringResource(R.plurals.spam_list_status, list.count, list.count, checked))
        }
        shownError(list)?.let { Text(errorText(it), color = MaterialTheme.colorScheme.error) }
        if (list.skipped > 0) Note(pluralStringResource(R.plurals.spam_list_skipped, list.skipped, list.skipped))
        val accepted = DateUtils.getRelativeTimeSpanString(list.termsAcceptedMs).toString()
        Note(stringResource(R.string.spam_list_accepted, accepted))
        Row {
            TextButton(onClick = { onUpdate(list.id) }, modifier = Modifier.testTag("spam_list_update")) { Text(stringResource(R.string.spam_list_update)) }
            TextButton(onClick = { onRemove(list.id) }, modifier = Modifier.testTag("spam_list_remove")) { Text(stringResource(R.string.spam_list_remove)) }
        }
    }
}

/** Every other error text says an earlier copy is still used, which is untrue with no copy. */
internal fun shownError(list: SeamSpamListRow): SeamSpamListError? =
    list.error?.takeIf { list.hasCopy || it == SeamSpamListError.SAVE_FAILED }

/**
 * The country list in the refusals is built from [CallerCountry.VALIDATED_COUNTRIES]
 * so adding a supported country cannot leave the text stale (#1393).
 */
internal fun supportedCountriesText(): String =
    CallerCountry.VALIDATED_COUNTRIES.sorted().joinToString(", ")

/** Nothing is installed after a failed add, so there is no earlier copy to mention. */
@Composable
private fun refusalText(refusal: SeamSpamListRefusal, maxLists: Int) = when (refusal) {
    SeamSpamListRefusal.DUPLICATE -> stringResource(R.string.spam_list_duplicate)
    SeamSpamListRefusal.FULL -> stringResource(R.string.spam_list_full, maxLists)
}

@Composable
private fun addErrorText(error: SeamSpamListError): String = when (error) {
    SeamSpamListError.NOT_A_LIST -> stringResource(R.string.spam_list_zero_valid)
    SeamSpamListError.UNSUPPORTED_COUNTRY ->
        stringResource(R.string.spam_list_unsupported_countries, supportedCountriesText())
    SeamSpamListError.TOO_LARGE -> stringResource(R.string.spam_list_add_too_large)
    SeamSpamListError.SAVE_FAILED -> stringResource(R.string.spam_list_error_save)
    else -> stringResource(R.string.spam_list_add_failed)
}

@Composable
private fun errorText(error: SeamSpamListError): String = when (error) {
    SeamSpamListError.NETWORK, SeamSpamListError.SERVER -> stringResource(R.string.spam_list_error_download)
    SeamSpamListError.TOO_LARGE -> stringResource(R.string.spam_list_error_large)
    SeamSpamListError.NOT_A_LIST, SeamSpamListError.INCOMPLETE -> stringResource(R.string.spam_list_error_unreadable)
    SeamSpamListError.SHRANK -> stringResource(R.string.spam_list_error_shrank)
    SeamSpamListError.GREW -> stringResource(R.string.spam_list_error_grew)
    SeamSpamListError.UNSUPPORTED_COUNTRY ->
        stringResource(R.string.spam_list_error_unsupported, supportedCountriesText())
    SeamSpamListError.SAVE_FAILED -> stringResource(R.string.spam_list_error_save)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun TextsChoiceChips(
    selected: TextsChoice,
    tagPrefix: String,
    onSelect: (TextsChoice) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        textsChoices.forEach { choice ->
            FilterChip(
                selected = choice == selected,
                onClick = { onSelect(choice) },
                label = { Text(stringResource(choice.label)) },
                modifier = Modifier.testTag(textsChoiceTag(tagPrefix, choice)),
            )
        }
    }
}

internal fun textsChoiceTag(prefix: String, choice: TextsChoice): String =
    "${prefix}_${choice.name.lowercase(Locale.ROOT)}"

@Composable
private fun Note(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)
