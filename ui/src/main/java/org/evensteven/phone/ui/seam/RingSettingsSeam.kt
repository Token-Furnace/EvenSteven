package org.evensteven.phone.ui.seam

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.ui.ring.AccountRingSettings

/**
 * #20 slice 6 settings-family seam: the ring-settings repository behind the
 * settings sheet's ring editor. App-side impl reads
 * EvenStevenApp.instance.ringSettingsRepository inside the impl; :ui stays
 * free of app couplings. The state type is the pure ui.ring model.
 */
interface RingSettingsSeam {
    val settings: StateFlow<Map<String, AccountRingSettings>>
    fun set(accountKey: String, value: AccountRingSettings)
    fun importCustomTone(accountKey: String, uri: Uri): Result<String>
    fun clearCustomTone(accountKey: String)
}
