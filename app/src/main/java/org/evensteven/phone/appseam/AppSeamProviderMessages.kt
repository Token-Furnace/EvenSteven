package org.evensteven.phone.appseam

import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.ui.seam.ProviderMessagesSeam

/**
 * App-side impl of the provider-message seam (#20 slice 6): every member
 * delegates to EvenStevenApp.instance.providerMessages with identical
 * arguments.
 */
object AppSeamProviderMessages : ProviderMessagesSeam {

    private val service get() = EvenStevenApp.instance.providerMessages

    override val mailboxRevision: StateFlow<Int>
        get() = service.mailboxRevision

    override fun mailboxSawOtherNumber(accountId: String): Boolean = service.mailboxSawOtherNumber(accountId)

    override fun mailboxGap(accountId: String): Boolean = service.mailboxGap(accountId)

    override fun sourceChanged(accountId: String) = service.sourceChanged(accountId)

    override fun invalidatePort(accountId: String) = service.invalidatePort(accountId)
}
