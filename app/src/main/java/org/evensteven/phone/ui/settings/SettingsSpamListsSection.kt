package org.evensteven.phone.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.Alignment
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
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.data.TextsChoice
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.screening.CountryGroup
import org.evensteven.phone.ui.sms.SmsRoleAction
import org.evensteven.phone.sms.SmsRoleSupportHolder
import org.evensteven.phone.spamlist.AddOutcome
import org.evensteven.phone.spamlist.OfferPlacement
import org.evensteven.phone.spamlist.PendingAdd
import org.evensteven.phone.spamlist.PendingReview
import org.evensteven.phone.spamlist.SpamListCatalog
import org.evensteven.phone.spamlist.SpamListError
import org.evensteven.phone.spamlist.SpamListOffer
import org.evensteven.phone.spamlist.SpamListRefreshJob
import org.evensteven.phone.spamlist.SpamListRefusal
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.spamlist.SpamListStore
import org.evensteven.phone.spamlist.SubscribedSpamList
import org.evensteven.phone.spamlist.groupOffers
import org.evensteven.phone.telecom.homeCountry

/** [SpamListsSection] on the app's own store. */
@Composable
internal fun SpamListsSettings(canAdd: Boolean) {
    val context = LocalContext.current.applicationContext
    val store = EvenStevenApp.instance.spamLists
    val lists by store.lists.collectAsState()
    val pendingAdd by store.pendingAdd.collectAsState()
    val pendingReview by store.pendingReview.collectAsState()
    val addError by store.addError.collectAsState()
    val adding by store.adding.collectAsState()
    val addRefusal by store.addRefusal.collectAsState()
    val saveFailed by store.saveFailed.collectAsState()
    // Read again on resume: access may have been given or taken in system settings.
    fun contactsAccess() =
        context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    var canReadContacts by remember { mutableStateOf(contactsAccess()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val stop = onEachResume(lifecycle) { canReadContacts = contactsAccess() }
        onDispose { stop() }
    }
    val homeCode = remember(context) { CallerCountry.callingCode(homeCountry(context)) }
    val repo = EvenStevenApp.instance.settingsRepository
    val settings by repo.settings.collectAsState()
    val textsTick by repo.textsSignal.collectAsState()
    val textsTickRead = remember(textsTick) { textsTick }
    val roleAction = SmsRoleSupportHolder.actionFor(context)
    // Master-gate cascade honesty (ES-SMS23 slice C): the Texts controls are
    // live only while master SMS screening is on and the SMS role is held.
    // Gate closed -> controls render disabled with the gate note, so they can
    // never imply protection the gate does not provide; a stored choice is
    // untouched either way and never removes the subscription.
    val textsGate = settings.smsScreeningEnabled && roleAction == SmsRoleAction.ALREADY_HELD
    // #961 keeps canAdd = call screening for the calls row honesty; the texts
    // channel may still install lists while calls screening is off, so the
    // add UI opens whenever calls screening is on OR the texts gate is held.
    val installAllowed = canAdd || textsGate
    // A plain thread, so leaving Settings does not stop a download.
    fun background(work: () -> Unit) { thread(name = "spam-list-settings") { work() } }
    fun schedule() = SpamListRefreshJob.schedule(context, store.lists.value.isNotEmpty())

    // With screening off, saved lists stay visible so their downloads can be stopped.
    if (!installAllowed && lists.isEmpty()) return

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
        textsGate = textsGate,
        textsChoiceOf = { repo.effectiveTextsChoiceFor(null, it) ?: TextsChoice.OFF },
        onSetTextsChoice = { id, choice -> repo.setTextsChoice(id, choice) },
        allLineDefault = repo.allLineDefault(),
        onSetAllLineDefault = { choice -> repo.setAllLineDefault(choice) },
        onAccept = { offer ->
            background {
                when (store.beginAdd(offer)) {
                    is AddOutcome.Installed -> schedule()
                    is AddOutcome.NeedsChoice -> Unit // pendingAdd flow shows the choice
                    // addError / addRefusal show the reason.
                    is AddOutcome.Refused, is AddOutcome.RefusedByRule, AddOutcome.Busy -> Unit
                }
            }
        },
        onConfirmAdd = { pending ->
            background {
                if (store.confirmAddValid(pending) != null) schedule()
            }
        },
        onDismissAdd = { store.dismissPendingAdd() },
        onSetBlock = { id, block -> background { store.setBlock(id, block) } },
        onUpdateNow = { id -> background { store.refresh(id, userAsked = true) } },
        onRemove = { id ->
            background {
                store.remove(id)
                // ES958 repair: the list's Texts choices (list cell and
                // per-SIM overrides) go with it, instead of orphaning
                // keys a future list id could silently inherit.
                EvenStevenApp.instance.settingsRepository.removeTextsChoicesForList(id)
                schedule()
            }
        },
        pendingReview = pendingReview,
        // The reviewed warning holds THIS download; accepting installs exactly it.
        // False means nothing was installed: the review stays held for a retry
        // while the save failed (re-prompt retry), or the flows already closed an
        // invalidated warning - the failure is surfaced, never a silent success.
        onConfirmReview = { review -> background { store.confirmReview(review) } },
        onDismissReview = { store.dismissReview() },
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
    lists: List<SubscribedSpamList>,
    homeCountryCode: String?,
    onAccept: (SpamListOffer) -> Unit,
    onSetBlock: (id: String, block: Boolean) -> Unit,
    onUpdateNow: (id: String) -> Unit,
    onRemove: (id: String) -> Unit,
    pendingAdd: PendingAdd? = null,
    addError: SpamListError? = null,
    adding: Boolean = false,
    addRefusal: SpamListRefusal? = null,
    onConfirmAdd: (PendingAdd) -> Unit = {},
    onDismissAdd: () -> Unit = {},
    pendingReview: PendingReview? = null,
    onConfirmReview: (PendingReview) -> Unit = {},
    onDismissReview: () -> Unit = {},
    canAdd: Boolean = true,
    canReadContacts: Boolean = true,
    saveFailed: Boolean = false,
    textsGate: Boolean = true,
    textsChoiceOf: (String) -> TextsChoice = { TextsChoice.OFF },
    onSetTextsChoice: (String, TextsChoice) -> Unit = { _, _ -> },
    allLineDefault: TextsChoice = TextsChoice.OFF,
    onSetAllLineDefault: (TextsChoice) -> Unit = {},
) {
    var address by remember { mutableStateOf("") }
    var perLineId by remember { mutableStateOf<String?>(null) }
    var asking by remember { mutableStateOf<SpamListOffer?>(null) }
    var drillKey by rememberSaveable { mutableStateOf("root") }
    val drill: Drill = decodeDrill(drillKey)
    fun setDrill(next: Drill) {
        drillKey = encodeDrill(next)
    }

    val visibleOffers = remember(lists) {
        SpamListCatalog.offers.filter { offer -> lists.none { it.offer.url == offer.url } }
    }
    val grouped = remember(visibleOffers) { groupOffers(visibleOffers) }
    // A drilled-to country whose last offer just got installed falls back a level.
    val current = drill
    val resolved: Drill = when (current) {
        Drill.Root -> Drill.Root
        is Drill.Continent ->
            if (grouped.any { it.group == current.group }) current else Drill.Root
        is Drill.Country ->
            if (grouped.any { c -> c.group == current.group && c.countries.any { it.iso == current.iso } }) current
            else if (grouped.any { it.group == current.group }) Drill.Continent(current.group)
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
        if (saveFailed && addError != SpamListError.SAVE_FAILED) {
            Text(stringResource(R.string.spam_list_error_save), color = MaterialTheme.colorScheme.error)
        }
        lists.forEach { list ->
            SubscribedList(list, canAdd, canReadContacts, onSetBlock, onUpdateNow, onRemove, textsChoice = textsChoiceOf(list.id), onSetTextsChoice = onSetTextsChoice, textsGate = textsGate, onPerLine = { perLineId = it }, onResetTexts = { org.evensteven.phone.EvenStevenApp.instance.settingsRepository.resetListToInherited(it) })
        }
        // All-lines default Texts selector (ES-SMS23 repair): the fallback every
        // list without its own cell inherits; gated by the same textsGate honesty.
        AllLinesDefaultRow(
            allLineDefault = allLineDefault,
            enabled = textsGate,
            onSetAllLineDefault = onSetAllLineDefault,
        )
        // #961 keeps canAdd = call screening for the calls row honesty; the texts
        // channel may still install lists while calls screening is off, so the add
        // UI opens whenever calls screening is on OR the texts gate is held.
        val installAllowed = canAdd || textsGate
        perLineId?.let { id ->
            PerLineTextsDialog(listId = id, textsGate = textsGate, onDismiss = { perLineId = null })
        }
        if (installAllowed) {
            when (val level = resolved) {
                Drill.Root -> grouped.forEach { continent ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { setDrill(Drill.Continent(continent.group)) }
                            .padding(vertical = 14.dp)
                            .testTag("spam_list_continent"),
                    ) {
                        Text(regionName(continent.group.unM49), Modifier.weight(1f))
                        Note(continent.listCount.toString())
                    }
                }
                is Drill.Continent -> {
                    BackRow { setDrill(Drill.Root) }
                    grouped.first { it.group == level.group }.countries.forEach { country ->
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
                    val placements = grouped.first { it.group == level.group }
                        .countries.first { it.iso == level.iso }.offers
                    placements.forEach { placement ->
                        OfferRow(placement) { asking = placement.offer }
                    }
                }
            }
            if (adding) Note(stringResource(R.string.messages_mms_downloading))
            addError?.let { Text(stringResource(addErrorText(it)), color = MaterialTheme.colorScheme.error) }
            addRefusal?.let { Text(refusalText(it), color = MaterialTheme.colorScheme.error) }
            val typed = SpamListCatalog.fromAddress(address, homeCountryCode)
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
            refusal = SpamListStore.refusal(lists, offer),
            busy = adding,
            onDismiss = { asking = null },
            onAccept = {
                asking = null
                address = ""
                onAccept(offer)
            },
        )
    }
    pendingAdd?.let { pending ->
        ChoiceStep(
            name = pending.offer.name,
            validCount = pending.validCount,
            rejectedCount = pending.rejectedCount,
            duplicateCount = pending.duplicateCount,
            dismissRes = R.string.spam_list_dont_install,
            onConfirm = { onConfirmAdd(pending) },
            onDismiss = onDismissAdd,
        )
    }
    pendingReview?.let { review ->
        ReviewedChangeStep(
            review = review,
            onConfirm = { onConfirmReview(review) },
            onDismiss = onDismissReview,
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
private fun OfferRow(placement: OfferPlacement, onAdd: () -> Unit) {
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
private fun TermsStep(offer: SpamListOffer, refusal: SpamListRefusal?, busy: Boolean, onDismiss: () -> Unit, onAccept: () -> Unit) {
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
                refusal?.let { Text(refusalText(it), color = MaterialTheme.colorScheme.error) }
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
    list: SubscribedSpamList,
    screeningOn: Boolean,
    canReadContacts: Boolean,
    onSetBlock: (String, Boolean) -> Unit,
    onUpdate: (String) -> Unit,
    onRemove: (String) -> Unit,
    textsChoice: TextsChoice = TextsChoice.OFF,
    onSetTextsChoice: (String, TextsChoice) -> Unit = { _, _ -> },
    textsGate: Boolean = true,
    onPerLine: (String) -> Unit = {},
    onResetTexts: (String) -> Unit = {},
) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        SettingsSwitchRow(
            title = list.offer.name,
            // With call screening off a listed caller just rings, whatever this switch says.
            subtitle = when {
                !screeningOn -> "${stringResource(R.string.screening_section_title)}: ${stringResource(R.string.access_state_off)}"
                !list.hasCopy -> stringResource(R.string.spam_list_not_downloaded)
                !canReadContacts -> stringResource(R.string.spam_list_needs_contacts)
                list.block -> stringResource(R.string.spam_list_blocks)
                list.actionOnAllLines == CallAction.WARN -> stringResource(R.string.spam_list_warns)
                else -> stringResource(list.actionOnAllLines.label)
            },
            checked = list.block,
            onCheckedChange = { onSetBlock(list.id, it) },
            testTag = "spam_list_block",
        )
        // A range stands for many numbers, so say how many before the user turns blocking on.
        if (list.coveredCount > list.count) {
            Note(stringResource(R.string.spam_list_ranges, NumberFormat.getIntegerInstance().format(list.coveredCount)))
        }
        TextButton(
            onClick = { onPerLine(list.id) },
            enabled = textsGate,
            modifier = Modifier.testTag("spam_list_texts_per_line"),
        ) {
            Text(stringResource(R.string.spam_list_texts_per_line))
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp).testTag("spam_list_texts_choice"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                stringResource(R.string.spam_list_texts_label),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(end = 8.dp),
            )
            TextsChoice.entries.forEach { option ->
                FilterChip(
                    selected = textsChoice == option,
                    onClick = { onSetTextsChoice(list.id, option) },
                    enabled = textsGate,
                    label = { Text(stringResource(textsChoiceLabelRes(option))) },
                    modifier = Modifier.testTag("spam_list_texts_choice_${option.name.lowercase()}"),
                )
            }
            TextButton(
                onClick = { onResetTexts(list.id) },
                enabled = textsGate,
                modifier = Modifier.testTag("spam_list_texts_reset"),
            ) {
                Text(stringResource(R.string.spam_list_texts_reset))
            }
        }
        if (!textsGate) Note(stringResource(R.string.spam_list_texts_gate_off))
        Note(list.offer.url)
        if (list.hasCopy && list.updatedMs > 0) {
            val checked = DateUtils.getRelativeTimeSpanString(list.updatedMs).toString()
            Note(pluralStringResource(R.plurals.spam_list_status, list.count, list.count, checked))
        }
        shownError(list)?.let { Text(stringResource(errorText(it)), color = MaterialTheme.colorScheme.error) }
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
internal fun shownError(list: SubscribedSpamList): SpamListError? =
    // A held (NEEDS_REVIEW) list never has a copy by construction, so it
    // must show without one — that is the only way the user learns to
    // remove and re-add it.
    list.error?.takeIf { list.hasCopy || it == SpamListError.SAVE_FAILED || it == SpamListError.NEEDS_REVIEW }
/** All-lines default Texts selector: the inherited fallback for lists without their own cell (ES-SMS23 repair, writes sms_texts_all_default). */
@Composable
private fun AllLinesDefaultRow(
    allLineDefault: TextsChoice,
    enabled: Boolean,
    onSetAllLineDefault: (TextsChoice) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp).testTag("spam_list_texts_all_default"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            stringResource(R.string.spam_list_texts_label),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(end = 8.dp),
        )
        TextsChoice.entries.forEach { option ->
            FilterChip(
                selected = allLineDefault == option,
                onClick = { onSetAllLineDefault(option) },
                enabled = enabled,
                label = { Text(stringResource(textsChoiceLabelRes(option))) },
                modifier = Modifier.testTag("spam_list_texts_all_default_${option.name.lowercase()}"),
            )
        }
    }
}

private fun textsChoiceLabelRes(choice: TextsChoice): Int = when (choice) {
    TextsChoice.OFF -> R.string.spam_list_texts_off
    TextsChoice.WARN -> R.string.spam_list_texts_warn
    TextsChoice.MOVE_TO_BLOCKED -> R.string.spam_list_texts_move_to_blocked
}

/** Nothing is installed after a failed add, so there is no earlier copy to mention. */
@Composable
private fun refusalText(refusal: SpamListRefusal) = when (refusal) {
    SpamListRefusal.DUPLICATE -> stringResource(R.string.spam_list_duplicate)
    SpamListRefusal.FULL -> stringResource(R.string.spam_list_full, SpamListStore.MAX_LISTS)
}

private fun addErrorText(error: SpamListError) = when (error) {
    SpamListError.NOT_A_LIST -> R.string.spam_list_zero_valid
    SpamListError.UNSUPPORTED_COUNTRY -> R.string.spam_list_unsupported_countries
    SpamListError.TOO_LARGE -> R.string.spam_list_add_too_large
    SpamListError.SAVE_FAILED -> R.string.spam_list_error_save
    else -> R.string.spam_list_add_failed
}

private fun errorText(error: SpamListError) = when (error) {
    SpamListError.NETWORK, SpamListError.SERVER -> R.string.spam_list_error_download
    SpamListError.TOO_LARGE -> R.string.spam_list_error_large
    SpamListError.NOT_A_LIST, SpamListError.INCOMPLETE -> R.string.spam_list_error_unreadable
    SpamListError.SHRANK -> R.string.spam_list_error_shrank
    SpamListError.GREW -> R.string.spam_list_error_grew
    SpamListError.UNSUPPORTED_COUNTRY -> R.string.spam_list_error_unsupported
    SpamListError.SAVE_FAILED -> R.string.spam_list_error_save
    // Held for re-review (ES958): no copy is downloaded until the list
    // is removed and re-added; the wording says exactly that.
    SpamListError.NEEDS_REVIEW -> R.string.spam_list_error_needs_review
}

@Composable
private fun Note(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)
