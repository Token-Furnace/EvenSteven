package org.evensteven.phone.ui.seam

import android.content.Context
import kotlinx.coroutines.flow.StateFlow

/**
 * #20 slice 6 settings-family seam: the spam-list store behind the settings
 * spam section. Ops are pure/primitive (carriers mirror the rows the UI
 * renders; enum mirrors carry entry names); schedule() wraps
 * SpamListRefreshJob app-side. App-side impl reads
 * EvenStevenApp.instance.spamLists inside the impl; :ui stays free of app
 * couplings.
 */
interface SpamListsSeam {
    val lists: StateFlow<List<SeamSpamListRow>>
    val pendingAdd: StateFlow<SeamPendingAdd?>
    val addError: StateFlow<SeamSpamListError?>
    val adding: StateFlow<Boolean>
    val addRefusal: StateFlow<SeamSpamListRefusal?>
    val saveFailed: StateFlow<Boolean>
    /** All-lists default Texts choice (enum name); absent/malformed reads as OFF. */
    val allLineDefaultTextsChoice: StateFlow<String>

    fun beginAdd(offer: SeamSpamListOffer): Boolean
    fun confirmAddValid(pending: SeamPendingAdd): Boolean
    fun dismissPendingAdd()
    fun setBlock(id: String, block: Boolean)
    fun setTextsChoice(id: String, choice: String)
    fun setAllLineDefaultTextsChoice(choice: String)
    fun refresh(id: String, userAsked: Boolean)
    fun remove(id: String)
    fun schedule(context: Context)
    fun maxLists(): Int
    fun refusal(offerUrl: String, listUrls: List<String>, listCount: Int): SeamSpamListRefusal?
}
