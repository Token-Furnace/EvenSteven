package org.evensteven.phone.appseam

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.TextsChoice
import org.evensteven.phone.spamlist.AddOutcome
import org.evensteven.phone.spamlist.PendingAdd
import org.evensteven.phone.spamlist.SpamListOffer
import org.evensteven.phone.spamlist.SpamListRefreshJob
import org.evensteven.phone.spamlist.SpamListStore
import org.evensteven.phone.spamlist.SubscribedSpamList
import org.evensteven.phone.ui.seam.SeamPendingAdd
import org.evensteven.phone.ui.seam.SeamSpamListError
import org.evensteven.phone.ui.seam.SeamSpamListOffer
import org.evensteven.phone.ui.seam.SeamSpamListRefusal
import org.evensteven.phone.ui.seam.SeamSpamListRow
import org.evensteven.phone.ui.seam.SpamListsSeam

/** Pure field-by-field mirror of one subscribed list onto the seam row carrier. */
internal fun mirrorSpamListRow(l: SubscribedSpamList): SeamSpamListRow = SeamSpamListRow(
    id = l.id,
    name = l.offer.name,
    url = l.offer.url,
    hasCopy = l.hasCopy,
    block = l.block,
    actionOnAllLines = l.actionOnAllLines.name,
    coveredCount = l.coveredCount,
    count = l.count,
    updatedMs = l.updatedMs,
    skipped = l.skipped,
    termsAcceptedMs = l.termsAcceptedMs,
    error = l.error?.let { SeamSpamListError.valueOf(it.name) },
    actions = l.actions.mapValues { (_, action) -> action.key },
)

/** Pure reconstruction of the app-side offer from the seam carrier, field by field. */
internal fun offerFromSeam(offer: SeamSpamListOffer): SpamListOffer = SpamListOffer(
    name = offer.name,
    url = offer.url,
    termsUrl = offer.termsUrl,
    license = offer.license,
    covers = offer.covers,
    canadianNumbers = offer.canadianNumbers,
    countryCode = offer.countryCode,
    scopeCountries = offer.scopeCountries,
    verifiedUpdateMs = offer.verifiedUpdateMs,
    licenseSummary = offer.licenseSummary,
)

/** Pure mirror of the store's pending-add onto the seam carrier, keeping the instance ref. */
internal fun pendingAddFromStore(p: PendingAdd?): SeamPendingAdd? = p?.let {
    SeamPendingAdd(it.offer.name, it.validCount, it.rejectedCount, it.duplicateCount, ref = it)
}

/** Pure text-control parser: enum name -> TextsChoice; unknown/malformed falls back to OFF. */
internal fun seamTextsChoice(name: String?): TextsChoice =
    TextsChoice.entries.firstOrNull { it.name == name } ?: TextsChoice.OFF

/**
 * App-side impl of the spam-lists seam (#20 slice 6): flows mirror the store's
 * rows field-by-field; ops delegate to EvenStevenApp.instance.spamLists with
 * identical arguments; schedule() wraps SpamListRefreshJob app-side.
 */
object AppSeamSpamLists : SpamListsSeam {

    private val store get() = EvenStevenApp.instance.spamLists
    private val settings get() = EvenStevenApp.instance.settingsRepository

    private val seamScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override val lists: StateFlow<List<SeamSpamListRow>> by lazy {
        combine(store.lists, settings.textsSignal) { rows, _ ->
            rows.map { row ->
                mirrorSpamListRow(row).copy(textsChoice = settings.effectiveTextsChoice(row.id).name)
            }
        }.stateIn(
            seamScope,
            SharingStarted.Eagerly,
            store.lists.value.map { row ->
                mirrorSpamListRow(row).copy(textsChoice = settings.effectiveTextsChoice(row.id).name)
            },
        )
    }

    override val allLineDefaultTextsChoice: StateFlow<String> by lazy {
        settings.textsSignal.map { settings.allLineDefaultTextsChoice().name }
            .stateIn(seamScope, SharingStarted.Eagerly, settings.allLineDefaultTextsChoice().name)
    }

    override val pendingAdd: StateFlow<SeamPendingAdd?> by lazy {
        store.pendingAdd.map(::pendingAddFromStore)
            .stateIn(seamScope, SharingStarted.Eagerly, pendingAddFromStore(store.pendingAdd.value))
    }

    override val addError: StateFlow<SeamSpamListError?> by lazy {
        store.addError.map { e -> e?.let { SeamSpamListError.valueOf(it.name) } }
            .stateIn(seamScope, SharingStarted.Eagerly, store.addError.value?.let { v -> SeamSpamListError.valueOf(v.name) })
    }

    override val adding: StateFlow<Boolean>
        get() = store.adding

    override val addRefusal: StateFlow<SeamSpamListRefusal?> by lazy {
        store.addRefusal.map { r -> r?.let { SeamSpamListRefusal.valueOf(it.name) } }
            .stateIn(seamScope, SharingStarted.Eagerly, store.addRefusal.value?.let { v -> SeamSpamListRefusal.valueOf(v.name) })
    }

    override val saveFailed: StateFlow<Boolean>
        get() = store.saveFailed

    override fun beginAdd(offer: SeamSpamListOffer): Boolean {
        val outcome = store.beginAdd(offerFromSeam(offer))
        return outcome is AddOutcome.Installed
    }

    override fun confirmAddValid(pending: SeamPendingAdd): Boolean {
        val expected = pending.ref as? PendingAdd ?: return false
        return store.confirmAddValid(expected) != null
    }

    override fun dismissPendingAdd() = store.dismissPendingAdd()

    override fun setBlock(id: String, block: Boolean) = store.setBlock(id, block)

    override fun setTextsChoice(id: String, choice: String) =
        settings.setTextsChoice(id, seamTextsChoice(choice))

    override fun setAllLineDefaultTextsChoice(choice: String) =
        settings.setAllLineDefaultTextsChoice(seamTextsChoice(choice))

    override fun refresh(id: String, userAsked: Boolean) = store.refresh(id, userAsked)

    override fun remove(id: String) = store.remove(id)

    override fun schedule(context: Context) =
        SpamListRefreshJob.schedule(context, store.lists.value.isNotEmpty())

    override fun maxLists(): Int = SpamListStore.MAX_LISTS

    override fun refusal(offerUrl: String, listUrls: List<String>, listCount: Int): SeamSpamListRefusal? =
        when {
            listUrls.contains(offerUrl) -> SeamSpamListRefusal.DUPLICATE
            listCount >= SpamListStore.MAX_LISTS -> SeamSpamListRefusal.FULL
            else -> null
        }
}
