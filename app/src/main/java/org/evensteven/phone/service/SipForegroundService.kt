package org.evensteven.phone.service

import java.net.InetAddress

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Uri
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.UserManager
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.evensteven.phone.messaging.TextNoticeNames
import org.evensteven.phone.messaging.TextPeer
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.PeerIdentity
import org.evensteven.phone.telecom.CallPeers
import org.evensteven.phone.telecom.callerDetails
import org.evensteven.phone.telecom.callerIdLine
import org.evensteven.phone.ui.ring.NoticeAlert
import org.evensteven.phone.ui.ring.NoticeChannelPolicy
import org.evensteven.phone.sip.SipDiagMarker
import org.evensteven.phone.R
import org.evensteven.phone.labcontrol.LabControl
import org.evensteven.phone.model.CallPhase
import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.UnifiedCallInfo
import org.evensteven.phone.model.incomingSpamText
import org.evensteven.phone.model.screeningNotice
import org.evensteven.phone.model.withScreeningNotice
import org.evensteven.phone.ui.MainActivity
import org.evensteven.phone.ui.incall.InCallActivity

/**
 * #1187: user-visible content of the line-status notification (id 1001) that
 * decides whether reposting it changes anything on screen. Extracted from the
 * built Notification by the thin adapter [SipForegroundService.statusNotificationFingerprint];
 * equality means the shade already shows exactly this, so notify() would only
 * repost the same content.
 */
internal data class StatusNotificationFingerprint(
    val channelId: String?,
    val title: String?,
    val text: String?,
    val subText: String?,
    val infoText: String?,
    val smallIconResId: Int,
    val ongoing: Boolean,
    val category: String?,
    val priority: Int,
    val defaults: Int
)

/**
 * #1187: true when [next] shows exactly what [previous] already posted, so
 * [SipForegroundService.updateStatusNotification] must skip notify(). A null
 * [previous] — nothing posted by this path yet, e.g. first call after a
 * service restart — always posts.
 */
internal fun statusNotificationUnchanged(
    previous: StatusNotificationFingerprint?,
    next: StatusNotificationFingerprint
): Boolean = previous != null && previous == next

class SipForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var initialNetworkSeen = false
    private var networkChangeNotice: NetworkChangeNotice? = null
    private var pendingNetworkRefresh: Runnable? = null

    // Greppable device-proof surface (issue #2): the last mask this service
    // successfully asserted via startForeground, and the last intended-mask
    // failure (state/mask/cause-category only, never exception payloads).
    // Mirrored in logcat `fgs_type` / `fgs_start_failed` lines and in dumpsys.
    @Volatile
    var activeFgsType: Int = 0

    @Volatile
    var lastFgsFailure: String? = null

    // Issue #2 coldboot: boot-originated startForeground can be denied
    // transiently (type prerequisites not yet satisfiable pre-unlock).
    // Retry inside the system's FGS-start window instead of stopping
    // self on first failure (which left SIP dead until manual launch).
    private var fgsRetryRunnable: Runnable? = null
    private var fgsRetryAttempt = 0

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createNotificationChannels()
        val statusNotif = buildStatusNotification(this)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            FgsTypePolicy.stateMask(FgsTypePolicy.State.REGISTRATION_IDLE, isVideoCall = false, hasCameraPermission = false, hasMicrophonePermission = false) ?: 0
        } else 0
        if (tryStartRegistrationForeground(statusNotif, fgsType)) {
            continueAfterForeground()
        } else {
            fgsRetryAttempt = 0
            scheduleFgsRetry(statusNotif, fgsType)
        }
    }

    private fun tryStartRegistrationForeground(statusNotif: Notification, fgsType: Int): Boolean {
        val attempt = runCatching {
            ServiceCompat.startForeground(this, STATUS_NOTIFICATION_ID, statusNotif, fgsType)
        }
        val started = attempt.isSuccess
        if (started) {
            recordFgsType(this, FgsTypePolicy.State.REGISTRATION_IDLE, fgsType)
            IncomingUnavailableNotice.clear(this)
            // #1187: startForeground just posted id 1001 with exactly this
            // content; remember it so an equal-content updateStatusNotification
            // can safely skip instead of reposting the same notification.
            lastPostedStatusFingerprint = statusNotificationFingerprint(statusNotif)
        } else {
            recordFgsFailure(this, FgsTypePolicy.State.REGISTRATION_IDLE, fgsType, attempt.exceptionOrNull())
        }
        return started
    }

    private fun scheduleFgsRetry(statusNotif: Notification, fgsType: Int) {
        val delaysMs = longArrayOf(1_000L, 2_000L)
        if (fgsRetryAttempt >= delaysMs.size) {
            // Avoid Android 14+ ForegroundServiceDidNotStartInTimeException crash
            Log.e(TAG, "onCreate: startForeground failed after retries, stopping self")
            // Publish before stopSelf(): onDestroy (and its push stop()) is
            // asynchronous and not guaranteed if the process dies first.
            runCatching {
                EvenStevenApp.instance.pushLifecycle.onSipForegroundStartFailed()
            }
            IncomingUnavailableNotice.show(this, IncomingUnavailableNotice.Reason.START_BLOCKED)
            stopSelf()
            return
        }
        val delay = delaysMs[fgsRetryAttempt]
        fgsRetryAttempt++
        Log.w(TAG, "onCreate: startForeground denied, retry $fgsRetryAttempt in ${delay}ms")
        val retry = Runnable {
            fgsRetryRunnable = null
            if (activeInstance !== this) return@Runnable
            if (tryStartRegistrationForeground(statusNotif, fgsType)) {
                continueAfterForeground()
            } else {
                scheduleFgsRetry(statusNotif, fgsType)
            }
        }
        fgsRetryRunnable = retry
        mainHandler.postDelayed(retry, delay)
    }

    private fun continueAfterForeground() {
        acquireWifiLock()
        registerNetworkRecoveryCallback()

        val app = EvenStevenApp.instance
        app.embeddedTailscaleManager.startIfEnabled()
        app.pushLifecycle.startOrUpdate()
        // Lab/debug remote-control transport lives with this service in
        // debug builds; the release LabControl variant is a no-op.
        LabControl.startServer(this)
        scope.launch {
            app.sipAccountRepository.accounts.collectLatest { accounts ->
                // Pre-unlock CE reads can spuriously emit empty: never sync
                // (which would deregister) or stopSelf on locked evidence.
                val unlockedNow =
                    (getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked != false
                if (!unlockedNow) return@collectLatest
                app.callCoordinator.syncSipAccounts(accounts)
                val cfg = app.settingsRepository.current
                val tsEnabled = cfg.embeddedTailscaleEnabled
                val directPushEnabled = app.pushLifecycle.keepsServiceAlive()
                // An enabled lab session also keeps the service (and its
                // loopback transport) alive; always false in release.
                val remoteEnabled = LabControl.isEnabled(applicationContext.filesDir)
                // Pre-unlock the CE stores are unreadable and the accounts
                // flow can spuriously emit empty: never stopSelf on that
                // evidence (issue #2 coldboot) — wait for unlock, when the
                // flow re-emits authoritative state.
                val userUnlocked =
                    (getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked != false
                if (userUnlocked && !tsEnabled && !directPushEnabled && !remoteEnabled && accounts.none { it.enabled } &&
                    app.callCoordinator.callState.value.primaryCall?.transportType != CallTransportType.SIP
                ) {
                    stopSelf()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Lab rebind: a session stop closes the listener while the
        // provisioning marker stays; re-start here so the next API leg
        // re-binds. No-op in switch-off builds (marker never read there).
        LabControl.startIfMarked(this)
        return START_STICKY
    }

    // Android 15+: a time-limited service type ran out. The system crashes the
    // app unless the service stops at once, so tell the user and stop.
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "fgs_timeout type=$fgsType")
        IncomingUnavailableNotice.show(this, IncomingUnavailableNotice.Reason.TIME_LIMIT)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep SIP registrations alive when the user swipes the app from Recents (e.g. Motorola / Android 12-15)
        val app = EvenStevenApp.instance
        val cfg = app.settingsRepository.current
        val shouldStayAlive = app.sipAccountRepository.getAccounts().any { it.enabled } ||
            cfg.embeddedTailscaleEnabled ||
            LabControl.isEnabled(applicationContext.filesDir) ||
            app.pushLifecycle.keepsServiceAlive()
        if (shouldStayAlive) {
            start(applicationContext)
            updateStatusNotification(applicationContext)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        fgsRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        fgsRetryRunnable = null
        if (activeInstance === this) {
            activeInstance = null
            // #1187: the service (and its foreground notification) is gone;
            // the next instance starts from startForeground again, so the
            // cache must not suppress its first post (null previous posts).
            lastPostedStatusFingerprint = null
        }
        // Lab server stops BEFORE the embedded tailnet (below), so no
        // tsnet-proxied connection can reach a live listener after the
        // node goes down. No-op in switch-off builds.
        LabControl.stopServer()
        unregisterNetworkRecoveryCallback()
        releaseWifiLock()
        EvenStevenApp.instance.pushLifecycle.stop()
        EvenStevenApp.instance.embeddedTailscaleManager.stop()
        EvenStevenApp.instance.callCoordinator.stopAllSip()
        scope.cancel()
        super.onDestroy()
    }

    private fun acquireWifiLock() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "EvenSteven:SipWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    /**
     * #1241/#1488-follow-up: true when no non-VPN network with INTERNET is left —
     * the phone knows its own network is gone. A VPN network (NET_CAPABILITY_NOT_VPN
     * cleared, e.g. a separate VPN app) never counts as the phone's own network:
     * with only the VPN left the loss wait must still start, and a VPN coming back
     * must not cancel it. The app's own built-in tsnet tunnel uses no VpnService
     * slot, so it never appears as a VPN network and own-tunnel lines are unaffected.
     */
    private fun ownNetworkGone(): Boolean = runCatching {
        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.allNetworks.none { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@none false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }.getOrDefault(false)

    private fun registerNetworkRecoveryCallback() {
        runCatching {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val notice = NetworkChangeNotice(applicationContext, mainHandler).also { it.start() }
            networkChangeNotice = notice
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    notice.onNetworkEvent()
                }

                override fun onAvailable(network: Network) {
                    notice.onNetworkEvent()
                    if (!initialNetworkSeen) {
                        initialNetworkSeen = true
                        return
                    }
                    scheduleNetworkRefresh(delayMs = 1200L)
                    // #1241: non-VPN network with INTERNET is back: cancel the pending
                    // own-network-loss end (stale timer); only a new loss re-arms. A VPN
                    // network coming back alone never cancels it.
                    if (!ownNetworkGone()) EvenStevenApp.instance.callCoordinator.onOwnNetworkBack()
                }

                override fun onLost(network: Network) {
                    notice.onNetworkEvent()
                    if (!initialNetworkSeen) return
                    // #755: Wi-Fi/lower transport loss must trigger refresh even when a
                    // separate VPN app keeps its VPN network up (it can still report
                    // INTERNET while the SIP server is unreachable). Without this the
                    // line stays "Online" until registration expiry/timeout (~71-77s).
                    // Refresh at once; the runnable is debounced via pendingNetworkRefresh.
                    scheduleNetworkRefresh(delayMs = 0L)
                    // #1241: the phone knows its own network is gone when no
                    // non-VPN network with INTERNET is left (#1488-follow-up: a
                    // separate VPN app's network, INTERNET with NOT_VPN cleared,
                    // never counts). Arms the single ~30 s grace timer from
                    // the loss; duplicate losses while armed neither restart nor
                    // extend it.
                    if (ownNetworkGone()) EvenStevenApp.instance.callCoordinator.onOwnNetworkLost()
                }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    // #1241: with Linphone's own watcher off, the app passes DNS
                    // servers on every link change (empty list keeps the previous
                    // set; the SDK watcher no longer does this for us).
                    // ConnectivityManager delivers this callback on its binder
                    // thread; the push reaches the Linphone core
                    // (setDnsServersApp), which is main-thread-only — marshal to
                    // main exactly like onAvailable above.
                    // E4: the callback arg can be stale/foreign-network by the time
                    // main runs; resolve the CURRENT active default network's link
                    // properties inside the posted runnable and push those DNS, so a
                    // late lost-network callback cannot clobber the active network's
                    // servers. Empty-list guard kept (before the push).
                    runCatching {
                        val push = Runnable {
                            runCatching {
                                val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                                val active = cm.activeNetwork ?: return@runCatching
                                val props = cm.getLinkProperties(active) ?: return@runCatching
                                val dns = dnsServerStrings(props.dnsServers)
                                if (dns.isEmpty()) return@runCatching
                                EvenStevenApp.instance.callCoordinator.onDnsServersChanged(dns)
                            }
                        }
                        mainHandler.post(push)
                    }
                }
            }
            // Run callbacks on mainHandler so debounce state (pendingNetworkRefresh /
            // pendingNetworkRefreshAtUptimeMs) is single-threaded with the posted Runnable.
            cm.registerNetworkCallback(req, cb, mainHandler)
            networkCallback = cb
        }
    }

    @Volatile
    private var pendingNetworkRefreshAtUptimeMs: Long = Long.MAX_VALUE

    private fun scheduleNetworkRefresh(delayMs: Long) {
        // Issue #755 REDIRECT: network transition is a 7.6 clock dimension.
        EvenStevenApp.instance.sipDiagnostics.mark(SipDiagMarker.NETWORK_TRANSITION)
        val nowUptimeMs = android.os.SystemClock.uptimeMillis()
        val targetUptimeMs = NetworkRefreshScheduler.targetUptimeMs(nowUptimeMs, delayMs)
        // Don't postpone an already-scheduled earlier/immediate refresh (e.g. onLost
        // scheduled 0ms, then onAvailable tries to schedule 1200ms).
        // Map Long.MAX_VALUE sentinel to null so shouldReplace treats "no pending" correctly.
        val pendingTarget = if (pendingNetworkRefresh == null || pendingNetworkRefreshAtUptimeMs == Long.MAX_VALUE) null else pendingNetworkRefreshAtUptimeMs
        if (!NetworkRefreshScheduler.shouldReplace(pendingTarget, targetUptimeMs)) {
            return
        }
        pendingNetworkRefresh?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            pendingNetworkRefresh = null
            pendingNetworkRefreshAtUptimeMs = Long.MAX_VALUE
            runCatching {
                val app = EvenStevenApp.instance
                app.callCoordinator.onNetworkAvailable()
                app.pushLifecycle.onNetworkAvailable()
            }
        }
        pendingNetworkRefresh = task
        pendingNetworkRefreshAtUptimeMs = targetUptimeMs
        mainHandler.postAtTime(task, targetUptimeMs)
    }

    private fun unregisterNetworkRecoveryCallback() {
        pendingNetworkRefresh?.let { mainHandler.removeCallbacks(it) }
        pendingNetworkRefresh = null
        pendingNetworkRefreshAtUptimeMs = Long.MAX_VALUE
        networkCallback?.let { cb ->
            runCatching {
                val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(cb)
            }
        }
        networkCallback = null
        networkChangeNotice?.stop()
        networkChangeNotice = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SIP_STATUS,
                getString(R.string.channel_sip_status),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setShowBadge(false)
            }
        )
        // #843/#844: the app owns incoming-call ringing now (IncomingRingController
        // resolves the per-account tone). This channel must never ring or vibrate:
        // channel sound is immutable after creation, hence the _v2 id below.
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_INCOMING_CALL,
                getString(R.string.channel_incoming_calls),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(false)
            }
        )
        // #843: delete the old ringing channel (sound was baked into it; it can
        // never be silenced in place). Users' old channel settings are dropped.
        nm.deleteNotificationChannel(LEGACY_CHANNEL_INCOMING_CALL)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ONGOING_CALL,
                getString(R.string.channel_ongoing_calls),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ESSENTIAL_MISSED,
                getString(R.string.channel_essential_missed),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        // #878: missed notices for lines whose ring setting is not the
        // default. Channel sound/vibration are immutable after creation, so
        // each alert mode is its own channel; the legacy channel above stays
        // exactly as it was for default/personal lines.
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ESSENTIAL_MISSED_SILENT,
                getString(R.string.channel_essential_missed_silent),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ESSENTIAL_MISSED_VIBRATE,
                getString(R.string.channel_essential_missed_vibrate),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = NOTICE_VIBRATION_PATTERN
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SIP_MESSAGES,
                getString(R.string.channel_sip_messages),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                enableVibration(true)
            }
        )
        // #878: message-notice counterparts of the two channels above.
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SIP_MESSAGES_SILENT,
                getString(R.string.channel_sip_messages_silent),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SIP_MESSAGES_VIBRATE,
                getString(R.string.channel_sip_messages_vibrate),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = NOTICE_VIBRATION_PATTERN
            }
        )
    }

    companion object {
        @Volatile
        private var activeInstance: SipForegroundService? = null

        // #1241: pure DNS mapping LinkProperties.dnsServers -> host strings.
        // Empty result keeps the previous set (callers skip the core call).
        fun dnsServerStrings(dns: List<InetAddress>): List<String> =
            dns.mapNotNull { it.hostAddress }

        // #1187: fingerprint of the line-status notification (id 1001) last
        // posted by updateStatusNotification's notify, seeded when
        // startForeground posts it. null until then (and reset on destroy), so
        // the first call after a service start always posts even when its
        // content equals the startForeground post.
        @Volatile
        private var lastPostedStatusFingerprint: StatusNotificationFingerprint? = null

        private const val TAG = "SipForegroundService"
        private const val CHANNEL_SIP_STATUS = "evensteven_sip_status"
        // #843: v2 - the old "evensteven_sip_incoming" channel had the ringtone
        // baked in (channel sound is immutable), so it is deleted and replaced.
        private const val CHANNEL_INCOMING_CALL = "evensteven_sip_incoming_v2"
        private const val LEGACY_CHANNEL_INCOMING_CALL = "evensteven_sip_incoming"
        private const val CHANNEL_ONGOING_CALL = "evensteven_sip_ongoing"
        private const val CHANNEL_ESSENTIAL_MISSED = "evensteven_essential_missed"
        // #878: separate channels because channel sound is immutable after
        // creation; one per notice category and non-default alert mode.
        private const val CHANNEL_ESSENTIAL_MISSED_SILENT = "evensteven_essential_missed_silent"
        private const val CHANNEL_ESSENTIAL_MISSED_VIBRATE = "evensteven_essential_missed_vibrate"
        private const val CHANNEL_SIP_MESSAGES = "evensteven_sip_messages"
        private const val CHANNEL_SIP_MESSAGES_SILENT = "evensteven_sip_messages_silent"
        private const val CHANNEL_SIP_MESSAGES_VIBRATE = "evensteven_sip_messages_vibrate"
        // Short single buzz for a vibrate-only notice (not the ring cadence).
        private val NOTICE_VIBRATION_PATTERN = longArrayOf(0, 250)
        private const val STATUS_NOTIFICATION_ID = 1001
        private const val CALL_NOTIFICATION_ID = 1002
        private const val ONGOING_FOREGROUND_NOTIFICATION_ID = 1004

        // One structured greppable line per successful transition; the same
        // values are recorded on the service instance (activeFgsType).
        private fun recordFgsType(service: SipForegroundService, state: FgsTypePolicy.State, mask: Int) {
            service.activeFgsType = mask
            service.lastFgsFailure = null
            Log.i(TAG, "fgs_type state=$state mask=$mask")
        }

        // Category only (exception simple name): no message/stack payload.
        // Callers degrade after this (stopSelf / plain notification / no
        // restore) and never retry with a different mask.
        private fun recordFgsFailure(
            service: SipForegroundService,
            state: FgsTypePolicy.State,
            mask: Int,
            error: Throwable?
        ) {
            val cause = error?.javaClass?.simpleName ?: "Unknown"
            service.lastFgsFailure = "state=$state mask=$mask cause=$cause"
            Log.w(TAG, "fgs_start_failed state=$state mask=$mask cause=$cause")
        }

        /**
         * @return true if `startForegroundService` was dispatched without an
         * exception. Callers that need to react (boot, incoming SIP) log
         * `fgs_start_denied` on false; other callers may ignore the result.
         */
        fun start(context: Context): Boolean {
            val intent = Intent(context, SipForegroundService::class.java)
            val result = runCatching { context.startForegroundService(intent) }
            if (result.isFailure) {
                val cause = result.exceptionOrNull()?.javaClass?.simpleName ?: "Unknown"
                Log.w(TAG, "fgs_start_denied state=service_start cause=$cause")
                if (activeInstance == null) {
                    IncomingUnavailableNotice.show(context, IncomingUnavailableNotice.Reason.START_BLOCKED)
                }
            }
            return result.isSuccess
        }

        fun updateStatusNotification(context: Context) {
            if (activeInstance == null) return
            val active = EvenStevenApp.instance.callCoordinator.callState.value.primaryCall
            if (active?.transportType == CallTransportType.SIP) return
            val notif = runCatching { buildStatusNotification(context) }.getOrElse { return }
            val next = statusNotificationFingerprint(notif)
            // #1187: repost only when the shown content changes. Renewal emits
            // Refreshing + registered pairs with identical content; reposting
            // those twice a minute churns notification 1001 although nothing
            // changed. Equal content is already on screen (startForeground
            // posts id 1001, or this path posted it before), so skipping is a
            // no-op for the user. A null previous (first call after start,
            // cache reset on destroy) always posts.
            if (statusNotificationUnchanged(lastPostedStatusFingerprint, next)) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (runCatching { nm.notify(STATUS_NOTIFICATION_ID, notif) }.isSuccess) {
                lastPostedStatusFingerprint = next
            }
        }

        /** The call whose notice is up, so a late contact name only redraws a notice that exists. */
        private var noticeCallId: String? = null

        /** Redraws the posted notice of [call] after its contact name or spam warning changed. */
        fun refreshCallNotification(context: Context, call: UnifiedCallInfo) {
            if (noticeCallId != call.callId || call.phase == CallPhase.ENDED) return
            if (call.isIncoming && call.phase == CallPhase.INCOMING) {
                showIncomingCallNotification(context, call, update = true)
            } else {
                showOngoingCallNotification(context, call)
            }
        }

        /**
         * An "Answer" button for exactly the SIP call [callId]. Both forms end in
         * answerCurrentOrById, which answers a ringing call only once. The per-call data URI
         * makes the PendingIntent identity call-specific.
         */
        private fun answerPendingIntent(
            context: Context,
            requestCode: Int,
            answerAction: String,
            callId: String,
            opensCallScreen: Boolean
        ): PendingIntent {
            val intent = if (opensCallScreen) {
                Intent(context, InCallActivity::class.java)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            } else {
                Intent(context, CallActionReceiver::class.java)
            }
            intent.action = answerAction
            intent.data = Uri.parse(sipActionUri(callId))
            intent.putExtra(CallActionReceiver.EXTRA_CALL_ID, callId)
            intent.putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.SIP.name)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (opensCallScreen) {
                PendingIntent.getActivity(context, requestCode, intent, flags)
            } else {
                PendingIntent.getBroadcast(context, requestCode, intent, flags)
            }
        }

        fun showIncomingCallNotification(context: Context, call: UnifiedCallInfo, update: Boolean = false) {
            noticeCallId = call.callId
            val peer = CallPeers.cached(call, context)
            val callerTitle = peer.title ?: context.getString(R.string.history_unknown)
            val callerId = context.callerDetails(peer)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val canFsi = canUseFullScreenIntentCompat(context)
            val isKeyguardLocked =
                (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
            Log.w(TAG, "showIncomingCallNotification: canUseFullScreenIntent=$canFsi isKeyguardLocked=$isKeyguardLocked")
            // A call that screening silenced waits in the shade: no banner, no full screen.
            // #3: ask also when the user has switched full-screen access off. Android then drops
            // the request and opens nothing, but it accepts a CallStyle notice only with one.
            // Without it the plain notice was posted, and Android stacked that one with the
            // app's other notices, which hides Answer and Decline.
            val requestFullScreen = !call.ringsQuietly
            val channelId = if (call.ringsQuietly) CHANNEL_ONGOING_CALL else CHANNEL_INCOMING_CALL
            val warning = listOfNotNull(
                context.incomingSpamText(call),
                context.screeningNotice(call),
            ).joinToString(" · ").ifEmpty { null }

            val fullScreenIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, InCallActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // #1569: from a broadcast the app is in the background, and Android refuses
            // to let it open the call screen. On an unlocked phone the button therefore
            // opens InCallActivity itself, which answers this exact call.
            val answerOpensScreen = answerOpensCallScreen(isKeyguardLocked)
            val answerIntent = answerPendingIntent(
                context, 1, CallActionReceiver.ACTION_ANSWER, call.callId, answerOpensScreen
            )

            val declineIntent = PendingIntent.getBroadcast(
                context,
                2,
                Intent(context, CallActionReceiver::class.java).apply {
                    action = CallActionReceiver.ACTION_DECLINE
                    data = Uri.parse(sipActionUri(call.callId))
                    putExtra(CallActionReceiver.EXTRA_CALL_ID, call.callId)
                    putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.SIP.name)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // Video answer PendingIntent: only when there's an incoming video offer
            // on a line that can actually do video (issue #1262).
            // Uses request code 4 to avoid collision with answer (1) and decline (2).
            // Mirrors answer/decline pattern: per-call sipActionUri, extras for id/transport.
            // #750 Part B (planner): the INVITE-pinned videoEnabled decides the
            // video answer action; a pinned audio-only provider hides it too,
            // and a null pin (legacy / account-only read) keeps the live domain
            // check exactly like the answer-time verdict.
            val domainAudioOnly = (call.lineId as? CallLineId.Sip)?.accountId
                ?.let { EvenStevenApp.instance.sipAccountRepository.getAccount(it) }
                ?.domain?.let(SipCallTransitions::isAudioOnlyProviderDomain) ?: false
            // #1262 split-source-of-truth fix: a persisted refusal (account
            // videoEnabled=false) hides the video answer action even when the
            // INVITE snapshot still says video-enabled.
            val accountVideoLive = (call.lineId as? CallLineId.Sip)?.accountId
                ?.let { EvenStevenApp.instance.sipAccountRepository.getAccount(it) }?.videoEnabled ?: true
            val lineCanDoVideo =
                call.videoEnabled && accountVideoLive &&
                    (call.pinnedAudioOnlyProvider ?: domainAudioOnly) != true
            val answerVideoIntent = if (call.incomingVideoOffer) {
                if (lineCanDoVideo) {
                    answerPendingIntent(
                        context, 4, CallActionReceiver.ACTION_ANSWER_WITH_VIDEO, call.callId, answerOpensScreen
                    )
                } else {
                    null
                }
            } else {
                null
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val caller = Person.Builder()
                    .setName(callerTitle)
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_launcher_foreground))
                    .setImportant(true)
                    .build()
                // Lockscreen defense-in-depth (issue #29 D2): generic public
                // version with no number/name; answer/decline and
                // contentIntent stay on the main notification only.
                val publicVersion = Notification.Builder(context, channelId)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(context.getString(R.string.history_unknown))
                    .build()
                val notif = Notification.Builder(context, channelId)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(callerTitle)
                    .setContentText(
                        withScreeningNotice(
                            listOfNotNull(warning, callerId).joinToString(" · ").ifEmpty { null },
                            if (call.remoteNumber.isNotBlank()) {
                                context.getString(
                                    R.string.incoming_call_sip_line_number,
                                    call.lineLabel,
                                    call.remoteNumber
                                )
                            } else {
                                context.getString(R.string.incoming_call_sip_line, call.lineLabel)
                            }
                        )
                    )
                    .setStyle(Notification.CallStyle.forIncomingCall(caller, declineIntent, answerIntent))
                    .setContentIntent(fullScreenIntent)
                    .setPublicVersion(publicVersion)
                    .setOnlyAlertOnce(update)
                    .apply { if (requestFullScreen) setFullScreenIntent(fullScreenIntent, true) }
                    .setCategory(Notification.CATEGORY_CALL)
                    .setOngoing(true)
                    .apply {
                        // CallStyle.forIncomingCall only accepts answer/decline intents.
                        // Video answer must be added via addAction() with visibility that
                        // may be OEM-dependent (often less prominent on lock screen).
                        answerVideoIntent?.let {
                            addAction(
                                R.drawable.ic_launcher_foreground,
                                context.getString(R.string.answer_with_video),
                                it
                            )
                        }
                    }
                    .build()
                if (runCatching { nm.notify(CALL_NOTIFICATION_ID, notif) }.isSuccess) return
            }

            // Lockscreen defense-in-depth (issue #29 D2): generic public
            // version, no identity and no actions; main builder keeps its
            // answer/decline actions and contentIntent.
            val publicFallbackVersion = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.history_unknown))
                .build()
            val fallback = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(callerTitle)
                .setContentText(
                    withScreeningNotice(
                        listOfNotNull(warning, callerId).joinToString(" · ").ifEmpty { null },
                        // The number is in the title unless a saved name took it.
                        peer.number?.let {
                            context.getString(R.string.incoming_call_sip_line_number, call.lineLabel, it)
                        } ?: context.getString(R.string.incoming_call_sip_line, call.lineLabel)
                    )
                )
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setOnlyAlertOnce(update)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentIntent(fullScreenIntent)
                .setPublicVersion(publicFallbackVersion)
                .apply { if (requestFullScreen) setFullScreenIntent(fullScreenIntent, true) }
                .addAction(0, context.getString(R.string.notif_answer), answerIntent)
                .addAction(0, context.getString(R.string.notif_decline), declineIntent)
                .apply {
                    if (call.incomingVideoOffer) {
                        answerVideoIntent?.let {
                            addAction(0, context.getString(R.string.answer_with_video), it)
                        }
                    }
                }
                .setOngoing(true)
                .build()
            runCatching { nm.notify(CALL_NOTIFICATION_ID, fallback) }
        }

        /**
         * The app is on screen now: give a call that runs without the microphone type (refused off
         * screen, or RECORD_AUDIO granted only now) or without the camera type on a video call
         * (refused off screen, or CAMERA granted only now) its type, so it keeps sending sound and
         * video afterwards.
         */
        fun onAppVisible(context: Context) {
            val service = activeInstance ?: return
            val call = EvenStevenApp.instance.callCoordinator.sipActiveCall ?: return
            // Also while dialing or connecting: after the answer the screen may already be off.
            if (call.phase == CallPhase.INCOMING || call.phase == CallPhase.ENDED) return
            val micAsserted = FgsTypePolicy.hasMicrophone(service.activeFgsType)
            val cameraReassertNeeded = call.isVideoCall &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED &&
                !FgsTypePolicy.hasCamera(service.activeFgsType)
            if (micAsserted && !cameraReassertNeeded) return
            if (!micAsserted &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED &&
                !cameraReassertNeeded
            ) return
            showOngoingCallNotification(context, call)
        }

        fun showOngoingCallNotification(context: Context, call: UnifiedCallInfo) {
            // A call that still rings has its own notification with Answer and Decline.
            // A captions or recording change must not add "Ongoing call" beside it (#957).
            if (call.isIncoming && call.phase == CallPhase.INCOMING) return
            noticeCallId = call.callId
            val peer = CallPeers.cached(call, context)
            val callerTitle = peer.title ?: context.getString(R.string.history_unknown)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(CALL_NOTIFICATION_ID)

            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, InCallActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val hangupIntent = PendingIntent.getBroadcast(
                context,
                3,
                Intent(context, CallActionReceiver::class.java).apply {
                    action = CallActionReceiver.ACTION_HANGUP
                    data = Uri.parse(sipActionUri(call.callId))
                    putExtra(CallActionReceiver.EXTRA_CALL_ID, call.callId)
                    putExtra(CallActionReceiver.EXTRA_TRANSPORT, CallTransportType.SIP.name)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val service = activeInstance
            // Issue #60 slice C: recording state for the ongoing-call
            // notification (read from the coordinator StateFlow, same accessor
            // pattern used elsewhere in this service, e.g. buildStatusNotification).
            val recordingActive = EvenStevenApp.instance.callCoordinator.sipRecordingActive.value
            val tapActive = EvenStevenApp.instance.callCoordinator.transcriptTapActive.value
            // #834 (DESIGN-C 5.5): phase-aware captions marker. Category only,
            // never transcript text. All active markers are combined so none
            // shadows another.
            val captionsActive = EvenStevenApp.instance.callCoordinator.captionsActive.value
            val markerTexts = buildList {
                if (captionsActive) add(context.getString(R.string.captions_active))
                if (recordingActive) add(context.getString(R.string.recording_active))
                if (tapActive) add(context.getString(R.string.transcript_tap_active))
            }
            val markerSuffix = markerTexts.joinToString(
                context.getString(R.string.display_separator_bullet)
            )
            val displayName = callerTitle
            // Under a saved name, its number, the caller ID name the far end sent (#1489) and the personal label (#37).
            val identityText = listOfNotNull(context.callerDetails(peer), peer.number)
                .joinToString(context.getString(R.string.display_separator_bullet))
            val detailText = listOf(identityText, markerSuffix).filter { it.isNotEmpty() }
                .joinToString(context.getString(R.string.display_separator_bullet))
            val displayTitle = if (markerSuffix.isEmpty()) {
                displayName
            } else {
                context.getString(R.string.call_notification_title_with_markers, displayName, markerSuffix)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && service != null) {
                val caller = Person.Builder()
                    .setName(callerTitle)
                    .setImportant(true)
                    .build()
                val callStyleNotif = Notification.Builder(context, CHANNEL_ONGOING_CALL)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    // Issue #60 slice C: CallStyle shows the caller's name in
                    // place of the title and no subtext, so the markers go in
                    // the content text; without them it says "Ongoing call".
                    .setContentTitle(displayTitle)
                    .apply { if (detailText.isNotEmpty()) setContentText(detailText) }
                    .setContentIntent(openIntent)
                    .setStyle(Notification.CallStyle.forOngoingCall(caller, hangupIntent))
                    .setUsesChronometer(call.connectedAtMs > 0L)
                    .setOngoing(true)
                    .build()
                val hasCameraPerm = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                val fgsState = if (call.isVideoCall) {
                    FgsTypePolicy.State.ACTIVE_VIDEO
                } else {
                    FgsTypePolicy.State.ACTIVE_AUDIO
                }
                val hasMicPerm = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                // Also below Android 14: since Android 11 the camera and microphone types decide
                // whether a service may use them while the app is off screen.
                var fgsType = FgsTypePolicy.stateMask(fgsState, call.isVideoCall, hasCameraPerm, hasMicPerm) ?: 0
                if (call.isVideoCall && !hasCameraPerm) {
                    // Not a failure: the policy excluded the camera bit upfront.
                    Log.i(TAG, "camera_type_not_asserted state=$fgsState mask=$fgsType")
                }
                var attempt = runCatching {
                    // ServiceCompat (androidx.core 1.15.0) below Android 14 masks any non-NONE type
                    // with ALLOWED_SINCE_Q: phoneCall/camera/microphone survive and only types added
                    // later (specialUse, health, remoteMessaging, systemExempted, shortService,
                    // mediaProcessing) are stripped; NONE(0) and MANIFEST pass untouched. This mask
                    // holds none of the stripped types, so call the platform directly and pass it
                    // through untouched on every version.
                    service.startForeground(ONGOING_FOREGROUND_NOTIFICATION_ID, callStyleNotif, fgsType)
                }
                if (FgsTypePolicy.isStartRefused(attempt.exceptionOrNull()?.javaClass?.simpleName) &&
                    FgsTypePolicy.hasMicrophone(fgsType)
                ) {
                    // Android 14+ refuses the microphone type while the app is off screen (a call answered
                    // with the screen off). Keep the call's service; onAppVisible asks for it again.
                    Log.w(TAG, "microphone_type_refused state=$fgsState mask=$fgsType running=${service.activeFgsType}")
                    if (FgsTypePolicy.hasMicrophone(service.activeFgsType)) {
                        // An update of a call that already has the microphone (hold, captions, recording):
                        // starting again without it would silence the call. Change only the notification.
                        runCatching { nm.notify(ONGOING_FOREGROUND_NOTIFICATION_ID, callStyleNotif) }
                        return
                    }
                    fgsType = FgsTypePolicy.withoutMicrophone(fgsType)
                    attempt = runCatching {
                        service.startForeground(ONGOING_FOREGROUND_NOTIFICATION_ID, callStyleNotif, fgsType)
                    }
                }
                if (FgsTypePolicy.isStartRefused(attempt.exceptionOrNull()?.javaClass?.simpleName) &&
                    FgsTypePolicy.hasCamera(fgsType)
                ) {
                    // Android 14+ refuses the camera type while the app is off screen (a video call
                    // answered with the screen off). Keep the call's service; onAppVisible asks for it again.
                    Log.w(TAG, "camera_type_refused state=$fgsState mask=$fgsType running=${service.activeFgsType}")
                    if (FgsTypePolicy.hasCamera(service.activeFgsType)) {
                        // An update of a call that already has the camera (video kept off screen):
                        // starting again without it would cut the camera stream. Change only the notification.
                        runCatching { nm.notify(ONGOING_FOREGROUND_NOTIFICATION_ID, callStyleNotif) }
                        return
                    }
                    fgsType = FgsTypePolicy.withoutCamera(fgsType)
                    attempt = runCatching {
                        service.startForeground(ONGOING_FOREGROUND_NOTIFICATION_ID, callStyleNotif, fgsType)
                    }
                }
                if (attempt.isSuccess) {
                    recordFgsType(service, fgsState, fgsType)
                    return
                }
                // No silent retry with a different mask: record the intended-mask
                // failure, then fall through to the plain CALL_NOTIFICATION_ID
                // notification below so a stale notification can be attributed
                // to the right id.
                recordFgsFailure(service, fgsState, fgsType, attempt.exceptionOrNull())
            } else if (service == null) {
                Log.w(TAG, "showOngoingCallNotification: activeInstance is null, using plain notification fallback")
            }

            val fallback = NotificationCompat.Builder(context, CHANNEL_ONGOING_CALL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(callerTitle)
                .setContentText(
                    listOf(
                        identityText,
                        context.getString(
                            R.string.line_status_format,
                            context.getString(R.string.phase_active),
                            call.lineLabel
                        )
                    ).filter { it.isNotEmpty() }
                        .joinToString(context.getString(R.string.display_separator_bullet))
                )
                .setContentIntent(openIntent)
                .setUsesChronometer(true)
                .addAction(0, context.getString(R.string.notif_hangup), hangupIntent)
                .setOngoing(true)
                // Issue #60 slice C: recording indicator in the ongoing-call
                // notification (fallback NotificationCompat builder). The
                // primary FGS path above uses Notification.CallStyle
                // (forOngoingCall), which owns its own content and does not
                // render setSubText, so the indicator is applied here only.
                // Recording state is not private content and is safe on the
                // lockscreen; setSubText is never gated behind a public
                // version because the ongoing notification has no public
                // fallback version (unlike the incoming-call builder).
                .apply {
                    if (markerSuffix.isNotEmpty()) setSubText(markerSuffix)
                }
                .build()
            runCatching { nm.notify(CALL_NOTIFICATION_ID, fallback) }
        }

        /**
         * #878: missed-call notice for [lineLabel]. [accountKey] is the line's
         * ring key ("sip:<id>"); null/unknown keeps the legacy channel.
         * [duringCall]: another call rings or is up, so no sound and no banner
         * over its buttons (#1057).
         *
         * #1380: the notice is posted under a per-(line, caller) identity so
         * several missed calls stay visible instead of replacing each other
         * in one fixed slot. [callerNumber] is the caller's number (not the
         * display name) so repeat calls from one caller update their own
         * notice. [sentName] is the name the caller sent; the notice names the
         * saved contact, else the number, and labels [sentName] (#1489). The legacy single-slot notice is cancelled once so an
         * upgrade does not leave a stale collapsed notice beside the new ones.
         */
        fun showMissedCallNotification(
            context: Context,
            lineLabel: String,
            callerNumber: String,
            sentName: String? = null,
            accountKey: String? = null,
            quiet: Boolean = false,
            duringCall: Boolean = false
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val identity = MissedCallNotificationIdentity.of(accountKey, callerNumber)
            val openMain = PendingIntent.getActivity(
                context,
                identity.requestCode,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            CallPeers.postFollowing(
                context,
                "missed:${identity.tag}:${identity.id}",
                callerNumber,
                stillShown = {
                    runCatching {
                        nm.activeNotifications.any { it.tag == identity.tag && it.id == identity.id }
                    }.getOrDefault(false)
                },
            ) { contactName, update ->
                val peer = PeerIdentity.of(contactName, sentName, callerNumber)
                val text = listOfNotNull(
                    context.getString(
                        R.string.notif_missed_call,
                        lineLabel,
                        peer.title ?: context.getString(R.string.history_unknown)
                    ),
                    peer.number,
                    context.callerIdLine(peer)
                ).joinToString(context.getString(R.string.display_separator_bullet))
                val notif = NotificationCompat.Builder(
                    context, if (quiet) CHANNEL_ESSENTIAL_MISSED_SILENT else missedChannelId(accountKey)
                )
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(context.getString(R.string.app_name))
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(openMain)
                    .setAutoCancel(true)
                    .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
                    .setSilent(duringCall)
                    .setOnlyAlertOnce(update)
                    .build()
                // #1380: per-caller slot (tag, id); one fixed id replaced the
                // previous caller's notice. The legacy untagged slot is retired so
                // an upgrade does not leave a stale collapsed notice beside it.
                runCatching { nm.cancel(null, MissedCallNotificationIdentity.legacyId()) }
                runCatching { nm.notify(identity.tag, identity.id, notif) }
            }
        }

        /**
         * #878: message notice for [lineLabel]. [accountKey] is the thread's
         * ring key ("sip:<id>"); null/unknown keeps the legacy channel.
         *
         * #1158: tag+id+requestCode are derived from the thread key so two
         * conversations never share a notification slot or PendingIntent.
         */
        fun showIncomingMessageNotification(
            context: Context,
            lineLabel: String,
            senderName: String,
            body: String,
            threadKey: String,
            accountKey: String? = null,
            tag: String? = null,
            address: String = "",
            sentName: String? = null,
            warning: String? = null
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val identity = SipMessageNotificationIdentity.of(threadKey)
            val openThread = PendingIntent.getActivity(
                context,
                identity.requestCode,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // #1489: saved name or number as the title, the sent name only labelled.
            fun NotificationCompat.Builder.named(contactOf: (String) -> String?) = apply {
                val peer = TextPeer.of(contactOf, address, sentName)
                setContentTitle("${peer.title ?: senderName} ($lineLabel)")
                setSubText(peer.sentName?.let { context.getString(R.string.peer_sender_name, it) })
            }
            val builder = NotificationCompat.Builder(context, messageChannelId(accountKey))
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .named { null }
                .setContentText(warning ?: body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(if (warning == null) body else "$warning\n\n$body"))
                .setContentIntent(openThread)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
            val notif = builder.build()
            // #1155: an unsaved text is not in its thread, so the caller tags it
            // with the message id and the next text must not replace it. #1158:
            // saved texts use the thread-key identity instead (tag + full-hash
            // id/requestCode), so two conversations never share a slot.
            val effectiveTag = tag ?: identity.tag
            if (tag == null) {
                // Remove a pre-#1158 notification for this same thread (posted
                // with no tag and the old colliding numeric id) so an upgrade
                // does not leave a duplicate/stale slot behind.
                runCatching { nm.cancel(null, SipMessageNotificationIdentity.legacyId(threadKey)) }
            }
            runCatching { nm.notify(effectiveTag, identity.id, notif) }
            if (address.isNotBlank()) {
                TextNoticeNames.update(context, effectiveTag, identity.id, listOf(address)) { contactOf ->
                    builder.named(contactOf).setOnlyAlertOnce(true).build()
                }
            }
        }

        /**
         * #1155/#1158: the thread is on screen, read, or deleted — its notice has
         * done its work. Cancels the tagged #1158 identity and also clears any
         * pre-#1158 notification for this thread (no tag, legacy colliding id).
         */
        fun cancelIncomingMessageNotification(context: Context, threadKey: String) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val identity = SipMessageNotificationIdentity.of(threadKey)
            runCatching { nm.cancel(identity.tag, identity.id) }
            runCatching { nm.cancel(null, SipMessageNotificationIdentity.legacyId(threadKey)) }
            // #1624: the conversation shows its unsent texts itself. The list of active notices
            // adds those of an earlier run of the app; it can lack one that was posted just now.
            runCatching { EvenStevenApp.instance.voipMessageRepository.unsentNotices?.seen(threadKey) }
            runCatching {
                nm.activeNotifications.filter { it.tag == identity.tag }.forEach { nm.cancel(it.tag, it.id) }
            }
        }

        /**
         * #1624: [problem] names an unsent text of [threadKey]. Tag of the conversation, id of the
         * text: a second unsent text gets its own notice and never replaces the first, and opening
         * the conversation takes all of them away.
         */
        fun showUnsentMessageNotification(
            context: Context,
            lineLabel: String,
            address: String,
            problem: String,
            threadKey: String,
            messageId: String,
            accountKey: String?,
            ifCurrent: (() -> Unit) -> Unit
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val identity = SipMessageNotificationIdentity.of(threadKey)
            val id = messageId.hashCode()
            val openThread = PendingIntent.getActivity(
                context,
                identity.requestCode,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(MainActivity.EXTRA_OPEN_MESSAGE_THREAD, threadKey)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            fun titled(contactOf: (String) -> String?) =
                "${TextPeer.of(contactOf, address, null).title ?: address} ($lineLabel)"
            val builder = NotificationCompat.Builder(context, messageChannelId(accountKey))
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(titled { null })
                .setContentText(problem)
                .setContentIntent(openThread)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
            nm.notify(identity.tag, id, builder.build())
            TextNoticeNames.update(context, identity.tag, id, listOf(address), guarded = ifCurrent) { contactOf ->
                builder.setContentTitle(titled(contactOf)).build()
            }
        }

        /** #1624: the text [messageId] was accepted after all, or is being sent again. */
        fun cancelUnsentMessageNotification(context: Context, threadKey: String, messageId: String) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(SipMessageNotificationIdentity.of(threadKey).tag, messageId.hashCode())
        }

        /**
         * #878: the line's notice alert family. No key or no reachable
         * repository/setting resolves to legacy, exactly today's behaviour.
         */
        internal fun noticeAlert(accountKey: String?): NoticeAlert {
            if (accountKey.isNullOrBlank()) return NoticeAlert.LEGACY
            val settings = runCatching {
                EvenStevenApp.instance.ringSettingsRepository.get(accountKey)
            }.getOrNull()
            return NoticeChannelPolicy.alertFor(settings)
        }

        internal fun missedChannelId(accountKey: String?): String = when (noticeAlert(accountKey)) {
            NoticeAlert.SILENT -> CHANNEL_ESSENTIAL_MISSED_SILENT
            NoticeAlert.VIBRATE -> CHANNEL_ESSENTIAL_MISSED_VIBRATE
            NoticeAlert.LEGACY -> CHANNEL_ESSENTIAL_MISSED
        }

        internal fun messageChannelId(accountKey: String?): String = when (noticeAlert(accountKey)) {
            NoticeAlert.SILENT -> CHANNEL_SIP_MESSAGES_SILENT
            NoticeAlert.VIBRATE -> CHANNEL_SIP_MESSAGES_VIBRATE
            NoticeAlert.LEGACY -> CHANNEL_SIP_MESSAGES
        }

        fun clearCallNotification(context: Context) {
            noticeCallId = null
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(CALL_NOTIFICATION_ID)
            val service = activeInstance
            if (service == null) {
                // No live service owns STATUS_NOTIFICATION_ID. The system removes a live
                // service's foreground notification itself and ignores app-side cancels of it,
                // so this only ever removes an orphaned ongoing-call notification.
                runCatching { nm.cancel(ONGOING_FOREGROUND_NOTIFICATION_ID) }
                return
            }
            val statusNotif = runCatching { buildStatusNotification(context) }.getOrElse { t ->
                Log.w(TAG, "clearCallNotification: cannot build status notification", t)
                return
            }
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                FgsTypePolicy.stateMask(FgsTypePolicy.State.TEARDOWN_RESTORE, isVideoCall = false, hasCameraPermission = false, hasMicrophonePermission = false) ?: 0
            } else 0
            val restored = runCatching {
                ServiceCompat.startForeground(service, STATUS_NOTIFICATION_ID, statusNotif, fgsType)
            }
            if (restored.isSuccess) {
                recordFgsType(service, FgsTypePolicy.State.TEARDOWN_RESTORE, fgsType)
                // #1187: startForeground just posted id 1001 with exactly this
                // content; remember it so an equal-content updateStatusNotification
                // can safely skip instead of reposting the same notification.
                lastPostedStatusFingerprint = statusNotificationFingerprint(statusNotif)
                // The service owns the idle notification again. The call banner can now be removed.
                nm.cancel(ONGOING_FOREGROUND_NOTIFICATION_ID)
            } else {
                recordFgsFailure(service, FgsTypePolicy.State.TEARDOWN_RESTORE, fgsType, restored.exceptionOrNull())
                // The idle restore failed: without this the call banner (id 1004) would outlive the
                // call and the service would keep the call mask until the next transition, so cancel
                // the banner and record the stuck type instead of leaving both behind.
                runCatching { nm.cancel(ONGOING_FOREGROUND_NOTIFICATION_ID) }
                Log.w(TAG, "clearCallNotification: restore failed, stuck fgs type mask=${service.activeFgsType}")
            }
        }

        /**
         * #1187: thin adapter — the user-visible fields of the built status
         * notification that decide whether reposting id 1001 changes anything.
         * Platform/NotificationCompat builders write title/text/subText/infoText
         * into extras (android.title/android.text/android.subText/android.infoText)
         * and the channel id onto the notification, so reading them back is the
         * same content the shade renders. Everything the builder pins
         * (small icon, ongoing, category, priority, defaults) is compared too so
         * a future builder change cannot hide behind equal text.
         */
        @Suppress("DEPRECATION")
        private fun statusNotificationFingerprint(notif: Notification): StatusNotificationFingerprint {
            val extras = notif.extras
            fun cs(key: String): String? = extras?.getCharSequence(key)?.toString()
            return StatusNotificationFingerprint(
                channelId = notif.channelId,
                title = cs(Notification.EXTRA_TITLE),
                text = cs(Notification.EXTRA_TEXT),
                subText = cs(Notification.EXTRA_SUB_TEXT),
                infoText = cs(Notification.EXTRA_INFO_TEXT),
                smallIconResId = notif.icon,
                ongoing = notif.flags and Notification.FLAG_ONGOING_EVENT != 0,
                category = notif.category,
                priority = notif.priority,
                defaults = notif.defaults
            )
        }

        private fun buildStatusNotification(context: Context): Notification {
            val app = EvenStevenApp.instance
            val accounts = app.sipAccountRepository.getAccounts().filter { it.enabled }
            val statuses = app.callCoordinator.accountStatuses.value
            val registeredCount = accounts.count { statuses[it.id]?.state == RegistrationState.REGISTERED }
            val registeringCount = accounts.count { statuses[it.id]?.state == RegistrationState.REGISTERING }

            val text = when {
                accounts.isEmpty() -> context.getString(R.string.notif_no_accounts)
                registeredCount == accounts.size -> context.resources.getQuantityString(R.plurals.notif_all_online, registeredCount, registeredCount, accounts.size)
                registeredCount == 0 && registeringCount > 0 -> context.resources.getQuantityString(R.plurals.notif_connecting, accounts.size, accounts.size)
                registeredCount == 0 -> context.resources.getQuantityString(R.plurals.notif_offline, accounts.size, accounts.size)
                else -> context.resources.getQuantityString(R.plurals.notif_partial_online, registeredCount, registeredCount, accounts.size)
            }

            val openMain = PendingIntent.getActivity(
                context,
                10,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, CHANNEL_SIP_STATUS)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("EvenSteven SIP")
                .setContentText(text)
                .setContentIntent(openMain)
                .setOngoing(true)
                .setSilent(true)
                .build()
        }
    }
}
