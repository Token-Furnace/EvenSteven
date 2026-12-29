package org.evensteven.phone.voicemail

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.evensteven.voicemail.omtp.ActivationReply
import org.evensteven.voicemail.testkit.ScriptedMailbox
import org.junit.Assert.assertTrue
import org.junit.rules.ExternalResource

/** One text that would have left the phone. */
data class SentText(val subId: Int, val number: String, val text: String)

/** The phone line without a line: it counts texts instead of sending them, and has the SIMs a test gives it. */
internal class FakeLine(private val real: VoicemailLine) : VoicemailLine {
    @Volatile var simList: List<Pair<Int, VoicemailCarrier>> = emptyList()
    /** Null: as it is on this device. */
    @Volatile var dialer: Boolean? = null
    @Volatile var samsung: SamsungVoicemailState? = null
    val sent = CopyOnWriteArrayList<SentText>()
    val filters = CopyOnWriteArrayList<Int>()

    override fun sims() = simList
    override fun carrier(subId: Int) = simList.firstOrNull { it.first == subId }?.second
    override fun providerName(subId: Int) = "Provider $subId"
    override fun isDefaultDialer() = dialer ?: real.isDefaultDialer()
    override fun samsungVoicemail() = samsung ?: real.samsungVoicemail()
    override fun setFilter(subId: Int, carrier: VoicemailCarrier) { filters += subId }
    override fun clearFilter(subId: Int) = Unit
    override fun sendText(subId: Int, number: String, text: String, sent: Intent) {
        this.sent += SentText(subId, number, text)
    }
}

/**
 * The app's real voicemail object against a mailbox on the device's loopback address. Every test
 * starts and ends with voicemail off and nothing saved.
 */
class VoicemailRig : ExternalResource() {
    val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    val voicemail: VisualVoicemail get() = VisualVoicemail.get(context)
    val state: VoicemailState get() = voicemail.store.state.value
    lateinit var server: ScriptedMailbox

    /** Stands in for the phone line in every test, before anything else happens. */
    internal lateinit var line: FakeLine

    override fun before() {
        line = FakeLine(AndroidVoicemailLine(context))
        voicemail.line = line
        server = ScriptedMailbox()
        reset()
    }

    override fun after() {
        server.close()
        reset()
        voicemail.line = AndroidVoicemailLine(context)
    }

    private fun reset() {
        voicemail.forget(state.subscriptionId)
        drain()
    }

    /** Waits until the voicemail thread has finished everything queued so far. */
    fun drain() {
        val field = VisualVoicemail::class.java.getDeclaredField("worker").apply { isAccessible = true }
        (field.get(voicemail) as ExecutorService).submit(Callable { }).get(60, TimeUnit.SECONDS)
    }

    fun login(password: String = server.password) =
        ActivationReply.Ready("127.0.0.1", server.port, server.user, password)

    /** Turned on and provisioned, as after a Ready STATUS and its first listing. */
    fun ready(unencryptedAccepted: Boolean = true, password: String = server.password) {
        assertTrue(voicemail.store.saveLogin(login(password)))
        voicemail.store.update {
            it.copy(subscriptionId = 1, phase = VoicemailPhase.READY, unencryptedAccepted = unencryptedAccepted)
        }
    }

    fun waiting() = voicemail.store.update {
        it.copy(subscriptionId = 1, phase = VoicemailPhase.WAITING_FOR_CARRIER, unencryptedAccepted = false)
    }

    fun sync() {
        voicemail.refresh()
        drain()
    }

    /** The app names a message by its key; the tests by its number at the server. */
    private fun keyOf(uid: Long) = state.messages.firstOrNull { it.uid == uid }?.key ?: "no such message"

    fun requestDelete(uid: Long) = voicemail.requestDelete(keyOf(uid))

    fun markHeard(uid: Long) = voicemail.markHeard(keyOf(uid))

    /** Deletes and waits past the undo time. */
    fun delete(uid: Long) {
        requestDelete(uid)
        Thread.sleep(5_500)
        drain()
    }

    fun text(event: String?, fields: Map<String, String>, receivedSubId: Int = 1) {
        val done = CountDownLatch(1)
        voicemail.onCarrierText(event, fields, done::countDown, receivedSubId)
        assertTrue("done was never called", done.await(60, TimeUnit.SECONDS))
    }

    fun status(st: String = "R", rc: String = "0", extra: Map<String, String> = emptyMap()) = text(
        "STATUS",
        mapOf(
            "st" to st, "rc" to rc, "srv" to "127.0.0.1", "ipt" to server.port.toString(),
            "u" to server.user, "pw" to server.password,
        ) + extra,
    )

    fun notice() {
        val done = CountDownLatch(1)
        voicemail.onMailboxNotice(done::countDown)
        assertTrue(done.await(60, TimeUnit.SECONDS))
    }

    fun enabled(component: Class<*>): Boolean =
        context.packageManager.getComponentEnabledSetting(ComponentName(context, component)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun enable(on: Boolean) {
        for (part in listOf(CarrierVoicemailService::class.java, CarrierDataTextReceiver::class.java)) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, part),
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    fun shell(command: String): String {
        val pipe = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(pipe).use { it.readBytes().decodeToString() }
    }
}
