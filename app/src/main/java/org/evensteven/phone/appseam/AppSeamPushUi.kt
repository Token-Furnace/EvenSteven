package org.evensteven.phone.appseam

import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.push.PushRuntimeState
import org.evensteven.phone.push.WebPushCrypto
import org.evensteven.phone.ui.seam.PushUiSeam
import org.evensteven.phone.ui.seam.SeamPushDistributor
import org.evensteven.phone.ui.seam.SeamPushRuntimeState
import org.evensteven.phone.ui.seam.SeamWebPushKeys

/**
 * App-side impl of the push UI seam (#20 slice 6): every member delegates to
 * the EvenStevenApp.instance push providers with identical arguments; runtime
 * state/distributors/keys are mirrored field-by-field onto the pure carriers.
 */
object AppSeamPushUi : PushUiSeam {

    private fun mirror(state: PushRuntimeState): SeamPushRuntimeState = SeamPushRuntimeState(
        active = state.active,
        connected = state.connected,
        endpointUrl = state.endpointUrl,
        statusDetail = state.statusDetail,
        lastWakeAtMs = state.lastWakeAtMs,
        lastWakeOk = state.lastWakeOk,
        lastWakeError = state.lastWakeError,
    )

    override fun handleIncomingPushWake() = EvenStevenApp.instance.pushUiDelegate.handleIncomingPushWake()

    override fun beginDistributorSwitch(previousDistributor: String) =
        EvenStevenApp.instance.pushUiDelegate.beginDistributorSwitch(previousDistributor)

    override fun currentDisplayEndpoint(): String = EvenStevenApp.instance.pushUiDelegate.currentDisplayEndpoint()

    override fun currentShareableEndpoint(): String = EvenStevenApp.instance.pushUiDelegate.currentShareableEndpoint()

    override fun currentState(): SeamPushRuntimeState = mirror(EvenStevenApp.instance.pushUiDelegate.currentState())

    override fun observeState(listener: (SeamPushRuntimeState) -> Unit): () -> Unit {
        val unsubscribe = EvenStevenApp.instance.pushUiDelegate.observeState { state -> listener(mirror(state)) }
        return unsubscribe
    }

    override fun startOrUpdate() = EvenStevenApp.instance.pushLifecycle.startOrUpdate()

    override fun discoverDistributors(): List<SeamPushDistributor> =
        EvenStevenApp.instance.pushDistributorProvider.discoverDistributors().map {
            SeamPushDistributor(it.packageName, it.label)
        }

    override fun getOrCreateKeys(): SeamWebPushKeys {
        val keys = EvenStevenApp.instance.webPushKeyProvider.getOrCreateKeys()
        return SeamWebPushKeys(keys.privateKeyPkcs8, keys.publicKey, keys.authSecret)
    }

    override fun getNtfyAuthToken(): String = EvenStevenApp.instance.pushSettingsProvider.getNtfyAuthToken()

    override fun setNtfyAuthToken(token: String) = EvenStevenApp.instance.pushSettingsProvider.setNtfyAuthToken(token)
}
