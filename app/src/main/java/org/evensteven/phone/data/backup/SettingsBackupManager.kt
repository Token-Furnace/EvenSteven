package org.evensteven.phone.data.backup

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.data.SettingsRepository
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SipAccountRepository
import org.evensteven.phone.service.SipForegroundService
import org.json.JSONObject

/** What a restore brought back, shown to the user afterwards. */
data class RestoreSummary(
    val lines: Int,
    val tailscaleSettings: Boolean,
    val tailscaleSignIn: Boolean,
    val preferences: Int,
    val credentialsIncluded: Boolean,
)

/**
 * Settings backup and restore (issue #783). One file: all preferences, every SIP line and the
 * Built-in Tailscale settings and each line's ring settings; with a passphrase also every credential (line passwords,
 * Tailscale auth key, tokens). Credentials are re-encrypted under this install's Keystore key
 * on restore. Tailscale node state is not copied: the saved auth key signs the node in again.
 */
class SettingsBackupManager(
    private val settings: SettingsRepository,
    private val sip: SipAccountRepository,
    private val ring: RingSettingsRepository,
    private val sims: SimRepository,
) {
    /** Builds the file bytes. A non-empty [passphrase] encrypts everything including credentials; otherwise credentials are left out. */
    fun createBackup(passphrase: CharArray?): ByteArray {
        val withCredentials = passphrase != null && passphrase.isNotEmpty()
        val payload = JSONObject()
            .put("createdAt", System.currentTimeMillis())
            .put("prefs", settings.exportPrefs())
            .put("sip", sip.exportSnapshot(includeCredentials = withCredentials))
            .put("ring", ring.exportBackup(includeSimHandles = withCredentials))
        if (withCredentials) payload.put("simNames", sims.exportCustomNames())
        return if (withCredentials) SettingsBackupCodec.encrypt(payload, passphrase!!) else SettingsBackupCodec.plain(payload)
    }

    fun needsPassphrase(file: ByteArray): Boolean = SettingsBackupCodec.isEncrypted(file)

    /**
     * Decrypts and applies [file]. Everything is decrypted and validated before the first
     * write, so a wrong passphrase or damaged file changes nothing (throws [BackupException]).
     */
    fun restore(file: ByteArray, passphrase: CharArray?): RestoreSummary {
        val payload = SettingsBackupCodec.decrypt(file, passphrase)
        val prefs = payload.optJSONObject("prefs")
        val sipPart = payload.optJSONObject("sip")
        if (prefs == null || sipPart == null || !settings.canRestorePrefs(prefs)) {
            throw BackupException(BackupFailure.DAMAGED)
        }
        // Optional parts: absent in older backups and (SIM names) in files without a passphrase.
        val ringPart = payload.optJSONObject("ring")
        val simNames = payload.optJSONObject("simNames")
        if (ringPart?.let(ring::canRestoreBackup) == false || simNames?.let(sims::canRestoreCustomNames) == false) {
            throw BackupException(BackupFailure.DAMAGED)
        }
        if (!sip.restoreSnapshot(sipPart)) throw BackupException(BackupFailure.DAMAGED)
        if (!settings.restorePrefs(prefs)) throw BackupException(BackupFailure.DAMAGED)
        ringPart?.let(ring::restoreBackup)
        simNames?.let(sims::restoreCustomNames)
        val cred = sipPart.optJSONObject("credentials")
        val s = settings.current
        return RestoreSummary(
            lines = sipPart.optJSONArray("sipAccounts")?.length() ?: 0,
            tailscaleSettings = s.embeddedTailscaleEnabled || s.embeddedTailscaleControlUrl.isNotBlank() ||
                prefs.optJSONObject("settings")?.has("embedded_ts_hostname") == true,
            tailscaleSignIn = cred?.optString("tailscaleAuthKey").orEmpty().isNotEmpty(),
            preferences = (prefs.optJSONObject("settings")?.length() ?: 0) + (prefs.optJSONObject("smsScreening")?.length() ?: 0),
            credentialsIncluded = cred != null,
        )
    }

    companion object {
        fun forApp(app: EvenStevenApp) = SettingsBackupManager(
            app.settingsRepository, app.sipAccountRepository, app.ringSettingsRepository, app.simRepository)

        /** Restarts SIP registration and Built-in Tailscale from the restored state. */
        fun restartServices(context: Context, app: EvenStevenApp) {
            val accounts = app.sipAccountRepository.getAccounts()
            if (accounts.any { it.enabled } || app.settingsRepository.current.embeddedTailscaleEnabled) {
                SipForegroundService.start(context)
            }
            app.embeddedTailscaleManager.restartIfEnabled()
            app.callCoordinator.syncSipAccounts(accounts)
        }
    }
}
