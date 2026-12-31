package org.evensteven.phone.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import org.evensteven.feature.FeatureAction
import android.provider.ContactsContract
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.CompositionLocalProvider
import androidx.activity.ComponentActivity
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.appseam.AppSeamBackup
import org.evensteven.phone.appseam.AppSeamCallCoordinator
import org.evensteven.phone.appseam.AppSeamCanUseFullScreenIntent
import org.evensteven.phone.appseam.AppSeamEvenStevenEventSink
import org.evensteven.phone.appseam.AppSeamForegroundServiceStarter
import org.evensteven.phone.sip.CallQualitySummary
import org.evensteven.phone.appseam.AppSeamProviderMessages
import org.evensteven.phone.appseam.AppSeamPushUi
import org.evensteven.phone.appseam.AppSeamRingSettings
import org.evensteven.phone.appseam.AppSeamSettings
import org.evensteven.phone.appseam.AppSeamSipAccount
import org.evensteven.phone.appseam.AppSeamSpamLists
import org.evensteven.phone.sip.SipDiagMarker
import org.evensteven.phone.data.MergedSeqKey
import org.evensteven.phone.data.MergedSeqOrdering
import org.evensteven.phone.data.RoleConsent
import org.evensteven.phone.data.RoleConsentStore
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.homeCountryOn
import org.evensteven.phone.data.screeningConfig
import org.evensteven.phone.ui.settings.withLookup
import org.evensteven.phone.data.smsScreeningConfig
import org.evensteven.phone.data.sortMergedConversations
import org.evensteven.phone.ui.messages.blockedCarrierRowsForDisplay
import org.evensteven.phone.messaging.mergeBlockedMessages
import org.evensteven.phone.ui.messages.withSingleBlockedFolder
import org.evensteven.phone.R
import org.evensteven.phone.messaging.VoipMessageRepository
import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.NearWriteUp
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.i18n.TelephoneSearch
import org.evensteven.phone.model.CallFailureDisplay
import org.evensteven.phone.model.FailedCallFacts
import org.evensteven.phone.model.CallIdentityMatcher
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.ContactMatch
import org.evensteven.phone.model.DeviceContact
import org.evensteven.phone.model.FavoriteContact
import org.evensteven.phone.model.GroupRepeatCalls
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.UnifiedCallRecord
import org.evensteven.phone.network.TailscaleMonitor
import org.evensteven.phone.routing.CallRouter
import org.evensteven.phone.routing.ListTapDecision
import org.evensteven.phone.routing.SipTarget
import org.evensteven.phone.routing.TapSource
import org.evensteven.phone.ui.CallPlacementResult
import org.evensteven.phone.service.CustomRingbackManager
import org.evensteven.phone.service.RINGBACK_TIMER_MILLIS_INT
import org.evensteven.phone.service.SipForegroundService
import org.evensteven.phone.telecom.DefaultDialerHelper
import org.evensteven.phone.telecom.homeCountry
import org.evensteven.phone.ui.incall.PersonalLabelLine
import org.evensteven.phone.ui.incall.SentNameLine
import org.evensteven.phone.ui.incall.rememberPeer
import org.evensteven.phone.ui.incall.titleOrUnknown
import org.evensteven.phone.ui.sms.SmsRoleAction
import org.evensteven.phone.sms.SmsRoleSupportHolder
import org.evensteven.phone.telecom.ScreeningRoleAction
import org.evensteven.phone.telecom.decideScreeningRoleAction
import org.evensteven.phone.ui.components.CallFailureDialog
import org.evensteven.phone.ui.components.HeldTextDialog
import org.evensteven.phone.calls.FailureBlame
import org.evensteven.phone.calls.FailureVerdict
import org.evensteven.phone.calls.RetryAdvice
import org.evensteven.phone.sip.CauseChain
import org.evensteven.phone.sip.isFailureClass
import org.evensteven.phone.ui.components.LinePickerDialog
import org.evensteven.phone.ui.contacts.ContactCardSheet
import org.evensteven.phone.ui.contacts.GroupedContact
import org.evensteven.phone.ui.contacts.groupContactsForStyle
import org.evensteven.phone.ui.contacts.loadSimContacts
import org.evensteven.phone.ui.contacts.mergeSimContacts
import org.evensteven.phone.ui.dialpad.DialpadSheet
import org.evensteven.phone.ui.incall.InCallActivity
import org.evensteven.phone.ui.messages.MessageThreadSheet
import org.evensteven.phone.ui.messages.PrefsComposerSimLossStore
import org.evensteven.phone.ui.messages.MessagesTab
import org.evensteven.phone.ui.messages.CarrierListState
import org.evensteven.phone.ui.messages.CarrierReadAttemptDecision
import org.evensteven.phone.ui.messages.CarrierReadFailure
import org.evensteven.phone.ui.messages.applyCarrierReadDecision
import org.evensteven.phone.ui.messages.rowsAfterQuickRead
import org.evensteven.phone.ui.messages.runCarrierReadAttempt
import org.evensteven.phone.ui.messages.CARRIER_READ_TIME_LIMIT_MS
import org.evensteven.phone.ui.messages.NewSipMessageDialog
import org.evensteven.phone.ui.messages.WithMessageStoreNotice
import org.evensteven.phone.ui.messages.SmsRoleLostNotice
import org.evensteven.phone.ui.messages.simOrPhoneAccountsExist
import org.evensteven.phone.ui.messages.initialCarrierReadIsPending
import org.evensteven.phone.ui.messages.plain
import org.evensteven.phone.ui.messages.simLossFailure
import org.evensteven.phone.labcontrol.LabBanner
import org.evensteven.phone.labcontrol.LabControl
import org.evensteven.phone.ui.setup.SetupDecisions
import org.evensteven.phone.ui.setup.SetupHost
import org.evensteven.phone.ui.setup.SetupPermissionRow
import org.evensteven.phone.ui.settings.SimRoleReadFailure
import org.evensteven.phone.ui.settings.simRoleReadFailure
import org.evensteven.phone.ui.setup.hiddenBehindSetup
import org.evensteven.phone.ui.setup.rememberSetupController
import org.evensteven.phone.labcontrol.RegisterLabHost
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.SipCaller
import org.evensteven.phone.ui.settings.rejectingOnAllLines
import org.evensteven.phone.ui.settings.withCountries
import org.evensteven.phone.ui.settings.LinesAndSettingsSheet
import org.evensteven.phone.ui.settings.ReportProblemDialog
import org.evensteven.phone.ui.settings.TsGapIssue
import org.evensteven.phone.ui.settings.TsGapPopupDialog
import org.evensteven.phone.ui.settings.openTsGapIssue
import org.evensteven.phone.report.CrashPromptState
import org.evensteven.phone.ui.settings.isNumberBlocked
import org.evensteven.phone.ui.settings.withScreenedNumber
import org.evensteven.phone.ui.theme.EvenStevenTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val intentEvents = MutableStateFlow<IncomingIntentEvent?>(null)
    private val heldTextRow = MutableStateFlow<HeldTextRow?>(null)
    private val heldTextTaps = HeldTextTaps { heldTextRow.value = it }
    private val showReportProblemHeld = MutableStateFlow(false)
    private val reportHeldTrace = MutableStateFlow<String?>(null)
    private val shareRequest = MutableStateFlow<ShareRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        parseIntent(intent)
        // #895: once the SIM question is gone, stop keeping the screen on for it.
        lifecycleScope.launch {
            EvenStevenApp.instance.callCoordinator.selectPhoneAccountRequest
                .collect { lockedLinePickerUnlock.onRequestChanged() }
        }

        setContent {
            val app = EvenStevenApp.instance
            val settings by app.settingsRepository.settings.collectAsState()
            val pendingEvent by intentEvents.collectAsState()

            EvenStevenTheme(
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EvenStevenMainScreen(
                        incomingEvent = pendingEvent,
                        sharePending = shareRequest.collectAsState().value,
                        heldRow = HeldTextLive.state.collectAsState().value
                            .popup(heldTextRow.collectAsState().value),
                        heldDismiss = { shown ->
                            org.evensteven.phone.sms.eligibility.onHeldTextDiscarded(
                                shown.id,
                                shown.key,
                                deleteKept = { id, key, onGone ->
                                    org.evensteven.phone.sms.eligibility.removeHeldText(this@MainActivity, id, key, onGone)
                                },
                                hide = { id ->
                                    heldTextRow.update { tapped -> tapped?.takeUnless { it.id == id } }
                                    org.evensteven.phone.sms.eligibility.hideHeldText(this@MainActivity, id)
                                },
                            )
                        },
                        onReportHeld = { trace ->
                            reportHeldTrace.value = trace
                            showReportProblemHeld.value = true
                        },
                        showReportHeld = showReportProblemHeld.collectAsState().value,
                        reportHeldTrace = reportHeldTrace.collectAsState().value,
                        onCloseReportHeld = {
                            showReportProblemHeld.value = false
                            reportHeldTrace.value = null
                        },
                        onConsumeIncomingEvent = { intentEvents.value = null },
                        onShareConsumed = {
                            shareRequest.value?.deliveryId?.let { shareRememberConsumed(it) }
                            shareRequest.value = null
                        }
                    )
                    CrashPromptHost()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        parseIntent(intent)
        // Already open under the lock screen: there may be no new onResume.
        lockedLinePickerUnlock.askIfNeeded()
    }

    // #895: a SIM question from a call another app placed, while the phone is locked.
    private val lockedLinePickerUnlock by lazy {
        lockedLinePickerUnlock(this, EvenStevenApp.instance.callCoordinator)
    }

    // Issue #755 REDIRECT: the 7.6 idle dimensions owned by the activity.
    override fun onUserInteraction() {
        super.onUserInteraction()
        EvenStevenApp.instance.sipDiagnostics.mark(SipDiagMarker.USER_INTERACTION)
    }

    override fun onResume() {
        super.onResume()
        SipForegroundService.onAppVisible(this)
        lockedLinePickerUnlock.askIfNeeded()
    }

    // #833: while this screen is up it shows a failed call itself.
    // Issue #828: a number or call to act on comes first; the crash prompt then
    // waits for the next time the app is opened.
    override fun onStart() {
        super.onStart()
        org.evensteven.phone.service.MainScreenVisibility.started.value++
        if (intentEvents.value == null) CrashPromptState.onForeground()
    }

    override fun onStop() {
        super.onStop()
        org.evensteven.phone.service.MainScreenVisibility.started.value--
        EvenStevenApp.instance.sipDiagnostics.mark(SipDiagMarker.BACKGROUND)
    }

    private fun sharePrefs() = applicationContext.getSharedPreferences("evensteven_share_consumed", android.content.Context.MODE_PRIVATE)

    /** #1152 D3: true once this share delivery already opened the compose dialog. */
    private fun shareDeliveryConsumed(id: String): Boolean {
        migrateLegacyConsumedOnce()
        return shareOrderedConsumed().contains(id)
    }

    private fun shareOrderedConsumed(): List<String> =
        (sharePrefs().getString("ordered_consumed", "") ?: "").split(",").filter { it.isNotBlank() }

    private fun migrateLegacyConsumedOnce() {
        val legacy = sharePrefs().getStringSet("consumed", emptySet()).orEmpty()
        if (legacy.isEmpty()) return
        val merged = (shareOrderedConsumed() + legacy).distinct()
        sharePrefs().edit().putString("ordered_consumed", merged.joinToString(",")).commit()
        sharePrefs().edit().putStringSet("consumed", emptySet()).commit()
    }

    private fun rememberOrderedConsumed(ids: List<String>) {
        sharePrefs().edit().putString("ordered_consumed", ids.joinToString(",")).commit()
    }

    private fun shareRememberConsumed(id: String) {
        // Round4: ordered, truly last-32 recency (insertion order), synchronous persist.
        migrateLegacyConsumedOnce()
        val kept = (shareOrderedConsumed() + id).distinct().takeLast(SHARE_CONSUMED_KEPT)
        rememberOrderedConsumed(kept)
    }

    private fun parseIntent(intent: Intent?) {
        // #1152 share entry: the messaging entry activity forwards the share here
        // with the stream uri and caption words; it opens new-message compose, never
        // a dialpad route, and nothing leaves before the dialog's own Send.
        if (intent != null && (intent.hasExtra(EXTRA_SHARE_STREAM) || intent.hasExtra(EXTRA_SHARE_CAPTION))) {
            // #1152 D3 consume-once: a delivery whose id was already recorded when
            // its dialog opened (onShareConsumed) is a replay (process death,
            // Recents restore) and never reopens.
            val id = runCatching { intent.getStringExtra(EXTRA_SHARE_ID) }.getOrDefault(null)
            if (id != null && shareDeliveryConsumed(id)) return
            val uri = runCatching { intent.getStringExtra(EXTRA_SHARE_STREAM) }
                .getOrDefault(null)?.takeIf { it.isNotBlank() }
            val caption = runCatching { intent.getStringExtra(EXTRA_SHARE_CAPTION) }
                .getOrDefault(null)?.takeIf { it.isNotBlank() }
            // share address checks tightened: only the entry activity's own cache
            // passes through; anything else is dropped (caption may stay).
            val allowed = uri?.let { u ->
                val parsed = runCatching { Uri.parse(u) }.getOrNull()
                sharedPictureAccepted(parsed?.scheme, parsed?.authority, parsed?.path, packageName)
            } ?: false
            shareRequest.value = ShareRequest(if (allowed) uri else null, caption, id)
            return
        }
        // Routing precedence lives in MainIntentRouter; only tel: parts are Uri-decoded there
        // (via decodeTel), so SIP %40 escapes can never turn into '@'.
        val route = MainIntentRouter.routeNullable(
            snapshot = intent?.let {
                MainIntentSnapshot(
                    openMessageThreadKey = it.getStringExtra(EXTRA_OPEN_MESSAGE_THREAD),
                    initialNumber = it.getStringExtra(EXTRA_INITIAL_NUMBER),
                    openLinePicker = it.getBooleanExtra(EXTRA_OPEN_LINE_PICKER, false),
                    dataScheme = it.data?.scheme,
                    dataSchemeSpecificPart = it.data?.schemeSpecificPart
                )
            },
            decodeTel = { Uri.decode(it) }
        )
        MainIntentRouter.toEvent(route)?.let { intentEvents.value = it }
        // Held-text dialog request from the storage-failure heads-up (PR #1098).
        // The dialog data rides the intent extras from the flavor notification;
        // the database is only asked whether the text is still held.
        if (openedAsHeldText(intent?.component?.className) && intent?.getBooleanExtra(EXTRA_OPEN_HELD_TEXT, false) == true) {
            val tapped = HeldTextRow(
                sender = intent.getStringExtra(HeldTextRow.EXTRA_SENDER).orEmpty(),
                body = intent.getStringExtra(HeldTextRow.EXTRA_BODY).orEmpty(),
                reason = intent.getStringExtra(HeldTextRow.EXTRA_REASON).orEmpty(),
                trace = intent.getStringExtra(HeldTextRow.EXTRA_TRACE).orEmpty(),
                id = intent.getLongExtra(HeldTextRow.EXTRA_ROW_ID, -1L),
                key = intent.getStringExtra(HeldTextRow.EXTRA_KEY).orEmpty(),
            )
            val tap = heldTextTaps.begin()
            org.evensteven.phone.sms.eligibility.ifHeldTextStillKept(this, tapped.id, tapped.key) { heldTextTaps.ready(tap, tapped) }
        }
    }

    companion object {
        const val EXTRA_INITIAL_NUMBER = "extra_initial_number"
        const val EXTRA_OPEN_LINE_PICKER = "extra_open_line_picker"
        const val EXTRA_OPEN_MESSAGE_THREAD = "extra_open_message_thread"
        const val EXTRA_OPEN_HELD_TEXT = "extra_open_held_text"
        /** #1152 share entry: the shared stream uri (string) and its caption words, set by ComposeEligibilityActivity. */
        const val EXTRA_SHARE_STREAM = "evensteven_share_stream"
        const val EXTRA_SHARE_CAPTION = "evensteven_share_caption"
        const val EXTRA_SHARE_ID = "evensteven_share_id"
    }
}

/**
 * Pure share address check: only the entry activity's own cache passes.
 * scheme content only; authority exactly ownPackage + ".mmspdu"; path must
 * start /mms/share_picture_ and never contain "..".
 */
fun sharedPictureAccepted(scheme: String?, authority: String?, path: String?, ownPackage: String): Boolean {
    if (scheme?.lowercase() != "content") return false
    val expected = (ownPackage + ".mmspdu").lowercase()
    if (authority?.lowercase() != expected) return false
    val p = path.orEmpty()
    if (!p.startsWith("/mms/share_picture_")) return false
    if (p.contains("..")) return false
    return true
}

/** #1152: a share another app handed to the messaging entry activity. */
data class ShareRequest(val streamUri: String?, val caption: String?, val deliveryId: String? = null)

/** #1152 round3: consumed-delivery ids kept for replay detection. */
private const val SHARE_CONSUMED_KEPT = 32

