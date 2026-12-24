package org.evensteven.phone.ui.incall

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

/**
 * #1038: only the video view follows the phone in all four directions, even
 * with rotation locked; everything else respects the lock. Linphone's Android
 * platform helper reads the display rotation, so sent video follows this.
 */
fun callScreenOrientation(videoStage: Boolean): Int =
    if (videoStage) ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
    else ActivityInfo.SCREEN_ORIENTATION_FULL_USER

@Composable
fun CallOrientationEffect(activity: Activity, videoStage: Boolean) {
    LaunchedEffect(videoStage) {
        activity.requestedOrientation = callScreenOrientation(videoStage)
    }
}
