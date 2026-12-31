package org.evensteven.phone.ui.setup

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.evensteven.phone.R
import org.evensteven.phone.data.RoleConsentStore
import org.evensteven.phone.labcontrol.LabControl
import org.evensteven.phone.sms.defaultSmsPackage
import org.evensteven.phone.telecom.DefaultDialerHelper
import org.evensteven.phone.ui.MainPermissionDecisions
import org.evensteven.phone.ui.RoleRefusedCard
import org.evensteven.phone.ui.isolateLtr
import org.evensteven.phone.ui.rememberPermissionOrAppInfo

/** #1507: remembers that the wizard is done, and the step of an unfinished one. */
object SetupStore {
    const val PREFS = "evensteven_setup"
    private const val KEY_SEEN = "wizard_seen"
    private const val KEY_STEP = "wizard_step"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun seen(context: Context): Boolean = prefs(context).getBoolean(KEY_SEEN, false)

    fun step(context: Context): SetupStep? =
        SetupDecisions.storedStep(prefs(context).getString(KEY_STEP, null))

    // commit(): Android may kill the process right after a restricted-settings change.
    fun saveStep(context: Context, step: SetupStep) {
        prefs(context).edit().putString(KEY_STEP, step.name).commit()
    }

    fun markSeen(context: Context) {
        prefs(context).edit().putBoolean(KEY_SEEN, true).remove(KEY_STEP).commit()
    }
}

private fun confirmedNoSim(context: Context): Boolean {
    if (context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) !=
        android.content.pm.PackageManager.PERMISSION_GRANTED
    ) return false
    return runCatching {
        val phone = context.getSystemService(TelephonyManager::class.java) ?: return false
        val subscriptions = context.getSystemService(SubscriptionManager::class.java) ?: return false
        SetupDecisions.confirmedNoSim(
            airplaneMode = Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) != 0,
            activeCount = subscriptions.activeSubscriptionInfoList?.size,
            slotStates = List(phone.activeModemCount) { phone.getSimState(it) },
        )
    }.getOrDefault(false)
}

private fun readSnapshot(context: Context, hasSipAccount: Boolean = false): SetupSnapshot {
    val sdk = Build.VERSION.SDK_INT
    val smsPackage = defaultSmsPackage(context)
    val label = smsPackage?.let {
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(it, 0)).toString()
        }.getOrNull()
    }
    val contactsAgreed = RoleConsentStore.contactsAccess(context)
    return SetupSnapshot(
        sdkInt = sdk,
        phoneRoleAvailable = DefaultDialerHelper.createRequestDefaultDialerIntent(context) != null,
        phoneRoleHeld = DefaultDialerHelper.isDefaultDialer(context),
        granted = SetupDecisions.wizardPermissions(sdk, contactsAgreed)
            .filter { context.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }
            .toSet(),
        notificationsOn = sdk < 33 || MainPermissionDecisions.areNotificationsEnabled(context),
        smsRoleHeld = org.evensteven.phone.sms.AndroidSmsRoleGate(context).isSmsRoleHeld() ||
            smsPackage == context.packageName,
        noSim = smsPackage != null && smsPackage != context.packageName && confirmedNoSim(context),
        textingAppLabel = SetupDecisions.textingAppLabel(smsPackage, label),
        hasSipAccount = hasSipAccount,
        contactsAgreed = contactsAgreed,
    )
}

private fun initialWizardStep(context: Context): SetupStep? {
    if (SetupStore.seen(context)) return null
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    return SetupDecisions.initialWizardStep(
        seen = false,
        saved = SetupStore.step(context),
        freshInstall = SetupDecisions.isFreshInstall(info.firstInstallTime, info.lastUpdateTime),
        labEnabled = LabControl.isEnabled(context.filesDir),
    )
}