// #489 catalog ids for controls rendered by two mutually exclusive
// layout branches: one const, one runtime instance — never both at once.
private const val TAG_MAIN_SET_DEFAULT_DIALER_BUTTON = "main_set_default_dialer_button"
private const val TAG_MAIN_DISMISS_DEFAULT_BANNER = "main_dismiss_default_banner"

@Composable
private fun EvenStevenMainScreen(
    incomingEvent: IncomingIntentEvent?,
    sharePending: ShareRequest? = null,
    heldRow: HeldTextRow? = null,
    heldDismiss: (shown: HeldTextRow) -> Unit = {},
    onReportHeld: (String) -> Unit = {},
    showReportHeld: Boolean = false,
    reportHeldTrace: String? = null,
    onCloseReportHeld: () -> Unit = {},
    onConsumeIncomingEvent: () -> Unit,
    onShareConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val app = EvenStevenApp.instance
    // #1507: the setup wizard never covers something that is waiting.
    val callsNow = app.callCoordinator.callState.collectAsState().value
    val setup = rememberSetupController(
        pending = SetupDecisions.wizardPending(
            incomingEvent,
            sharePending,
            heldRow,
            callsNow.primaryCall?.callId,
            callsNow.secondaryCall?.callId,
        )
    )

    // Known security gap: turning built-in Tailscale on first shows the popup
    // while the local-relay token issue is open (TsGapIssue.OPEN); flip OPEN to
    // false with the fix and delete this gate with the dialog.
    var tsGapPopupOpen by remember { mutableStateOf(false) }
    var tsGapTurnOnArmed by remember { mutableStateOf(false) }
    val toggleEmbeddedTailscaleGated: (Boolean) -> Unit = { enable ->
        if (
            enable && TsGapIssue.OPEN && !tsGapTurnOnArmed &&
            !org.evensteven.phone.BuildConfig.WITHOUT_EMBEDDED_TAILSCALE
        ) {
            tsGapPopupOpen = true
        } else {
            if (enable) {
                SipForegroundService.start(context)
                app.embeddedTailscaleManager.enable()
            } else {
                app.embeddedTailscaleManager.disable()
            }
            tsGapTurnOnArmed = false
        }
    }

    // Note: sipLogsFlow is intentionally NOT collected here so background SIP logs never recompose scrolling lists.
    val settings by app.settingsRepository.settings.collectAsState()
    val simInventory by app.simRepository.inventory.collectAsState()
    val sims = simInventory.lines
    val sipAccounts by app.sipAccountRepository.accounts.collectAsState()
    val sipStatuses by app.callCoordinator.accountStatuses.collectAsState()
    val availableLines by app.callCoordinator.availableLines.collectAsState()
    val callState by app.callCoordinator.callState.collectAsState()
    val selectPhoneAccountRequest by app.callCoordinator.selectPhoneAccountRequest.collectAsState()
    val callLogs by app.callLogRepository.callLogs.collectAsState()
    val callLogsReadState by app.callLogRepository.callLogsReadState.collectAsState()
    val callLogsReadError by app.callLogRepository.callLogsReadError.collectAsState()
    val callLogsTruncated by app.callLogRepository.callLogsTruncated.collectAsState()
    // #1464: SIM lines whose subscription reports waiting voicemail, one badge row each.
    val waitingBySubId by app.messageWaitingIndicator.waitingBySubId.collectAsState()
    val waitingVoicemailLines = remember(waitingBySubId, simInventory.bindings) {
        waitingBySubId.filterValues { it }.mapNotNull { (subId, _) ->
            val binding = simInventory.bindings.firstOrNull { it.subscriptionId == subId }
                ?: return@mapNotNull null
            WaitingVoicemailLine(binding.descriptor.id, binding.descriptor.effectiveLabel, subId)
        }
    }
    val favorites by app.callLogRepository.favorites.collectAsState()
    val legacyHistoryStranded by app.callLogRepository.legacyHistoryStranded.collectAsState()
    var legacyNoticeClosed by rememberSaveable { mutableStateOf(false) }
    val tailscaleStatus by app.tailscaleMonitor.status.collectAsState()
    val embeddedTsStatus by app.embeddedTailscaleManager.status.collectAsState()
    val callFailure by app.callCoordinator.lastCallFailure.collectAsState()
    // #833 slice b: failure-class-only trigger (not any-chain). The gate is
    // direction-agnostic, so incoming failure-class chains can qualify (see
    // CauseChainFailureGate KDoc). A ringing or running call comes first: the
    // message waits in its slot and opens here once no call is left.
    val failurePresent = isFailureClass(callFailure) && !callState.hasActiveCall
    val sipConversations by app.voipMessageRepository.conversations.collectAsState()
    val totalUnreadMessages by app.voipMessageRepository.totalUnreadCount.collectAsState()
    val messagesVersion by app.voipMessageRepository.messagesVersion.collectAsState()

    // #9: Int is natively Bundle-saveable, so a locale/config change keeps the
    // selected tab. A stale out-of-range index still clamps: snapshotNav() goes
    // through MainTab.fromIndex (RECENTS fallback) and the LaunchedEffect below
    // writes the corrected index back via applyNav().
    var selectedTab by rememberSaveable {
        mutableIntStateOf(MainNavigationDefaults.DEFAULT_TAB.index)
    }
    // Carrier SMS history in Messages (issue #42 overnight §1-B):
    // proof-flavor provider reads merged over the SIP conversations.
    // Release builds have no CarrierSmsHistorySupport impl -> empty.
    var carrierConversations by remember { mutableStateOf<List<org.evensteven.phone.model.VoipConversation>>(emptyList()) }
    var blockedCarrierMessages by remember { mutableStateOf<List<org.evensteven.phone.model.VoipMessage>>(emptyList()) }
    var carrierVersion by remember { mutableIntStateOf(0) }
    // SMS role (proof flavor only; UNAVAILABLE in release builds). Declared
    // before the Messages load below: the role is one of its keys (#1573).
    var smsRoleAction by remember {
        mutableStateOf(SmsRoleSupportHolder.actionFor(context))
    }
    var textsAgreed by remember { mutableStateOf(RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)) }
    /** The process in which the information pop-up opened; null = closed. */
    var heldRoleNoticeOpenedIn by rememberSaveable { mutableStateOf<String?>(null) }
    var heldRoleNoticeShown by remember { mutableStateOf(HeldRoleNoticeStore.shown(context)) }

    // #1509 four states: the carrier read lifecycle drives what the empty area
    // says instead of the old SIP empty text. [carrierReadGen] stamps each
    // attempt; a completion that arrives after a timeout or a retry is stale
    // and ignored.
    var carrierReadGen by remember { mutableIntStateOf(0) }
    var carrierReadLoading by remember { mutableStateOf(false) }
    var carrierReadFailed: CarrierReadFailure? by remember { mutableStateOf<CarrierReadFailure?>(null) }
    var carrierReadSucceededEmpty by remember { mutableStateOf(false) }
    var carrierNotDefaultApp by remember { mutableStateOf<String?>(null) }
    var carrierReadTimedOut by remember { mutableStateOf(false) }
    // A picture from the new-message dialog is read off-main, then leaves on the main scope (#1106).
    val newMessagePictureScope = androidx.compose.runtime.rememberCoroutineScope()
    // #1509 four states: carrier read lifecycle; #1573 texting role keyed so a
    // grant or loss while open reloads without leaving the screen.
    LaunchedEffect(selectedTab, carrierVersion, textsAgreed, smsRoleAction) {
        if (selectedTab == MainTab.MESSAGES.index) {
            val gen = carrierReadGen + 1
            carrierReadGen = gen
            carrierReadLoading = org.evensteven.phone.sms.CarrierSmsHistoryHolder.available()
            carrierReadFailed = null
            carrierReadSucceededEmpty = false
            carrierReadTimedOut = false
            // state3: another app as default texting app is known before the read.
            carrierNotDefaultApp = org.evensteven.phone.sms.defaultTextingAppOtherThanOwn(context)
            val accessOff = !org.evensteven.phone.sms.textReadAccessAllowed(context)
            val decision = runCarrierReadAttempt(
                gen = gen,
                currentGen = { carrierReadGen },
                timedOutNow = { carrierReadTimedOut },
                loadingNow = { carrierReadLoading },
                applyTimeout = { timedOut, loading, failed ->
                    carrierReadTimedOut = timedOut
                    carrierReadLoading = loading
                    if (failed != null) carrierReadFailed = failed
                },
                quickRead = { org.evensteven.phone.sms.CarrierSmsHistoryHolder.quickConversations(app) },
                onQuickRows = { quickConvs ->
                    carrierConversations = rowsAfterQuickRead(
                        shown = carrierConversations,
                        quick = quickConvs,
                        textsReadable = !accessOff &&
                            org.evensteven.phone.sms.AndroidSmsRoleGate(context).isSmsRoleHeld() &&
                            RoleConsentStore.isAgreed(context, RoleConsent.TEXTS),
                    )
                },
                fullRead = {
                    org.evensteven.phone.sms.CarrierSmsHistoryHolder.conversations(app) to
                        org.evensteven.phone.sms.CarrierSmsHistoryHolder.blockedMessages(app)
                },
                holderAvailable = { org.evensteven.phone.sms.CarrierSmsHistoryHolder.available() },
                accessOff = accessOff,
                timeLimitMs = CARRIER_READ_TIME_LIMIT_MS,
            )
            applyCarrierReadDecision(
                decision,
                setConversations = { carrierConversations = it },
                setBlocked = { blockedCarrierMessages = it },
                setSucceededEmpty = { carrierReadSucceededEmpty = it },
                setFailed = { carrierReadFailed = it },
            )
            if (!carrierReadTimedOut) carrierReadLoading = false
        }
    }
    // New carrier texts appear without reopening Messages (overnight §1-B.1).
    // Restarted when the user agrees: texts held until then are shown now.
    // #1573: the role is a key too, so the observer re-arms (and registers the
    // provider observers) as soon as EvenSteven becomes the texting app.
    val heldTextCheck = remember { HeldTextCheck() }
    DisposableEffect(textsAgreed, smsRoleAction) {
        val checked = heldTextCheck.begin(textsAgreed to smsRoleAction)
        val handle = org.evensteven.phone.sms.CarrierSmsHistoryHolder.startObserving(
            app,
            onHeldTextsChecked = { androidx.core.content.ContextCompat.getMainExecutor(app).execute(checked) },
        ) { carrierVersion++ }
        onDispose { handle?.close() }
    }
    // #1509 role gain or loss while Messages stays open: reload whenever the
    // default-texting-app state changes, whatever watcher the history holder armed.
    DisposableEffect(Unit) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(received: android.content.Context?, intent: android.content.Intent?) {
                if (intent?.action != org.evensteven.phone.sms.SmsRoleBroadcasts.defaultSmsPackageChanged) return
                val prev = carrierNotDefaultApp
                carrierNotDefaultApp = org.evensteven.phone.sms.defaultTextingAppOtherThanOwn(context)
                if (prev != carrierNotDefaultApp) carrierVersion++
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            context, receiver,
            android.content.IntentFilter(org.evensteven.phone.sms.SmsRoleBroadcasts.defaultSmsPackageChanged),
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    val visibleBlockedCarrierMessages = blockedCarrierRowsForDisplay(
        blockedCarrierMessages,
        roleHeld = smsRoleAction == SmsRoleAction.ALREADY_HELD && carrierNotDefaultApp == null,
        textsAgreed = textsAgreed,
    )
    val blockedLabel = stringResource(R.string.history_blocked)
    // #609 merged ordering: sort by persisted unified seq keyed on each
    // conversation's last-message identity (VoIP DB `merged_conv_seq`),
    // never wall lastTimestampMs. Assignment is a DB write, so it runs on
    // IO per republication (encounter: SIP, carrier, blocked folder);
    // empty seqs (first frame / failure) degrade to wall for that frame.
    var conversationSeqs by remember { mutableStateOf<Map<MergedSeqKey, Long>>(emptyMap()) }
    LaunchedEffect(sipConversations, carrierConversations, visibleBlockedCarrierMessages) {
        val encounterKeys = sipConversations.map(MergedSeqOrdering::conversationKey) +
            carrierConversations.map(MergedSeqOrdering::conversationKey) +
            listOfNotNull(
                visibleBlockedCarrierMessages.lastOrNull()
                    ?.let { MergedSeqOrdering.blockedFolderKey(it.id) }
            )
        conversationSeqs = withContext(Dispatchers.IO) {
            runCatching { app.voipMessageRepository.assignMergedConversationSeqs(encounterKeys) }
                .getOrDefault(emptyMap())
        }
    }
    val conversations = remember(sipConversations, carrierConversations, visibleBlockedCarrierMessages, blockedLabel, conversationSeqs) {
        val blockedFolder = visibleBlockedCarrierMessages.lastOrNull()?.let { last ->
            org.evensteven.phone.model.VoipConversation(
                threadKey = org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY,
                accountId = "carrier:blocked",
                remoteAddress = last.remoteAddress,
                remoteDisplayName = blockedLabel,
                lastMessagePreview = last.body,
                lastTimestampMs = last.timestampMs,
                unreadCount = 0,
                transport = org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS,
                lastMessageId = last.id,
            )
        }
        sortMergedConversations(
            sipConversations + carrierConversations + listOfNotNull(blockedFolder),
            conversationSeqs,
        ).withSingleBlockedFolder(blockedLabel)
    }
    // #9: enums need an explicit saver; name()/valueOf mirrors the persisted
    // settings pattern (SettingsSnapshotMapper.enum). Unknown names fall back
    // to ALL instead of throwing.
    var recentsFilter by rememberSaveable(
        stateSaver = Saver(
            save = { it.name },
            restore = { runCatching { RecentsFilter.valueOf(it) }.getOrDefault(RecentsFilter.ALL) }
        )
    ) { mutableStateOf(RecentsFilter.ALL) }
    var selectedRecentKeys by rememberSaveable(
        stateSaver = Saver(
            save = { it.toList() },
            restore = { (it as? List<*>)?.filterIsInstance<String>()?.toSet() ?: emptySet() }
        )
    ) { mutableStateOf<Set<String>>(emptySet()) }
    var selectedContactForCard by remember { mutableStateOf<GroupedContact?>(null) }
    // #834: the exact Recents row that opened the contact card (kept even when
    // a contact matched) and the row whose transcript sheet is open.
    var detailsRecord by remember { mutableStateOf<UnifiedCallRecord?>(null) }
    var transcriptRecord by remember { mutableStateOf<UnifiedCallRecord?>(null) }
    val storedTranscriptCallIds by app.callLogRepository.transcriptCallIds.collectAsState()
    val nearWriteUps by app.callLogRepository.nearWriteUps.collectAsState()
    // #834/#1280: a call whose own side an older version saved may have no transcript yet, but its sheet says why.
    val transcriptCallIds = remember(storedTranscriptCallIds, nearWriteUps) {
        storedTranscriptCallIds +
            nearWriteUps.filterValues { it == NearWriteUp.PENDING || it == NearWriteUp.FAILED }.keys
    }
    var selectedCallForCard by remember { mutableStateOf<UnifiedCallRecord?>(null) }
    // #1383: every call of the collapsed group the open card belongs to; a
    // single call keeps the list at one entry and the card unchanged.
    var selectedGroupCalls by remember { mutableStateOf<List<UnifiedCallRecord>>(emptyList()) }
    // Saveable like showDialpad/dialpadNumber below: a locale/config change
    // (activity recreation) must not silently drop the typed query (#9).
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showDialpad by rememberSaveable {
        mutableStateOf(
            MainNavigationDefaults.initialShowDialpad(
                openDialpadOnStart = app.settingsRepository.current.openDialpadOnStart,
                hasIncomingEvent = incomingEvent != null
            )
        )
    }
    var dialpadNumber by rememberSaveable { mutableStateOf("") }
    // #9: the Lines/Settings sheet is a main surface; keep it open across a
    // locale/config change (its LazyColumn scroll state is Saveable internally).
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }
    var showAddFavoriteDialog by remember { mutableStateOf(false) }
    var editingFavorite by remember { mutableStateOf<FavoriteContact?>(null) }
    var contactsRefreshTick by rememberSaveable { mutableIntStateOf(0) }
    // #9: String? is Bundle-saveable, so the open thread survives recreation.
    var activeMessageThreadKey by rememberSaveable { mutableStateOf<String?>(null) }
    // #41 persistence leg: the new-message dialog carries draft fields (target/
    // body/line chip), so it must survive recreation like the open thread key.
    var showNewMessageDialog by rememberSaveable { mutableStateOf(false) }
    // #1152: a share opens this dialog with its picture pre-attached; the uri
    // stays saveable so a recreation keeps it until the dialog is dismissed.
    var shareStreamUri by rememberSaveable { mutableStateOf<String?>(null) }
    var shareCaption by rememberSaveable { mutableStateOf<String?>(null) }
    var shareDeliveryId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingLinePick by rememberSaveable(
        stateSaver = Saver(
            save = { pick ->
                pick?.let {
                    listOf(
                        it.number, it.displayName, it.filterKind?.name ?: "",
                        it.withVideo.toString(), it.fromIntent.toString()
                    )
                }
            },
            restore = { saved ->
                if (saved == null || saved.size != 5) null
                else PendingLinePick(
                    number = saved[0],
                    displayName = saved[1],
                    filterKind = saved[2].ifEmpty { null }
                        ?.let { name -> LineTransportKind.entries.firstOrNull { it.name == name } },
                    withVideo = saved[3].toBooleanStrictOrNull() ?: false,
                    fromIntent = saved[4].toBooleanStrictOrNull() ?: false,
                )
            }
        )
    ) { mutableStateOf<PendingLinePick?>(null) }
    // #750: refused dial -> inline reason under the dialpad (no modal).
    var dialpadCallFailure by remember { mutableStateOf<String?>(null) }
    var dialpadRefusedLine by remember { mutableStateOf<CallLineId?>(null) }
    var isDefaultDialer by remember { mutableStateOf(DefaultDialerHelper.isDefaultDialer(context)) }
    var screeningRoleAction by remember {
        mutableStateOf(
            decideScreeningRoleAction(DefaultDialerHelper.callScreeningRoleState(context))
        )
    }
    var dismissDefaultBanner by remember { mutableStateOf(false) }
    var dismissRoleRefusedCard by remember { mutableStateOf(false) }
    // #1103 ongoing leg: the lost-SMS-role notice is dismissible, but a
    // restored role clears the dismiss so the next loss re-shows it.
    var smsRoleLostNoticeDismissed by remember { mutableStateOf(false) }
    var smsRoleRefusalFeedback by remember {
        mutableStateOf(org.evensteven.phone.ui.messages.SmsRoleRefusalFeedback())
    }
    // #1689: where "Set default" was tapped last, for the request it starts.
    var smsRoleAskedInMessages by remember { mutableStateOf(false) }
    val dismissSmsRoleRefusal: () -> Unit = {
        smsRoleRefusalFeedback =
            org.evensteven.phone.ui.messages.smsRoleRefusalDismissed(smsRoleRefusalFeedback)
    }

    // #1103 ongoing leg: SIM/phone accounts exist on this device, so SIM texts
    // would be shown while the SMS role is held; re-derived when the role or the
    // provider version moves.
    var accountsTick by remember { mutableIntStateOf(0) }
    val accountsExist = remember(smsRoleAction, carrierVersion, accountsTick) {
        if (smsRoleAction == org.evensteven.phone.ui.sms.SmsRoleAction.UNAVAILABLE) false
        else simOrPhoneAccountsExist(context)
    }
    // #1103: a restored SMS role clears the notice dismiss, so the notice is
    // persistent across role losses instead of dismissable once forever.
    LaunchedEffect(smsRoleAction) {
        smsRoleRefusalFeedback = smsRoleRefusalFeedback.onRoleObserved(smsRoleAction)
        if (smsRoleAction == org.evensteven.phone.ui.sms.SmsRoleAction.ALREADY_HELD) {
            smsRoleLostNoticeDismissed = false
        }
    }

    // Hoisted scroll states preserve smooth scroll position across tab switches
    val favoritesGridState = rememberLazyGridState()
    val recentsListState = rememberLazyListState()
    // Lives as long as recentsListState, so a call that arrives on another tab is noticed (#837)
    val recentsPreviousNewestKey = remember { mutableStateOf<String?>(null) }
    val contactsListState = rememberLazyListState()
    val messagesListState = rememberLazyListState()
    val messagesPreviousNewestKey = remember { mutableStateOf<String?>(null) }

    var hasContactsPermission by remember {
        mutableStateOf(RoleConsentStore.canReadContacts(context))
    }
    var hasPhonePermission by remember {
        mutableStateOf(hasPermission(context, Manifest.permission.READ_PHONE_STATE))
    }
    val contactDirectoryState = remember { org.evensteven.phone.ui.contacts.ContactDirectoryState<DeviceContact>() }
    var deviceContacts by remember { mutableStateOf<List<DeviceContact>>(emptyList()) }
    var contactEmails by remember { mutableStateOf<Map<Long, List<String>>>(emptyMap()) }

    // Navigation transitions go through the pure MainNavigationState reducer; Compose vars
    // remain the storage (showDialpad/dialpadNumber stay rememberSaveable for recreation).
    fun snapshotNav(): MainNavigationState = MainNavigationState(
        tab = MainTab.fromIndex(selectedTab),
        showDialpad = showDialpad,
        dialpadNumber = dialpadNumber,
        activeMessageThreadKey = activeMessageThreadKey,
        pendingLinePick = pendingLinePick,
        recentsFilter = recentsFilter,
        selectedRecentKeys = selectedRecentKeys
    )

    fun applyNav(next: MainNavigationState) {
        selectedTab = next.tab.index
        showDialpad = next.showDialpad
        dialpadNumber = next.dialpadNumber
        activeMessageThreadKey = next.activeMessageThreadKey
        pendingLinePick = next.pendingLinePick
        recentsFilter = next.recentsFilter
        selectedRecentKeys = next.selectedRecentKeys
    }

    // Lab seen host registration (no-op in switch-off builds; real in switch-on builds of any build type).
    // Tab/dialog lambdas are re-read at capture time, so no
    // re-registration on state change.
    RegisterLabHost(
        activityName = "org.evensteven.phone.ui.MainActivity",
        activeTab = { MainTab.fromIndex(selectedTab).name.lowercase() },
        openDialogs = {
            buildList {
                if (showSettingsSheet) add("settings_sheet")
                if (showDialpad) add("dialpad_sheet")
                if (showAddFavoriteDialog || editingFavorite != null) add("favorite_editor")
                if (selectedContactForCard != null) add("contact_card_sheet")
                if (selectedCallForCard != null) add("recents_call_card_sheet")
                if (activeMessageThreadKey != null &&
                    conversations.any { it.threadKey == activeMessageThreadKey }) {
                    add("message_thread_sheet")
                }
                if (showNewMessageDialog) add("new_message_dialog")
                if (pendingLinePick != null) add("line_picker")
                if (failurePresent) add("call_failure_dialog")
            }
        },
    )

    fun refreshContactsPermission() {
        // Names looked up without the permission, or kept past its loss, are stale (#1489).
        val allowed = RoleConsentStore.canReadContacts(context)
        if (hasContactsPermission != allowed) {
            org.evensteven.phone.telecom.ContactNames.invalidate()
        }
        hasContactsPermission = allowed
        if (!hasContactsPermission) {
            contactDirectoryState.onPermissionRevoked()
            deviceContacts = emptyList()
            contactEmails = emptyMap()
            selectedContactForCard = null
        }
    }

    fun selectContact(contact: GroupedContact?) {
        if (contact != null) refreshContactsPermission()
        // #834: any card opened through this path starts without a pinned
        // "this call" record; the Recents details path sets it right after.
        detailsRecord = null
        // Keep the provider-derived directory selection in sync (entry level)
        // so the post-reload re-pin below can resolve the grouped row again.
        // The row's number may be a grouping copy, so resolve the live entry by id.
        val chosen = contact?.defaultNumber ?: contact?.numbers?.firstOrNull()
        val entry = chosen?.let { c -> deviceContacts.firstOrNull { it.id == c.id } ?: c }
        contactDirectoryState.onContactSelected(entry)
        selectedContactForCard = contact
    }

    val permissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        // #1402: say it at setup, not only in Settings: a denied notification
        // permission means incoming SIP calls may show nowhere.
        if (result[Manifest.permission.POST_NOTIFICATIONS] == false) {
            Toast.makeText(
                context,
                context.getString(R.string.notifications_denied_title) + ": " +
                    context.getString(R.string.notifications_denied_subtitle),
                Toast.LENGTH_LONG
            ).show()
        }
        refreshContactsPermission()
        hasPhonePermission = hasPermission(context, Manifest.permission.READ_PHONE_STATE)
        app.simRepository.refreshSims()
        app.callLogRepository.refreshAll()
    }

    // #981: an "Allow" button must never do nothing.
    val requestOrOpenAppInfo = rememberPermissionOrAppInfo {
        refreshContactsPermission()
        hasPhonePermission = hasPermission(context, Manifest.permission.READ_PHONE_STATE)
        app.simRepository.refreshSims()
        app.callLogRepository.refreshAll()
    }

    // Roles commonly grant contacts themselves. Wait for the role result so
    // the permission dialog never competes with the Android role picker.
    val contactsPermissionMissing = {
        RoleConsentStore.contactsAccess(context) &&
            !hasPermission(context, Manifest.permission.READ_CONTACTS)
    }

    // #1503 states declared before their launchers (local forward references
    // do not compile inside a composable body).
    var defaultDialerRoleRefused by remember { mutableStateOf(false) }
    var defaultDialerReturnedResult by remember { mutableStateOf("") }

    // The wizard can be interrupted or advance while Android owns the role dialog.
    val wizardShowing by rememberUpdatedState(setup.wizard)
    var dialerFromWizard by rememberSaveable { mutableStateOf(false) }
    val defaultDialerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        isDefaultDialer = DefaultDialerHelper.isDefaultDialer(context)
        val fromWizard = dialerFromWizard
        dialerFromWizard = false
        SetupDecisions.requestAfterDialer(
            fromWizard = fromWizard,
            isDefaultDialer = isDefaultDialer,
            hasPermission = { hasPermission(context, it) },
            contactsPermissionMissing = contactsPermissionMissing,
            stillDefault = { DefaultDialerHelper.isDefaultDialer(context) },
            launch = { permissionsLauncher.launch(it) },
        )
        // #1503 Shri approved (review fix): when the request ENDED and the app
        // still is not default (refused, cancelled, or an unexpected OK that
        // granted nothing), show the card with what Android really returned;
        // cancellation vs actual denial is not distinguishable here, so the
        // wording never invents a cause ("If Android blocked it...").
        val roleStillAbsent = !DefaultDialerHelper.isDefaultDialer(context)
        val code = result.resultCode
        defaultDialerReturnedResult = roleResultLabel(code)
        if (roleStillAbsent) {
            defaultDialerRoleRefused = true
            dismissRoleRefusedCard = false
        } else {
            defaultDialerRoleRefused = false
        }
        app.simRepository.refreshSims()
        app.callLogRepository.refreshAll()
    }

    // Independent CALL_SCREENING role (#35): on return ONLY re-read the
    // screening role state. Never request call-log permissions and never
    // refresh dialer/SIM state here - those belong to the dialer launcher.
    var screeningRoleDenied by remember { mutableStateOf(false) }
    val screeningRoleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // Android answers a repeatedly denied request at once, with no dialog (#957).
        screeningRoleDenied = result.resultCode != android.app.Activity.RESULT_OK
        screeningRoleAction =
            decideScreeningRoleAction(DefaultDialerHelper.callScreeningRoleState(context))
    }

    // SMS role return: re-read only (snapshot also syncs component
    // enablement in the proof flavor; no-op in release).
    val smsRoleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        smsRoleAction = SmsRoleSupportHolder.actionFor(context)
        smsRoleRefusalFeedback =
            org.evensteven.phone.ui.messages.smsRoleRefusalRequestReturned(
                action = smsRoleAction,
                returnedResult = roleResultLabel(result.resultCode),
                askedInMessages = smsRoleRefusalFeedback.askedInMessages,
            )
        if (smsRoleAction == SmsRoleAction.ALREADY_HELD) {
            smsRoleLostNoticeDismissed = false
        }
        textsAgreed = RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)
        refreshContactsPermission()
        if (smsRoleAction == SmsRoleAction.ALREADY_HELD && contactsPermissionMissing()) {
            permissionsLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS))
        }
        accountsTick++
    }

    // Camera permission is requested on demand when the user places a SIP video call
    var pendingCameraAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingCameraAction
        pendingCameraAction = null
        if (granted) {
            action?.invoke()
        } else if (action != null) {
            // #970: after two denials Android answers without a dialog, so a
            // silent return leaves the Video button looking dead.
            Toast.makeText(context, R.string.in_call_camera_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    // #1105: the microphone is a first-need permission, asked when a call is
    // placed without it — never at startup, so opening any screen (a
    // conversation included) cannot prompt. A denied ask still places the
    // call mic-less, exactly like a denied startup ask behaved before.
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val action = pendingMicAction
        pendingMicAction = null
        // #1105: granted or denied, the pending dial still runs — a denied mic
        // ask must not block placing the call, so permanent denial keeps calls
        // placable exactly as a denied startup ask was before.
        action?.invoke()
    }

    // #1105: every outgoing placement asks for the microphone first when it is
    // missing; emergency dials skip the ask so a prompt never delays them.
    val placeWithMicFirstNeed: (String, () -> Unit) -> Unit = { number, dial ->
        if (MainPermissionDecisions.needsMicrophonePermissionForCall(
                hasMic = hasPermission(context, Manifest.permission.RECORD_AUDIO),
                emergencyDial = CallRouter.reachesEmergencyNumber(number) {
                    app.callCoordinator.emergencyDetector.isEmergencyNumber(it)
                }
            )
        ) {
            pendingMicAction = dial
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            dial()
        }
    }

    val placeCallAndCloseDialpad: (String, CallLineId?, String, Boolean) -> Unit =
        { number, lineId, displayName, withVideo ->
            val place = {
                val result = app.callCoordinator.placeCall(
                    number,
                    lineId,
                    displayName,
                    withVideo = withVideo
                )
                when (result) {
                    CallPlacementResult.Placed -> {
                        app.callCoordinator.consumeCallError()
                        dialpadCallFailure = null
                        applyNav(snapshotNav().closeDialpad())
                    }
                    is CallPlacementResult.Blocked -> {
                        // #750 race: no modal, no call screen. With the dialpad
                        // open, show the reason inline; otherwise CallNotices
                        // shows it once.
                        if (showDialpad) {
                            app.callCoordinator.consumeCallError()
                            dialpadRefusedLine = lineId
                            dialpadCallFailure = if (result.lineOffline) {
                                val label = availableLines.labelFor(lineId) ?: context.getString(R.string.sip_badge)
                                context.getString(R.string.dialpad_call_failed_offline, isolateLtr(label))
                            } else {
                                result.message
                            }
                        }
                    }
                }
            }
            val dialWithCamera = {
                if (MainPermissionDecisions.needsCameraPermissionForCall(
                        withVideo = withVideo,
                        hasCamera = hasPermission(context, Manifest.permission.CAMERA)
                    )
                ) {
                    pendingCameraAction = place
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                } else {
                    place()
                }
            }
            placeWithMicFirstNeed(number, dialWithCamera)
        }

    // #750: refresh SIM/service availability when the dialpad opens so the
    // grey/reason state is current before the first tap (SIP statuses are live).
    LaunchedEffect(showDialpad) {
        if (showDialpad) app.simRepository.refreshSims()
    }

    LaunchedEffect(incomingEvent) {
        if (incomingEvent != null) {
            applyNav(snapshotNav().applyIncomingEvent(incomingEvent))
            if (incomingEvent.openMessageThreadKey.isNotBlank()) {
                // Opening a text notice does not reset the one-time role notice.
                app.voipMessageRepository.markThreadRead(incomingEvent.openMessageThreadKey)
                SipForegroundService.cancelIncomingMessageNotification(context, incomingEvent.openMessageThreadKey)
            }
            onConsumeIncomingEvent()
        }
    }

    // #1152: a share opens new-message compose with the attachment pre-attached
    // through the #1106 picture pipeline; the recipient field stays empty for
    // the user and nothing leaves until the dialog's own Send.
    LaunchedEffect(sharePending) {
        if (sharePending != null) {
            shareStreamUri = sharePending.streamUri
            shareCaption = sharePending.caption
            shareDeliveryId = sharePending.deliveryId
            showNewMessageDialog = true
            onShareConsumed()
        }
    }

    // #1507: no permission is asked at start; the setup wizard and first need ask.
    LaunchedEffect(Unit) {
        if (MainPermissionDecisions.shouldStartSipForegroundService(
                hasEnabledSip = sipAccounts.any { it.enabled },
                embeddedTsEnabled = settings.embeddedTailscaleEnabled
            ) ||
            // Lab marker (adb/settings provisioning, switch-on builds)
            // also arms the service — its onCreate hosts the loopback
            // server. Started from foreground activity context (FGS
            // allowed); the Application.onCreate attempt alone can be denied.
            LabControl.isEnabled(context.filesDir)
        ) {
            SipForegroundService.start(context)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val prevNotDefault = carrierNotDefaultApp
                isDefaultDialer = DefaultDialerHelper.isDefaultDialer(context)
                textsAgreed = RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)
                screeningRoleAction =
                    decideScreeningRoleAction(DefaultDialerHelper.callScreeningRoleState(context))
                smsRoleAction = SmsRoleSupportHolder.actionFor(context)
                accountsTick++
                refreshContactsPermission()
                hasPhonePermission = hasPermission(context, Manifest.permission.READ_PHONE_STATE)
                app.simRepository.refreshSims()
                // Role/permission may have changed while backgrounded: invalidate
                // synchronously before reloading.
                carrierNotDefaultApp = org.evensteven.phone.sms.defaultTextingAppOtherThanOwn(context)
                // #1509 role gain/loss while Messages stays open: reload when the
                // actual default-texting-app state changed on resume.
                if (prevNotDefault != carrierNotDefaultApp) carrierVersion++
                app.callLogRepository.onRoleOrPermissionChanged()
                contactsRefreshTick++
                app.tailscaleMonitor.refresh(notifyIfChanged = true)
                app.callCoordinator.onAppForeground()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Public-API role-change signal (RoleManager has no public role-holder listener).
    // Registered for the composition lifetime and always unregistered on dispose.
    DisposableEffect(context) {
        val dialerChangedReceiver = DefaultDialerHelper.registerDefaultDialerChangedReceiver(context) {
            isDefaultDialer = DefaultDialerHelper.isDefaultDialer(context)
            refreshContactsPermission()
            app.callLogRepository.onRoleOrPermissionChanged()
        }
        onDispose {
            DefaultDialerHelper.unregisterDefaultDialerChangedReceiver(context, dialerChangedReceiver)
        }
    }

    // #846 sync back: a contacts change (system hand-off edit/add/delete) must
    // refresh Recents names and the open card's name without a restart. Reuse
    // the existing reload plumbing: bump contactsRefreshTick (LaunchedEffect
    // reloads deviceContacts and re-pins a provider-backed selected contact)
    // and refreshAll() re-resolves contact names into every Recents row
    // (HistoryPublication.visible resolveName). Coalesced like CellularCallManager's
    // contacts observer (180 ms handler-delay precedent).
    DisposableEffect(context, hasContactsPermission) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val refresh = Runnable {
            contactsRefreshTick++
            app.callLogRepository.refreshAll()
        }
        val observer = object : android.database.ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
                handler.removeCallbacks(refresh)
                handler.postDelayed(refresh, 180L)
            }
        }
        val registered = hasContactsPermission && runCatching {
            context.contentResolver.registerContentObserver(
                android.provider.ContactsContract.Contacts.CONTENT_URI,
                true,
                observer
            )
        }.isSuccess
        onDispose {
            if (registered) {
                handler.removeCallbacks(refresh)
                runCatching { context.contentResolver.unregisterContentObserver(observer) }
            }
        }
    }

    LaunchedEffect(hasContactsPermission, contactsRefreshTick) {
        if (MainPermissionDecisions.shouldLoadDeviceContacts(hasContactsPermission)) {
            val generation = contactDirectoryState.onPermissionGranted()
            val loaded = withContext(Dispatchers.IO) { loadDeviceContacts(context) }
            val entries = withContext(Dispatchers.IO) {
                mergeSimContacts(loaded.entries, loadSimContacts(context))
            }
            refreshContactsPermission()
            if (hasContactsPermission && contactDirectoryState.loadGeneration == generation) {
                contactDirectoryState.onContactsLoaded(generation, entries)
                deviceContacts = contactDirectoryState.contacts
                contactEmails = loaded.emailsByContactId
                if (selectedContactForCard?.contactId != null) {
                    val entry = contactDirectoryState.selectedContact
                    selectedContactForCard = entry?.takeIf { it.contactId != null }?.let { e ->
                        groupContactsForStyle(
                            deviceContacts,
                            settings.contactListStyle,
                            contactEmails
                        ).firstOrNull { it.contactId == e.contactId }
                    }
                }
            }
        }
    }

    // #971: Back clears a search before it leaves the app. Declared first, so
    // the handlers below (and on screens opened later) take priority.
    BackHandler(enabled = searchQuery.isNotEmpty()) {
        searchQuery = ""
    }

    // Exit Recents multi-select mode cleanly on back press or tab switch
    BackHandler(enabled = selectedRecentKeys.isNotEmpty()) {
        selectedRecentKeys = emptySet()
    }
    BackHandler(enabled = selectedCallForCard != null) {
        selectedCallForCard = null
        selectedGroupCalls = emptyList()
    }
    LaunchedEffect(selectedTab) {
        applyNav(snapshotNav().selectTab(MainTab.fromIndex(selectedTab)))
    }

    // Play prominent disclosure: every request for the phone or texting role
    // goes through this gate, so the data use is shown and agreed to first.
    // The call-log permission is asked only in defaultDialerLauncher's result,
    // which only the CALLS branch below can start.
    val launchDefaultDialerRequest: () -> Unit = remember(context) {
        {
            DefaultDialerHelper.createRequestDefaultDialerIntent(context)?.let { intent ->
                dialerFromWizard = wizardShowing
                defaultDialerLauncher.launch(intent)
            }
        }
    }

    val requestScreeningRole: () -> Unit = remember(context) {
        {
            // Fresh gate at tap time. Both branches launch through the
            // screening-only launcher (its callback only re-reads the
            // screening role state), so neither can trigger dialer or
            // call-log side effects.
            when (decideScreeningRoleAction(DefaultDialerHelper.callScreeningRoleState(context))) {
                ScreeningRoleAction.REQUEST_SCREENING ->
                    (if (screeningRoleDenied) DefaultDialerHelper.createDefaultAppsSettingsIntent()
                    else DefaultDialerHelper.createRequestCallScreeningRoleIntent(context))?.let { intent ->
                        screeningRoleLauncher.launch(intent)
                    }
                ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS ->
                    screeningRoleLauncher.launch(DefaultDialerHelper.createDefaultAppsSettingsIntent())
                else -> Unit
            }
        }
    }

    val launchSmsRoleRequest: () -> Unit = remember(context) {
        {
            // Fresh gate at tap time; proof flavor only (action is
            // UNAVAILABLE in release, so this never launches there).
            when (SmsRoleSupportHolder.actionFor(context)) {
                SmsRoleAction.REQUEST_SMS ->
                    SmsRoleSupportHolder.requestIntent(context)?.let { intent ->
                        smsRoleRefusalFeedback =
                            org.evensteven.phone.ui.messages.smsRoleRefusalRequestStarted(smsRoleAskedInMessages)
                        smsRoleLostNoticeDismissed = false
                        smsRoleLauncher.launch(intent)
                    }
                SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS -> {
                    smsRoleRefusalFeedback =
                        org.evensteven.phone.ui.messages.smsRoleRefusalRequestStarted(smsRoleAskedInMessages)
                    smsRoleLostNoticeDismissed = false
                    smsRoleLauncher.launch(SmsRoleSupportHolder.defaultAppsSettingsIntent())
                }
                else -> Unit
            }
        }
    }

    val shownRoleConsent = rememberSaveable { mutableStateOf<RoleConsent?>(null) }
    val roleConsentGate = remember(context) {
        RoleConsentGate(
            shownRoleConsent,
            save = { consent, agreed -> RoleConsentStore.setAnswer(context, consent, agreed) },
        ) { agreed ->
            when (agreed) {
                RoleConsent.CALLS -> launchDefaultDialerRequest()
                RoleConsent.TEXTS -> launchSmsRoleRequest()
            }
        }
    }
    // #1644: a role chosen in Android is the yes to its use, so nothing waits for
    // this pop-up. It only informs, once, about the roles held right now.
    val heldRoles = buildSet {
        if (isDefaultDialer) add(RoleConsent.CALLS)
        if (smsRoleAction == SmsRoleAction.ALREADY_HELD) add(RoleConsent.TEXTS)
    }
    val mayExplain = mayExplainHeldRole(
        callUp = callState.primaryCall != null,
        dialpadOpen = showDialpad,
        // A text that was not saved opens its own pop-up at the start; that one comes first.
        eventWaiting = incomingEvent != null || heldRow != null || showReportHeld,
        consentOpen = shownRoleConsent.value != null,
        setupVisible = setup.visible,
        setupOwed = setup.owed,
        heldTextsChecked = heldTextCheck.isDone(textsAgreed to smsRoleAction),
    )
    val heldRoleNoticeOpen = heldRoleNoticeOpen(heldRoleNoticeOpenedIn, HeldRoleNoticeStore.process)
    LaunchedEffect(mayExplain, heldRoles, heldRoleNoticeShown, heldRoleNoticeOpen) {
        if (heldRoleNoticeOpen) {
            if (heldRoles.isEmpty()) heldRoleNoticeOpenedIn = null
            return@LaunchedEffect
        }
        // [heldRow] can arrive a frame after the search ended; then this waits for the source.
        HeldTextLive.state.first { it.waiting.isEmpty() }
        val roles = heldRoleNotice(mayExplain, heldRoleNoticeShown, heldRoles) {
            RoleConsentStore.agreedOnScreen(context, it)
        }
        if (roles.isNotEmpty()) heldRoleNoticeOpenedIn = HeldRoleNoticeStore.process
    }
    val requestDefaultDialer: () -> Unit = remember(roleConsentGate) {
        { roleConsentGate.request(RoleConsent.CALLS) }
    }
    val requestSmsRole: () -> Unit = remember(roleConsentGate) {
        {
            smsRoleAskedInMessages = false
            roleConsentGate.request(RoleConsent.TEXTS)
        }
    }
    val requestSmsRoleInMessages: () -> Unit = remember(roleConsentGate) {
        {
            smsRoleAskedInMessages = true
            roleConsentGate.request(RoleConsent.TEXTS)
        }
    }

    val handleListTap: (TapSource) -> Unit = remember {
        { source ->
            when (val decision = app.callCoordinator.resolveListTap(source)) {
                is ListTapDecision.DialWithLine -> {
                    placeWithMicFirstNeed(source.number) {
                        app.callCoordinator.placeCall(source.number, decision.lineId, source.displayName)
                    }
                }
                ListTapDecision.AskUser -> {
                    pendingLinePick = PendingLinePick(source.number, source.displayName)
                }
            }
        }
    }

    val query = remember(searchQuery) { TelephoneSearch.parseQuery(searchQuery) }
    val favoriteDigits = remember(favorites) { favorites.map { TelephoneSearch.indexDigits(it.number) } }
    val recentDigits = remember(callLogs) { callLogs.map { TelephoneSearch.indexDigits(it.remoteNumber) } }
    val filteredFavorites = remember(favorites, query) {
        if (query.raw.isBlank()) favorites
        else favorites.filterIndexed { i, favorite ->
            TelephoneSearch.matchesFavorite(favorite, query, favoriteDigits[i]) ||
                TelephoneSearch.literalContains(favorite.name, query.raw)
        }
    }

    val filteredLogs = remember(callLogs, recentsFilter, query) {
        if (recentsFilter == RecentsFilter.ALL && query.raw.isBlank()) callLogs
        else callLogs.filterIndexed { i, rec ->
            val matchesFilter = when (recentsFilter) {
                RecentsFilter.ALL -> true
                RecentsFilter.MISSED -> recentCallIsMissed(rec)
                RecentsFilter.SIM -> rec.transportType == CallTransportType.CELLULAR
                RecentsFilter.SIP -> rec.transportType == CallTransportType.SIP
            }
            matchesFilter && (query.raw.isBlank() ||
                TelephoneSearch.matchesRecent(rec, query, recentDigits[i]) ||
                TelephoneSearch.literalContains(rec.remoteName, query.raw) ||
                TelephoneSearch.literalContains(rec.sentName.orEmpty(), query.raw) ||
                TelephoneSearch.literalContains(rec.lineLabel, query.raw))
        }
    }

    val hasVisibleSipLogs = remember(filteredLogs) {
        filteredLogs.any { it.transportType == CallTransportType.SIP }
    }

    // #1382 grouped rows: raw per-number entries stay the source for every other
    // surface; only the Contacts tab renders grouped rows for the chosen style.
    val contactRows = remember(deviceContacts, contactEmails, settings.contactListStyle) {
        groupContactsForStyle(deviceContacts, settings.contactListStyle, contactEmails)
    }
    val filteredContactRows = remember(contactRows, query) {
        if (query.raw.isBlank()) contactRows
        else contactRows.filter { row ->
            row.matchesSearch(query.normalizedDigits, query.raw) ||
                row.numbers.any { TelephoneSearch.matchesContactT9(it, query) } ||
                row.numbers.any { TelephoneSearch.literalContains(it.number, query.raw) } ||
                TelephoneSearch.literalContains(row.name, query.raw)
        }
    }

    val searchNames = org.evensteven.phone.ui.messages.rememberContactNames(
        remember(conversations, searchQuery) {
            if (searchQuery.isBlank()) emptyList()
            else conversations.flatMap(org.evensteven.phone.messaging.TextPeer::addresses)
        }
    )
    val filteredConversations = remember(conversations, searchQuery, searchNames) {
        if (searchQuery.isBlank()) conversations
        else conversations.filter { c ->
            org.evensteven.phone.messaging.TextPeer.addresses(c).any {
                TelephoneSearch.literalContains(searchNames[it].orEmpty(), searchQuery)
            } ||
                TelephoneSearch.literalContains(c.remoteDisplayName, searchQuery) ||
                TelephoneSearch.literalContains(c.remoteAddress, searchQuery) ||
                TelephoneSearch.literalContains(c.lastMessagePreview, searchQuery)
        }
    }

    val enabledSips = remember(sipAccounts) { sipAccounts.filter { it.enabled } }
    val onlineSipsCount = remember(enabledSips, sipStatuses) {
        enabledSips.count { sipStatuses[it.id]?.state == RegistrationState.REGISTERED }
    }
    val hasSipError = remember(enabledSips, sipStatuses) {
        enabledSips.any { sipStatuses[it.id]?.state == RegistrationState.ERROR }
    }
    val statusDotColor = when {
        enabledSips.isNotEmpty() && onlineSipsCount == enabledSips.size -> Color(0xFF34A853)
        onlineSipsCount > 0 -> Color(0xFFFBBC04)
        hasSipError -> MaterialTheme.colorScheme.error
        sims.isNotEmpty() -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outline
    }

    val badgeLabel = when {
        enabledSips.isNotEmpty() && sims.isNotEmpty() -> "${sims.size} SIM • SIP"
        enabledSips.isNotEmpty() -> stringResource(R.string.sip_badge)
        sims.isNotEmpty() -> "${sims.size} SIM"
        else -> stringResource(R.string.lines_badge)
    }

    // Feature boundaries: only the selected tab and flagged sheets are composed below.
    // Unselected features (settings, dialpad, message thread, editors) are never initialized.
    val shellPlan = MainShellFeatureBoundaries.plan(
        state = snapshotNav(),
        showSettingsSheet = showSettingsSheet,
        hasSelectedContact = selectedContactForCard != null,
        hasConversationForActiveThread = conversations.any {
            it.threadKey == activeMessageThreadKey
        },
        showNewMessageDialog = showNewMessageDialog,
        showAddFavoriteDialog = showAddFavoriteDialog,
        hasEditingFavorite = editingFavorite != null,
        failurePresent = failurePresent
    )



    Scaffold(
        modifier = Modifier.hiddenBehindSetup(setup.visible),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                // Lab banner — first child so it is above search/banners;
                // renders nothing unless a lab session is active (and
                // nothing at all in release builds).
                LabBanner()
                // Compact search row (#8 slice 6): threshold on the Surface width;
                // 308dp here == 340dp screen width (topBar Column pads 16dp/side),
                // so <340dp screens compact and >=360dp phones are unchanged.
                // Slice 9: fontScale >= 1.2f also compacts (360dp/1.3 pill starves
                // the field); 1.15-1.19 residual ellipsizing accepted.
                BoxWithConstraints {
                    val compactSearch = maxWidth < 308.dp || LocalDensity.current.fontScale >= 1.2f
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 1.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (searchQuery.isEmpty()) {
                                    // #1190: decorative hint behind the field; hidden from
                                    // TalkBack so the field's own name is read once.
                                    Text(
                                        text = stringResource(R.string.search_hint),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.clearAndSetSemantics { }
                                    )
                                }
                                val searchFieldLabel = stringResource(R.string.search_hint)
                                BasicTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    enabled = !showDialpad,
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    // Compact: reserve end space for the overlaid clear
                                    // button below so typed text never slides under it.
                                    // #1190: constant name, empty or filled.
                                    modifier = Modifier.fillMaxWidth()
                                        .semantics { contentDescription = searchFieldLabel }
                                        .then(
                                        if (compactSearch && searchQuery.isNotEmpty()) {
                                            Modifier.padding(end = 32.dp)
                                        } else {
                                            Modifier
                                        }
                                    )
                                )
                                if (compactSearch && searchQuery.isNotEmpty()) {
                                    IconButton(
                                        onClick = { searchQuery = "" },
                                        modifier = Modifier.align(Alignment.CenterEnd).size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Clear,
                                            contentDescription = stringResource(R.string.clear_search),
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                            if (!compactSearch && searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { searchQuery = "" },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Clear,
                                        contentDescription = stringResource(R.string.clear_search),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.width(4.dp))
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { showSettingsSheet = true }
                                    .testTag("main_lines_settings_button")
                            ) {
                                Row(
                                    modifier = Modifier.padding(
                                        horizontal = if (compactSearch) 8.dp else 10.dp,
                                        vertical = 6.dp
                                    ),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(statusDotColor)
                                    )
                                    // Compact: dot+gear only — the badge text is what
                                    // starved the field; gear CD/semantics unchanged.
                                    if (!compactSearch) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = badgeLabel,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1
                                        )
                                    }
                                    Spacer(Modifier.width(4.dp))
                                    Icon(
                                        Icons.Rounded.Settings,
                                        contentDescription = stringResource(R.string.settings_title),
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                callState.primaryCall?.let { call ->
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF1E8E3E),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .testTag("main_active_call_banner")
                            .clickable {
                                context.startActivity(
                                    Intent(context, InCallActivity::class.java).apply {
                                        // #834 D3: InCallActivity lives in its own
                                        // (excluded-from-Recents) task; NEW_TASK is
                                        // what routes it there.
                                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    }
                                )
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Call,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            val peer = rememberPeer(call)
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.active_call_banner, peer.titleOrUnknown()),
                                    color = Color.White,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                SentNameLine(peer, Color.White)
                                PersonalLabelLine(peer, Color.White)
                            }
                            Text(
                                text = stringResource(R.string.return_to_call),
                                color = Color.White.copy(alpha = 0.9f),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                if (defaultDialerRoleRefused && !isDefaultDialer && !dismissRoleRefusedCard) {
                    Spacer(Modifier.height(8.dp))
                    RoleRefusedCard(
                        context = context,
                        returnedResult = defaultDialerReturnedResult,
                        onDismiss = { dismissRoleRefusedCard = true }
                    )
                }
                if (!isDefaultDialer && !dismissDefaultBanner) {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        // Compact/font-large (#8 slice 9): Set-default drops below
                        // the text (full-width column); close stays top-end but is
                        // composed LAST (overlay) so TalkBack order remains
                        // title -> subtitle -> button -> close in both layouts.
                        // 308dp == 340dp screen (topBar pads 16dp/side), as search.
                        BoxWithConstraints {
                            val compactBanner = maxWidth < 308.dp || LocalDensity.current.fontScale >= 1.2f
                            if (compactBanner) {
                                Box(
                                    modifier = Modifier.padding(
                                        start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp
                                    )
                                ) {
                                    Column {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(
                                                Icons.Rounded.PhoneAndroid,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.size(20.dp)
                                            )
                                            Spacer(Modifier.width(10.dp))
                                            Column(Modifier.weight(1f).padding(end = 34.dp)) {
                                                Text(
                                                    text = stringResource(R.string.default_dialer_title),
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = stringResource(R.string.default_dialer_subtitle),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End
                                        ) {
                                            TextButton(onClick = requestDefaultDialer, modifier = Modifier.testTag(TAG_MAIN_SET_DEFAULT_DIALER_BUTTON)) {
                                                Text(stringResource(R.string.set_default))
                                            }
                                        }
                                    }
                                    IconButton(
                                        onClick = { dismissDefaultBanner = true },
                                        modifier = Modifier.align(Alignment.TopEnd).size(28.dp)
                                            .testTag(TAG_MAIN_DISMISS_DEFAULT_BANNER)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Close,
                                            contentDescription = stringResource(R.string.close),
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Rounded.PhoneAndroid,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(R.string.default_dialer_title),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            // 2 lines unconditionally (#8 slice 7): fits-on-1-line
                                            // widths are unchanged; narrow/1.3 wraps instead of
                                            // ellipsizing the title to dots.
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = stringResource(R.string.default_dialer_subtitle),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    TextButton(onClick = requestDefaultDialer, modifier = Modifier.testTag(TAG_MAIN_SET_DEFAULT_DIALER_BUTTON)) {
                                        Text(stringResource(R.string.set_default))
                                    }
                                    IconButton(
                                        onClick = { dismissDefaultBanner = true },
                                        modifier = Modifier.size(28.dp)
                                            .testTag(TAG_MAIN_DISMISS_DEFAULT_BANNER)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Close,
                                            contentDescription = stringResource(R.string.close),
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        floatingActionButton = {
            if (shellPlan.fabAction == MainFabAction.COMPOSE_NEW_MESSAGE) {
                FloatingActionButton(
                    onClick = { showNewMessageDialog = true },
                    modifier = Modifier.testTag("main_fab_compose_message"),
                    shape = RoundedCornerShape(18.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.messages_new))
                }
            } else {
                FloatingActionButton(
                    onClick = { applyNav(snapshotNav().openDialpad()) },
                    modifier = Modifier.testTag("main_fab_open_dialpad"),
                    shape = RoundedCornerShape(18.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ) {
                    Icon(Icons.Rounded.Dialpad, contentDescription = stringResource(R.string.dialpad_desc))
                }
            }
        },
        bottomBar = {
            // #983: cap the label scale so each tab name stays on one line.
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, navLabelFontScale(density.fontScale))
            ) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        modifier = Modifier.testTag("main_tab_favorites"),
                        icon = { Icon(Icons.Rounded.Star, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_favorites), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        modifier = Modifier.testTag("main_tab_recents"),
                        icon = { Icon(Icons.Rounded.Schedule, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_recents), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        modifier = Modifier.testTag("main_tab_contacts"),
                        icon = { Icon(Icons.Rounded.People, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_contacts), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        modifier = Modifier.testTag("main_tab_messages"),
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (totalUnreadMessages > 0) {
                                        Badge { Text(totalUnreadMessages.coerceAtMost(99).toString()) }
                                    }
                                }
                            ) {
                                Icon(Icons.Rounded.ChatBubble, contentDescription = null)
                            }
                        },
                        label = { Text(stringResource(R.string.tab_messages), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (shellPlan.tab) {
                MainTab.FAVORITES -> FavoritesTab(
                    favorites = filteredFavorites,
                    gridState = favoritesGridState,
                    availableLines = availableLines,
                    onCall = { fav ->
                        handleListTap(
                            TapSource.Favorite(
                                number = fav.number,
                                displayName = fav.name,
                                pinnedLineId = fav.pinnedLineId
                            )
                        )
                    },
                    onAddClick = { showAddFavoriteDialog = true },
                    onEdit = { fav -> editingFavorite = fav },
                    onRemove = { app.callLogRepository.removeFavorite(it) }
                )

                MainTab.RECENTS -> RecentsTab(
                    logs = filteredLogs,
                    hasVisibleSipLogs = hasVisibleSipLogs,
                    readState = callLogsReadState,
                    readErrorReason = callLogsReadError,
                    noCallAccessNote = if (!isDefaultDialer) R.string.recents_no_phone_app else null,
                    listState = recentsListState,
                    previousNewestKey = recentsPreviousNewestKey,
                    waitingVoicemail = waitingVoicemailLines,
                    onTapVoicemail = { line ->
                        val number = app.messageWaitingIndicator.voiceMailNumber(line.subscriptionId)
                        if (!number.isNullOrBlank()) {
                            app.callCoordinator.placeCall(
                                number,
                                line.lineId,
                                context.getString(R.string.history_voicemail)
                            )
                        }
                    },
                    filter = recentsFilter,
                    selectedKeys = selectedRecentKeys,
                    multiLine = availableLines.sims.size + availableLines.enabledSips.size > 1,
                    groupedCallsEnabled = settings.groupRepeatCalls == GroupRepeatCalls.ON,
                    onFilterChange = {
                        applyNav(snapshotNav().changeRecentsFilter(it))
                    },
                    onToggleSelect = { keys ->
                        val keySet = keys.toSet()
                        val next = if (keySet.all { it in selectedRecentKeys }) {
                            selectedRecentKeys - keySet
                        } else {
                            selectedRecentKeys + keySet
                        }
                        applyNav(snapshotNav().copy(selectedRecentKeys = next))
                    },
                    onSelectAll = {
                        applyNav(
                            snapshotNav().selectVisibleRecents(
                                filteredLogs.map { it.uniqueKey }.toSet()
                            )
                        )
                    },
                    onClearSelection = { applyNav(snapshotNav().clearRecentSelection()) },
                    onDeleteSelected = {
                        val toDelete = filteredLogs.filter { it.uniqueKey in selectedRecentKeys }
                        app.callLogRepository.deleteCallRecords(toDelete)
                        applyNav(snapshotNav().clearRecentSelection())
                    },
                    onOpenCard = { calls ->
                        selectedCallForCard = calls.firstOrNull()
                        selectedGroupCalls = calls
                    },
                    onClearSip = { app.callLogRepository.clearSipCallLogs() },
                    truncated = callLogsTruncated,
                    truncatedCap = app.callLogRepository.recentsHistoryCap
                )

                MainTab.CONTACTS -> ContactsTab(
                    rows = filteredContactRows,
                    listState = contactsListState,
                    hasPermission = MainPermissionDecisions.canShowContactsContent(
                        hasContacts = hasContactsPermission,
                        hasPhone = hasPhonePermission
                    ),
                    onRequestPermission = {
                        RoleConsentStore.agreeToContacts(context)
                        refreshContactsPermission()
                        requestOrOpenAppInfo(MainPermissionDecisions.contactsTabPermissions().toTypedArray())
                    },
                    onOpenContactCard = { contact -> selectContact(contact) },
                    onQuickCall = { contact ->
                        handleListTap(TapSource.Contact(contact.number, contact.name))
                    }
                )

                MainTab.MESSAGES -> Column {
                    // #1509 four states: derived from the carrier read lifecycle.
                    val carrierListState = carrierNotDefaultApp
                        ?.let { CarrierListState.NotDefault(it) }
                        ?: carrierReadFailed?.let { failure ->
                            CarrierListState.Failed(
                                when (failure) {
                                    CarrierReadFailure.AccessOff -> context.getString(R.string.messages_state4_access_off)
                                    CarrierReadFailure.TimeLimit -> context.getString(R.string.messages_state4_too_long)
                                    CarrierReadFailure.NoReason -> context.getString(R.string.messages_state4_no_reason)
                                    is CarrierReadFailure.AndroidError -> failure.error
                                }
                            )
                        }
                    val emptyOkInfo = if (
                        carrierReadSucceededEmpty &&
                        carrierReadFailed == null &&
                        carrierNotDefaultApp == null &&
                        textsAgreed &&
                        org.evensteven.phone.sms.AndroidSmsRoleGate(context).isSmsRoleHeld()
                    ) context.getString(R.string.messages_state2_zero_texts) else null
                    SmsRoleLostNotice(
                        action = smsRoleAction,
                        accountsExist = accountsExist,
                        dismissed = smsRoleLostNoticeDismissed,
                        onDismiss = { smsRoleLostNoticeDismissed = true },
                        onRequestSmsRole = requestSmsRoleInMessages,
                        hidden = carrierNotDefaultApp != null,
                    )
                    // #1509: what the tab was given, for Report a problem.
                    androidx.compose.runtime.SideEffect {
                        org.evensteven.phone.sms.MessageLoadDiagnostics.shared.onScreen(
                            sim = carrierConversations.size,
                            total = conversations.size,
                            shown = filteredConversations.size,
                            searching = searchQuery.isNotBlank(),
                        )
                    }
                    WithMessageStoreNotice(app.voipMessageRepository) { MessagesTab(
                    conversations = filteredConversations,
                    listState = messagesListState,
                    previousNewestKey = messagesPreviousNewestKey,
                    sipAccounts = sipAccounts,
                    sipStatuses = sipStatuses,
                    carrierLoading = carrierReadLoading || initialCarrierReadIsPending(
                        messagesSelected = selectedTab == MainTab.MESSAGES.index,
                        readGeneration = carrierReadGen,
                        providerAvailable = org.evensteven.phone.sms.CarrierSmsHistoryHolder.available(),
                    ),
                    carrierState = carrierListState,
                    carrierReadCompleted = carrierReadGen > 0 && !carrierReadLoading,
                    emptyOkMoreInfo = emptyOkInfo,
                    onTryAgain = { carrierVersion++ },
                    onRequestSmsRole = requestSmsRoleInMessages,
                    roleRefusedCard = if (
                        org.evensteven.phone.ui.messages.smsRoleRefusalIsVisibleInMessages(
                            smsRoleRefusalFeedback, smsRoleAction,
                        )
                    ) {
                        {
                            RoleRefusedCard(
                                context = context,
                                returnedResult = smsRoleRefusalFeedback.returnedResult,
                                onDismiss = dismissSmsRoleRefusal,
                                titleRes = R.string.sms_role_refused_title,
                            )
                        }
                    } else null,
                    onOpenConversation = { conv ->
                        applyNav(snapshotNav().openMessageThread(conv.threadKey))
                    },
                    onDeleteConversation = { key ->
                        val conv = conversations.firstOrNull { it.threadKey == key }
                        if (conv?.transport != org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS) {
                            applyNav(snapshotNav().onConversationDeleted(key))
                            app.deleteMessageThread(key)
                            SipForegroundService.cancelIncomingMessageNotification(context, key)
                        } else {
                            deleteCarrierTexts(
                                app,
                                onDone = { carrierVersion++ },
                                onDeleted = { applyNav(snapshotNav().onConversationDeleted(key)) },
                            ) {
                                org.evensteven.phone.sms.CarrierSmsHistoryHolder.deleteThread(app, key)
                            }
                        }
                    },
                    onComposeNew = { showNewMessageDialog = true }
                ) }
                }
            }
        }
    }

    // #1507: without Phone access no SIM is listed; the line menu and picker offer it.
    val allowPhoneAccess: (() -> Unit)? = if (hasPhonePermission) null else {
        {
            requestOrOpenAppInfo(
                SetupPermissionRow.PHONE.permissionsFor(Build.VERSION.SDK_INT).toTypedArray()
            )
        }
    }

    // #1507: Android refuses the SIM details until EvenSteven is the phone app (#1502).
    val requestPhoneAppForSims: (() -> Unit)? = requestDefaultDialer.takeIf {
        simRoleReadFailure(
            hasLines = availableLines.sims.isNotEmpty(),
            androidRefusedRead = simInventory.androidRefusedRead,
            isDefaultDialer = isDefaultDialer,
        ) == SimRoleReadFailure.DEFAULT_DIALER_REQUIRED
    }

    if (shellPlan.showDialpadSheet && !setup.visible) {
        DialpadSheet(
            initialNumber = dialpadNumber,
            lines = availableLines,
            selectedLineId = settings.selectedLineId,
            forceEmergencyViaSim = settings.forceEmergencyViaSim,
            emergencyNoSimLine = settings.emergencyNoSimLine,
            listTapBehavior = settings.listTapBehavior,
            callButtonMode = settings.dialpadCallButtonMode,
            skin = settings.dialpadSkin,
            emergencyDetector = app.callCoordinator.emergencyDetector,
            contacts = deviceContacts,
            onSelectLine = { app.settingsRepository.setSelectedLine(it, markAsUserChosen = true) },
            dialpadCallFailure = dialpadCallFailure,
            refusedLineId = dialpadRefusedLine,
            onClearCallFailure = { dialpadCallFailure = null },
            onCall = { number, lineId, displayName, withVideo ->
                dialpadCallFailure = null
                placeCallAndCloseDialpad(number, lineId, displayName, withVideo)
            },
            onAskLine = { number, displayName, filterKind, withVideo ->
                pendingLinePick = PendingLinePick(number, displayName, filterKind, withVideo)
            },
            onAllowPhoneAccess = allowPhoneAccess,
            onRequestPhoneApp = requestPhoneAppForSims,
            onDismiss = {
                dialpadCallFailure = null
                applyNav(snapshotNav().closeDialpad())
            }
        )
    }

    // Issue #22: a fresh install with no lines offers to restore from a backup, once.
    val restoreController = org.evensteven.phone.ui.settings.rememberBackupRestoreController(AppSeamBackup)
    var showRestoreOffer by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(
            org.evensteven.phone.ui.settings.RestoreOffer.shouldOffer(
                context,
                // Lines that cannot be opened are not a fresh install: the notice with Retry must be seen first.
                app.sipAccountRepository.getAccounts().isNotEmpty() ||
                    app.sipAccountRepository.storeState.value != org.evensteven.phone.data.LineStoreState.OK,
            )
        )
    }
    // #1507: the restore question waits until the wizard is closed.
    if (showRestoreOffer && !setup.owed) {
        org.evensteven.phone.ui.settings.RestoreOfferDialog(restoreController) {
            org.evensteven.phone.ui.settings.RestoreOffer.markAnswered(context)
            showRestoreOffer = false
        }
    }
    restoreController.Dialogs()

    if (shellPlan.showSettingsSheet) {
        var recordingsList by androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf<List<org.evensteven.phone.data.RecordingFileEntry>>(emptyList())
        }
        val recordingsVersion = androidx.compose.runtime.remember {
            java.util.concurrent.atomic.AtomicInteger(0)
        }
        val recordingsVersionState = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableIntStateOf(recordingsVersion.get())
        }
        androidx.compose.runtime.LaunchedEffect(recordingsVersionState.intValue) {
            recordingsList = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                app.callCoordinator.listSipRecordings()
            }
        }
        LinesAndSettingsSheet(
            recordings = recordingsList,
            onDeleteRecording = { name ->
                Thread {
                    app.callCoordinator.deleteSipRecording(name)
                    val v = recordingsVersion.incrementAndGet()
                    Handler(Looper.getMainLooper()).post {
                        // Monotonic collect: a later-posted older value must not regress the version.
                        if (v > recordingsVersionState.intValue) recordingsVersionState.intValue = v
                    }
                }.start()
            },
            simInventory = simInventory,
            sipAccounts = sipAccounts,
            statuses = sipStatuses,
            sipLogsFlow = app.callCoordinator.sipLogs,
            sipLoggingEnabledFlow = app.callCoordinator.sipLoggingEnabled,
            onSetSipLoggingEnabled = { app.callCoordinator.setSipLoggingEnabled(it) },
            onClearSipLogs = { app.callCoordinator.clearSipLogs() },
            sipEngineSettingsFlow = app.callCoordinator.sipEngineSettings,
            onRequestSipEngine = { app.callCoordinator.requestSipEngine(it) },
            tailscaleStatus = tailscaleStatus,
            embeddedTailscaleStatus = embeddedTsStatus,
            currentTailscaleAuthKey = app.sipAccountRepository.getTailscaleAuthKey(),
            onRefreshTailscale = { app.tailscaleMonitor.refresh(notifyIfChanged = true) },
            onOpenTailscale = { TailscaleMonitor.launchTailscaleApp(context) },
            onToggleEmbeddedTailscale = toggleEmbeddedTailscaleGated,
            onOpenEmbeddedTailscaleLogin = { app.embeddedTailscaleManager.openLoginUrl(context) },
            onAskNewSignInAddress = { app.embeddedTailscaleManager.askNewSignInAddress() },
            onConfigureEmbeddedTailscale = { hostname, authKey, controlUrl ->
                app.settingsRepository.setEmbeddedTailscaleConfig(hostname, controlUrl)
                // A new key is the user's own choice of sign-in: it replaces a restored one (#783).
                // So is saving the same key again once the restored one was refused.
                if (authKey.trim() != app.sipAccountRepository.getTailscaleAuthKey().trim() ||
                    app.embeddedTailscaleManager.status.value.restoredSignInInvalid
                ) {
                    app.settingsRepository.embeddedTsRestoredSignInPending = false
                }
                app.sipAccountRepository.setTailscaleAuthKey(authKey)
                app.embeddedTailscaleManager.restartIfEnabled()
            },
            onLogoutEmbeddedTailscale = {
                app.embeddedTailscaleManager.disableAndLogout()
            },
            settings = settings,
            onSetGroupRepeatCalls = { app.settingsRepository.setGroupRepeatCalls(it) },
            settingsRepository = app.settingsRepository,
            isDefaultDialer = isDefaultDialer,
            onRequestDefaultDialer = requestDefaultDialer,
            roleRefused = defaultDialerRoleRefused,
            roleRefusedResult = defaultDialerReturnedResult,
            dismissRoleRefused = dismissRoleRefusedCard,
            onDismissRoleRefused = { dismissRoleRefusedCard = true },
            screeningRoleAction = screeningRoleAction,
            onRequestScreeningRole = requestScreeningRole,
            smsRoleAction = smsRoleAction,
            smsRoleRefusalFeedback = smsRoleRefusalFeedback,
            onDismissSmsRoleRefusal = dismissSmsRoleRefusal,
            onRequestSmsRole = requestSmsRole,
            onSetScreeningEnabled = { enabled ->
                app.settingsRepository.setScreeningConfig(
                    app.settingsRepository.current.screeningConfig.copy(enabled = enabled)
                )
                // Without the role Android never asks us about cellular calls; this is a no-op when held (#957).
                if (enabled) requestScreeningRole()
            },
            onSetScreeningRejectUnknown = { rejectUnknown ->
                app.settingsRepository.setScreeningConfig(
                    app.settingsRepository.current.screeningConfig.rejectingOnAllLines(CallRule.NOT_CONTACT, rejectUnknown)
                )
            },
            onSetScreeningCountries = { choice ->
                app.settingsRepository.setScreeningConfig(
                    app.settingsRepository.current.screeningConfig.withCountries(choice)
                )
            },
            onSetScreeningAction = { line, rule, action ->
                if (rule.isSpamList) {
                    // Writes a file, so not on the main thread.
                    kotlin.concurrent.thread { app.spamLists.setAction(rule, line, action) }
                } else {
                    val config = app.settingsRepository.current.screeningConfig
                    app.settingsRepository.setScreeningConfig(
                        config.copy(actions = config.actions.with(line, rule, action))
                    )
                }
            },
            onSetScreeningLookup = { on ->
                val config = app.settingsRepository.current.screeningConfig
                app.settingsRepository.setScreeningConfig(config.copy(actions = config.actions.withLookup(on)))
            },
            onSetScreeningRejectWithheld = { rejectWithheld ->
                app.settingsRepository.setScreeningConfig(
                    app.settingsRepository.current.screeningConfig.rejectingOnAllLines(CallRule.HIDDEN, rejectWithheld)
                )
            },
            onSetScreeningRules = { deny, allow ->
                app.settingsRepository.setScreeningConfig(
                    app.settingsRepository.current.screeningConfig.copy(
                        explicitDeny = deny,
                        explicitAllow = allow
                    )
                )
            },
            onSetSmsScreeningEnabled = { enabled ->
                app.settingsRepository.setSmsScreeningConfig(
                    app.settingsRepository.current.smsScreeningConfig.copy(enabled = enabled)
                )
            },
            onSetSmsScreeningRejectUnknown = { rejectUnknown ->
                app.settingsRepository.setSmsScreeningConfig(
                    app.settingsRepository.current.smsScreeningConfig.copy(
                        rejectUnknown = rejectUnknown
                    )
                )
            },
            onSetSmsScreeningRejectWithheld = { rejectWithheld ->
                app.settingsRepository.setSmsScreeningConfig(
                    app.settingsRepository.current.smsScreeningConfig.copy(
                        rejectWithheld = rejectWithheld
                    )
                )
            },
            onSetSmsSavedSendersOnly = { savedSendersOnly ->
                app.settingsRepository.setSmsSavedSendersOnly(savedSendersOnly)
            },
            onAllowSimAccess = {
                requestOrOpenAppInfo(arrayOf(Manifest.permission.READ_PHONE_STATE))
            },
            onRenameSim = { id, newName ->
                app.simRepository.setCustomName(id, newName, app.simRepository.slotIndexForId(id))
                app.callLogRepository.refreshAll()
            },
            onSaveSipAccount = { acc ->
                // Issue #591: a refused write (unreadable store) leaves the
                // stored lines untouched; tell the user instead of silently
                // syncing/starting SIP as if the save had happened.
                val saved = app.sipAccountRepository.saveAccount(acc)
                if (!saved) {
                    Toast.makeText(context, R.string.sip_account_store_unreadable, Toast.LENGTH_LONG).show()
                } else {
                    if (acc.enabled) SipForegroundService.start(context)
                    app.callCoordinator.syncSipAccounts(app.sipAccountRepository.getAccounts())
                    // At once, not at the next pass: the user name may be the corrected number of the line's mailbox.
                    app.providerMessages.invalidatePort(acc.id)
                    app.providerMessages.sourceChanged(acc.id)
                }
                saved
            },
            onDeleteSipAccount = { accId ->
                if (!app.sipAccountRepository.deleteAccount(accId)) {
                    Toast.makeText(context, R.string.sip_account_store_unreadable, Toast.LENGTH_LONG).show()
                } else {
                    app.callCoordinator.syncSipAccounts(app.sipAccountRepository.getAccounts())
                    app.providerMessages.invalidatePort(accId)
                }
            },
            onToggleSipAccount = { acc, enabled ->
                if (!app.sipAccountRepository.saveAccount(acc.copy(enabled = enabled))) {
                    Toast.makeText(context, R.string.sip_account_store_unreadable, Toast.LENGTH_LONG).show()
                } else {
                    if (enabled) SipForegroundService.start(context)
                    app.callCoordinator.syncSipAccounts(app.sipAccountRepository.getAccounts())
                    app.providerMessages.invalidatePort(acc.id)
                }
            },
            onReconnectAllSip = {
                if (app.sipAccountRepository.getAccounts().any { it.enabled }) {
                    SipForegroundService.start(context)
                }
                app.callCoordinator.reconnectAllSip()
            },
            onSetForceEmergencyViaSim = { app.settingsRepository.setForceEmergencyViaSim(it) },
            onSetEmergencyNoSimLine = { app.settingsRepository.setEmergencyNoSimLine(it) },
            onSetEmergencyLineFailLine = { app.settingsRepository.setEmergencyLineFailLine(it) },
            onSetEmergencyAllowUnencrypted = { app.settingsRepository.setEmergencyAllowUnencrypted(it) },
            onSetEmergencyAllowPathSkip = { app.settingsRepository.setEmergencyAllowPathSkip(it) },
            onSetListTapBehavior = { app.settingsRepository.setListTapBehavior(it) },
            onSetDialpadCallButtonMode = { app.settingsRepository.setDialpadCallButtonMode(it) },
            onSetDialpadSkin = { app.settingsRepository.setDialpadSkin(it) },
            onSetOpenDialpadOnStart = { app.settingsRepository.setOpenDialpadOnStart(it) },
            onLoadAudioCodecs = { app.callCoordinator.getSipAudioCodecs() },
            onSaveAudioCodecs = { app.callCoordinator.updateAudioCodecPreferences(it) },
            onSetThemeMode = { app.settingsRepository.setThemeMode(it) },
            onSetDynamicColor = { app.settingsRepository.setDynamicColor(it) },
            onSetCustomRingbackEnabled = { app.settingsRepository.setCustomRingbackEnabled(it) },
            onPickCustomRingback = { uri ->
                CustomRingbackManager.saveRingback(context, app.settingsRepository, uri)
            },
            onResetCustomRingback = { CustomRingbackManager.clearRingback(app.settingsRepository) },
            onSetAutoStartSip = { app.settingsRepository.setAutoStartSipOnBoot(it) },
            onSetGlyphEnabled = { app.settingsRepository.setNothingGlyphEnabled(it) },
            onSetRecordingConsentEnabled = { app.settingsRepository.setRecordingConsentEnabled(it) }, // #60
            onSetCaptionsEnabled = { app.settingsRepository.setCaptionsEnabled(it) },
            onSetSlowPhoneCaptions = { app.settingsRepository.setSlowPhoneCaptions(it) },
            onSetTranscriptTapEnabled = { app.settingsRepository.setTranscriptTapEnabled(it) }, // spike toggle
            featureReadModelFlow = app.featureReadModel,
            onFeatureAction = { feature, action ->
                // Issue #13: manager ops return via its serial executor; the
                // bundled adapters complete synchronously, results publish
                // back through featureReadModel.
                when (action) {
                    FeatureAction.INSTALL -> app.featureManager.install(feature)
                    FeatureAction.CANCEL -> app.featureManager.cancel(feature)
                    FeatureAction.START -> app.featureManager.start(feature)
                    FeatureAction.STOP -> app.featureManager.stop(feature)
                    FeatureAction.ENABLE -> app.featureManager.enable(feature)
                    FeatureAction.DISABLE -> app.featureManager.disable(feature)
                    FeatureAction.UNINSTALL -> app.featureManager.uninstall(feature)
                }
            },
            onDismiss = { showSettingsSheet = false },
            onOpenSetup = {
                showSettingsSheet = false
                setup.openPage()
            },
            foregroundStarter = AppSeamForegroundServiceStarter,
            fsiCompat = AppSeamCanUseFullScreenIntent,
            eventsSink = AppSeamEvenStevenEventSink,
            sipAccountSeam = AppSeamSipAccount,
            providerMessagesSeam = AppSeamProviderMessages,
            settingsSeam = AppSeamSettings,
            ringSettingsSeam = AppSeamRingSettings,
            stoppedCallsProvider = { app.callLogRepository.readStoppedCallsForReport() },
            pushUiSeam = AppSeamPushUi,
            callCoordinatorSeam = AppSeamCallCoordinator,
            spamListsSeam = AppSeamSpamLists,
            backupSeam = AppSeamBackup
        )
    }

    if (tsGapPopupOpen) {
        TsGapPopupDialog(
            onView = { context.openTsGapIssue() },
            // Cancel (also back/outside dismiss) leaves built-in Tailscale off.
            onCancel = { tsGapPopupOpen = false },
            onTurnOn = {
                tsGapPopupOpen = false
                tsGapTurnOnArmed = true
                toggleEmbeddedTailscaleGated(true)
            }
        )
    }

    // Contact Card Sheet (opens on contact tap instead of immediate call)
    if (shellPlan.showContactCard) selectedContactForCard?.let { contact ->
        ContactCardSheet(
            contact = contact,
            lines = availableLines,
            recentHistory = callLogs,
            onCallDefault = { number ->
                selectContact(null)
                handleListTap(TapSource.Contact(number.number, number.name))
            },
            onCallViaLine = { chosenLine, number ->
                selectContact(null)
                placeWithMicFirstNeed(number.number) {
                    app.callCoordinator.placeCall(number.number, chosenLine, number.name)
                }
            },
            onOpenInDialpad = { number ->
                selectContact(null)
                applyNav(snapshotNav().openDialpad(number.number))
            },
            onAddToFavorites = { number ->
                app.callLogRepository.addFavorite(
                    FavoriteContact(name = number.name, number = number.number)
                )
            },
            onDismiss = { selectContact(null) },
            detailsRecord = detailsRecord,
            transcriptCallIds = transcriptCallIds,
            onViewTranscript = { rec ->
                // One sheet at a time: close the contact card, then open the
                // transcript viewer for the exact record.
                selectContact(null)
                transcriptRecord = rec
            },
            eventsSink = AppSeamEvenStevenEventSink
        )
    }

    // #834: transcript viewer for one call (DESIGN-C 3.4); the repository read
    // runs on Dispatchers.IO inside the sheet.
    transcriptRecord?.let { rec ->
        CallTranscriptSheet(
            record = rec,
            onDismiss = { transcriptRecord = null },
            loadTranscript = { callId -> app.callLogRepository.transcriptForCall(callId) },
            nearWriteUp = rec.localDbId?.let(nearWriteUps::get) ?: NearWriteUp.NONE,
        )
    }

    // Recents call card (#846): one press on a row opens everything behind it.
    // #1399: selectedCallForCard holds the record the card was opened with. Resolve
    // it from the live history instead: a label add/edit/remove republishes the
    // history, and the open card must show the new label at once, not the snapshot
    // (the row is right, the open card was not) until the card is reopened.
    selectedCallForCard?.let { selected ->
        val rec = openCallCardRecord(selected, callLogs)
        val region = rec.homeCountryOn(availableLines.sims)
        // SIP calls are stored with their full address, such as sip:5550100@pbx.example.
        val phoneNumber = SipCaller.phoneNumber(rec.remoteNumber)
        val quality by produceState<CallQualitySummary?>(null, rec.localDbId) {
            value = rec.localDbId?.let { withContext(Dispatchers.IO) { app.callLogRepository.qualityForCall(it) } }
        }
        RecentsCallCardSheet(
            record = rec,
            quality = quality,
            contacts = deviceContacts,
            homeCountry = region,
            onCallBack = {
                selectedCallForCard = null
                selectedGroupCalls = emptyList()
                handleListTap(
                    TapSource.Recent(
                        number = rec.remoteNumber,
                        displayName = rec.remoteName.ifBlank { rec.remoteNumber },
                        lastLineId = rec.lineId
                    )
                )
            },
            onStar = {
                app.callLogRepository.addFavorite(
                    FavoriteContact(
                        name = rec.remoteName.ifBlank { rec.remoteNumber },
                        number = rec.remoteNumber,
                        pinnedLineKey = rec.lineId?.storageKey.orEmpty()
                    )
                )
            },
            blocked = phoneNumber?.let { isNumberBlocked(settings.screeningExplicitDeny, it, region) },
            onSetBlocked = { block ->
                val config = app.settingsRepository.current.screeningConfig
                withScreenedNumber(config.explicitDeny, config.explicitAllow, phoneNumber.orEmpty(), block, region)
                    ?.let { (deny, allow) ->
                        app.settingsRepository.setScreeningConfig(
                            config.copy(explicitDeny = deny, explicitAllow = allow)
                        )
                        // The changed button shows the state; the message says what happened,
                        // and that a SIM call still rings while the role is missing.
                        if (block) {
                            val roleMissing = screeningRoleAction == ScreeningRoleAction.REQUEST_SCREENING ||
                                screeningRoleAction == ScreeningRoleAction.OPEN_DEFAULT_APPS_SETTINGS
                            val message = context.getString(R.string.history_blocked) + ": " + phoneNumber +
                                if (roleMissing) "\n" + context.getString(R.string.screening_role_missing) else ""
                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                        }
                    }
            },
            onDelete = {
                if (selectedGroupCalls.size > 1) {
                    app.callLogRepository.deleteCallRecords(selectedGroupCalls)
                } else {
                    app.callLogRepository.deleteCallRecord(rec)
                }
                selectedCallForCard = null
                selectedGroupCalls = emptyList()
            },
            onViewTranscript = if (rec.localDbId?.let { it in transcriptCallIds } == true) {
                {
                    selectedCallForCard = null
                    selectedGroupCalls = emptyList()
                    transcriptRecord = rec
                }
            } else null,
            // #1293: personal label write (blank removes); setLabel republishes,
            // and #1399 re-resolves the open record from the live history, so the
            // open card shows the new label at once.
            onSetLabel = { label -> app.callLogRepository.setLabel(rec.remoteNumber, label) },
            onDismiss = {
                selectedCallForCard = null
                selectedGroupCalls = emptyList()
            },
            groupedCalls = selectedGroupCalls
        )
    }

    // #895: Telecom SELECT_PHONE_ACCOUNT (two SIMs, no default) — reuse the
    // existing LinePickerDialog. Selecting answers the waiting call via the
    // coordinator; dismiss fails closed (disconnects), never dials another line.
    selectPhoneAccountRequest?.let { req ->
        val reqLines = availableLines.copy(
            sims = availableLines.sims.filter { sim ->
                val handleId = app.simRepository.inventory.value.bindings
                    .firstOrNull { it.descriptor.id == sim.id }?.handle?.id
                handleId != null && handleId in req.candidateHandleIds
            },
            sips = emptyList()
        )
        LinePickerDialog(
            onAllowPhoneAccess = allowPhoneAccess,
            onRequestPhoneApp = requestPhoneAppForSims,
            targetDisplay = req.number.ifBlank { stringResource(R.string.history_unknown) },
            lines = reqLines,
            filterKind = LineTransportKind.SIM,
            // Closing this question ends a waiting call: only Back or Cancel may do that.
            dismissOnClickOutside = false,
            onSelectLine = { chosenLine ->
                val handleId = app.simRepository.inventory.value.bindings
                    .firstOrNull { it.descriptor.id == chosenLine }?.handle?.id
                if (handleId != null) {
                    app.callCoordinator.resolveSelectPhoneAccountRequest(handleId)
                } else {
                    app.callCoordinator.dismissSelectPhoneAccountRequest("error, chosen SIM not found")
                }
            },
            onDismiss = { app.callCoordinator.dismissSelectPhoneAccountRequest("person closed the question") }
        )
    }

    if (shellPlan.showLinePicker) pendingLinePick?.let { pick ->
        LinePickerDialog(
            onAllowPhoneAccess = allowPhoneAccess,
            onRequestPhoneApp = requestPhoneAppForSims,
            targetDisplay = pick.displayName.ifBlank { pick.number }
                .ifBlank { stringResource(R.string.history_unknown) },
            lines = availableLines,
            filterKind = pick.filterKind ?: if (SipTarget.looksLikeSipTarget(pick.number)) LineTransportKind.SIP else null,
            withVideo = pick.withVideo,
            onSelectLine = { chosenLine ->
                pendingLinePick = null
                placeCallAndCloseDialpad(
                    pick.number,
                    chosenLine,
                    pick.displayName,
                    pick.withVideo
                )
            },
            onDismiss = {
                pendingLinePick = null
                // A cancelled external request keeps its number in the dialpad.
                if (pick.fromIntent) applyNav(snapshotNav().openDialpad(pick.number))
            }
        )
    }

    activeMessageThreadKey?.let { threadKey ->
        val conv = conversations.firstOrNull { it.threadKey == threadKey }
        if (shellPlan.showMessageThread && conv != null) {
            val isCarrier = conv.transport ==
                org.evensteven.phone.model.VoipMessageTransport.CARRIER_SMS
            val threadMessages = remember(threadKey, messagesVersion, carrierVersion, visibleBlockedCarrierMessages) {
                if (threadKey == org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY) {
                    mergeBlockedMessages(visibleBlockedCarrierMessages, app.voipMessageRepository.getMessagesForThread(threadKey))
                } else if (isCarrier) {
                    org.evensteven.phone.sms.CarrierSmsHistoryHolder.messages(app, threadKey)
                } else {
                    app.voipMessageRepository.getMessagesForThread(threadKey)
                }
            }
            val acc = sipAccounts.firstOrNull { it.id == conv.accountId }
            val composerStore = remember { PrefsComposerSimLossStore(context) }
            MessageThreadSheet(
                conversation = conv,
                messages = threadMessages,
                account = acc,
                accountStatus = sipStatuses[conv.accountId],
                simInventory = simInventory,
                covered = heldRow != null || showReportHeld,
                onSend = { accountId, target, body, displayName, onResult ->
                    if (threadKey == org.evensteven.phone.data.CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY) {
                        onResult(
                            VoipMessageSendResult.Failed(
                                context.getString(R.string.messages_blocked_folder_no_reply),
                            )
                        )
                    } else if (isCarrier) {
                        val subId = accountId.removePrefix("carrier:").toIntOrNull() ?: -1
                        sendCarrierTextFromCompose(app, simLabel(app, simInventory, subId), onResult = { carrierVersion++; onResult(it) }) {
                            val sent = org.evensteven.phone.sms.CarrierSmsHistoryHolder
                                .send(app, subId, target, body)
                            sent ?: VoipMessageSendResult.Failed("sms_unavailable")
                        }
                    } else {
                        onResult(
                            app.callCoordinator.sendSipMessage(accountId, target, body, displayName)
                        )
                    }
                },
                onCallPeer = { accountId, target, displayName ->
                    applyNav(snapshotNav().closeMessageThread())
                    composerStore.clear(threadKey)
                    placeWithMicFirstNeed(target) {
                        app.callCoordinator.placeCall(target, CallLineId.Sip(accountId), displayName)
                    }
                },
                onDeleteMessage = { msgId ->
                    if (!isCarrier) {
                        // A joined bubble id names its piece rows; delete them all.
                        val ids = org.evensteven.phone.ui.messages.resolveDeleteMessageIds(msgId)
                        ids.forEach { app.voipMessageRepository.deleteMessage(it) }
                        app.providerMessages.forget(ids)
                    } else {
                        deleteCarrierTexts(app, onDone = { carrierVersion++ }) {
                            org.evensteven.phone.sms.CarrierSmsHistoryHolder.deleteMessage(app, msgId)
                        }
                    }
                },
                onDeleteThread = {
                    if (!isCarrier) {
                        applyNav(snapshotNav().closeMessageThread())
                        composerStore.clear(threadKey)
                        app.deleteMessageThread(threadKey)
                        SipForegroundService.cancelIncomingMessageNotification(context, threadKey)
                    } else {
                        deleteCarrierTexts(
                            app,
                            onDone = { carrierVersion++ },
                            onDeleted = {
                                applyNav(snapshotNav().closeMessageThread())
                                composerStore.clear(threadKey)
                            },
                        ) {
                            org.evensteven.phone.sms.CarrierSmsHistoryHolder.deleteThread(app, threadKey)
                        }
                    }
                },
                onActiveThreadChanged = { openKey ->
                    app.callCoordinator.activeMessageThreadKey = openKey
                    // On screen (opened, or back from Home or the lock screen, #1155): read.
                    if (openKey != null && isCarrier) {
                        Thread {
                            org.evensteven.phone.sms.CarrierSmsHistoryHolder.markRead(app, openKey)
                            android.os.Handler(android.os.Looper.getMainLooper())
                                .post { carrierVersion++ }
                        }.start()
                        // #1159: the carrier thread is read, so its notice is done
                        // with and must not linger in the shade. postCarrierAlert
                        // filed it under (threadKey, threadKey.hashCode()).
                        val nm = app.getSystemService(android.app.NotificationManager::class.java)
                        nm?.cancel(openKey, openKey.hashCode())
                    } else if (openKey != null) {
                        app.voipMessageRepository.markThreadRead(openKey)
                        SipForegroundService.cancelIncomingMessageNotification(app, openKey)
                    }
                },
                onDismiss = {
                    applyNav(snapshotNav().closeMessageThread())
                    composerStore.clear(threadKey)
                },
                onSentInOtherThread = { otherKey ->
                    composerStore.clear(threadKey)
                    applyNav(snapshotNav().openMessageThread(otherKey))
                },
                eventsSink = AppSeamEvenStevenEventSink
            )
        }
    }

    if (shellPlan.showNewMessageDialog) {
        NewSipMessageDialog(
            sipAccounts = sipAccounts,
            sipStatuses = sipStatuses,
            lastUsedSenderId = settings.lastMessageSenderId,
            onSenderUsed = app.settingsRepository::setLastMessageSender,
            carrierOptions = remember(simInventory) {
                if (org.evensteven.phone.sms.CarrierSmsHistoryHolder.available() &&
                    org.evensteven.phone.sms.SmsRoleSupportHolder.actionFor(app) ==
                    org.evensteven.phone.ui.sms.SmsRoleAction.ALREADY_HELD
                ) {
                    org.evensteven.phone.sms.textSimLines(app, simInventory).map { line ->
                        org.evensteven.phone.ui.messages.AccountOptionUi(
                            id = "carrier:${line.subscriptionId}",
                            label = line.descriptor.effectiveLabel,
                            registrationKind = org.evensteven.phone.ui.messages.RegistrationKind.REGISTERED,
                            isSelected = false,
                        )
                    }
                } else {
                    emptyList()
                }
            },
            pictureLineReady = { accountId ->
                accountId.startsWith("carrier:") || app.providerMessages.isReady(accountId)
            },
            onSend = { accountId, target, body, pictureUri, onResult ->
                if (accountId.startsWith("carrier:")) {
                    val subId = accountId.removePrefix("carrier:").toIntOrNull() ?: -1
                    sendCarrierTextFromCompose(app, simLabel(app, simInventory, subId), onResult = { carrierVersion++; onResult(it) }) {
                        if (pictureUri != null) {
                            // #1150: an oversize animated GIF must not leave silently as a still JPEG.
                            val textBytes = body.takeIf(String::isNotBlank)?.toByteArray()?.size ?: 0
                            val gifBlocked = runCatching {
                                org.evensteven.phone.ui.messages.GifStillNotice.stillOnlyNow(app, pictureUri, textBytes, subId)
                            }.getOrElse { false }
                            val videoBlocked = runCatching {
                                org.evensteven.phone.ui.messages.VideoSendGate.tooLargeNow(app, pictureUri, textBytes, subId)
                            }.getOrElse { false }
                            if (gifBlocked) {
                                VoipMessageSendResult.Failed(app.getString(R.string.messages_mms_gif_still_notice))
                            } else if (videoBlocked) {
                                // #1151: an oversize video cannot leave byte-identical at all.
                                VoipMessageSendResult.Failed(app.getString(R.string.messages_mms_video_too_large))
                            } else {
                                // One group MMS for every recipient, picture and words together (#1106):
                                // one call, with the de-duplicated recipient list as one address.
                                val people = org.evensteven.phone.data.CarrierSmsHistoryMapper
                                    .distinctRecipients(target).joinToString(";")
                                val pictureResult = org.evensteven.phone.sms.CarrierSmsHistoryHolder
                                    .sendPicture(app, subId, people, Uri.parse(pictureUri), body)
                                if (pictureResult is VoipMessageSendResult.Dispatched) {
                                    VoipMessageSendResult.Dispatched(
                                        "carrier-mms",
                                        org.evensteven.phone.data.CarrierSmsHistoryMapper.carrierThreadKey(subId, target, homeCountry(app, subId)),
                                    )
                                } else {
                                    // #1153: the holder's category travels on (a lost
                                    // role names itself) instead of a generic code.
                                    pictureResult
                                }
                            }
                        } else {
                            val sent = org.evensteven.phone.sms.CarrierSmsHistoryHolder
                                .send(app, subId, target, body)
                            sent ?: VoipMessageSendResult.Failed("sms_unavailable")
                        }
                    }
                } else if (pictureUri != null) {
                    // SIP line: the conversation sheet's rule — a picture leaves only through
                    // the line's provider service, read off the main thread (#1106).
                    // NonCancellable, as in the conversation sheet: disposing the dialog
                    // mid-send must neither drop the picture nor lose its outcome (#1106 review).
                    newMessagePictureScope.launch(
                        kotlinx.coroutines.NonCancellable,
                        start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED,
                    ) {
                        val picture = withContext(Dispatchers.IO) {
                            org.evensteven.phone.ui.messages.readPictureForSending(app, Uri.parse(pictureUri))
                        }
                        val result = if (picture == null) {
                            VoipMessageSendResult.Failed(app.getString(R.string.messages_mms_picture_not_sent))
                        } else {
                            app.callCoordinator.sendPictures(accountId, target, body, "", listOf(picture))
                        }
                        // A dialog closed meanwhile cannot show the failure: say it on a toast.
                        if (!onResult(result) && result is VoipMessageSendResult.Failed) {
                            android.widget.Toast.makeText(app, result.reason, android.widget.Toast.LENGTH_LONG).show()
                            AppSeamEvenStevenEventSink.text(kind = "toast", text = result.reason)
                        }
                    }
                } else {
                    onResult(app.callCoordinator.sendSipMessage(accountId, target, body))
                }
            },
            onOpenThread = { accountId, target, threadKey ->
                val key = threadKey.ifBlank {
                    accountId.removePrefix("carrier:").toIntOrNull()
                        ?.takeIf { accountId.startsWith("carrier:") }
                        ?.let { org.evensteven.phone.data.CarrierSmsHistoryMapper.carrierThreadKey(it, target, homeCountry(app, it)) }
                        ?: VoipMessageRepository.threadKeyOf(accountId, target)
                }
                applyNav(snapshotNav().openMessageThread(key))
            },
            onDismiss = {
                showNewMessageDialog = false
                shareStreamUri = null
                shareCaption = null
                shareDeliveryId = null
            },
            simInventory = simInventory,
            initialPictureUri = shareStreamUri,
            initialCaption = shareCaption,
            initialShareId = shareDeliveryId,
        )
    }

    if (shellPlan.showFavoriteEditor) {
        val currentFav = editingFavorite
        FavoriteEditorDialog(
            existing = currentFav,
            availableLines = availableLines,
            onSave = { name, number, pinnedLine ->
                if (currentFav != null) {
                    app.callLogRepository.updateFavorite(
                        currentFav.copy(
                            name = name,
                            number = number,
                            pinnedLineKey = pinnedLine?.storageKey.orEmpty()
                        )
                    )
                } else {
                    app.callLogRepository.addFavorite(
                        FavoriteContact(
                            name = name,
                            number = number,
                            pinnedLineKey = pinnedLine?.storageKey.orEmpty()
                        )
                    )
                }
                showAddFavoriteDialog = false
                editingFavorite = null
            },
            onDismiss = {
                showAddFavoriteDialog = false
                editingFavorite = null
            }
        )
    }

    shownRoleConsent.value?.let { consent ->
        RoleConsentDialog(
            consent,
            onAgree = roleConsentGate::agree,
            onNotNow = roleConsentGate::notNow,
        )
    }
    // A call that comes in while it is open hides it; it is back when the call is over.
    if (heldRoleNoticeOpen && mayExplain && heldRoles.isNotEmpty()) {
        LaunchedEffect(Unit) {
            // Recorded once a frame was drawn: only then was it really shown.
            androidx.compose.runtime.withFrameNanos { }
            HeldRoleNoticeStore.markShown(context)
            heldRoleNoticeShown = true
        }
        HeldRoleInfoDialog(heldRoles) { heldRoleNoticeOpenedIn = null }
    }

    if (legacyHistoryStranded && !legacyNoticeClosed) {
        AlertDialog(
            onDismissRequest = { legacyNoticeClosed = true },
            title = { Text(stringResource(R.string.legacy_history_title)) },
            text = { Text(stringResource(R.string.legacy_history_message)) },
            confirmButton = {
                TextButton(
                    onClick = { legacyNoticeClosed = true },
                    modifier = Modifier.testTag("main_legacy_history_notice_close")
                ) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }

    heldRow?.let { held ->
        androidx.compose.runtime.key(held.id) { HeldTextDialog(
            sender = org.evensteven.phone.ui.messages.rememberContactNames(listOf(held.sender))[held.sender]
                ?: held.sender,
            body = held.body,
            reason = held.reason,
            trace = held.trace,
            onReport = { onReportHeld(held.trace.orEmpty()) },
            onCopyText = {
                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText(held.sender, held.body))
            },
            onDiscard = { heldDismiss(held) },
        ) }
    }
    if (showReportHeld) {
        ReportProblemDialog(
            startWithReview = false,
            heldTextDetails = reportHeldTrace,
            onDismiss = { onCloseReportHeld() },
        )
    }

    if (shellPlan.showCallFailure) callFailure?.let { chain ->
        // #833 slice b: svc-e lands the verbatim capture chain in lastCallFailure;
        // interim verdict composition to the agreed Steve+Shri layout until the
        // engine slice lands its verdict (PENDING-SHRI-RULING wording/format marks).
        val context = LocalContext.current
        val composed = chainToFailureVerdict(
                chain, callFailureWords(LocalContext.current), callFailureAppEndedRingingLine(LocalContext.current)
            )
            .withRefusedVideo(context, chain, app.callCoordinator.placedWithVideo(chain))
        val baseDetails = assembleMoreInfoDetails(
                facts = callFailureDetails(context, app.callCoordinator.failedCallFactsOf(chain), chain.endedAtMs),
                verdict = composed,
                appEndedRingingLine = callFailureAppEndedRingingLine(context),
            )
        // #815 SIP 486: "The line is busy" main + "SIP 486" small line; More info
        // carries the received phrase once, when it is a plain observed reason
        // phrase, then the facts.
        val observedPhrase = chain.sipStatus?.takeIf { it == 486 }?.let {
            val label = chain.telecomLabel?.takeIf { it.isNotBlank() }
            val desc = chain.telecomDescription?.takeIf { it.isNotBlank() }
            val codeLine = chain.sipStatus?.let { status -> "SIP $status" }
            desc?.takeIf { d -> (label == null || d != label) && d != codeLine }
        }
        val safePhraseLines = observedPhrase?.let { listOf(context.getString(R.string.call_failure_network_said, it)) }
        val fullDetails = (safePhraseLines ?: emptyList()) + baseDetails
        val verdict = composed.copy(details = fullDetails)
        // #851 interim emit via the existing category-only log seam (codes only,
        // never raw text/numbers per capture privacy rule); #851 in-app event log
        // hookup pending owner Shri-SMU - do not build #851 here.
        android.util.Log.i("EvenStevenCallFailure", "dialog codes-only echo=${verdict.rawChainEcho}")
        CallFailureDialog(
            verdict = verdict,
            onDismiss = { app.callCoordinator.consumeLastCallFailure() },
            // #833: same number, same line, only on tap. A line that is gone gives
            // a notice from placeCall, never a switch to another line.
            onCallAgain = app.callCoordinator.callAgainTarget(chain)?.let { target ->
                {
                    app.callCoordinator.consumeLastCallFailure()
                    placeCallAndCloseDialpad(
                        target.number,
                        target.lineId,
                        target.displayName,
                        target.withVideo
                    )
                }
            }
        )
    }

    SetupHost(
        controller = setup,
        hasSipAccount = sipAccounts.isNotEmpty(),
        roleRefused = defaultDialerRoleRefused && !dismissRoleRefusedCard,
        roleRefusedResult = defaultDialerReturnedResult,
        onDismissRoleRefused = { dismissRoleRefusedCard = true },
        onRequestDefaultDialer = requestDefaultDialer,
        onSetupCallsAnswer = roleConsentGate::answerSetupCalls,
        onPermissionResult = {
            refreshContactsPermission()
            hasPhonePermission = hasPermission(context, Manifest.permission.READ_PHONE_STATE)
            app.simRepository.refreshSims()
            app.callLogRepository.refreshAll()
        },
    )
}

/** Issue #828: offers a report after a crash or freeze, never during a call. */
@Composable
private fun CrashPromptHost() {
    val pending by CrashPromptState.pending.collectAsState()
    val callState by EvenStevenApp.instance.callCoordinator.callState.collectAsState()
    var showReportProblem by rememberSaveable { mutableStateOf(false) }

    if (pending && callState.primaryCall == null) {
        AlertDialog(
            onDismissRequest = { CrashPromptState.discard() },
            title = { Text(stringResource(R.string.exit_prompt_title)) },
            text = { Text(stringResource(R.string.exit_prompt_body)) },
            confirmButton = {
                Button(
                    onClick = {
                        CrashPromptState.consumed()
                        showReportProblem = true
                    },
                    modifier = Modifier.testTag("crash_prompt_review"),
                ) {
                    Text(stringResource(R.string.report_review))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { CrashPromptState.discard() },
                    modifier = Modifier.testTag("crash_prompt_not_now"),
                ) {
                    Text(stringResource(R.string.exit_prompt_not_now))
                }
            },
        )
    }
    // A call hides the report; what was typed is back after the call.
    val typed = rememberSaveableStateHolder()
    if (showReportProblem && callState.primaryCall == null) {
        typed.SaveableStateProvider("report") {
            ReportProblemDialog(
                startWithReview = true,
                stoppedCallsProvider = { EvenStevenApp.instance.callLogRepository.readStoppedCallsForReport() },
                onDismiss = {
                    showReportProblem = false
                    typed.removeState("report")
                },
            )
        }
    }
}

private fun simLabel(app: Context, simInventory: SimInventory, subscriptionId: Int): String? =
    org.evensteven.phone.sms.textSimLines(app, simInventory)
        .firstOrNull { it.subscriptionId == subscriptionId }?.descriptor?.effectiveLabel

/** [org.evensteven.phone.sms.sendCarrierText] on a worker thread; [app] outlives the screen, so a toast still works. */
private fun sendCarrierTextFromCompose(
    app: Context,
    lineLabel: String?,
    onResult: (VoipMessageSendResult) -> Boolean,
    send: () -> VoipMessageSendResult,
) = org.evensteven.phone.sms.sendCarrierText(
    background = { work -> Thread(work, "carrier-text-send").start() },
    main = { work -> android.os.Handler(android.os.Looper.getMainLooper()).post(work) },
    failureText = {
        // A SIM lost at send time gets the same plain words as one lost before it (#41).
        simLossFailure(it, lineLabel)?.plain(app) ?: org.evensteven.phone.sms.carrierFailureText(
            it, app.getString(R.string.msg_status_failed), app.getString(R.string.msg_status_not_confirmed),
        )
    },
    notify = { text ->
        android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show()
        AppSeamEvenStevenEventSink.text(kind = "toast", text = text)
    },
    onResult = onResult,
    send = send,
)

private fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

/** The translated texts for [CallFailureDisplay.lines]. */
internal fun callFailureWords(context: Context) = CallFailureDisplay.Words(
    notConnected = context.getString(R.string.call_not_connected),
    declined = context.getString(R.string.call_declined),
    numberNotFound = context.getString(R.string.call_number_not_found),
    busy = context.getString(R.string.call_line_is_busy),
)

/** #833 90s no-answer: the approved More info line, formatted with the real time limit (Shri 27 Dec: "EvenSteven ended the call after 90 seconds of ringing." only when the app itself ended the unanswered internet call). */
internal fun callFailureAppEndedRingingLine(context: Context): String =
    context.getString(R.string.call_failure_app_ended_ringing, (RINGBACK_TIMER_MILLIS_INT / 1000).toInt())

/**
 * A video call the other side refused with 488, RFC 3261 §21.4.26: "some aspects of
 * the session description ... were not acceptable". The message then says that the
 * video call wasn't connected and what the server said (Shri, 24 December 2026).
 * [short] is for the toast and banner, which cut a long main line: the server's
 * words go before the code there.
 */
internal fun FailureVerdict.withRefusedVideo(
    context: Context, chain: CauseChain, placedWithVideo: Boolean, short: Boolean = false
): FailureVerdict = withRefusedVideo(
    chain, placedWithVideo, short,
    notConnected = context.getString(R.string.video_call_not_connected),
    serverSaidText = { context.getString(R.string.video_call_not_connected_server_said, it) },
)

internal fun FailureVerdict.withRefusedVideo(
    chain: CauseChain, placedWithVideo: Boolean, short: Boolean,
    notConnected: String, serverSaidText: (String) -> String,
): FailureVerdict {
    if (!placedWithVideo || chain.sipStatus != 488) return this
    val said = serverSaid ?: return copy(plainMessage = notConnected)
    return if (short) copy(plainMessage = notConnected, exactCode = "$said · $exactCode")
    else copy(plainMessage = serverSaidText(said))
}

/** The app's own facts as lines for "More info": line, server, time and connection, each only when known. */
internal fun callFailureDetails(context: Context, facts: FailedCallFacts, endedAtMs: Long): List<String> = listOf(
    R.string.recents_call_card_line to facts.line,
    R.string.call_failure_server to facts.server,
    R.string.recents_call_card_time to endedAtMs.takeIf { it > 0L }?.let {
        android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(it))
    },
    R.string.call_failure_connection to facts.connection,
).mapNotNull { (label, value) ->
    value?.let { context.getString(R.string.label_value_format, context.getString(label), it) }
}

/**
 * #833 repair (job 400 L1, board 179b7e9f): the failure dialog's "More info"
 * assembles the app's own facts ([facts]: line, server, time and connection,
 * each only when known) plus the approved app-ended line exactly once, only
 * when the app itself ended the unanswered internet call at its ringing limit.
 * [verdict.details] carries that approved line on exactly that watchdog case
 * (chainToFailureVerdict), so network-ends-first - the code received, no
 * app-ended line (Shri 8133079551) - a user tap End and own declines keep it
 * out. The facts stay first, the approved line last (catalogue
 * call_failure_more_info states column).
 */
internal fun assembleMoreInfoDetails(
    facts: List<String>,
    verdict: FailureVerdict,
    appEndedRingingLine: String,
): List<String> = facts + verdict.details.filter { it == appEndedRingingLine }

/**
 * #833 verdict composition, two lines (Shri and Steve, 21 and 23 December).
 * Maps the verbatim capture chain to the dialog layout:
 *   main line = the network's reason EXACTLY as received - SIP reason
 *   phrase exactly as received (RFC 3261 §7.2 status-line text), Android
 *   DisconnectCause label/description OS-localized as supplied (the
 *   DisconnectCause reason string is not-for-display/logging per Android
 *   and is never used here). A missing, vague or declined reason gets the
 *   app's own translated [words] instead, see CallFailureDisplay.lines.
 *   small line under it = the code: "SIP <code>" plus " · Q.850 <cause>"
 *   only when a Q.850-protocol Reason header carried that cause
 *   (RFC 3326 §2; RFC 3398 §7.2.4.1 mapping context - echoed, never
 *   derived from the SIP code); SIM: the network's own "SIP <code>" when it sent
 *   one (CallFailureDisplay.networkSipStatus), else the telecom constant "code N".
 * The SIP code-line label (telecomLabel "SIP <code>" [+ · Q.850 suffix])
 * is never treated as a phrase: label == description is the code-only
 * shape and falls through to the no-reason main line above.
 */
internal fun chainToFailureVerdict(
    chain: CauseChain,
    words: CallFailureDisplay.Words,
    /** #833 90s no-answer: the approved More info line, formatted; shown only when the app itself ended the unanswered internet call ([CauseChain.appEndedRingingLimit]). */
    appEndedRingingLine: String? = null
): FailureVerdict {
    val localIoError = chain.telecomDescription?.contains("io error", ignoreCase = true) == true ||
        chain.telecomDescription?.contains("i/o error", ignoreCase = true) == true ||
        chain.telecomReason?.contains("io error", ignoreCase = true) == true ||
        chain.telecomReason?.contains("i/o error", ignoreCase = true) == true
    val rangRinging = chain.lastProvisionalCodes?.contains(180) == true ||
        chain.lastProvisionalCodes?.contains(183) == true ||
        chain.farSideRang == true
    val returnedNoAnswerCode = rangRinging && chain.neverConnected &&
        (chain.sipStatus == 480 || chain.sipStatus == 408)
    val androidEndedNoAnswer = rangRinging && chain.neverConnected &&
        chain.waitDurationMs >= 120_000L && chain.sipStatus == null
    // #833 90s no-answer (Shri 27 Dec): the app itself ended the unanswered
    // internet call at its ringing limit. Only this end carries the flag; a
    // network end first, a user tap End or an own decline keep it false.
    val appEndedNoAnswer = rangRinging && chain.neverConnected && chain.appEndedRingingLimit == true
    val farSideRangNoAnswer = returnedNoAnswerCode || androidEndedNoAnswer || appEndedNoAnswer
    // Q.850 cause only for a Q.850-protocol Reason (or the legacy shape
    // where the protocol was not recorded); a SIP-protocol cause is a SIP
    // status code and is never relabelled Q.850.
    val q850Cause = chain.sipReasonCause?.takeIf {
        chain.sipReasonProtocol == null || chain.sipReasonProtocol.equals("Q.850", ignoreCase = true)
    }
    val sipCodeLine = chain.sipStatus?.let { status ->
        buildString {
            append("SIP $status")
            q850Cause?.let { append(" · Q.850 $it") }
        }
    }
    val reportedCodeLine = sipCodeLine
        ?: CallFailureDisplay.networkSipStatus(chain.imsCode, chain.imsExtra)?.let { "SIP $it" }
        ?: "code ${chain.telecomCode}"
    val networkText = chain.imsExtraText?.takeIf { it.isNotBlank() }
    // The reason string is deliberately excluded (Android: not for display).
    val androidText = chain.telecomLabel?.takeIf { it.isNotBlank() }
        ?: chain.telecomDescription?.takeIf { it.isNotBlank() }
    val phrase = if (chain.sipStatus != null) {
        // SIP end: reason phrase exactly as received (description), unless
        // description is just the code-line label repeated (code-only end).
        val label = chain.telecomLabel?.takeIf { it.isNotBlank() }
        chain.telecomDescription?.takeIf { it.isNotBlank() }
            ?.takeIf { desc -> (label == null || desc != label) && desc != sipCodeLine }
    } else {
        // SIM call: the network's own words first (ImsReasonInfo), then
        // Android's (Shri, 24 December 2026).
        networkText ?: androidText
    }
    val (ordinaryMain, ordinaryCodeLine) = CallFailureDisplay.lines(
        reported = phrase,
        code = reportedCodeLine,
        sipStatus = chain.sipStatus,
        imsCode = chain.imsCode,
        imsExtra = chain.imsExtra,
        // Android's precise cause uses the Q.850 number for an unallocated number.
        q850Causes = listOfNotNull(q850Cause, chain.preciseCause?.takeIf { !chain.preciseCauseDefaulted }),
        words = words,
    )
    val main = when {
        localIoError -> "Call not connected. This phone lost its network connection."
        farSideRangNoAnswer -> "No answer"
        else -> ordinaryMain
    }
    val codeLine = when {
        localIoError -> chain.sipStatus?.let { "SIP $it" }
        farSideRangNoAnswer -> chain.sipStatus?.takeIf { it == 480 || it == 408 }?.let { "SIP $it" }
        else -> ordinaryCodeLine
    }
    val retryAdvice = when (chain.retryAdvice) {
        "retry-now" -> RetryAdvice.retryNow
        "retry-later" -> RetryAdvice.retryLater
        "do-not-retry" -> RetryAdvice.doNotRetry
        else -> RetryAdvice.unknown
    }
    val blame = when (chain.blame) {
        "network" -> FailureBlame.network
        "far-end" -> FailureBlame.farEnd
        "phone" -> FailureBlame.phone
        "app" -> FailureBlame.app
        else -> FailureBlame.none
    }
    val rawEcho = buildString {
        append("telecom=${chain.telecomCode}")
        chain.telephonyCause?.let { append(" telephony=$it") }
        chain.preciseCause?.let { append(" precise=$it") }
        chain.imsCode?.let { append(" ims=$it") }
        chain.sipStatus?.let { append(" sip=$it") }
        q850Cause?.let { append(" q850=$it") }
    }
    // #833 90s no-answer: the approved More info line rides only the app-ended
    // unanswered internet call (Shri 27 Dec); network-ends-first, user tap End
    // and own declines keep it out.
    val appEndedLine = if (chain.appEndedRingingLimit == true && chain.neverConnected) appEndedRingingLine else null
    return FailureVerdict(
        plainMessage = main,
        exactCode = codeLine ?: if (farSideRangNoAnswer || localIoError) "" else reportedCodeLine,
        retryAdvice = retryAdvice,
        blame = blame,
        rawChainEcho = rawEcho,
        networkSaid = networkText.takeIf { chain.sipStatus == null },
        serverSaid = if (chain.sipStatus == 486) null else phrase.takeIf { chain.sipStatus != null && !localIoError },
        androidSaid = androidText.takeIf { chain.sipStatus == null && !localIoError },
        details = if (localIoError) {
            listOfNotNull("Reported by the app: I/O error", appEndedLine)
        } else {
            listOfNotNull(appEndedLine)
        },
    )
}

/** #983: largest font scale at which four tab labels fit a 360 dp screen. */
internal fun navLabelFontScale(fontScale: Float): Float = fontScale.coerceAtMost(1.15f)

/**
 * Runs a SIM text deletion off the main thread; anything left behind is said,
 * never shown as done. [onDeleted] is the close/remove path and runs only
 * once the deletion itself succeeded, so a failure leaves the thread on
 * screen instead of closing it as if deleted (#1014).
 */
private fun deleteCarrierTexts(
    context: android.content.Context,
    onDone: () -> Unit,
    onDeleted: () -> Unit = {},
    delete: () -> Boolean,
) {
    val app = context.applicationContext
    Thread {
        val done = runCatching(delete).getOrDefault(false)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            onDone()
            if (done) {
                onDeleted()
            } else {
                android.widget.Toast.makeText(app, R.string.messages_delete_failed, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }.start()
}

/** #1503: verbatim Android role-request result label, shown in More info. Pure, testable. */
internal fun roleResultLabel(code: Int): String = when (code) {
    android.app.Activity.RESULT_OK -> "RESULT_OK ($code)"
    android.app.Activity.RESULT_CANCELED -> "RESULT_CANCELED ($code)"
    else -> "resultCode $code"
}
