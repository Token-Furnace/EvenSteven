package org.evensteven.phone.appseam

import android.content.Context
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.ui.seam.ForegroundServiceStarter

object AppSeamForegroundServiceStarter : ForegroundServiceStarter {
    override fun startSipForegroundService(context: Context): Boolean = SipForegroundService.start(context)
}
