package org.evensteven.phone.service

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.telecom.TelecomManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.evensteven.phone.data.*
import org.evensteven.phone.model.*
import org.evensteven.phone.sip.SipEngine
import org.evensteven.phone.telecom.CellularCallManager
import org.evensteven.phone.telecom.CellularCallsSnapshot
import org.evensteven.phone.telecom.VoipConnection
import org.junit.Test
import org.mockito.Mockito.*

@OptIn(ExperimentalCoroutinesApi::class)
class CallInterleavingTest {
    @Test fun appAnswer() {
        val clock = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(clock))
        try {
            mockStatic(SystemClock::class.java).use { time ->
                time.`when`<Long> { SystemClock.elapsedRealtime() }.thenAnswer { 1_000L + clock.currentTime }
                mockConstruction(IncomingRingController::class.java).use {
                    val cell = MutableStateFlow(CellularCallsSnapshot())
                    mockConstruction(CellularCallManager::class.java) { m, _ ->
                        `when`(m.snapshot).thenReturn(cell)
                        `when`(m.simCallAnsweredOrActive()).thenAnswer { cell.value.primary?.phase == CallPhase.ACTIVE }
                    }.use {
                        val context = mock(Context::class.java)
                        val telecom = mock(TelecomManager::class.java)
                        val notifications = mock(NotificationManager::class.java)
                        `when`(context.applicationContext).thenReturn(context)
                        `when`(context.getSystemService(Context.TELECOM_SERVICE)).thenReturn(telecom)
                        `when`(context.getSystemService(Context.NOTIFICATION_SERVICE)).thenReturn(notifications)
                        val sims = mock(SimRepository::class.java)
                        `when`(sims.inventory).thenReturn(MutableStateFlow(SimInventory(SimStatus.EMPTY)))
                        val accounts = mock(SipAccountRepository::class.java)
                        `when`(accounts.accounts).thenReturn(MutableStateFlow(emptyList()))
                        val settings = mock(SettingsRepository::class.java)
                        `when`(settings.settings).thenReturn(MutableStateFlow(AppSettings()))
                        `when`(settings.current).thenReturn(AppSettings())
                        val sut = UnifiedCallCoordinator(context, sims, accounts, settings,
                            mock(RingSettingsRepository::class.java), mock(UnifiedCallLogRepository::class.java),
                            mock(NothingGlyphManager::class.java), captionsSupported = { false })
                        fun field(name: String) = sut.javaClass.getDeclaredField(name).apply { isAccessible = true }
                        try {
                            val engine = mock(SipEngine::class.java)
                            `when`(engine.setHold("sip", true)).thenReturn(true)
                            field("engine").set(sut, engine)
                            clock.runCurrent()
                            val sip = UnifiedCallInfo("sip", CallTransportType.SIP, CallLineId.Sip("line"),
                                "line", "5550100", "caller", isIncoming = false, phase = CallPhase.ACTIVE, connectedAtMs = 1)
                            val conn = mock(VoipConnection::class.java)
                            @Suppress("UNCHECKED_CAST")
                            (field("sipConnections").get(sut) as MutableMap<String, VoipConnection>)["sip"] = conn
                            @Suppress("UNCHECKED_CAST")
                            (field("_sipActiveCall").get(sut) as MutableStateFlow<UnifiedCallInfo?>).value = sip
                            clock.runCurrent()
                            val sim = sip.copy(callId = "sim", lineId = null, transportType = CallTransportType.CELLULAR,
                                isIncoming = true, phase = CallPhase.RINGING, connectedAtMs = 0)
                            cell.value = CellularCallsSnapshot(sim)
                            clock.runCurrent()
                            sut.answerCurrentOrById("sim", CallTransportType.CELLULAR)
                            verify(engine).setHold("sip", true)
                            check(sut.setSipHold("sip", true, conn))
                            sut.onSipLocalHoldChanged("sip", true)
                            cell.value = CellularCallsSnapshot(sim.copy(phase = CallPhase.ACTIVE))
                            clock.runCurrent()
                            check(sut.sipActiveCall?.isOnHold == true)
                            verify(conn, never()).setActive()
                        } finally {
                            (field("scope").get(sut) as CoroutineScope).cancel()
                            clock.runCurrent()
                        }
                    }
                }
            }
        } finally {
            AnswerFlipCooldown.settle()
            Dispatchers.resetMain()
        }
    }
}
