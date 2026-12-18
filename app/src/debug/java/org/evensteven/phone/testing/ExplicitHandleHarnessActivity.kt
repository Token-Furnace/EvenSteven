package org.evensteven.phone.testing

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.widget.FrameLayout
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.userIdFromHandleString
import org.evensteven.phone.ui.CallIntentActivity

/**
 * Debug-only explicit-handle harness for the #28/#334 device leg.
 *
 * It exists only in the `debug` source set (declared by
 * `app/src/debug/AndroidManifest.xml`), never in a release build. The
 * instrumentation test (androidTest) launches it in the app process with
 * [EXTRA_MODE]/[EXTRA_NUMBER], it fires one explicit `ACTION_CALL` intent at
 * [CallIntentActivity], and it records what it fired in [last] so the test
 * can assert the full handle identity.
 *
 * Why a debug activity and not an androidTest one: a test-APK activity runs in
 * the test APK's own process, while `Instrumentation` (and therefore the
 * `androidTest` code) runs in the target app process; `Instrumentation`
 * `startActivitySync` refuses to start an activity whose `processName` differs
 * from the instrumentation process, so `ActivityScenario` cannot launch an
 * androidTest-manifest activity in an application module. The documented
 * workaround is to declare test activities in the `debug` (or production)
 * manifest, which is also what the existing debug fixture provider does.
 *
 * The handle modes copy a real, currently eligible SIM account discovered by
 * [TelecomManager.getCallCapablePhoneAccounts]:
 * - [MODE_EXACT]: the real handle (component + id + user) exactly as Telecom
 *   reports it, so the app's full-identity gate must match it Exactly.
 * - [MODE_WRONG_PACKAGE]: same class + id, package replaced with this app's
 *   package (never an exact match).
 * - [MODE_WRONG_USER]: same component + id, user replaced with a secondary
 *   profile's user when one exists.
 * - [MODE_MISSING]: same component + user, handle id that is not in the
 *   inventory.
 * - [MODE_NONE]: no handle extra at all (ordinary `tel:` routing).
 *
 * The harness only fires the intent. Whether the app places, rejects or asks
 * is observed by the test; a placement is captured by the coordinator's
 * test-only placement seam, so no real call is ever dialed for the Exact case.
 */
class ExplicitHandleHarnessActivity : Activity() {

    /** What the harness fired, read by the instrumentation test after launch. */
    data class Fired(
        val mode: String,
        val number: String,
        val handle: PhoneAccountHandle?,
        val skipReason: String? = null
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this))
        last = fire()
    }

    private fun fire(): Fired {
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_EXACT
        val number = intent.getStringExtra(EXTRA_NUMBER) ?: DEFAULT_NUMBER
        val exact = exactSimHandle()
        val handle: PhoneAccountHandle? = when (mode) {
            MODE_EXACT -> exact
            MODE_WRONG_PACKAGE -> exact?.let {
                PhoneAccountHandle(
                    ComponentName(packageName, it.componentName.className),
                    it.id,
                    it.userHandle
                )
            }
            MODE_WRONG_USER -> exact?.let {
                val secondary = secondaryUserHandle()
                    ?: return Fired(mode, number, null, "no-secondary-user")
                PhoneAccountHandle(it.componentName, it.id, secondary)
            }
            MODE_MISSING -> exact?.let {
                PhoneAccountHandle(it.componentName, "${it.id}-missing", it.userHandle)
            }
            MODE_NONE -> null
            else -> return Fired(mode, number, null, "unknown-mode")
        }
        if (handle == null && mode != MODE_NONE) {
            return Fired(mode, number, null, "no-exact-sim-account")
        }
        val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$number"))
            .setComponent(ComponentName(this, CallIntentActivity::class.java))
        if (handle != null) {
            callIntent.putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
        }
        startActivity(callIntent)
        return Fired(mode, number, handle)
    }

    /**
     * First call-capable Telecom account whose full identity is also an eligible
     * line in the app's current SIM inventory. Using the raw Telecom handle keeps
     * the exact case a REAL account (component, id and user all from Telecom).
     */
    private fun exactSimHandle(): PhoneAccountHandle? {
        val candidates = EvenStevenApp.instance.simRepository.refreshSims().lines.map { it.id }
        if (candidates.isEmpty()) return null
        val telecom = getSystemService(TelecomManager::class.java) ?: return null
        return telecom.callCapablePhoneAccounts.firstOrNull { handle ->
            CallLineId.Sim(
                packageName = handle.componentName.packageName,
                componentClassName = handle.componentName.className,
                handleId = handle.id,
                userId = userIdFromHandleString(handle.userHandle.toString())
            ) in candidates
        }
    }

    private fun secondaryUserHandle(): UserHandle? {
        val profiles = runCatching {
            getSystemService(UserManager::class.java).userProfiles
        }.getOrDefault(emptyList())
        val current = Process.myUserHandle()
        return profiles.firstOrNull { it != current }
    }

    companion object {
        const val EXTRA_MODE = "harness_mode"
        const val EXTRA_NUMBER = "harness_number"

        const val MODE_EXACT = "exact"
        const val MODE_WRONG_PACKAGE = "wrong-package"
        const val MODE_WRONG_USER = "wrong-user"
        const val MODE_MISSING = "missing"
        const val MODE_NONE = "none"

        const val DEFAULT_NUMBER = "18002428478"

        @Volatile
        var last: Fired? = null
    }
}
