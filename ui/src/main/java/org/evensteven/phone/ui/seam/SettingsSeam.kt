package org.evensteven.phone.ui.seam

/**
 * #20 slice 6 settings-family seam: the settings-repository writers the
 * settings screens call, narrowed to primitive args (the AppSettings carrier
 * stays app-side; screens already receive it as a param). App-side impl reads
 * EvenStevenApp.instance.settingsRepository inside the impl; :ui stays free of
 * app couplings.
 */
interface SettingsSeam {
    fun setBatteryExemptionAsked()
    fun setFsiExplainerDismissed(dismissed: Boolean)
    fun setPushEnabled(enabled: Boolean)
    /** [choiceName] is the PushWakeChoice enum entry name. */
    fun setPushWakeChoice(choiceName: String)
    /** [modeName] is the PushMode enum entry name. */
    fun setPushMode(modeName: String)
    fun setPushDistributorPackage(packageName: String)
    fun setPushNtfyConfig(serverUrl: String, topic: String)
    fun setPushRfc8599Enabled(enabled: Boolean)
    fun setPushWebPushEncrypted(enabled: Boolean)
    /** Snapshot of settingsRepository.current.pushNtfyServerUrl at call time. */
    fun ntfyServerUrl(): String
}
