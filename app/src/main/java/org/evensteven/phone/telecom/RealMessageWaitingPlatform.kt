package org.evensteven.phone.telecom

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import java.util.concurrent.Executor

/**
 * #1464 platform seam for the SIM message-waiting (voicemail waiting) indicator.
 *
 * Every platform call is wrapped so a permission loss or service absence
 * fails safe to "no indicator": [activeSubscriptionIds] empty hides the
 * feature exactly like a SIM without waiting voicemail, and a refused
 * registration never takes the app down.
 */
interface MessageWaitingPlatform {

    /** Active subscription ids; empty on permission loss or platform absence (fail-safe hidden). */
    fun activeSubscriptionIds(): Set<Int>

    /**
     * Registers the per-subscription message-waiting listener. [onChange] is
     * invoked with the current value at registration and on every change.
     * Returns the unregister handle, or null when the platform refuses
     * (older Android: the feature is hidden).
     */
    fun registerMessageWaiting(subId: Int, onChange: (Boolean) -> Unit): AutoCloseable?

    /** Subscription-set changes; null when the platform refuses. */
    fun onSubscriptionsChanged(callback: () -> Unit): AutoCloseable?

    /** The subscription's voicemail number, or null when unreadable. */
    fun voiceMailNumber(subId: Int): String?
}

/** Real Android adapter behind [MessageWaitingPlatform] (#1464). */
internal class RealMessageWaitingPlatform(private val context: Context) : MessageWaitingPlatform {

    private val appContext = context.applicationContext
    private val subscriptions: SubscriptionManager? =
        runCatching { appContext.getSystemService(SubscriptionManager::class.java) as? SubscriptionManager }
            .getOrNull()
    private val telephony: TelephonyManager? =
        runCatching { appContext.getSystemService(TelephonyManager::class.java) as? TelephonyManager }
            .getOrNull()

    private val callbackExecutor: Executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "message-waiting-cb").also { it.isDaemon = true }
    }

    @SuppressLint("MissingPermission")
    override fun activeSubscriptionIds(): Set<Int> = runCatching {
        subscriptions?.activeSubscriptionInfoList
            ?.mapNotNull { it?.subscriptionId }
            ?.toSet()
            ?: emptySet()
    }.getOrDefault(emptySet())

    @SuppressLint("MissingPermission")
    override fun registerMessageWaiting(subId: Int, onChange: (Boolean) -> Unit): AutoCloseable? {
        if (Build.VERSION.SDK_INT < 31) return null // older Android: feature hidden (#1464)
        val tm = runCatching { telephony?.createForSubscriptionId(subId) }.getOrNull() ?: return null
        val callback = object : TelephonyCallback(), TelephonyCallback.MessageWaitingIndicatorListener {
            override fun onMessageWaitingIndicatorChanged(messageWaiting: Boolean) {
                onChange(messageWaiting)
            }
        }
        val registered = runCatching { tm.registerTelephonyCallback(callbackExecutor, callback) }.isSuccess
        if (!registered) return null
        return AutoCloseable { runCatching { tm.unregisterTelephonyCallback(callback) } }
    }

    override fun onSubscriptionsChanged(callback: () -> Unit): AutoCloseable? {
        val sm = subscriptions ?: return null
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() { callback() }
        }
        val registered = runCatching { sm.addOnSubscriptionsChangedListener(callbackExecutor, listener) }.isSuccess
        if (!registered) return null
        return AutoCloseable { runCatching { sm.removeOnSubscriptionsChangedListener(listener) } }
    }

    @SuppressLint("MissingPermission")
    override fun voiceMailNumber(subId: Int): String? = runCatching {
        telephony?.createForSubscriptionId(subId)?.getVoiceMailNumber()
    }.getOrNull()
}
