package org.evensteven.phone.ui.seam

import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.model.SipAccount

/**
 * #20 slice 6 settings-family seam: the SIP account store behind the settings
 * screens. App-side impl reads EvenStevenApp.instance.sipAccountRepository
 * inside the impl; :ui stays free of app couplings.
 */
interface SipAccountSeam {
    /** True while the saved line store cannot be opened at all. */
    val storeClosed: StateFlow<Boolean>
    /** True while the store is lost (start-fresh offered). */
    val storeLost: StateFlow<Boolean>

    fun getAccounts(): List<SipAccount>
    fun retry(): Boolean
    fun startFresh(): Boolean

    fun getNtfyTopicUrl(accountId: String): String?
    fun setNtfyTopicUrl(accountId: String, url: String?): Boolean
    fun getVoipMsDid(accountId: String): String
    fun setVoipMsDid(accountId: String, did: String?)
    fun voipMsToken(accountId: String): String?
    fun setVoipMsToken(accountId: String, token: String?)
    fun messageRelay(accountId: String): SeamRelayConfig?
    fun setMessageRelay(accountId: String, relay: SeamRelayConfig?)
    /** Message relays by account id; carriers mirror usability so screens can repeat the service's relay filter. */
    fun getMessageRelays(): Map<String, SeamRelayConfig>
}
