package org.evensteven.phone.sip.baresip

import java.io.File
import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.SignalingProxyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #43 host-JVM proof for [NativeBaresipPort]: lifecycle against a fake
 * bridge (standing in for a pinned libbaresip build), missing-library and
 * retry behaviour, capability reporting, pre-network rejection of
 * unsupported settings, and explicit errors for unimplemented operations.
 * This is NOT a native registrar proof; see FINDINGS.md.
 */
class NativeBaresipPortTest {

    private class FakeBridge(
        var mask: Int = NativeBaresipPort.CAP_TLS or NativeBaresipPort.CAP_SRTP or
            NativeBaresipPort.CAP_AUDIO,
        var revision: String? = "baresip-fake-revision-1",
        var initCode: Int = 0,
        var addCode: Int = 0,
        var updateCode: Int = 0,
        var registerCode: Int = 0,
        var removeCode: Int = 0,
        var throwLinkErrorOnInit: Boolean = false,
    ) : BaresipNativeBridge {
        var initCount = 0
        var addCount = 0
        var updateCount = 0
        var removeCount = 0
        var registerCount = 0
        var shutdownCount = 0
        val addedAccounts = mutableListOf<BaresipNativePort.Account>()
        val registered = mutableListOf<Pair<String, Boolean>>()
        var listener: ((BaresipNativePort.Event) -> Unit)? = null

        override fun nativeRevision(): String? = revision
        override fun nativeCapabilitiesMask(): Int = mask
        override fun nativeInitialize(userAgent: String, dataDir: String?): Int {
            initCount++
            if (throwLinkErrorOnInit) throw UnsatisfiedLinkError("no symbols")
            return initCode
        }
        override fun nativeAddAccount(account: BaresipNativePort.Account): Int {
            addCount++
            addedAccounts += account
            return addCode
        }
        override fun nativeUpdateAccount(account: BaresipNativePort.Account): Int {
            updateCount++
            return updateCode
        }
        override fun nativeRemoveAccount(accountId: String): Int {
            removeCount++
            return removeCode
        }
        override fun nativeRegister(accountId: String, refresh: Boolean, attemptId: Long): Int {
            registerCount++
            registered += accountId to refresh
            return registerCode
        }
        override fun nativeShutdown() {
            shutdownCount++
        }
        override fun attachEventListener(listener: (BaresipNativePort.Event) -> Unit) {
            this.listener = listener
        }
    }

    private fun account(
        transport: SipTransport = SipTransport.TLS,
        mediaEncryption: SipMediaEncryption = SipMediaEncryption.SRTP,
        mandatory: Boolean = true,
        requiresRelay: Boolean = false,
        proxyType: SignalingProxyType = SignalingProxyType.NONE,
        relayPolicy: MediaRelayPolicy = MediaRelayPolicy.OFF,
        outboundProxy: String? = null,
        routeHostBare: String = "example.com",
        routePort: Int? = 5061,
        port: Int = 5061,
    ) = BaresipNativePort.Account(
        id = "acc-1",
        uri = "sip:alice@example.com",
        authUser = "alice",
        password = "secret",
        transport = transport,
        mediaEncryption = mediaEncryption,
        mediaEncryptionMandatory = mandatory,
        outboundProxy = outboundProxy,
        registerExpirySec = 3600,
        keepAliveIntervalSec = 60,
        port = port,
        routeHostBare = routeHostBare,
        routePort = routePort,
        tlsServerName = "example.com",
        requiresRelay = requiresRelay,
        signalingProxyType = proxyType,
        mediaRelayPolicy = relayPolicy,
    )

    private fun loadedPort(bridge: FakeBridge, loader: (String) -> Unit = {}): NativeBaresipPort {
        val port = NativeBaresipPort(loader) { bridge }
        assertEquals(BaresipNativePort.Result.Ok(), port.initialize(BaresipNativePort.Config()))
        return port
    }

