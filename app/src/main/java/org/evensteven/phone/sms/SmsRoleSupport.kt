package org.evensteven.phone.sms

import android.content.Context
import android.content.Intent
import android.provider.Settings
import java.util.ServiceLoader
import org.evensteven.phone.ui.sms.SmsRoleAction
import org.evensteven.smsprovider.SmsRoleSnapshot

/**
 * Main-source seam for the proof flavor's SMS role support (#38/#39).
 *
 * Carrier-role APIs stay confined to the carrier-SMS implementation (guarded
 * by scripts/test_play_policy.py), which lives behind this interface and is
 * discovered via [ServiceLoader]. Without it every entry point answers
 * UNAVAILABLE/null — no role prompt, no component sync.
 */
interface SmsRoleSupport {
    fun snapshot(context: Context): SmsRoleSnapshot
    fun requestIntent(context: Context): Intent?
}

object SmsRoleSupportHolder {

    private val impl: SmsRoleSupport? by lazy {
        runCatching { ServiceLoader.load(SmsRoleSupport::class.java).firstOrNull() }.getOrNull()
    }

    fun actionFor(context: Context): SmsRoleAction {
        val support = impl ?: return SmsRoleAction.UNAVAILABLE
        val s = support.snapshot(context)
        return decide(
            supported = s.roleSupported,
            available = s.roleAvailable,
            held = s.roleHeld,
        )
    }

    /** Pure decision, mirrored from the screening pattern: held wins. */
    fun decide(
        supported: Boolean,
        available: Boolean?,
        held: Boolean,
    ): SmsRoleAction = when {
        !supported -> SmsRoleAction.UNAVAILABLE
        held -> SmsRoleAction.ALREADY_HELD
        available == true -> SmsRoleAction.REQUEST_SMS
        available == false -> SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS
        else -> SmsRoleAction.UNAVAILABLE // observation failed: stay hidden
    }

    fun requestIntent(context: Context): Intent? = impl?.requestIntent(context)

    /** Plain system Default-apps settings intent (no role token needed here). */
    fun defaultAppsSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
}
