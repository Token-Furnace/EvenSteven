package org.evensteven.phone.appseam

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.LineStoreState
import org.evensteven.phone.messaging.MessageRelayConfig
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.seam.SeamRelayConfig
import org.evensteven.phone.ui.seam.SipAccountSeam

/**
 * App-side impl of the SIP-account store seam (#20 slice 6): every member
 * delegates to EvenStevenApp.instance.sipAccountRepository with identical
 * arguments; storeClosed/storeLost derive from storeState.
 */
object AppSeamSipAccount : SipAccountSeam {

    private val repo get() = EvenStevenApp.instance.sipAccountRepository

    private val seamScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override val storeClosed: StateFlow<Boolean> by lazy {
        repo.storeState.map { state -> state != LineStoreState.OK }
            .stateIn(seamScope, SharingStarted.Eagerly, repo.storeState.value != LineStoreState.OK)
    }

    override val storeLost: StateFlow<Boolean> by lazy {
        repo.storeState.map { state -> state == LineStoreState.LOST }
            .stateIn(seamScope, SharingStarted.Eagerly, repo.storeState.value == LineStoreState.LOST)
    }

    override fun getAccounts(): List<SipAccount> = repo.getAccounts()

    override fun retry(): Boolean = repo.retry()

    override fun startFresh(): Boolean = repo.startFresh()

    override fun getNtfyTopicUrl(accountId: String): String? = repo.getNtfyTopicUrl(accountId)

    override fun setNtfyTopicUrl(accountId: String, url: String?): Boolean = repo.setNtfyTopicUrl(accountId, url)

    override fun getVoipMsDid(accountId: String): String = repo.getVoipMsDid(accountId)

    override fun setVoipMsDid(accountId: String, did: String?) = repo.setVoipMsDid(accountId, did)

    override fun voipMsToken(accountId: String): String? = repo.getVoipMsTokens()[accountId]

    override fun setVoipMsToken(accountId: String, token: String?) = repo.setVoipMsToken(accountId, token)

    override fun messageRelay(accountId: String): SeamRelayConfig? =
        repo.getMessageRelays()[accountId]?.let { SeamRelayConfig(it.url, it.token, it.certSha256, it.isUsable) }

    override fun getMessageRelays(): Map<String, SeamRelayConfig> =
        repo.getMessageRelays().mapValues { (_, cfg) -> SeamRelayConfig(cfg.url, cfg.token, cfg.certSha256, cfg.isUsable) }

    override fun setMessageRelay(accountId: String, relay: SeamRelayConfig?) {
        repo.setMessageRelay(
            accountId,
            relay?.let { MessageRelayConfig(it.url, it.token, it.certSha256) },
        )
    }
}
