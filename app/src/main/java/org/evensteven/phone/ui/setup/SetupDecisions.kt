package org.evensteven.phone.ui.setup

import android.Manifest
import org.evensteven.phone.ui.MainPermissionDecisions

/** #1507: the steps of the first-run setup wizard, in order. */
enum class SetupStep { WELCOME, PHONE_APP, PERMISSIONS, TEXTS, SETUP }

/** #1507: one row of the permission step and of the Setup page. */
enum class SetupPermissionRow(private val permissions: List<String>) {
    CONTACTS(listOf(Manifest.permission.READ_CONTACTS)),
    PHONE(
        listOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS,
        )
    ),
    NOTIFICATIONS(listOf(Manifest.permission.POST_NOTIFICATIONS)),
    MICROPHONE(listOf(Manifest.permission.RECORD_AUDIO)),
    NEARBY(listOf(Manifest.permission.BLUETOOTH_CONNECT));

    /** Empty when this Android version does not have the row's permissions. */
    fun permissionsFor(sdkInt: Int): List<String> {
        val known = SetupDecisions.wizardPermissions(sdkInt)
        return permissions.filter { it in known }
    }
}

/** #1507: what Android says right now. Never stored. */
data class SetupSnapshot(
    val sdkInt: Int,
    val phoneRoleAvailable: Boolean,
    val phoneRoleHeld: Boolean,
    val granted: Set<String>,
    /** Includes the app's notification switch, not only the permission. */
    val notificationsOn: Boolean,
    val smsRoleHeld: Boolean,
    /** Android's name for the current texting app; null when there is none. */
    val textingAppLabel: String?,
    val hasSipAccount: Boolean = false,
)

/** #1507: pure decisions of the setup wizard and the Setup page. */
object SetupDecisions {

    /** The list the app used to ask for at startup, plus the microphone. */
    fun wizardPermissions(sdkInt: Int): List<String> =
        MainPermissionDecisions.startupPermissions(sdkInt) + Manifest.permission.RECORD_AUDIO

    fun missingPermissions(snapshot: SetupSnapshot): List<String> =
        MainPermissionDecisions.missingPermissions(wizardPermissions(snapshot.sdkInt), snapshot.granted)

    fun rows(sdkInt: Int): List<SetupPermissionRow> =
        SetupPermissionRow.entries.filter { it.permissionsFor(sdkInt).isNotEmpty() }

    fun missingInRow(row: SetupPermissionRow, snapshot: SetupSnapshot): List<String> =
        MainPermissionDecisions.missingPermissions(row.permissionsFor(snapshot.sdkInt), snapshot.granted)

    fun rowOn(row: SetupPermissionRow, snapshot: SetupSnapshot): Boolean =
        missingInRow(row, snapshot).isEmpty() &&
            (row != SetupPermissionRow.NOTIFICATIONS || snapshot.notificationsOn)

    fun needsStep(step: SetupStep, snapshot: SetupSnapshot): Boolean = when (step) {
        // Says what the app is before anything is asked.
        SetupStep.WELCOME -> true
        SetupStep.PHONE_APP -> snapshot.phoneRoleAvailable && !snapshot.phoneRoleHeld
        SetupStep.PERMISSIONS -> missingPermissions(snapshot).isNotEmpty()
        SetupStep.TEXTS -> !snapshot.smsRoleHeld && snapshot.textingAppLabel != null
        SetupStep.SETUP -> true
    }

    /** The step to show: [current], or the first later one that still has something to do. */
    fun shownStep(current: SetupStep, snapshot: SetupSnapshot): SetupStep =
        SetupStep.entries.first { it >= current && needsStep(it, snapshot) }

    fun nextStep(shown: SetupStep, snapshot: SetupSnapshot): SetupStep =
        SetupStep.entries.firstOrNull { it > shown && needsStep(it, snapshot) } ?: SetupStep.SETUP

    /** Null on the first step that has something to do: Back then leaves the app. */
    fun previousStep(shown: SetupStep, snapshot: SetupSnapshot): SetupStep? =
        SetupStep.entries.lastOrNull { it < shown && needsStep(it, snapshot) }

    /** The Setup page says where to add an internet line until there is one. */
    fun showInternetHint(snapshot: SetupSnapshot): Boolean = !snapshot.hasSipAccount

    /**
     * A Setup page opened by hand covers what was already waiting then (a
     * running call); it closes for anything that arrives afterwards.
     */
    fun pageStaysOpen(atOpen: Collection<String>, now: Collection<String>): Boolean =
        atOpen.containsAll(now)

    fun storedStep(name: String?): SetupStep? = SetupStep.entries.firstOrNull { it.name == name }

    /**
     * Whether the wizard opens by itself at this start. Someone who updates
     * never gets it: only a fresh install, or a wizard left unfinished.
     * A pending call, number, share or message is decided by the caller.
     */
    fun shouldAutoShow(
        seen: Boolean,
        unfinished: Boolean,
        freshInstall: Boolean,
        labEnabled: Boolean,
        snapshot: SetupSnapshot,
    ): Boolean {
        if (seen || labEnabled) return false
        if (unfinished) return true
        return freshInstall &&
            (needsStep(SetupStep.PHONE_APP, snapshot) || needsStep(SetupStep.PERMISSIONS, snapshot))
    }

    fun isFreshInstall(firstInstallTime: Long, lastUpdateTime: Long): Boolean =
        firstInstallTime == lastUpdateTime
}
