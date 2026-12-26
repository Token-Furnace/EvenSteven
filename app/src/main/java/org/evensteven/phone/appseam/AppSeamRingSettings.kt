package org.evensteven.phone.appseam

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.seam.RingSettingsSeam

/**
 * App-side impl of the ring-settings seam (#20 slice 6): every member delegates
 * to EvenStevenApp.instance.ringSettingsRepository with identical arguments.
 */
object AppSeamRingSettings : RingSettingsSeam {

    private val repo get() = EvenStevenApp.instance.ringSettingsRepository

    override val settings: StateFlow<Map<String, AccountRingSettings>>
        get() = repo.settings

    override fun set(accountKey: String, value: AccountRingSettings) = repo.set(accountKey, value)

    override fun importCustomTone(accountKey: String, uri: Uri): Result<String> = repo.importCustomTone(accountKey, uri)

    override fun clearCustomTone(accountKey: String) = repo.clearCustomTone(accountKey)
}
