package org.evensteven.phone.appseam

import android.content.Context
import org.evensteven.phone.service.canUseFullScreenIntentCompat
import org.evensteven.phone.ui.seam.CanUseFullScreenIntent

object AppSeamCanUseFullScreenIntent : CanUseFullScreenIntent {
    override fun canUse(context: Context): Boolean = canUseFullScreenIntentCompat(context)
}
