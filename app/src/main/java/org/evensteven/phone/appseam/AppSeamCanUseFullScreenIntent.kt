package org.evensteven.phone.appseam

import android.content.Context
import org.evensteven.phone.service.FullScreenIntentCompat
import org.evensteven.phone.ui.seam.CanUseFullScreenIntent

object AppSeamCanUseFullScreenIntent : CanUseFullScreenIntent {
    override fun canUse(context: Context): Boolean = FullScreenIntentCompat.canUseFullScreenIntentCompat(context)
}
