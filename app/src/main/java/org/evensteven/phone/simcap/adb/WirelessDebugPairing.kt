package org.evensteven.phone.simcap.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.InetSocketAddress
import java.net.Socket
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Pairing and connecting to the handset's own adbd (Developer options >
 * Wireless debugging). Needs the user to turn Wireless debugging on, tap "Pair
 * device with pairing code" and give us the code and port shown there.
 */
class WirelessDebugPairing(private val context: Context, private val keys: AdbKeyStore) {
    private val tls by lazy { ConscryptTls(keys.loadOrCreate()) }

    /** One-time pairing; throws IOException("... wrong code?") on a bad code. */
    fun pair(port: Int, code: String, host: String = "127.0.0.1") {
        val id = keys.loadOrCreate()
        val plain = Socket().apply { connect(InetSocketAddress(host, port), 5000); soTimeout = 15000 }
        val ssl = tls.wrap(plain, host, port)
        try {
            val info = PairingProtocol.peerInfo(PairingProtocol.PEER_TYPE_RSA_PUB_KEY,
                AdbKeys.adbPublicKeyText(id.keyPair.public as RSAPublicKey))
            PairingSession(tls.channel(ssl), isClient = true, pairingCode = code, ourPeerInfo = info).run()
        } finally { runCatching { ssl.close() } }
    }

    fun connect(port: Int, host: String = "127.0.0.1"): AdbConnection =
        AdbConnection(SocketAdbTransport(host, port, tls)).also { it.connect() }

    /** Discovers the current connect port via mDNS `_adb-tls-connect._tcp` (changes whenever Wireless debugging is toggled). */
    fun discoverConnectPort(timeoutMs: Long = 5000): Int? = discover("_adb-tls-connect._tcp", timeoutMs)
    fun discoverPairingPort(timeoutMs: Long = 15000): Int? = discover("_adb-tls-pairing._tcp", timeoutMs)

    private fun discover(type: String, timeoutMs: Long): Int? {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val latch = CountDownLatch(1)
        var found: Int? = null
        val local = java.net.NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }.map { it.hostAddress }.toSet()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String?) = Unit
            override fun onStopDiscoveryFailed(t: String?, e: Int) = Unit
            override fun onStartDiscoveryFailed(t: String?, e: Int) { latch.countDown() }
            override fun onDiscoveryStopped(t: String?) = Unit
            override fun onServiceLost(i: NsdServiceInfo?) = Unit
            @Suppress("DEPRECATION")
            override fun onServiceFound(i: NsdServiceInfo) {
                nsd.resolveService(i, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo?, e: Int) = Unit
                    override fun onServiceResolved(s: NsdServiceInfo) {
                        // only accept a service hosted on this very handset
                        if (s.host?.hostAddress in local || s.host?.isLoopbackAddress == true) { found = s.port; latch.countDown() }
                    }
                })
            }
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l)
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        runCatching { nsd.stopServiceDiscovery(l) }
        return found
    }
}
