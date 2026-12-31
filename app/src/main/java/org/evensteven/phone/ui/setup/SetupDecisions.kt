package org.evensteven.phone.ui.setup

import android.Manifest
import org.evensteven.phone.ui.HeldTextRow
import org.evensteven.phone.ui.IncomingIntentEvent
import org.evensteven.phone.ui.MainPermissionDecisions
import org.evensteven.phone.ui.ShareRequest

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
    fun permissionsFor(sdkInt: Int, contactsAgreed: Boolean = false): List<String> {
        val known = SetupDecisions.wizardPermissions(sdkInt, contactsAgreed)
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
    /** Label or package of the default texting app. Null only when Android names no app. */
    val textingAppLabel: String?,
    val hasSipAccount: Boolean = false,
    /** The person agreed to the use of contacts; before that the app may not ask for or read them. */
    val contactsAgreed: Boolean = false,
    val noSim: Boolean = false,
) {
    val showSmsRow: Boolean get() = smsRoleHeld || textingAppLabel != null
}

/** #1507: pure decisions of the setup wizard and the Setup page. */
object SetupDecisions {

    fun textingAppLabel(packageName: String?, label: String?): String? =
        packageName?.let { label?.takeIf(String::isNotBlank) ?: it }

    /**
     * The list the app used to ask for at startup, plus the microphone. Contacts
     * only after the calls or texts explanation, which names them, was agreed to.
     */
    fun wizardPermissions(sdkInt: Int, contactsAgreed: Boolean = false): List<String> =
        MainPermissionDecisions.startupPermissions(sdkInt) + Manifest.permission.RECORD_AUDIO +
            listOfNotNull(Manifest.permission.READ_CONTACTS.takeIf { contactsAgreed })

    fun missingPermissions(snapshot: SetupSnapshot): List<String> =
        MainPermissionDecisions.missingPermissions(
            wizardPermissions(snapshot.sdkInt, snapshot.contactsAgreed), snapshot.granted
        )

    fun rows(snapshot: SetupSnapshot): List<SetupPermissionRow> =
        SetupPermissionRow.entries.filter {
            it.permissionsFor(snapshot.sdkInt, snapshot.contactsAgreed).isNotEmpty()
        }

    fun missingInRow(row: SetupPermissionRow, snapshot: SetupSnapshot): List<String> =
        MainPermissionDecisions.missingPermissions(
            row.permissionsFor(snapshot.sdkInt, snapshot.contactsAgreed), snapshot.granted
        )

    fun rowOn(row: SetupPermissionRow, snapshot: SetupSnapshot): Boolean =
        missingInRow(row, snapshot).isEmpty() &&
            (row != SetupPermissionRow.NOTIFICATIONS || snapshot.notificationsOn)

    fun needsStep(step: SetupStep, snapshot: SetupSnapshot): Boolean = when (step) {
        // Says what the app is before anything is asked.
        SetupStep.WELCOME -> true
        SetupStep.PHONE_APP -> snapshot.phoneRoleAvailable && !snapshot.phoneRoleHeld
        SetupStep.PERMISSIONS -> missingPermissions(snapshot).isNotEmpty()
        SetupStep.TEXTS -> !snapshot.smsRoleHeld && snapshot.textingAppLabel != null && !snapshot.noSim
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

    /**
     * What waits for the user, as the wizard's pending keys: a call, a dialled
     * number or opened message, a share, a held text.
     */
    fun wizardPending(
        event: IncomingIntentEvent?,
        share: ShareRequest?,
        held: HeldTextRow?,
        primaryCallId: String?,
        secondaryCallId: String?,
    ): Set<String> = setOfNotNull(
        event?.let { "event:${it.id}" },
        share?.let { "share:${it.deliveryId}:${it.streamUri}:${it.caption}" },
        held?.let { "held:${it.id}:${it.trace}" },
        primaryCallId?.let { "call:$it" },
        secondaryCallId?.let { "call:$it" },
    )

    /** The wizard stands aside while anything waits, and comes back at the next start. */
    fun wizardShows(auto: Boolean, deferred: Boolean, pending: Collection<String>): Boolean =
        auto && !deferred && pending.isEmpty()

    fun storedStep(name: String?): SetupStep? = SetupStep.entries.firstOrNull { it.name == name }

    /** An update also retires any unfinished guide from the older version. */
    fun initialWizardStep(
        seen: Boolean,
        freshInstall: Boolean,
        labEnabled: Boolean,
        saved: SetupStep?,
    ): SetupStep? = if (freshInstall && !seen && !labEnabled) saved ?: SetupStep.WELCOME else null

    /** During setup only Continue on the permission page may ask for Contacts. */
    fun requestAfterDialer(
        fromWizard: Boolean,
        isDefaultDialer: Boolean,
        hasPermission: (String) -> Boolean,
        contactsPermissionMissing: () -> Boolean,
        stillDefault: () -> Boolean,
        launch: (Array<String>) -> Unit,
    ) {
        if (!isDefaultDialer) return
        val granted = listOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
            .filter(hasPermission).toSet()
        val missing = MainPermissionDecisions.callLogPermissionsToRequestAfterDefaultDialer(
            isDefaultDialer, granted
        ).toMutableList()
        if (!fromWizard && contactsPermissionMissing()) missing += Manifest.permission.READ_CONTACTS
        if (missing.isNotEmpty() && stillDefault()) launch(missing.toTypedArray())
    }

    fun answerPermissions(
        allow: Boolean,
        snapshot: SetupSnapshot,
        request: (List<String>) -> Unit,
        goTo: (SetupStep) -> Unit,
    ) {
        if (allow) request(missingPermissions(snapshot))
        else goTo(nextStep(SetupStep.PERMISSIONS, snapshot))
    }

    // A missing active subscription alone also describes a locked SIM or disabled radio.
    fun confirmedNoSim(airplaneMode: Boolean, activeCount: Int?, slotStates: List<Int>): Boolean =
        !airplaneMode && activeCount == 0 && slotStates.isNotEmpty() &&
            slotStates.all { it == android.telephony.TelephonyManager.SIM_STATE_ABSENT }

    fun isFreshInstall(firstInstallTime: Long, lastUpdateTime: Long): Boolean =
        firstInstallTime == lastUpdateTime
}
