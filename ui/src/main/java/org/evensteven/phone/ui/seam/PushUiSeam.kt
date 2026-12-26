package org.evensteven.phone.ui.seam

/**
 * #20 slice 6 settings-family seam: the push operations the settings screens
 * call — the settings-UI delegate contract, the push lifecycle start, and the
 * settings/provider reads the push cards need. App-side impl reads
 * EvenStevenApp.instance.pushUiDelegate / pushLifecycle / pushDistributorProvider /
 * webPushKeyProvider / pushSettingsProvider inside the impl; :ui stays free of
 * app couplings. Runtime-state observations carry the pure [SeamPushRuntimeState]
 * mirror so the screen keeps reading connected/statusDetail/endpointUrl fields.
 */
interface PushUiSeam {
    fun handleIncomingPushWake()
    fun beginDistributorSwitch(previousDistributor: String)
    fun currentDisplayEndpoint(): String
    fun currentShareableEndpoint(): String
    fun currentState(): SeamPushRuntimeState
    fun observeState(listener: (SeamPushRuntimeState) -> Unit): () -> Unit
    fun startOrUpdate()
    fun discoverDistributors(): List<SeamPushDistributor>
    fun getOrCreateKeys(): SeamWebPushKeys
    fun getNtfyAuthToken(): String
    fun setNtfyAuthToken(token: String)
}