    private fun readRepoFile(relativePath: String): String? = listOf(
        File(relativePath),
        File("app/$relativePath"),
        File("../$relativePath"),
    ).firstOrNull { it.exists() }?.readText()

    @Test
    fun pinnedRevisionLiteralMatchesShimSource() {
        val shim = readRepoFile("engine-baresip/src/main/cpp/jni_baresip_shim.c")
        assertNotNull("jni_baresip_shim.c not found from the test working directory", shim)
        val pinned = NativeBaresipPort.PINNED_REVISION
        assertNotNull(pinned)
        val literal = "\"$pinned\""
        assertEquals(
            "jni_baresip_shim.c must contain the PINNED_REVISION literal exactly once",
            1,
            shim!!.split(literal).size - 1,
        )
    }

    /** The shim finds the callback by its exact signature; a mismatch would lose every incoming call. */
    @Test
    fun incomingCallbackMatchesTheShimAndAnOlderLibrary() {
        val shim = readRepoFile("engine-baresip/src/main/cpp/jni_baresip_shim.c")!!
        val signature = shim.substringAfter("g_sink_class, \"onIncomingCall\",").substringAfter('"').substringBefore('"')
        assertEquals("(Ljava/lang/String;JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;ZZ)V", signature)
        val text = String::class.java
        val flag = Boolean::class.javaPrimitiveType
        val long = Long::class.javaPrimitiveType
        val current = BaresipNativeCallbackSink::class.java
            .getMethod("onIncomingCall", text, long, text, text, text, flag, flag)
        val older = BaresipNativeCallbackSink::class.java
            .getMethod("onIncomingCall", text, long, text, text, text, flag)
        val events = mutableListOf<BaresipNativePort.Event>()
        val before = BaresipNativeCallbackSink.dialogListener
        BaresipNativeCallbackSink.dialogListener = { events += it }
        try {
            current.invoke(null, "c1", 1L, "acc-1", "+12025550143", "Bob", false, false)
            current.invoke(null, "c2", 2L, "acc-1", "+12025550143", "Bob", false, true)
            older.invoke(null, "c3", 3L, "acc-1", "+12025550143", "Bob", false)
        } finally {
            BaresipNativeCallbackSink.dialogListener = before
        }
        assertEquals(
            listOf(
                BaresipNativePort.Event.IncomingCall("c1", 1L, "acc-1", "+12025550143", "Bob", false, addressHidden = false),
                BaresipNativePort.Event.IncomingCall("c2", 2L, "acc-1", "+12025550143", "Bob", false, addressHidden = true),
                // It cannot tell, so it counts as hidden: the call arrives, nothing is looked up.
                BaresipNativePort.Event.IncomingCall("c3", 3L, "acc-1", "+12025550143", "Bob", false, addressHidden = true),
            ),
            events,
        )
    }

    // Audit remainder 4 (#51/#53): the Baresip native-TURN branch stays
    // unreachable — the pinned shim must never claim CAP_TURN_RELAY
    // (bit 14) and the pinned build's module list must keep excluding
    // stun/turn/ice. If either pin breaks, BaresipSipEngine admission
    // (nativeTurnRelayCapable=false) and the missing
    // RelayTerminationPolicy-equivalent guard must be revisited first.
    @Test
    fun pinnedShimAndBuildNeverClaimNativeTurnRelay() {
        val shim = readRepoFile("engine-baresip/src/main/cpp/jni_baresip_shim.c")
        assertNotNull("jni_baresip_shim.c not found from the test working directory", shim)
        assertFalse(shim!!.contains("CAP_TURN_RELAY"))
        // Bit-14 spellings scoped to the capabilities function itself (the
        // hex form 0x4000 appears elsewhere in the shim inside the
        // unrelated epoch-counter literal, so a whole-file pin on it
        // would false-positive).
        val capsStart = shim.indexOf("nativeCapabilities")
        val capsEnd = shim.indexOf("nativeInit", capsStart)
        assertTrue(capsStart >= 0 && capsEnd > capsStart)
        val capsBody = shim.substring(capsStart, capsEnd)
        assertFalse(capsBody.contains("<< 14"))
        assertFalse(capsBody.contains("<<14"))
        assertFalse(capsBody.contains("16384"))
        assertFalse(capsBody.contains("0x4000"))

        val buildScript = readRepoFile("scripts/build-baresip.sh")
        assertNotNull("scripts/build-baresip.sh not found from the test working directory", buildScript)
        assertTrue(
            buildScript!!.contains(
                "want = [\"account\", \"g711\", \"g722\", \"srtp\", \"dtls_srtp\", " +
                    "\"aaudio\", \"auconv\", \"auresamp\", \"plc\"]",
            ),
        )
    }

