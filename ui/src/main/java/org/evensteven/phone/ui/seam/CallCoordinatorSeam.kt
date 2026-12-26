package org.evensteven.phone.ui.seam

import org.evensteven.phone.model.SipAccount

/**
 * #20 slice 6 settings-family seam, bounded cut: only the settings sheet's
 * syncSipAccounts calls go through this seam (the full coordinator seam is a
 * later incall slice). App-side impl reads
 * EvenStevenApp.instance.callCoordinator inside the impl; :ui stays free of
 * app couplings.
 */
interface CallCoordinatorSeam {
    fun syncSipAccounts(accounts: List<SipAccount>)
}
