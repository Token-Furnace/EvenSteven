package org.evensteven.phone.ui.settings

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.concurrent.thread
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.screening.CallerCountry
import org.evensteven.phone.spamlist.SpamListCatalog
import org.evensteven.phone.spamlist.SpamListError
import org.evensteven.phone.spamlist.SpamListOffer
import org.evensteven.phone.spamlist.SpamListRefreshJob
import org.evensteven.phone.spamlist.SpamListRefusal
import org.evensteven.phone.spamlist.SpamListStore
import org.evensteven.phone.spamlist.SubscribedSpamList
import org.evensteven.phone.telecom.homeCountry

/** [SpamListsSection] on the app's own store. */
@Composable
internal fun SpamListsSettings(canAdd: Boolean) {
    val context = LocalContext.current.applicationContext
    val store = EvenStevenApp.instance.spamLists
    val lists by store.lists.collectAsState()
    val homeCode = remember(context) { CallerCountry.callingCode(homeCountry(context)) }
    // A plain thread, so leaving Settings does not stop a download.
    fun background(work: () -> Unit) { thread(name = "spam-list-settings") { work() } }
    fun schedule() = SpamListRefreshJob.schedule(context, store.lists.value.isNotEmpty())

    // With screening off, saved lists stay visible so their downloads can be stopped.
    if (!canAdd && lists.isEmpty()) return

    SpamListsSection(
        lists = lists,
        canAdd = canAdd,
        homeCountryCode = homeCode,
        onAccept = { offer ->
            background {
                store.add(offer)?.let {
                    schedule()
                    store.refresh(it.id)
                }
            }
        },
        onSetBlock = { id, block -> background { store.setBlock(id, block) } },
        onUpdateNow = { id -> background { store.refresh(id, acceptSmaller = true) } },
        onRemove = { id ->
            background {
                store.remove(id)
                schedule()
            }
        },
    )
}

/**
 * Spam-number lists the user picked (#958). Choosing one opens the terms step;
 * [onAccept] is the only way to a download and runs after "I accept".
 */
@Composable
internal fun SpamListsSection(
    lists: List<SubscribedSpamList>,
    homeCountryCode: String?,
    onAccept: (SpamListOffer) -> Unit,
    onSetBlock: (id: String, block: Boolean) -> Unit,
    onUpdateNow: (id: String) -> Unit,
    onRemove: (id: String) -> Unit,
    canAdd: Boolean = true,
) {
    var address by remember { mutableStateOf("") }
    var asking by remember { mutableStateOf<SpamListOffer?>(null) }

    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        SettingsSectionHeader(title = stringResource(R.string.spam_lists_title))
        Note(stringResource(R.string.spam_lists_intro))
        lists.forEach { list ->
            SubscribedList(list, onSetBlock, onUpdateNow, onRemove)
        }
        if (canAdd) {
            SpamListCatalog.offers.filter { offer -> lists.none { it.offer.url == offer.url } }.forEach { offer ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(offer.name)
                        offer.covers?.let { Note(stringResource(it)) }
                        offer.canadianNumbers?.let { Note(pluralStringResource(R.plurals.spam_list_canadian, it, it)) }
                    }
                    TextButton(onClick = { asking = offer }, modifier = Modifier.testTag("spam_list_add")) { Text(stringResource(R.string.spam_list_add)) }
                }
            }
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
            onDismiss = { asking = null },
            onAccept = {
                asking = null
                address = ""
                onAccept(offer)
            },
        )
    }
}

@Composable
private fun TermsStep(offer: SpamListOffer, refusal: SpamListRefusal?, onDismiss: () -> Unit, onAccept: () -> Unit) {
    val browser = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(offer.name) },
        text = {
            Column {
                Text(stringResource(R.string.spam_list_terms_explained))
                offer.license?.let { Note(stringResource(R.string.spam_list_license, it)) }
                TextButton(onClick = { runCatching { browser.openUri(offer.termsUrl) } }, modifier = Modifier.testTag("spam_list_open_terms")) {
                    Text(stringResource(R.string.spam_list_open_terms))
                }
                Note(offer.termsUrl)
                // Self-attestation sits immediately above the confirm button.
                Text(stringResource(R.string.spam_list_terms_attest))
                refusal?.let {
                    val why = when (it) {
                        SpamListRefusal.DUPLICATE -> stringResource(R.string.spam_list_duplicate)
                        SpamListRefusal.FULL -> stringResource(R.string.spam_list_full, SpamListStore.MAX_LISTS)
                    }
                    Text(why, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        // One explicit self-attestation action (#958): the button label states
        // the user visited the publisher site and accepts its terms. Opening
        // the terms link above is optional and never gates this button.
        confirmButton = { TextButton(onClick = onAccept, enabled = refusal == null, modifier = Modifier.testTag("spam_list_accept")) { Text(stringResource(R.string.spam_list_accept)) } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("spam_list_cancel")) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@Composable
private fun SubscribedList(
    list: SubscribedSpamList,
    onSetBlock: (String, Boolean) -> Unit,
    onUpdateNow: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        SettingsSwitchRow(
            title = list.offer.name,
            subtitle = stringResource(if (list.block) R.string.spam_list_blocks else R.string.spam_list_warns),
            checked = list.block,
            onCheckedChange = { onSetBlock(list.id, it) },
            testTag = "spam_list_block",
        )
        Note(list.offer.url)
        if (list.updatedMs > 0) {
            val checked = DateUtils.getRelativeTimeSpanString(list.updatedMs).toString()
            Note(pluralStringResource(R.plurals.spam_list_status, list.count, list.count, checked))
        }
        list.error?.let { Text(stringResource(errorText(it)), color = MaterialTheme.colorScheme.error) }
        val accepted = DateUtils.getRelativeTimeSpanString(list.termsAcceptedMs).toString()
        Note(stringResource(R.string.spam_list_accepted, accepted))
        Row {
            TextButton(onClick = { onUpdateNow(list.id) }, modifier = Modifier.testTag("spam_list_update")) { Text(stringResource(R.string.spam_list_update)) }
            TextButton(onClick = { onRemove(list.id) }, modifier = Modifier.testTag("spam_list_remove")) { Text(stringResource(R.string.spam_list_remove)) }
        }
    }
}

private fun errorText(error: SpamListError) = when (error) {
    SpamListError.NETWORK, SpamListError.SERVER -> R.string.spam_list_error_download
    SpamListError.TOO_LARGE -> R.string.spam_list_error_large
    SpamListError.NOT_A_LIST, SpamListError.INCOMPLETE -> R.string.spam_list_error_unreadable
    SpamListError.SHRANK -> R.string.spam_list_error_shrank
}

@Composable
private fun Note(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)
