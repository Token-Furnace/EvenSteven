package org.evensteven.phone.ui.seam

import android.content.Context

/**
 * Answers whether the platform currently allows full-screen intents (#20
 * service-package seam). Screens receive this as an injected parameter.
 */
interface CanUseFullScreenIntent {
    fun canUse(context: Context): Boolean
}