/** Which of the two surfaces is up: the first-run wizard or the Setup page opened by hand. */
@Stable
class SetupController internal constructor(
    val wizard: Boolean,
    internal val initialStep: SetupStep?,
    private val page: Boolean,
    /** The wizard is still to be closed, also while it stands aside for something pending. */
    val owed: Boolean,
    private val onOpenPage: () -> Unit,
    internal val onClose: () -> Unit,
) {
    val visible: Boolean get() = wizard || page

    fun openPage() = onOpenPage()
}

/**
 * [pending] names each call, dialled number, share, held text or opened message
 * that is waiting. The wizard never covers one; it comes back at the next start.
 */
@Composable
fun rememberSetupController(pending: Set<String>): SetupController {
    val context = LocalContext.current
    // Recheck install times on recreation. SetupStore already persists the current step.
    var initialStep by remember(context) { mutableStateOf(initialWizardStep(context)) }
    val auto = initialStep != null
    var deferred by rememberSaveable { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf(false) }
    var pendingAtOpen by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val pageStays = SetupDecisions.pageStaysOpen(pendingAtOpen, pending)
    SideEffect {
        if (pending.isNotEmpty()) deferred = true
        if (!pageStays) page = false
    }
    val wizard = SetupDecisions.wizardShows(auto, deferred, pending)
    return SetupController(
        wizard = wizard,
        initialStep = initialStep,
        page = page && pageStays,
        owed = auto,
        onOpenPage = {
            pendingAtOpen = pending.toList()
            page = true
        },
        onClose = {
            if (wizard) {
                SetupStore.markSeen(context)
                initialStep = null
            }
            page = false
        },
    )
}

/** Hides the screen underneath from TalkBack while the wizard covers it. */
fun Modifier.hiddenBehindSetup(hidden: Boolean): Modifier =
    if (hidden) clearAndSetSemantics {} else this

