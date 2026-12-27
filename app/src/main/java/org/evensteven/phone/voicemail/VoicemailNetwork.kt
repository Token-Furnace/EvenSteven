package org.evensteven.phone.voicemail

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TelephonyNetworkSpecifier
import android.util.Log
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class NoMobileNetworkException : IOException("mobile network not available for voicemail")

/**
 * Opens connections to the mailbox server.
 *
 * The carrier's own network comes first, because the server may offer no encryption. Another
 * connection (Wi-Fi, or a VPN that does not let apps choose) is used only if the user allowed it.
 */
class VoicemailNetwork(context: Context, private val subscriptionId: Int) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    fun <T> use(otherNetworksAllowed: Boolean, block: (open: (String, Int, Int) -> Socket) -> T): T {
        val found = CompletableFuture<Network>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                found.complete(network)
            }

            override fun onUnavailable() {
                found.completeExceptionally(NoMobileNetworkException())
            }
        }
        // Telus carries voicemail on its MMS network.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_MMS)
            .setNetworkSpecifier(
                TelephonyNetworkSpecifier.Builder().setSubscriptionId(subscriptionId).build(),
            )
            .build()
        connectivity.requestNetwork(request, callback, MOBILE_WAIT_MS)
        try {
            val mobile = runCatching {
                found.get(MOBILE_WAIT_MS + 1_000L, TimeUnit.MILLISECONDS)
            }.getOrNull()
            return block { host, port, timeoutMs -> open(mobile, otherNetworksAllowed, host, port, timeoutMs) }
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }

    private fun open(mobile: Network?, otherAllowed: Boolean, host: String, port: Int, timeoutMs: Int): Socket {
        if (mobile != null) {
            try {
                return connect(mobile.getAllByName(host), port, timeoutMs, mobile::bindSocket)
                    .also { Log.i(TAG, "connected over the mobile network") }
            } catch (e: IOException) {
                Log.i(TAG, "mobile network refused: ${e.javaClass.simpleName}")
            }
        }
        if (!otherAllowed) throw NoMobileNetworkException()
        return connect(InetAddress.getAllByName(host), port, timeoutMs) {}
            .also { Log.i(TAG, "connected over the default network") }
    }

    private fun connect(
        addresses: Array<InetAddress>,
        port: Int,
        timeoutMs: Int,
        prepare: (Socket) -> Unit,
    ): Socket {
        var last: IOException? = null
        for (address in addresses) {
            val socket = Socket()
            try {
                prepare(socket)
                socket.connect(InetSocketAddress(address, port), timeoutMs)
                return socket
            } catch (e: IOException) {
                socket.close()
                last = e
            }
        }
        throw last ?: IOException("mailbox server has no address")
    }

    private companion object {
        const val TAG = "EsVoicemail"
        const val MOBILE_WAIT_MS = 10_000
    }
}
