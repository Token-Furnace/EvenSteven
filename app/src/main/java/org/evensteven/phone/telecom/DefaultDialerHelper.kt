package org.evensteven.phone.telecom

import android.Manifest
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import org.evensteven.phone.data.RoleConsent
import org.evensteven.phone.data.RoleConsentStore

object DefaultDialerHelper {

    fun isDefaultDialer(context: Context): Boolean {
        return runCatching {
            // minSdk 30 (#1357): RoleManager exists on every supported device.
            val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            roleManager?.isRoleHeld(RoleManager.ROLE_DIALER) == true
        }.getOrDefault(false)
    }

    /**
     * Default-dialer role, the user's agreement AND call-log permission. Play
     * policy allows call-log access only while holding the default phone/dialer
     * role. The permission alone proves neither: Android's texting role grants
     * it too, and a role given in Android's settings skips our explanation.
     */
    fun hasCallLogAccess(context: Context): Boolean =
        isDefaultDialer(context) &&
            RoleConsentStore.isAgreed(context, RoleConsent.CALLS) &&
            context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    /**
     * True when EvenSteven is not the default phone app while SIM or phone
     * accounts exist: without the role (or phone-number access) the phone
     * accounts' metadata cannot be read, so every SIM line is dropped as
     * unverifiable and texting has no SIM to send on (#1153). The refusal
     * must name this cause and the fix instead of a bare send failure.
     */
    fun phoneRoleBlocksSimAccess(context: Context): Boolean {
        if (isDefaultDialer(context)) return false
        val active = runCatching {
            context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
        }.getOrDefault(emptyList())
        if (active.isNotEmpty()) return true
        val handles = runCatching {
            (context.getSystemService(TelecomManager::class.java))?.callCapablePhoneAccounts.orEmpty()
        }.getOrDefault(emptyList())
        // Own SIP/self-managed accounts never count: mirror SimDiscovery's
        // own-package exclusion so a SIM-less device cannot false-positive.
        return handles.any {
            it.userHandle == android.os.Process.myUserHandle() &&
                it.componentName.packageName != context.packageName
        }
    }

    fun createRequestDefaultDialerIntent(context: Context): Intent? {
        return runCatching {
            val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER)
            } else {
                null
            }
        }.getOrNull()
    }

    /**
     * Current CALL_SCREENING role state, re-read after the role activity
     * returns and on every resume (there is no public role-holder broadcast).
     *
     * This is separate from the dialer role: reading it never changes the
     * Phone, SMS or default-dialer defaults. The role model is API 29+, and
     * the app floor is 30 (#1357), so it is always supported.
     */
    fun callScreeningRoleState(context: Context): ScreeningRoleState {
        return runCatching {
            val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            ScreeningRoleState(
                roleAvailable = roleManager?.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) == true,
                roleHeld = roleManager?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true,
            )
        }.getOrDefault(ScreeningRoleState(roleAvailable = false, roleHeld = false))
    }

    /**
     * Explicit, opt-in request for the CALL_SCREENING role only; null when
     * unsupported, unavailable or already held. Mirrors
     * [createRequestDefaultDialerIntent] but never touches the dialer role.
     */
    fun createRequestCallScreeningRoleIntent(context: Context): Intent? {
        return runCatching {
            val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            if (roleManager != null &&
                roleManager.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) &&
                !roleManager.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)
            ) {
                roleManager.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)
            } else {
                null
            }
        }.getOrNull()
    }

    /**
     * Plain system Default-apps settings intent, for devices where
     * RoleManager reports CALL_SCREENING unavailable even though the role
     * is grantable there (Samsung). Opening settings never creates a role
     * request intent, so the availability gate above stays untouched.
     */
    fun createDefaultAppsSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)

    // The broadcast triggers a fresh role check. Never trust intent extras.
    fun registerDefaultDialerChangedReceiver(
        context: Context,
        onChanged: () -> Unit
    ): BroadcastReceiver? = runCatching {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action == TelecomManager.ACTION_DEFAULT_DIALER_CHANGED) onChanged()
            }
        }
        val filter = IntentFilter(TelecomManager.ACTION_DEFAULT_DIALER_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        receiver
    }.getOrNull()

    fun unregisterDefaultDialerChangedReceiver(context: Context, receiver: BroadcastReceiver?) {
        if (receiver == null) return
        runCatching { context.unregisterReceiver(receiver) }
    }
}