/** The full-screen surface. Draws nothing unless [controller] is visible. */
@Composable
fun SetupHost(
    controller: SetupController,
    hasSipAccount: Boolean,
    roleRefused: Boolean,
    roleRefusedResult: String,
    onDismissRoleRefused: () -> Unit,
    onRequestDefaultDialer: () -> Unit,
    onSetupCallsAnswer: (Boolean) -> Unit,
    onPermissionResult: () -> Unit,
) {
    if (!controller.visible) return
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    // Bumped on every resume and permission answer; the state is read from Android again.
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) tick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var askedNotifications by rememberSaveable { mutableStateOf(false) }
    val requestPermissions = rememberPermissionOrAppInfo {
        tick++
        onPermissionResult()
        // #1402: a refused notification permission is said at setup.
        if (askedNotifications && !MainPermissionDecisions.areNotificationsEnabled(context)) {
            Toast.makeText(
                context,
                context.getString(R.string.notifications_denied_title) + ": " +
                    context.getString(R.string.notifications_denied_subtitle),
                Toast.LENGTH_LONG
            ).show()
        }
        askedNotifications = false
    }
    val request: (List<String>) -> Unit = { missing ->
        askedNotifications = android.Manifest.permission.POST_NOTIFICATIONS in missing
        requestPermissions(missing.toTypedArray())
    }
    val snapshot = key(tick) { readSnapshot(context, hasSipAccount) }

    var current by remember {
        mutableStateOf(controller.initialStep ?: SetupStep.SETUP)
    }
    val wizard = controller.wizard
    val shown = if (wizard) SetupDecisions.shownStep(current, snapshot) else SetupStep.SETUP
    val goTo: (SetupStep) -> Unit = {
        current = it
        SetupStore.saveStep(context, it)
    }
    LaunchedEffect(wizard, shown) { if (wizard) goTo(shown) }

    val previous = if (wizard) SetupDecisions.previousStep(shown, snapshot) else null
    // On the wizard's first step Back leaves the app and the wizard returns at the next start.
    BackHandler(enabled = previous != null || shown == SetupStep.SETUP) {
        if (previous != null) goTo(previous) else controller.onClose()
    }

    Surface(modifier = Modifier.fillMaxSize().testTag("setup_surface")) {
        key(shown) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                val refusedCard: @Composable () -> Unit = {
                    if (roleRefused && !snapshot.phoneRoleHeld) {
                        RoleRefusedCard(
                            context = context,
                            returnedResult = roleRefusedResult,
                            onDismiss = onDismissRoleRefused,
                            moreInfoInitiallyOpen = true,
                        )
                    }
                }
                when (shown) {
                    SetupStep.WELCOME -> WelcomeStep(
                        onStart = { goTo(SetupDecisions.nextStep(shown, snapshot)) },
                    )
                    SetupStep.PHONE_APP -> PhoneAppStep(
                        refusedCard = refusedCard,
                        // The card says "Tap Set default again"; the button it means has that name.
                        agreeLabel = if (roleRefused) R.string.setup_set_default else R.string.role_consent_agree,
                        onAgree = { onSetupCallsAnswer(true) },
                        onNotNow = {
                            onSetupCallsAnswer(false)
                            goTo(SetupDecisions.nextStep(shown, snapshot))
                        },
                    )
                    SetupStep.PERMISSIONS -> PermissionsStep(
                        rows = SetupDecisions.rows(snapshot),
                        onAllow = { SetupDecisions.answerPermissions(true, snapshot, request, goTo) },
                        onSkip = { SetupDecisions.answerPermissions(false, snapshot, request, goTo) },
                    )
                    SetupStep.TEXTS -> TextsStep(
                        onContinue = { goTo(SetupDecisions.nextStep(shown, snapshot)) },
                    )
                    SetupStep.SETUP -> SetupPage(
                        firstRun = wizard,
                        snapshot = snapshot,
                        refusedCard = refusedCard,
                        onSetDefault = onRequestDefaultDialer,
                        onFixRow = { row ->
                            val missing = SetupDecisions.missingInRow(row, snapshot)
                            if (missing.isEmpty()) {
                                MainPermissionDecisions.openNotificationSettings(context)
                            } else {
                                request(missing)
                            }
                        },
                        onDone = controller.onClose,
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.headlineSmall,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun SetupBody(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodyLarge)
}

private val wideButton = Modifier.fillMaxWidth().heightIn(min = 48.dp)

@Composable
private fun WelcomeStep(onStart: () -> Unit) {
    SetupTitle(stringResource(R.string.setup_welcome_title))
    SetupBody(stringResource(R.string.setup_welcome_body))
    SetupBody(stringResource(R.string.setup_welcome_next))
    Button(onClick = onStart, modifier = wideButton.testTag("setup_start_button")) {
        Text(stringResource(R.string.setup_start))
    }
}

@Composable
private fun PhoneAppStep(
    refusedCard: @Composable () -> Unit,
    @StringRes agreeLabel: Int,
    onAgree: () -> Unit,
    onNotNow: () -> Unit,
) {
    SetupTitle(stringResource(R.string.role_consent_calls_title))
    SetupBody(stringResource(R.string.role_consent_calls_body))
    refusedCard()
    Button(onClick = onAgree, modifier = wideButton.testTag("setup_set_default_button")) {
        Text(stringResource(agreeLabel))
    }
    TextButton(onClick = onNotNow, modifier = wideButton.testTag("setup_phone_skip_button")) {
        Text(stringResource(R.string.role_consent_not_now))
    }
}

private fun rowName(row: SetupPermissionRow): Int = when (row) {
    SetupPermissionRow.CONTACTS -> R.string.setup_perm_contacts
    SetupPermissionRow.PHONE -> R.string.setup_perm_phone
    SetupPermissionRow.NOTIFICATIONS -> R.string.setup_perm_notifications
    SetupPermissionRow.MICROPHONE -> R.string.setup_perm_microphone
    SetupPermissionRow.NEARBY -> R.string.setup_perm_nearby
}

private fun rowReason(row: SetupPermissionRow): Int = when (row) {
    SetupPermissionRow.CONTACTS -> R.string.setup_perm_contacts_reason
    SetupPermissionRow.PHONE -> R.string.setup_perm_phone_reason
    SetupPermissionRow.NOTIFICATIONS -> R.string.setup_perm_notifications_reason
    SetupPermissionRow.MICROPHONE -> R.string.setup_perm_microphone_reason
    SetupPermissionRow.NEARBY -> R.string.setup_perm_nearby_reason
}

@Composable
private fun PermissionsStep(rows: List<SetupPermissionRow>, onAllow: () -> Unit, onSkip: () -> Unit) {
    SetupTitle(stringResource(R.string.setup_allow_title))
    SetupBody(stringResource(R.string.setup_allow_body))
    rows.forEach { row ->
        Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(stringResource(rowName(row)), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(rowReason(row)), style = MaterialTheme.typography.bodyMedium)
        }
    }
    Button(onClick = onAllow, modifier = wideButton.testTag("setup_allow_button")) {
        Text(stringResource(R.string.setup_allow))
    }
    TextButton(onClick = onSkip, modifier = wideButton.testTag("setup_permissions_skip_button")) {
        Text(stringResource(R.string.setup_skip))
    }
}

@Composable
private fun TextsStep(onContinue: () -> Unit) {
    SetupTitle(stringResource(R.string.setup_texts_title))
    SetupBody(stringResource(R.string.setup_texts_body))
    SetupBody(stringResource(R.string.setup_texts_instructions))
    Button(onClick = onContinue, modifier = wideButton.testTag("setup_texts_continue_button")) {
        Text(stringResource(R.string.setup_continue))
    }
}

/** [onSetUp] null means the row is information only. */
@Composable
private fun SetupRow(
    name: String,
    state: String,
    onSetUp: (() -> Unit)?,
    id: String,
    actionRes: Int = R.string.setup_action,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text(state, style = MaterialTheme.typography.bodyMedium)
        }
        if (onSetUp != null) {
            TextButton(onClick = onSetUp, modifier = Modifier.heightIn(min = 48.dp).testTag("setup_fix_${id}_button")) {
                Text(stringResource(actionRes))
            }
        }
    }
}

