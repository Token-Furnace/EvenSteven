package org.evensteven.phone.testing

import android.app.Activity
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.widget.FrameLayout

/**
 * Issue #828 debug-only death triggers (app/src/debug ONLY; never in
 * release/main source sets). Emulator smoke shapes from the ES-REPORT-01
 * design notes; expected reasons are PARTIAL where device verification flags
 * uncertainty — do not hard-assert them in tests or copy.
 *
 * Reachability (debug builds only, declared in the debug manifest overlay
 * app/src/debug/AndroidManifest.xml, non-exported):
 *   adb shell am start -n org.evensteven.phone/.testing.ExitDeathTriggerActivity \
 *       --es trigger crash|anr|signal
 * (shell uid may start non-exported components on debuggable builds; the
 * emulator leg verifies — if refused, fall back to instrumentation launch.)
 *
 * API note: android.system.Os/OsConstants is API 24 and minSdk is 26, so no
 * version guard is needed here.
 * Before a smoke run, reset the system exit history so only your trigger
 * remains: `am clear-exit-info org.evensteven.phone` (system persists exit
 * history under /data/system/procexitstore; survives reboot, cleared by
 * uninstall, kept across in-place updates).
 *
 * Triggers:
 *  - crash: uncaught JVM exception on the main thread (existing slice-1
 *    capture path; expected reason PARTIAL, design table says CRASH 4).
 *  - anr: main-thread sleep past the ANR timeout (slow on emulator; budget
 *    the window). Expected reason PARTIAL (design table says ANR 6).
 *  - signal: SIGSEGV delivered to our own pid via android.system.Os.kill.
 *    Expected reason PARTIAL: the design table says SIGNALED 2 + status=signal
 *    no., but AOSP debuggerd/NativeCrashListener sources suggest an external
 *    SIGSEGV may record CRASH_NATIVE 5/status 11 instead — the smoke leg
 *    settles it; this trigger never claims a shape.
 *
 * CRASH_NATIVE true segfault (a tiny debug-only JNI null-deref lib) was
 * assessed and SKIPPED in this slice: the app module has no CMake integration
 * today and a debug-variant-only native build could not be kept provably out
 * of release packaging; follow-up is the lab native audio hook placement, not
 * a new module here.
 */
class ExitDeathTriggerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this))
        val trigger = intent.getStringExtra(EXTRA_TRIGGER) ?: TRIGGER_CRASH
        when (trigger) {
            TRIGGER_ANR -> {
                // Main-thread block past the ANR timeout; never return.
                Thread.sleep(ANR_BLOCK_MS)
                finishAndRemoveTask()
            }
            TRIGGER_SIGNAL -> {
                Os.kill(Process.myPid(), OsConstants.SIGSEGV)
                // unreachable when the signal lands
                finishAndRemoveTask()
            }
            else -> throw IllegalStateException("ES-REPORT-01 debug trigger: JVM crash")
        }
    }

    companion object {
        const val EXTRA_TRIGGER = "trigger"
        const val TRIGGER_CRASH = "crash"
        const val TRIGGER_ANR = "anr"
        const val TRIGGER_SIGNAL = "signal"
        private const val ANR_BLOCK_MS = 30_000L
    }
}
