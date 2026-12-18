package org.evensteven.phone.sms

import android.content.Context
import android.content.Intent
import android.provider.Settings
import java.util.ServiceLoader
import org.evensteven.smsprovider.SmsRoleSnapshot

/** What the SMS-role offer should do (proof flavor only; mirrors screening). */
enum class SmsRoleAction {
    UNAVAILABLE,
    ALREADY_HELD,
    REQUEST_SMS,
    OPEN_DEFAULT_APPS_SETTINGS,
}

/**
 * Main-source seam for the proof flavor's SMS role support (#38/#39).
 *
 * The release build must not reference carrier-role APIs (guarded by
 * scripts/test_play_policy.py), so the real implementation lives in the
 * smsRoleProof source set behind this interface and is discovered via
 * [ServiceLoader]. Release builds find no implementation and every entry
 * point answers UNAVAILABLE/null — no role prompt, no component sync.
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
