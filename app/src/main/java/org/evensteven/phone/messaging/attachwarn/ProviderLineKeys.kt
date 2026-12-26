package org.evensteven.phone.messaging.attachwarn

import org.evensteven.phone.model.ProviderPreset
import org.evensteven.phone.model.SipAccount
import java.util.Locale

/**
 * PROVIDER-REJECT slice D trigger precision (#757 TRIGGER PRECISION): the popup matches rows
 * FOR THAT LINE's provider, taken from the account profile (preset brand; a custom voip.ms
 * domain line still classifies voip.ms the way the rest of the app classifies it).
 */
fun lineProviderId(account: SipAccount?): String? {
    if (account == null) return null
    val brand = account.preset.brandName.trim().lowercase(Locale.ROOT)
    if (account.preset != ProviderPreset.CUSTOM) return brand
    return if (org.evensteven.phone.service.SipCallTransitions.isAudioOnlyProviderDomain(account.domain)) "voip.ms" else brand
}