    // ---- loopback-plugin effective route (single helper, dup hunt item 4) ----

    @Test
    fun loopbackPluginAccountUsesLoopbackOutboundAndZeroPort() {
        val loopback = account(
            transport = SipTransport.TCP,
            outboundProxy = "sip:proxy.example.com",
            routeHostBare = "127.0.0.1",
            routePort = 5080,
        )
        assertTrue(loopback.isLoopbackPluginAccount())
        assertEquals("sip:127.0.0.1:5080;transport=tcp", loopback.effectiveOutboundProxy())
        assertEquals(0, loopback.effectivePort())
    }

    @Test
    fun addAccountForwardsContactParamsToBridge() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        val withParams = account().copy(contactParams = "pn-provider=unifiedpush;pn-prid=abc")
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(withParams))
        assertEquals(
            "pn-provider=unifiedpush;pn-prid=abc",
            bridge.addedAccounts.single().contactParams,
        )
    }

    @Test
    fun nonLoopbackAccountsKeepOutboundAndPort() {
        val tlsLoopbackHost = account(
            transport = SipTransport.TLS,
            outboundProxy = "sip:proxy.example.com",
            routeHostBare = "127.0.0.1",
            routePort = 5080,
        )
        assertFalse(tlsLoopbackHost.isLoopbackPluginAccount())
        assertEquals("sip:proxy.example.com", tlsLoopbackHost.effectiveOutboundProxy())
        assertEquals(5061, tlsLoopbackHost.effectivePort())

        val tcpNoRoutePort = account(
            transport = SipTransport.TCP,
            outboundProxy = "sip:proxy.example.com",
            routeHostBare = "127.0.0.1",
            routePort = null,
        )
        assertFalse(tcpNoRoutePort.isLoopbackPluginAccount())
        assertEquals("sip:proxy.example.com", tcpNoRoutePort.effectiveOutboundProxy())
        assertEquals(5061, tcpNoRoutePort.effectivePort())

        val tcpRemoteHost = account(
            transport = SipTransport.TCP,
            outboundProxy = null,
            routeHostBare = "example.com",
            routePort = 5080,
        )
        assertFalse(tcpRemoteHost.isLoopbackPluginAccount())
        assertNull(tcpRemoteHost.effectiveOutboundProxy())
        assertEquals(5061, tcpRemoteHost.effectivePort())
    }

    // ---- missing library ----

    @Test
    fun missingLibraryFailsExplicitlyWithoutCrashingOrBridgeCalls() {
        val bridge = FakeBridge()
        val port = NativeBaresipPort({ throw UnsatisfiedLinkError("no libbaresip") }) { bridge }
        val result = port.initialize(BaresipNativePort.Config())
        assertEquals(
            BaresipNativePort.Result.Error(
                NativeBaresipPort.ERROR_LIBRARY_UNAVAILABLE,
                "baresip native library unavailable",
            ),
            result,
        )
        assertEquals(0, bridge.initCount)
        assertEquals(BaresipNativePort.Capabilities(), port.capabilities())
        assertNull(port.loadedNativeRevision())
        // Account ops before a successful init are explicit errors, never Ok.
        assertTrue(port.addAccount(account()) is BaresipNativePort.Result.Error)
        assertTrue(port.register("acc-1", false, 1) is BaresipNativePort.Result.Error)
        assertEquals(0, bridge.addCount)
        assertEquals(0, bridge.registerCount)
    }

    @Test
    fun repeatedStartupAfterFailedInitRetriesAndSucceeds() {
        val bridge = FakeBridge()
        var attempts = 0
        val port = NativeBaresipPort({
            attempts++
            if (attempts == 1) throw UnsatisfiedLinkError("not staged yet")
        }) { bridge }
        assertTrue(port.initialize(BaresipNativePort.Config()) is BaresipNativePort.Result.Error)
        assertEquals(BaresipNativePort.Result.Ok(), port.initialize(BaresipNativePort.Config()))
        assertEquals(2, attempts)
        assertEquals(1, bridge.initCount)
        assertEquals("baresip-fake-revision-1", port.loadedNativeRevision())
    }

    @Test
    fun missingNativeEntryPointsAreExplicitErrorNotCrash() {
        val bridge = FakeBridge(throwLinkErrorOnInit = true)
        val port = NativeBaresipPort({}) { bridge }
        assertEquals(
            NativeBaresipPort.ERROR_NATIVE_LINK_MISSING,
            (port.initialize(BaresipNativePort.Config()) as BaresipNativePort.Result.Error).code,
        )
    }

    // The native teardown runs in the background; a start in that window is a
    // temporary refusal with its own code, and the next try succeeds.
    @Test
    fun initializeDuringPreviousShutdownIsTemporaryAndRetryable() {
        val bridge = FakeBridge(initCode = NativeBaresipPort.NATIVE_EBUSY)
        val port = NativeBaresipPort({}) { bridge }
        assertEquals(
            BaresipNativePort.ERROR_SHUTDOWN_IN_PROGRESS,
            (port.initialize(BaresipNativePort.Config()) as BaresipNativePort.Result.Error).code,
        )
        bridge.initCode = 0
        assertEquals(BaresipNativePort.Result.Ok(), port.initialize(BaresipNativePort.Config()))
    }

    // S25 freeze: re_cancel() alone does not wake an idle libre loop, and the
    // main thread joined it. The behaviour is proven by test_engine_loop.c;
    // this pins that the shim goes through that code and never joins itself.
    @Test
    fun shimShutdownNeverJoinsTheLoopThreadOnTheCaller() {
        val shim = readRepoFile("engine-baresip/src/main/cpp/jni_baresip_shim.c")
        assertNotNull("jni_baresip_shim.c not found from the test working directory", shim)
        assertFalse(shim!!.contains("pthread_join("))
        assertFalse(shim.contains("re_cancel("))
        val body = shim.substringAfter("static void shim_shutdown(void)").substringBefore("\n}")
        assertTrue(body.contains("engine_loop_request_stop(&g_loop);"))
        assertFalse(body.contains("shim_teardown_all"))
    }

    // ---- lifecycle against the (fake) loaded build ----

    @Test
    fun accountLifecycleAddRegisterRefreshUpdateRemove() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(account()))
        assertEquals(BaresipNativePort.Result.Ok(), port.register("acc-1", false, 11))
        assertEquals(BaresipNativePort.Result.Ok(), port.register("acc-1", true, 12))
        assertEquals(BaresipNativePort.Result.Ok(), port.updateAccount(account()))
        assertEquals(BaresipNativePort.Result.Ok(), port.removeAccount("acc-1"))
        assertEquals(listOf("acc-1" to false, "acc-1" to true), bridge.registered)
        assertEquals(1, bridge.addCount)
        assertEquals(1, bridge.updateCount)
        assertEquals(1, bridge.removeCount)
        // After removal the account is unknown: explicit error, no bridge call.
        assertTrue(port.register("acc-1", false, 13) is BaresipNativePort.Result.Error)
        assertEquals(2, bridge.registerCount)
    }

    // Issue #44 peer-proof defect B: concurrent initialize() calls race
    // the lazy load. Single-flight: library loads exactly once.
    @Test
    fun concurrentInitializeLoadsLibraryOnce() {
        val bridge = FakeBridge()
        val loadCount = java.util.concurrent.atomic.AtomicInteger(0)
        val port = NativeBaresipPort({
            loadCount.incrementAndGet()
            Thread.sleep(30)
        }) { bridge }
        val results = java.util.Collections.synchronizedList(mutableListOf<BaresipNativePort.Result>())
        val threads = (1..4).map {
            Thread { results += port.initialize(BaresipNativePort.Config()) }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1, loadCount.get())
        assertTrue(results.all { it == BaresipNativePort.Result.Ok() })
    }

    // Issue #44 soak bug (product-lead): a FAILED native update must leave
    // port/native state consistent. The shim's update is atomic-in-effect
    // (alloc-new-then-swap: old account intact on failure), so keeping the
    // id in accountIds on error is correct — register/remove after a
    // failed update must behave exactly as if the update never happened.
    @Test
    fun failedUpdateLeavesAccountLiveAndConsistent() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(account()))
        assertEquals(BaresipNativePort.Result.Ok(), port.register("acc-1", false, 11))

        bridge.updateCode = 22 // EINVAL: shim-side create failure, old intact
        val failed = port.updateAccount(account())
        assertEquals(22, (failed as BaresipNativePort.Result.Error).code)

        // Account still tracked and operable after the failed update.
        assertEquals(BaresipNativePort.Result.Ok(), port.register("acc-1", true, 12))
        bridge.updateCode = 0
        assertEquals(BaresipNativePort.Result.Ok(), port.updateAccount(account()))
        assertEquals(BaresipNativePort.Result.Ok(), port.removeAccount("acc-1"))
        assertTrue(port.register("acc-1", false, 13) is BaresipNativePort.Result.Error)
    }

    // ENOENT from the shim means "no such native account" (concurrent
    // removal): the port must heal by forgetting the id, not keep it.
    @Test
    fun enoentUpdateForgetsId() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(account()))
        bridge.updateCode = 2 // ENOENT
        val failed = port.updateAccount(account())
        assertEquals(2, (failed as BaresipNativePort.Result.Error).code)
        // Id forgotten: register/remove now fail as unknown, no bridge call.
        val registersBefore = bridge.registerCount
        assertTrue(port.register("acc-1", false, 11) is BaresipNativePort.Result.Error)
        assertEquals(registersBefore, bridge.registerCount)
    }

    @Test
    fun deniedRegistrationSurfacesNativeCode() {
        val bridge = FakeBridge(registerCode = 403)
        val port = loadedPort(bridge)
        port.addAccount(account())
        assertEquals(
            BaresipNativePort.Result.Error(403, "register failed"),
            port.register("acc-1", false, 1),
        )
    }

    @Test
    fun nativeRegistrationEventForwardsThroughAttachedListener() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        val events = mutableListOf<BaresipNativePort.Event>()
        port.setEventListener { events += it }
        bridge.listener?.invoke(
            BaresipNativePort.Event.Registration("acc-1", 7, RegistrationState.REGISTERED),
        )
        assertEquals(1, events.size)
        assertEquals(7, (events.single() as BaresipNativePort.Event.Registration).attemptId)
    }

    @Test
    fun initializeIsIdempotentAndShutdownAllowsReinitialize() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertEquals(BaresipNativePort.Result.Ok(), port.initialize(BaresipNativePort.Config()))
        assertEquals(1, bridge.initCount)
        port.shutdown()
        assertEquals(1, bridge.shutdownCount)
        assertTrue(port.register("acc-1", false, 1) is BaresipNativePort.Result.Error)
        assertEquals(BaresipNativePort.Result.Ok(), port.initialize(BaresipNativePort.Config()))
        assertEquals(2, bridge.initCount)
    }

    // ---- capabilities from the loaded implementation ----

    @Test
    fun capabilitiesComeFromLoadedBridgeMask() {
        val bridge = FakeBridge(
            mask = NativeBaresipPort.CAP_TLS or NativeBaresipPort.CAP_SRTP,
        )
        val port = loadedPort(bridge)
        val caps = port.capabilities()
        assertTrue(caps.tls)
        assertTrue(caps.srtp)
        assertFalse(caps.video)
        assertFalse(caps.dtls)
        assertFalse(caps.turnRelay)
    }

    // ---- unsupported settings rejected before any bridge/network call ----

    @Test
    fun tlsAccountRejectedWhenBuildHasNoTls() {
        val bridge = FakeBridge(mask = NativeBaresipPort.CAP_SRTP)
        val port = loadedPort(bridge)
        val result = port.addAccount(account())
        assertEquals(
            NativeBaresipPort.ERROR_UNSUPPORTED_SETTING,
            (result as BaresipNativePort.Result.Error).code,
        )
        assertEquals(0, bridge.addCount)
    }

    // Issue #51 remainder 5: tlsServerName is consumed at preflight. For
    // direct TLS it must name the dialed route host (libre verifies the
    // connection host); mismatches/blanks never reach the bridge.
    @Test
    fun tlsServerNameMismatchOrBlankRefusedBeforeNetwork() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        val mismatch = port.addAccount(account().copy(tlsServerName = "other.example.com"))
        assertEquals(
            NativeBaresipPort.ERROR_UNSUPPORTED_SETTING,
            (mismatch as BaresipNativePort.Result.Error).code,
        )
        val blankName = port.addAccount(account().copy(tlsServerName = "  "))
        assertEquals(
            NativeBaresipPort.ERROR_UNSUPPORTED_SETTING,
            (blankName as BaresipNativePort.Result.Error).code,
        )
        assertTrue(
            port.addAccount(account().copy(routeHostBare = " "))
                is BaresipNativePort.Result.Error,
        )
        assertEquals(0, bridge.addCount)

        // Bracket/case variants of the same host are the same name.
        val bracketed = account(routeHostBare = "[2001:db8::1]")
            .copy(tlsServerName = "2001:DB8::1")
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(bracketed))
        assertEquals(1, bridge.addCount)

        // Reverse variant: bracketed name vs bare IPv6 route host.
        val reverseBracketed = account(routeHostBare = "2001:db8::2")
            .copy(id = "acc-3", tlsServerName = "[2001:db8::2]")
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(reverseBracketed))
        assertEquals(2, bridge.addCount)

        // The same gate applies on updateAccount, before any bridge call.
        val badUpdate = port.updateAccount(
            account().copy(tlsServerName = "other.example.com"),
        )
        assertEquals(
            NativeBaresipPort.ERROR_UNSUPPORTED_SETTING,
            (badUpdate as BaresipNativePort.Result.Error).code,
        )
        assertEquals(0, bridge.updateCount)
    }

    @Test
    fun loopbackAndPlainLegsDoNotGateOnTlsServerName() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        // Loopback plugin leg: plaintext TCP to 127.0.0.1; tlsServerName
        // keeps the remote route host for the plugin, which owns TLS.
        val loopback = account(transport = SipTransport.TCP).copy(
            routeHostBare = "127.0.0.1",
            routePort = 5099,
            port = 5099,
            tlsServerName = "registrar.example.com",
        )
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(loopback))
        // Plain UDP carries no TLS name at all.
        val plain = account(
            transport = SipTransport.UDP,
            mediaEncryption = SipMediaEncryption.NONE,
            mandatory = false,
        ).copy(id = "acc-2", tlsServerName = "anything.example.com")
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(plain))
        assertEquals(2, bridge.addCount)
    }

    @Test
    fun mandatoryEncryptionSettingsRejectedBeforeNetwork() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertTrue(
            port.addAccount(
                account(mediaEncryption = SipMediaEncryption.NONE, mandatory = true),
            ) is BaresipNativePort.Result.Error,
        )
        assertTrue(
            port.addAccount(
                account(transport = SipTransport.UDP, mandatory = true),
            ) is BaresipNativePort.Result.Error,
        )
        assertTrue(
            port.addAccount(
                account(mediaEncryption = SipMediaEncryption.DTLS),
            ) is BaresipNativePort.Result.Error,
        )
        assertEquals(0, bridge.addCount)
    }

    @Test
    fun relayProxyAndRelayOnlySettingsRejectedBeforeNetwork() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertTrue(port.addAccount(account(requiresRelay = true)) is BaresipNativePort.Result.Error)
        assertTrue(
            port.addAccount(account(proxyType = SignalingProxyType.SOCKS5)) is BaresipNativePort.Result.Error,
        )
        assertTrue(
            port.addAccount(account(relayPolicy = MediaRelayPolicy.RELAY_ONLY)) is BaresipNativePort.Result.Error,
        )
        assertEquals(0, bridge.addCount)
    }

    @Test
    fun loopbackPluginTcpWithMandatorySrtpPassesPreflightWhileDirectTcpRefuses() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        val loopbackAccount = account(
            transport = SipTransport.TCP,
            mediaEncryption = SipMediaEncryption.SRTP,
            mandatory = true,
        ).copy(
            routeHostBare = "127.0.0.1",
            routePort = 5099,
            port = 5099,
        )
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(loopbackAccount))
        assertEquals(1, bridge.addCount)

        val directTcpMandatory = account(
            transport = SipTransport.TCP,
            mediaEncryption = SipMediaEncryption.SRTP,
            mandatory = true,
        ).copy(routeHostBare = "example.com", routePort = 5060, port = 5060)
        assertTrue(port.addAccount(directTcpMandatory) is BaresipNativePort.Result.Error)
        assertEquals(1, bridge.addCount)
    }

    // ---- unimplemented operations are explicit, never silent Ok ----

    @Test
    fun unimplementedOperationsReturnExplicitUnsupported() {
        val port = loadedPort(FakeBridge())
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL),
            port.makeCall("acc-1", "sip:bob@example.com", false),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.VIDEO_CALL),
            port.makeCall("acc-1", "sip:bob@example.com", true),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.HOLD),
            port.hold("c1", true),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.REINVITE),
            port.reinviteCall("c1"),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.DTMF),
            port.sendDtmf("c1", '1'),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.SIP_MESSAGE),
            port.sendMessage("acc-1", "sip:bob@example.com", "hi"),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_ROUTE),
            port.setAudioRoute(AudioRoute.SPEAKER),
        )
        assertEquals(BaresipNativePort.DialogState.Unknown, port.dialogState("c1", 1))
        assertTrue(port.audioCodecs().isEmpty())
        assertTrue(port.availableRoutes().isEmpty())
        assertNull(port.callStats("c1"))
    }

    // ---- engine-level repeated startup after failed initialization ----

    @Test
    fun engineRetriesInitializationAfterFailureInsteadOfCachingIt() {
        val fake = FakeBaresipPort()
        fake.initResult = BaresipNativePort.Result.Error(-4301, "baresip native library unavailable")
        val listener = RecordingVoipListener()
        val engine = BaresipSipEngine(fake, listener)
        val sipAccount = SipAccount(
            id = "acc-1",
            displayName = "Alice",
            username = "alice",
            password = "secret",
            domain = "example.com",
            port = 5061,
            transport = SipTransport.TLS,
            mediaEncryption = SipMediaEncryption.SRTP,
            mediaEncryptionMandatory = true,
            enabled = true,
        )
        engine.syncAccounts(listOf(sipAccount))
        assertEquals(1, fake.initCount)
        assertEquals(0, fake.added.size)
        assertEquals(
            RegistrationState.ERROR,
            listener.registrations.last().state,
        )
        // Library staged later: the same engine instance must retry, not
        // replay the cached failure.
        fake.initResult = BaresipNativePort.Result.Ok()
        engine.syncAccounts(listOf(sipAccount))
        assertEquals(2, fake.initCount)
        assertEquals(1, fake.added.size)
        assertEquals(1, fake.registered.size)
    }
}
