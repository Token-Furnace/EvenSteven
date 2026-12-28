package org.evensteven.phone.service

import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.TelecomManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.evensteven.phone.data.AppSettings
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimInventory
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SimStatus
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.data.UnifiedCallLogRepository
import org.evensteven.phone.model.*
import org.evensteven.phone.service.Step.*
import org.evensteven.phone.sip.EngineBinding
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.telecom.CellularCallManager
import org.evensteven.phone.telecom.CellularCallsSnapshot
import org.evensteven.phone.telecom.VoipConnection
import org.junit.Test
import org.mockito.Mockito.*

@OptIn(ExperimentalCoroutinesApi::class)
class CallInterleavingTest {
    @Test fun interleavings() {
        val clock = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(clock))
        try {
            mockStatic(SystemClock::class.java).use { time ->
                time.`when`<Long> { SystemClock.elapsedRealtime() }.thenAnswer { 1_000L + clock.currentTime }
                mockStatic(Looper::class.java).use {
                    mockConstruction(Handler::class.java).use {
                        mockConstruction(IncomingRingController::class.java).use { search(clock) }
                    }
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun search(clock: TestCoroutineScheduler) {
        val findings = mutableMapOf<String, List<Step>>()
        for (seed in listOf(1580L, 1355L, 1230L, 1330L)) {
            for (script in scripts(seed)) {
                val failure = replay(clock, script) ?: continue
                check(failure != "invalid") { "Infeasible generated script $script" }
                findings.getOrPut(failure) {
                    val minimal = shrink(script) { replay(clock, it) == failure }
                    println("seed=$seed $failure $minimal")
                    minimal
                }
            }
        }
        check(findings.isEmpty()) { findings.toString() }
    }

    private fun replay(clock: TestCoroutineScheduler, script: List<Step>): String? {
        val sim = MutableStateFlow(CellularCallsSnapshot())
        mockConstruction(CellularCallManager::class.java) { m, _ ->
            `when`(m.snapshot).thenReturn(sim)
            `when`(m.simCallAnsweredOrActive()).thenAnswer { sim.value.primary?.phase == CallPhase.ACTIVE }
            `when`(m.simCallRingingOrUnanswered()).thenAnswer { sim.value.primary?.phase == CallPhase.INCOMING }
        }.use {
            val run = Run(clock, sim)
            try {
                for (step in script) {
                    if (!run.apply(step)) return "invalid"
                    run.violation(step)?.let { return it }
                }
                return null
            } finally {
                run.close()
            }
        }
    }

    private class Run(val clock: TestCoroutineScheduler, val sim: MutableStateFlow<CellularCallsSnapshot>) {
        private val context = mock(Context::class.java)
        private val connectivity = mock(ConnectivityManager::class.java)
        private val network = mock(Network::class.java)
        private var online = true
        private var muted = false
        private var wantMute = false
        private var paused = false
        private var pending: Boolean? = null
        private var answer: Step? = null
        private var parked = false
        private var simHeld = false
        private var localEnd = false
        private var ended = false
        private val sent = mutableListOf<String>()
        private var key = "sip-A"
        private val dialogs = mutableSetOf<String>()
        private var engine = newEngine()
        private val sut = coordinator()
        private var listener = bind()
        private var retired: EngineBinding? = null
        private lateinit var connection: VoipConnection

        private fun field(name: String) = sut.javaClass.getDeclaredField(name).apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        private val connections get() = field("sipConnections").get(sut) as MutableMap<String, VoipConnection>
        @Suppress("UNCHECKED_CAST")
        private val active get() = field("_sipActiveCall").get(sut) as MutableStateFlow<UnifiedCallInfo?>

        // Kotlin exposes both getAccounts() and the accounts getter with the same
        // JVM parameters. Mockito dispatches both to the List-returning method.
        private class NoAccounts : List<SipAccount> by emptyList(),
            StateFlow<List<SipAccount>> by MutableStateFlow(emptyList<SipAccount>())

        private fun coordinator(): UnifiedCallCoordinator {
            val telecom = mock(TelecomManager::class.java)
            val notifications = mock(NotificationManager::class.java)
            val caps = mock(NetworkCapabilities::class.java)
            `when`(context.applicationContext).thenReturn(context)
            `when`(context.getSystemService(Context.TELECOM_SERVICE)).thenReturn(telecom)
            `when`(context.getSystemService(Context.NOTIFICATION_SERVICE)).thenReturn(notifications)
            `when`(context.getSystemService(Context.CONNECTIVITY_SERVICE)).thenReturn(connectivity)
            `when`(connectivity.allNetworks).thenAnswer { if (online) arrayOf(network) else emptyArray<Network>() }
            `when`(connectivity.getNetworkCapabilities(network)).thenReturn(caps)
            `when`(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(true)
            val sims = mock(SimRepository::class.java)
            `when`(sims.inventory).thenReturn(MutableStateFlow(SimInventory(SimStatus.EMPTY)))
            val accounts = mock(SipAccountRepository::class.java)
            doReturn(NoAccounts()).`when`(accounts).accounts
            val settings = mock(SettingsRepository::class.java)
            `when`(settings.settings).thenReturn(MutableStateFlow(AppSettings()))
            `when`(settings.current).thenReturn(AppSettings())
            return UnifiedCallCoordinator(context, sims, accounts, settings,
                mock(RingSettingsRepository::class.java), mock(UnifiedCallLogRepository::class.java),
                mock(NothingGlyphManager::class.java), captionsSupported = { false })
        }

        private fun newEngine() = mock(SipEngine::class.java) { call ->
            val id = call.arguments.firstOrNull() as? String
            when (call.method.name) {
                "setMute" -> { muted = call.getArgument(0); null }
                "hasCall", "isLiveIncomingCall" -> id in dialogs
                "setHold" -> {
                    val hold = call.getArgument<Boolean>(1)
                    val accept = id in dialogs && paused != hold && pending == null
                    if (accept) pending = hold
                    accept
                }
                "hangup" -> {
                    if (online && id != null && id in dialogs) sent.add(id)
                    id in dialogs
                }
                "shutdown" -> true
                else -> RETURNS_DEFAULTS.answer(call)
            }
        }

        private fun bind(): EngineBinding {
            val instance = engine
            field("engine").set(sut, instance)
            return EngineBinding(sut) { field("engine").get(sut) === instance }
        }

        init {
            // Do not start the unrelated contacts IO collector on the host.
            (field("contactNameJob").get(sut) as Job).cancel()
            listener.onRegistrationChanged(AccountStatus("line", RegistrationState.REGISTERED, answered = true))
            clock.runCurrent()
        }

        private fun startSip(incoming: Boolean) {
            dialogs.add(key)
            connection = mock(VoipConnection::class.java)
            `when`(connection.sipCallId).thenReturn(key)
            `when`(connection.accountId).thenReturn("line")
            `when`(connection.isIncoming).thenReturn(incoming)
            doAnswer { parked = true; null }.`when`(connection).setOnHold()
            doAnswer {
                parked = false
                if (sim.value.primary?.phase == CallPhase.ACTIVE) simHeld = true
                null
            }.`when`(connection).setActive()
            val call = UnifiedCallInfo(key, CallTransportType.SIP, CallLineId.Sip("line"),
                "line", "5550100", "caller", isIncoming = incoming,
                phase = if (incoming) CallPhase.INCOMING else CallPhase.DIALING)
            active.value = call
            if (incoming) {
                check(sut.acceptIncomingConnection(key, connection))
                active.value = checkNotNull(SipCallTransitions.answer(call, key, false))
            } else connections[key] = connection
            active.value = checkNotNull(SipCallTransitions.connected(active.value, key, "opus",
                clock.currentTime + 1, AudioRoute.EARPIECE, setOf(AudioRoute.EARPIECE)))
        }

        fun close() {
            (field("scope").get(sut) as CoroutineScope).cancel()
            clock.runCurrent()
            AnswerFlipCooldown.settle()
            for (id in listOf("sip-A", "sip-B")) PendingByeTracker().confirmDone(id)
        }

        // A deletion that breaks a precondition isn't a smaller witness.
        fun apply(step: Step): Boolean {
            val cell = sim.value.primary
            val sip = sut.sipActiveCall
            when (step) {
                SIP_IN, SIP_OUT -> {
                    if (sip != null || ended) return false
                    startSip(step == SIP_IN)
                }
                MUTE -> {
                    if (sip == null || cell != null) return false
                    sut.toggleMute()
                    sut.onInCallServiceMuteEcho()
                    `when`(connection.telecomAckedMuted).thenReturn(true)
                    wantMute = true
                }
                SIM_IN, SIM_OUT -> {
                    if (sip == null || cell != null || (step == SIM_OUT && !paused)) return false
                    sim.value = CellularCallsSnapshot(UnifiedCallInfo("sim", CallTransportType.CELLULAR,
                        CallLineId.Sim("demo", "service", "sim", 0), "sim", "5550101", "caller",
                        isIncoming = step == SIM_IN,
                        phase = if (step == SIM_IN) CallPhase.INCOMING else CallPhase.DIALING))
                }
                APP, HEADSET, CALL_KEY -> {
                    if (cell?.phase != CallPhase.INCOMING || answer != null) return false
                    answer = step
                    if (step == APP) sut.answerCurrentOrById(cell.callId, CallTransportType.CELLULAR)
                }
                TELECOM_HOLD -> {
                    if (cell?.phase != CallPhase.INCOMING || sip == null) return false
                    sut.setSipHold(key, true, connection)
                }
                FLIP -> {
                    if (answer == null || !wantMute) return false
                    sut.onInCallServiceUnmuteEcho()
                }
                MUTE_ECHO -> {
                    if (answer == null || !wantMute) return false
                    sut.onSipTelecomMuteUpdated(key, false)
                }
                SIM_ACTIVE -> {
                    if (cell == null || (cell.isIncoming && (answer == null || !parked))) return false
                    sim.value = CellularCallsSnapshot(cell.copy(phase = CallPhase.ACTIVE))
                    if (cell.isIncoming) sut.onSimCallAnsweredTransition()
                }
                HOLD, RESUME -> {
                    if (sip == null || cell != null || paused != (step == RESUME)) return false
                    sut.setSipHold(key, step == HOLD)
                }
                PAUSED, STREAMS -> {
                    val hold = step == PAUSED
                    if (sip == null || (pending != hold && !(paused && hold))) return false
                    paused = hold
                    pending = null
                    listener.onSipLocalHoldChanged(key, hold)
                }
                DELAY -> clock.advanceTimeBy(400)
                END_SIM -> {
                    if (cell == null) return false
                    sut.hangupCurrentOrById(cell.callId, CallTransportType.CELLULAR)
                    verify(sut.cellularCallManager).hangup(cell.callId)
                    sim.value = CellularCallsSnapshot()
                }
                END_SIP -> {
                    if (sip == null) return false
                    localEnd = true
                    sut.hangupCurrentOrById(key, CallTransportType.SIP)
                }
                REMOTE_END, ENDED -> {
                    if (step == REMOTE_END && sip == null || step == ENDED && !localEnd) return false
                    // A deferred offline call is still in the engine until registration.
                    if (localEnd && debt()) return true
                    listener.onCallEnded(key, "Call ended")
                    dialogs.remove(key)
                    ended = true
                }
                LOST -> {
                    if (sip == null) return false
                    online = false
                    listener.onRegistrationChanged(AccountStatus("line", RegistrationState.ERROR))
                }
                BACK -> {
                    if (online) return false
                    online = true
                }
                REGISTERED -> {
                    if (!online) return false
                    listener.onRegistrationChanged(AccountStatus("line", RegistrationState.REGISTERED, answered = true))
                }
                RESTART -> {
                    if (!ended || !sut.disposeEngine("model")) return false
                    retired = listener
                    engine = newEngine()
                    listener = bind()
                    key = "sip-B"
                    ended = false
                }
                OLD_END -> {
                    if (sip == null || retired == null) return false
                    retired!!.onCallEnded("sip-A", "Call ended")
                }
                DRAIN -> clock.advanceTimeBy(6_000)
            }
            clock.runCurrent()
            return true
        }

        private fun debt() = PendingByeTracker().hasPending(key)

        fun violation(step: Step): String? {
            val sip = sut.sipActiveCall
            val talking = sim.value.primary?.phase == CallPhase.ACTIVE
            return when {
                simHeld && talking && paused -> "both held"
                talking && sip != null && !paused && pending != true -> "two active"
                sip != null && !paused && wantMute && !muted -> "muted microphone reopened"
                !wantMute && muted -> "unexpected mute"
                sent.any { it != key } || sent.size > 1 -> "wrong or duplicate BYE"
                localEnd && !debt() && key !in sent -> "no BYE or debt"
                (ended || debt()) && sip != null -> "UI survived end"
                sip != null && (sip.callId !in dialogs || !sut.ownsSipConnection(connection)) -> "unowned UI"
                dialogs.any { it != sip?.callId && !PendingByeTracker().hasPending(it) && it !in sent } -> "orphan dialog"
                step == DRAIN && (pending != null || sip?.holdPending == true || debt() || sut.hasPendingEnd(key)) ->
                    "stuck after drain"
                else -> null
            }
        }
    }
}
