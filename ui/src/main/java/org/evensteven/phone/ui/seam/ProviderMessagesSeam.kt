package org.evensteven.phone.ui.seam

import kotlinx.coroutines.flow.StateFlow

/**
 * #20 slice 6 settings-family seam: the provider-message service behind the
 * mailbox/voip.ms rows. App-side impl reads EvenStevenApp.instance.providerMessages
 * inside the impl; :ui stays free of app couplings.
 */
interface ProviderMessagesSeam {
    val mailboxRevision: StateFlow<Int>
    fun mailboxSawOtherNumber(accountId: String): Boolean
    fun mailboxGap(accountId: String): Boolean
    fun sourceChanged(accountId: String)
    fun invalidatePort(accountId: String)
}
