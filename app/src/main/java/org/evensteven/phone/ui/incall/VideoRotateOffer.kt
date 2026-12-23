package org.evensteven.phone.ui.incall

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.database.ContentObserver
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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

/**
 * Whether the user lets the system rotate at all: `ACCELEROMETER_ROTATION` is
 * 0 while the rotation lock is on. Missing means the platform default (on).
 */
internal fun autoRotateEnabled(resolver: ContentResolver): Boolean =
    Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1) != 0

/** What the video stage renders for the offer, plus its three answers. */
internal class VideoRotateOfferHandle(
    val state: RotateOfferState,
    val onButtonTap: () -> Unit,
    val onYes: () -> Unit,
    val onNo: () -> Unit,
)

/**
 * Runs the offer while [enabled] (the video stage is shown) *and* the system
 * auto-rotate switch is on:
 *
 * - holds the current window orientation with
 *   [ActivityInfo.SCREEN_ORIENTATION_LOCKED] on the exact orientation already
 *   shown (no rotation table needed to hold it), and restores the manifest
 *   value (`fullUser`) when the stage ends, the activity stops, or the user
 *   turns the rotation lock on;
 * - with the user's rotation lock on it neither offers anything nor touches
 *   `requestedOrientation` (the setting is observed live);
 * - feeds [OrientationEventListener] degrees (hysteresis applied) into the
 *   machine as candidates, unregistering the listener when disabled;
 * - ticks the machine every 100 ms so debounce and timeouts fire even when
 *   the sensor goes quiet.
 *
 * Accepting the offer (button or Yes) requests the confirmed physical
 * orientation and tells the machine the shown orientation is now that value;
 * the configuration sync below corrects it if the system lands elsewhere.
 *
 * The machine is remembered per [callId], so a second call in the same
 * activity starts from a clean state (no inherited suppression/candidate).
 */
@Composable
internal fun rememberVideoRotateOffer(
    callId: String,
    enabled: Boolean,
    accessibilityAid: Boolean,
): VideoRotateOfferHandle {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val machineState: MutableState<RotateOfferState> = remember(context, callId) {
        mutableStateOf(RotateOfferState(shown = currentShownOrientation(context)))
    }

    // The user's rotation lock wins: observe the system switch while the
    // offer is around, and re-read it when it changes (or on registration).
    val resolver = context.contentResolver
    var autoRotate by remember(resolver) { mutableStateOf(autoRotateEnabled(resolver)) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                autoRotate = autoRotateEnabled(resolver)
            }
        }
        resolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION),
            false,
            observer,
        )
        autoRotate = autoRotateEnabled(resolver)
        onDispose { resolver.unregisterContentObserver(observer) }
    }

    // The window is not ours while the activity is stopped (screen off, Home):
    // release the lock, the sensor and the ticker, and re-apply on start.
    val lifecycleOwner = LocalLifecycleOwner.current
    var started by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> started = true
                Lifecycle.Event.ON_STOP -> started = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val active = enabled && autoRotate && started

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

    DisposableEffect(active, activity, callId) {
        val act = activity
        if (active && act != null) {
            val shownNow = currentShownOrientation(context)
            val now = SystemClock.elapsedRealtime()
            val synced = VideoRotateLogic.onShownChanged(machineState.value, shownNow, now)
            if (synced != machineState.value) machineState.value = synced
            // Hold exactly what is on screen: no orientation table involved.
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
            listener.enable()
        }
        onDispose {
            if (active && act != null) {
                listener.disable()
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            }
        }
    }

    // A rotation the user accepted lands here as a configuration change: keep
    // the machine's shown orientation describing the window as it is.
    val configuration = LocalConfiguration.current
    LaunchedEffect(active, callId, configuration.orientation, configuration.screenWidthDp, configuration.screenHeightDp) {
        if (!active) return@LaunchedEffect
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

    LaunchedEffect(active, callId, accessibilityAid) {
        if (!active) return@LaunchedEffect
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
        if (!active) return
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

    // While the offer is not allowed (rotation lock, stopped activity) show
    // nothing: the faded-out exit animation still runs, but no stale phase
    // can keep an offer on screen or accept a tap.
    val state = if (active) machineState.value else machineState.value.copy(phase = RotateOfferPhase.NONE)

    return VideoRotateOfferHandle(
        state = state,
        onButtonTap = { acceptOffer() },
        onYes = { acceptOffer() },
        onNo = {
            if (active) machineState.value = VideoRotateLogic.onNo(machineState.value)
        },
    )
}
