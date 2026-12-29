package org.evensteven.phone.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.Log
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.ui.MainActivity
import java.util.Date

/**
 * Remembers which network the phone is on and says when it moved to another one.
 * The first network seen is the starting point, not a change. Being offline
 * (null) keeps the last network, so Wi-Fi dropping and coming back counts.
 */
class NetworkChangeTracker(private var last: Long? = null) {
    fun onNetwork(current: Long?): Boolean {
        if (current == null || current == last) return false
        val changed = last != null
        last = current
        return changed
    }
}

/**
 * #1654: quiet "you may have missed an internet call" notice on a network
 * change. Has no watcher of its own: [SipForegroundService]'s network callback
 * calls [onNetworkEvent]. All calls are on the main thread ([handler]).
 */
class NetworkChangeNotice(private val context: Context, private val handler: Handler) {

    private val connectivity: ConnectivityManager?
        get() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var tracker = NetworkChangeTracker()
    private var checkPending = false
    private val check = Runnable {
        checkPending = false
        runCatching {
            if (!tracker.onNetwork(currentNetwork())) return@runCatching
            val hasSipLine = EvenStevenApp.instance.sipAccountRepository.getAccounts().any { it.enabled }
            if (shouldShow(hasSipLine, SystemClock.elapsedRealtime())) show()
        }
    }

    fun start() {
        tracker = NetworkChangeTracker(runCatching { currentNetwork() }.getOrNull())
    }

    /** The default network can switch just after a callback, so look a moment later. */
    fun onNetworkEvent() {
        if (checkPending) return
        checkPending = true
        handler.postDelayed(check, SETTLE_MS)
    }

    fun stop() {
        handler.removeCallbacks(check)
        checkPending = false
    }

    /** The default network; under a VPN, the Wi-Fi or mobile network beneath it. */
    private fun currentNetwork(): Long? {
        val cm = connectivity ?: return null
        val active = cm.activeNetwork ?: return null
        fun caps(network: Network) = cm.getNetworkCapabilities(network)
        if (caps(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) return active.networkHandle
        return cm.allNetworks
            .mapNotNull { network -> caps(network)?.let { network to it } }
            .filter { (_, c) ->
                c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
            .minByOrNull { (_, c) ->
                (if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 0 else 2) +
                    (if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) 1 else 0)
            }
            ?.first?.networkHandle
    }

    private fun show() {
        Log.i(TAG, "network_change_notice")
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // IMPORTANCE_LOW: no sound, vibration or pop-up.
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.channel_network_change),
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
        )
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val time = DateFormat.getTimeFormat(context).format(Date())
        val text = context.getString(R.string.notif_network_change_text)
        // One fixed id: a new change replaces the notice instead of stacking.
        nm.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(context.getString(R.string.notif_network_change_title, time))
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
    }

    companion object {
        private const val TAG = "NetworkChangeNotice"
        private const val CHANNEL = "evensteven_network_change"
        private const val NOTIFICATION_ID = 1007
        private const val SETTLE_MS = 1500L
        private const val BOOT_QUIET_MS = 120_000L

        /** Only with an internet line, and not while the phone is still starting up. */
        fun shouldShow(hasSipLine: Boolean, sinceBootMs: Long): Boolean =
            hasSipLine && sinceBootMs >= BOOT_QUIET_MS
    }
}
