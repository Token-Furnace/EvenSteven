package org.evensteven.phone.ui

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.evensteven.phone.service.UnifiedCallCoordinator
import org.evensteven.phone.service.UnifiedCallCoordinator.SelectPhoneAccountRequest

/** How Android ended an unlock request (KeyguardManager.KeyguardDismissCallback). */
internal enum class UnlockEnd { UNLOCKED, CANCELLED, ERROR }

/**
 * #895: another app placed a call that needs a SIM choice while the phone is
 * locked. The question is behind the lock screen, so ask to unlock. The app
 * itself never becomes visible over the lock screen: that would show call
 * history and messages.
 *
 * Only a person cancelling ends the call. Android also reports "cancelled" when
 * the screen goes dark (Galaxy S25: 5.0 s after it came on, reported 0.2 s after
 * sleep began). Then the call keeps waiting, and the question is there once the
 * person unlocks.
 *
 * Main thread only. The Android calls are passed in so this can be unit tested.
 */
internal class LockedLinePickerUnlock(
    private val pending: () -> SelectPhoneAccountRequest?,
    private val isLocked: () -> Boolean,
    private val isScreenOn: () -> Boolean,
    /** Turns the screen on and keeps it on (true), or gives it back to Android (false). */
    private val holdScreen: (Boolean) -> Unit,
    private val requestUnlock: (onEnded: (UnlockEnd) -> Unit) -> Unit,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val dismiss: (SelectPhoneAccountRequest) -> Unit,
    private val log: (String) -> Unit,
) {
    private class Ask(val request: SelectPhoneAccountRequest) {
        var holding = true
        var screenWentOff = false
    }

    private var current: Ask? = null

    fun askIfNeeded() {
        val request = pending() ?: return
        if (request.unlockAsked || !isLocked()) return
        // After the screen went dark once, never light it again by ourselves.
        if (request.leftWaiting && !isScreenOn()) return
        request.unlockAsked = true
        val ask = Ask(request)
        current = ask
        holdScreen(true)
        later(SCREEN_HOLD_MS) { release(ask) }
        log("asked to unlock")
        requestUnlock { end -> if (current === ask) onUnlockEnded(ask, end) }
    }

    /** The phone's screen went off, for whatever reason. */
    fun onScreenOff() {
        val ask = current ?: return
        ask.screenWentOff = true
        release(ask)
    }

    /** The question was answered, or the call ended: nothing to unlock for any more. */
    fun onRequestChanged() {
        val ask = current ?: return
        if (pending() !== ask.request) finish(ask)
    }

    /**
     * The activity goes away; the call keeps waiting. A cancel report or timer of
     * this request means nothing any more, and the next activity may ask again.
     */
    fun onDestroy() {
        val ask = current ?: return
        ask.request.unlockAsked = false
        if (ask.screenWentOff) ask.request.leftWaiting = true
        finish(ask, "screen closed, call keeps waiting")
    }

    private fun onUnlockEnded(ask: Ask, end: UnlockEnd) {
        // Given back before judging: if only our hold kept the screen on, it goes
        // dark now. After Back it stays on, because a key press restarts the timeout.
        release(ask)
        when (end) {
            UnlockEnd.UNLOCKED -> finish(ask, "unlocked, question shown")
            UnlockEnd.ERROR -> {
                // The person can still unlock by hand and find the question.
                ask.request.unlockAsked = false
                ask.request.leftWaiting = true
                finish(ask, "unlock error, call keeps waiting")
            }
            // The report can come just before the screen counts as off.
            UnlockEnd.CANCELLED -> later(CANCEL_SETTLE_MS) { if (current === ask) judgeCancel(ask) }
        }
    }

    private fun judgeCancel(ask: Ask) {
        when {
            !isLocked() -> finish(ask, "unlocked another way, question shown")
            ask.screenWentOff || !isScreenOn() -> {
                ask.request.unlockAsked = false
                ask.request.leftWaiting = true
                finish(ask, "screen went off, call keeps waiting")
            }
            else -> {
                finish(ask, "person cancelled the unlock request, ending the call")
                dismiss(ask.request)
            }
        }
    }

    private fun release(ask: Ask) {
        if (!ask.holding) return
        ask.holding = false
        // A newer request may be holding the screen by now.
        if (current === ask) holdScreen(false)
    }

    private fun finish(ask: Ask, reason: String? = null) {
        release(ask)
        current = null
        reason?.let(log)
    }

    companion object {
        /** Upper limit for keeping the screen on: time to notice, pick the phone up and type a PIN. */
        const val SCREEN_HOLD_MS = 30_000L
        const val CANCEL_SETTLE_MS = 1_000L
    }
}

/** [LockedLinePickerUnlock] connected to Android for [activity]. */
internal fun lockedLinePickerUnlock(
    activity: ComponentActivity,
    coordinator: UnifiedCallCoordinator,
): LockedLinePickerUnlock {
    val keyguard = activity.getSystemService(KeyguardManager::class.java)
    val power = activity.getSystemService(PowerManager::class.java)
    val handler = Handler(Looper.getMainLooper())
    // Not FLAG_KEEP_SCREEN_ON: Android ignores it on a window hidden by the lock
    // screen. The power button still turns the screen off.
    @Suppress("DEPRECATION")
    val screenLock = power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "EvenSteven:simQuestion")
        .apply { setReferenceCounted(false) }
    lateinit var unlock: LockedLinePickerUnlock
    var receiver: BroadcastReceiver? = null
    unlock = LockedLinePickerUnlock(
        pending = { coordinator.selectPhoneAccountRequest.value },
        isLocked = { keyguard.isKeyguardLocked },
        isScreenOn = { power.isInteractive },
        holdScreen = { on ->
            // KeyguardManager.requestDismissKeyguard: "If the value set for the Activity
            // attr turnScreenOn is true, the screen will turn on when the keyguard is
            // dismissed." It must be set before asking, and is taken back afterwards.
            activity.setTurnScreenOn(on)
            if (on) {
                screenLock.acquire(LockedLinePickerUnlock.SCREEN_HOLD_MS)
            } else if (screenLock.isHeld) {
                screenLock.release()
            }
        },
        requestUnlock = { onEnded ->
            if (receiver == null) {
                receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) = unlock.onScreenOff()
                }.also {
                    ContextCompat.registerReceiver(
                        activity, it, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
                }
            }
            keyguard.requestDismissKeyguard(activity, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = onEnded(UnlockEnd.UNLOCKED)
                override fun onDismissCancelled() = onEnded(UnlockEnd.CANCELLED)
                override fun onDismissError() = onEnded(UnlockEnd.ERROR)
            })
        },
        later = { delayMs, action -> handler.postDelayed(action, delayMs) },
        dismiss = { request ->
            if (coordinator.selectPhoneAccountRequest.value === request) {
                coordinator.dismissSelectPhoneAccountRequest("unlock request cancelled")
            }
        },
        log = { Log.i("SimQuestion", it) },
    )
    activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY) {
            unlock.onDestroy()
            receiver?.let { runCatching { activity.unregisterReceiver(it) } }
            receiver = null
        }
    })
    return unlock
}
