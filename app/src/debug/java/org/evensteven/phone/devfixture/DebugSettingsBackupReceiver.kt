package org.evensteven.phone.devfixture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.backup.BackupException
import org.evensteven.phone.data.backup.SettingsBackupManager
import org.evensteven.phone.model.DialpadSkin
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.ThemeMode
import java.io.File
import java.security.MessageDigest

/**
 * DEBUG BUILDS ONLY (declared in src/debug): lets tooling export and import a settings backup
 * without tapping, for emulator proof of issue #22. Files live in this app's filesDir and are
 * reached with `run-as`; the name may not contain a path separator. Result: ordered-broadcast
 * result data "OK ..." or "FAIL CODE", also logged under tag SettingsBackupDebug (never the passphrase).
 *
 *   am broadcast -n org.evensteven.phone/org.evensteven.phone.devfixture.DebugSettingsBackupReceiver \
 *     -a org.evensteven.phone.debug.SETTINGS_EXPORT --es file backup.json --es passphrase PHRASE
 *   ... -a org.evensteven.phone.debug.SETTINGS_IMPORT --es file backup.json --es passphrase PHRASE
 */
class DebugSettingsBackupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val name = intent.getStringExtra("file").orEmpty()
        val pass = intent.getStringExtra("passphrase")?.takeIf { it.isNotEmpty() }?.toCharArray()
        val action = intent.action
        val pending = goAsync()
        Thread {
            val result = try {
                val needsFile = action == ACTION_EXPORT || action == ACTION_IMPORT
                require(!needsFile || (name.isNotEmpty() && '/' !in name && ".." !in name)) { "bad file name" }
                val file = File(context.filesDir, name.ifEmpty { "unused" })
                val app = EvenStevenApp.instance
                val manager = SettingsBackupManager.forApp(app)
                when (action) {
                    ACTION_EXPORT -> {
                        val bytes = runBlocking { manager.createBackup(pass) }
                        file.writeBytes(bytes)
                        "OK exported bytes=${bytes.size} encrypted=${pass != null}"
                    }
                    ACTION_IMPORT -> {
                        val s = runBlocking { manager.restore(file.readBytes(), pass) }
                        SettingsBackupManager.restartServices(
                            context, app, restartTailscale = !s.tailscaleNodeStateIncluded)
                        "OK imported lines=${s.lines} tsSignIn=${s.tailscaleSignIn} tsNode=${s.tailscaleNodeStateIncluded} prefs=${s.preferences} credentials=${s.credentialsIncluded} texts=${s.texts ?: "-"} pictures=${s.pictures ?: "-"} historyFailed=${s.historyFailed}"
                    }
                    ACTION_SEED -> {
                        // FAKE test values only, passed by the proof tooling.
                        app.sipAccountRepository.saveAccount(
                            SipAccount(
                                id = "proof-line", displayName = "Proof Line", username = "1000",
                                password = intent.getStringExtra("sipPassword").orEmpty(),
                                domain = "pbx.example.invalid", enabled = true,
                            )
                        )
                        app.sipAccountRepository.setTailscaleAuthKey(intent.getStringExtra("tsKey").orEmpty())
                        app.settingsRepository.setEmbeddedTailscaleConfig("proof-node", "https://headscale.example.invalid")
                        app.settingsRepository.setThemeMode(ThemeMode.DARK)
                        app.settingsRepository.setDialpadSkin(DialpadSkin.values().last())
                        SettingsBackupManager.restartServices(context, app)
                        "OK seeded"
                    }
                    ACTION_STATE -> state(app)
                    else -> "FAIL UNKNOWN_ACTION"
                }
            } catch (e: BackupException) {
                "FAIL ${e.failure}"
            } catch (e: Exception) {
                "FAIL ${e.javaClass.simpleName}"
            }
            Log.i("SettingsBackupDebug", result)
            pending.setResultData(result)
            pending.finish()
        }.start()
    }

    /** One comparable line: digests only, never the secrets themselves. */
    private fun state(app: EvenStevenApp): String {
        fun d(v: String) = if (v.isEmpty()) "-" else MessageDigest.getInstance("SHA-256").digest(v.toByteArray())
            .take(4).joinToString("") { "%02x".format(it) }
        val accounts = app.sipAccountRepository.getAccounts()
        val st = app.settingsRepository.current
        val statuses = app.callCoordinator.accountStatuses.value
        val nodeState = runBlocking { app.embeddedTailscaleManager.readNodeStateForBackup() }
        val tsNode = nodeState?.let {
            MessageDigest.getInstance("SHA-256").digest(it).take(4).joinToString("") { b -> "%02x".format(b) }
        } ?: "-"
        nodeState?.fill(0)
        return "STATE lines=" + accounts.joinToString(",") { "${it.id}:${it.domain}:${it.username}:pw=${d(it.password)}:enabled=${it.enabled}" }.ifEmpty { "none" } +
            " tsKey=" + d(app.sipAccountRepository.getTailscaleAuthKey()) + " tsNode=" + tsNode + " tsHost=" + st.embeddedTailscaleHostname +
            " tsControl=" + st.embeddedTailscaleControlUrl + " theme=" + st.themeMode + " skin=" + st.dialpadSkin +
            " reg=" + statuses.entries.joinToString(",") { "${it.key}:${it.value.state}" }.ifEmpty { "none" }
    }

    companion object {
        const val ACTION_SEED = "org.evensteven.phone.debug.SETTINGS_SEED"
        const val ACTION_STATE = "org.evensteven.phone.debug.SETTINGS_STATE"
        const val ACTION_EXPORT = "org.evensteven.phone.debug.SETTINGS_EXPORT"
        const val ACTION_IMPORT = "org.evensteven.phone.debug.SETTINGS_IMPORT"
    }
}