@Composable
private fun SetupPage(
    firstRun: Boolean,
    snapshot: SetupSnapshot,
    refusedCard: @Composable () -> Unit,
    onSetDefault: () -> Unit,
    onFixRow: (SetupPermissionRow) -> Unit,
    onDone: () -> Unit,
) {
    val on = stringResource(R.string.setup_on)
    val off = stringResource(R.string.setup_off)
    SetupTitle(stringResource(R.string.setup_title))
    if (firstRun) SetupBody(stringResource(R.string.setup_change_later))
    if (snapshot.phoneRoleAvailable) {
        SetupRow(
            name = stringResource(R.string.setup_row_phone_app),
            state = if (snapshot.phoneRoleHeld) on else off,
            onSetUp = onSetDefault.takeIf { !snapshot.phoneRoleHeld },
            id = "phone_app",
            actionRes = R.string.setup_set_default,
        )
        refusedCard()
    }
    SetupDecisions.rows(snapshot).forEach { row ->
        val rowOn = SetupDecisions.rowOn(row, snapshot)
        SetupRow(
            name = stringResource(rowName(row)),
            state = if (rowOn) on else off,
            onSetUp = if (rowOn) null else ({ onFixRow(row) }),
            id = row.name.lowercase(),
        )
    }
    val textingApp = snapshot.textingAppLabel
    if (snapshot.showSmsRow) {
        SetupRow(
            name = stringResource(R.string.setup_row_sim_texts),
            state = if (snapshot.smsRoleHeld) on
            else stringResource(R.string.setup_in_app, isolateLtr(textingApp.orEmpty())),
            onSetUp = null,
            id = "sim_texts",
        )
    }
    if (SetupDecisions.showInternetHint(snapshot)) {
        SetupBody(stringResource(R.string.setup_internet_hint))
    }
    Button(onClick = onDone, modifier = wideButton.testTag("setup_done_button")) {
        Text(stringResource(R.string.setup_done))
    }
}
