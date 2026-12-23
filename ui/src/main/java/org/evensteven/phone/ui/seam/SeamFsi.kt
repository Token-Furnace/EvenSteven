package org.evensteven.phone.ui.seam

import android.os.Build

/** Pure visibility for the one-time FSI explainer in settings (API 34+ only). */
fun shouldShowFsiExplainer(sdkInt: Int, canUseFsi: Boolean, dismissed: Boolean): Boolean =
    sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !canUseFsi && !dismissed
