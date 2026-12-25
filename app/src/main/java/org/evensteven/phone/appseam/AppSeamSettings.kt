package org.evensteven.phone.appseam

import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.push.PushMode
import org.evensteven.phone.push.PushWakeChoice
import org.evensteven.phone.ui.seam.SettingsSeam

/**
 * App-side impl of the settings-repository seam (#20 slice 6): every writer
 * delegates to EvenStevenApp.instance.settingsRepository with identical
 * arguments; enum entry names are resolved app-side.
 */
object AppSeamSettings : SettingsSeam {

    private val repo get() = EvenStevenApp.instance.settingsRepository

    override fun setBatteryExemptionAsked() = repo.setBatteryExemptionAsked()
    override fun setFsiExplainerDismissed(dismissed: Boolean) = repo.setFsiExplainerDismissed(dismissed)

    override fun setPushEnabled(enabled: Boolean) = repo.setPushEnabled(enabled)

    override fun setPushWakeChoice(choiceName: String) =
        repo.setPushWakeChoice(PushWakeChoice.valueOf(choiceName))

    override fun setPushMode(modeName: String) = repo.setPushMode(PushMode.valueOf(modeName))

    override fun setPushDistributorPackage(packageName: String) = repo.setPushDistributorPackage(packageName)

    override fun setPushNtfyConfig(serverUrl: String, topic: String) = repo.setPushNtfyConfig(serverUrl, topic)

    override fun setPushRfc8599Enabled(enabled: Boolean) = repo.setPushRfc8599Enabled(enabled)

    override fun setPushWebPushEncrypted(enabled: Boolean) = repo.setPushWebPushEncrypted(enabled)

    override fun ntfyServerUrl(): String = repo.current.pushNtfyServerUrl
}
