package org.evensteven.phone.voicemail

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.evensteven.voicemail.testkit.KnownBugRule
import org.evensteven.voicemail.testkit.ScriptedMailbox.Companion.voiceMail
import org.evensteven.voicemail.testkit.ScriptedMailbox.Mail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * The process can die between two writes of saved state. Here what is on disk at the moment the new
 * login is committed is copied, put back, and read by a new voicemail object, as after a restart.
 */
@RunWith(AndroidJUnit4::class)
class VoicemailRestartWindowTest {
    private val rig = VoicemailRig()
    @get:Rule val rules: TestRule = RuleChain.outerRule(KnownBugRule()).around(rig)

    private var atLoginCommit: Map<String, Any?>? = null

    private fun real(): SharedPreferences =
        rig.context.getSharedPreferences("visual_voicemail", Context.MODE_PRIVATE)

    private fun watchedContext(): Context = object : ContextWrapper(rig.context) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val prefs = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = prefs.edit()
                    var writesLogin = false
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String, value: String?): SharedPreferences.Editor {
                            if (key == "login" && value != null) writesLogin = true
                            editor.putString(key, value)
                            return this
                        }

                        override fun commit(): Boolean {
                            val ok = editor.commit()
                            if (writesLogin) atLoginCommit = prefs.all.toMap()
                            return ok
                        }
                    }
                }
            }
        }
    }

    private fun newProcess(context: Context): VisualVoicemail =
        VisualVoicemail::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }.newInstance(context)
            .also { it.line = rig.line }

    private fun drain(voicemail: VisualVoicemail) {
        val worker = VisualVoicemail::class.java.getDeclaredField("worker").apply { isAccessible = true }
        (worker.get(voicemail) as ExecutorService).submit(Callable { }).get(60, TimeUnit.SECONDS)
    }

    @Suppress("UNCHECKED_CAST")
    private fun putBack(saved: Map<String, Any?>) {
        val editor = real().edit().clear()
        for ((key, value) in saved) {
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value as Set<String>)
            }
        }
        assertTrue(editor.commit())
    }

    /** A second STATUS with a new login, after an earlier listing already succeeded. */
    @Test
    fun dyingRightAfterTheNewLoginKeepsTheNextListingReadOnly() {
        rig.server.messages[1] = Mail(voiceMail(), listOf("\\UNHEARD"))
        rig.ready()
        rig.sync()
        rig.voicemail.store.update { s -> s.copy(messages = s.messages.map { it.copy(heard = true, heardNotSent = true) }) }

        val first = newProcess(watchedContext())
        val done = CountDownLatch(1)
        first.onCarrierText(
            "STATUS",
            mapOf(
                "st" to "R", "rc" to "0", "srv" to "localhost", "ipt" to rig.server.port.toString(),
                "u" to rig.server.user, "pw" to rig.server.password,
            ),
            done::countDown,
            receivedSubId = 1,
        )
        assertTrue(done.await(60, TimeUnit.SECONDS))
        drain(first)

        putBack(checkNotNull(atLoginCommit) { "the new login was never committed" })
        rig.server.commands.clear()
        val restarted = newProcess(rig.context)
        assertEquals("localhost", restarted.store.readLogin()?.host)
        assertTrue(restarted.store.state.value.messages.single().heardNotSent)
        assertTrue("changed host must revoke consent", !restarted.store.state.value.unencryptedAccepted)
        restarted.acceptUnencrypted()
        drain(restarted)
        // Without this a restart that never reaches the server would look like a safe one.
        assertTrue("the restarted app listed the mailbox", rig.server.sent("UID ").isNotEmpty())
        assertEquals("the listing after the restart", emptyList<String>(), rig.server.sent("UID STORE"))
    }
}
