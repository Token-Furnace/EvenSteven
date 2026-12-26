package org.evensteven.phone.appseam

import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.ui.seam.CallCoordinatorSeam

/**
 * App-side impl of the bounded call-coordinator seam (#20 slice 6): only the
 * settings sheet's syncSipAccounts calls; delegates to
 * EvenStevenApp.instance.callCoordinator with identical arguments.
 */
object AppSeamCallCoordinator : CallCoordinatorSeam {
    override fun syncSipAccounts(accounts: List<SipAccount>) =
        EvenStevenApp.instance.callCoordinator.syncSipAccounts(accounts)
}
