package org.evensteven.phone.ui.incall

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay

/**
 * Thin Android glue for the video-call rotation offer: it owns the sensor
 * listener, the activity orientation lock, and the ticker, and forwards
 * everything else to the pure machine in [VideoRotateLogic]. Nothing here
 * decides anything the machine does not.
 */

/** The exact activity orientation that locks the window to this shown orientation. */
internal fun VideoShownOrientation.toActivityOrientation(): Int = when (this) {
    VideoShownOrientation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    VideoShownOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    VideoShownOrientation.REVERSE_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
    VideoShownOrientation.REVERSE_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Suppress("DEPRECATION")
private fun displayRotationDegrees(context: Context): Int {
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    return (windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0) * 90
}

/**
 * Whether the display is natural-landscape right now, from the configuration
 * axis and the display rotation (see [VideoRotateLogic.naturalLandscape]).
 * Neither signal alone says it: a landscape configuration at rotation 90 is a
 * portrait-natural phone held sideways, at rotation 0 a landscape tablet.
 */
internal fun naturalLandscapeNow(context: Context): Boolean =
    VideoRotateLogic.naturalLandscape(
        configurationLandscape =
            context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
        displayRotationDegrees = displayRotationDegrees(context),
    )

/** The orientation the window is actually shown in, normal vs reverse included. */
internal fun currentShownOrientation(context: Context): VideoShownOrientation =
    VideoRotateLogic.shownForDisplayRotation(
        rotationDegrees = displayRotationDegrees(context),
        naturalLandscape = naturalLandscapeNow(context),
    )

/** What the video stage renders for the offer, plus its three answers. */
internal class VideoRotateOfferHandle(
    val state: RotateOfferState,
    val onButtonTap: () -> Unit,
    val onYes: () -> Unit,
    val onNo: () -> Unit,
)

/**
 * Runs the offer while [enabled] (the video stage is shown):
 *
 * - locks the activity to the exact currently shown orientation, so the
 *   screen does not rotate by itself, and restores the manifest value
 *   (`fullUser`) when the stage ends;
 * - feeds [OrientationEventListener] degrees (hysteresis applied) into the
 *   machine as candidates, unregistering the listener when disabled;
 * - ticks the machine every 100 ms so debounce and timeouts fire even when
 *   the sensor goes quiet.
 *
 * Accepting the offer (button or Yes) requests the confirmed physical
 * orientation and tells the machine the shown orientation is now that value;
 * the configuration sync below corrects it if the system lands elsewhere.
 */
@Composable
internal fun rememberVideoRotateOffer(
    enabled: Boolean,
    accessibilityAid: Boolean,
): VideoRotateOfferHandle {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val machineState: MutableState<RotateOfferState> = remember(context) {
        mutableStateOf(RotateOfferState(shown = currentShownOrientation(context)))
    }

    val listener = remember(context, machineState) {
        object : OrientationEventListener(context, SensorManager.SENSOR_DELAY_NORMAL) {
            override fun onOrientationChanged(orientation: Int) {
                val current = machineState.value
                val candidate = VideoRotateLogic.orientationForDegree(
                    degrees = orientation,
                    naturalLandscape = naturalLandscapeNow(context),
                    previous = current.candidate,
                )
                val next = VideoRotateLogic.onCandidate(
                    current,
                    candidate,
                    SystemClock.elapsedRealtime(),
                )
                if (next != current) machineState.value = next
            }
        }
    }

    DisposableEffect(enabled, activity) {
        if (enabled && activity != null) {
            val shownNow = currentShownOrientation(context)
            val now = SystemClock.elapsedRealtime()
            val synced = VideoRotateLogic.onShownChanged(machineState.value, shownNow, now)
            if (synced != machineState.value) machineState.value = synced
            activity.requestedOrientation = shownNow.toActivityOrientation()
            listener.enable()
        }
        onDispose {
            if (enabled) {
                listener.disable()
                val act = activity
                if (act != null) {
                    act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                }
            }
        }
    }

    // A rotation the user accepted lands here as a configuration change: keep
    // the machine's shown orientation describing the window as it is.
    val configuration = LocalConfiguration.current
    LaunchedEffect(enabled, configuration.orientation, configuration.screenWidthDp, configuration.screenHeightDp) {
        if (!enabled) return@LaunchedEffect
        val shownNow = currentShownOrientation(context)
        val current = machineState.value
        if (shownNow != current.shown) {
            machineState.value = VideoRotateLogic.onShownChanged(
                current,
                shownNow,
                SystemClock.elapsedRealtime(),
            )
        }
    }

    LaunchedEffect(enabled, accessibilityAid) {
        if (!enabled) return@LaunchedEffect
        while (true) {
            val current = machineState.value
            val ticked = VideoRotateLogic.tick(
                current,
                SystemClock.elapsedRealtime(),
                accessibilityAid,
            )
            if (ticked != current) machineState.value = ticked
            delay(100L)
        }
    }

    fun acceptOffer() {
        val current = machineState.value
        val target = current.physical
        var next = VideoRotateLogic.onButtonTap(current)
        if (target != null) {
            val act = activity
            if (act != null) act.requestedOrientation = target.toActivityOrientation()
            next = VideoRotateLogic.onShownChanged(next, target, SystemClock.elapsedRealtime())
        }
        machineState.value = next
    }

    return VideoRotateOfferHandle(
        state = machineState.value,
        onButtonTap = { acceptOffer() },
        onYes = { acceptOffer() },
        onNo = {
            machineState.value = VideoRotateLogic.onNo(machineState.value)
        },
    )
}
