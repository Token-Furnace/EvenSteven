package org.evensteven.phone.lab

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.EvenStevenApp
import java.io.File
import java.util.Locale

/**
 * #845: adb-only control of lab file audio, declared in the DEBUG manifest
 * only (release builds have no such component).
 *
 * ```
 * adb shell am broadcast -a org.evensteven.phone.LAB_SET_AUDIO \
 *   --es account_id <uuid|sip-user> \
 *   --es src_path /data/user/0/org.evensteven.phone/files/lab-audio/source.wav \
 *   --ez loop true \
 *   --es record_path /data/user/0/org.evensteven.phone/files/lab-audio/downlink.wav \
 *   [--es callee 600] [--es direction outgoing] \
 *   org.evensteven.phone
 * adb shell am broadcast -a org.evensteven.phone.LAB_GET_AUDIO [--es account_id ...] org.evensteven.phone
 * adb shell am broadcast -a org.evensteven.phone.LAB_CLEAR_AUDIO [--es account_id ...] org.evensteven.phone
 * adb logcat -s EvenStevenLabAudio
 * ```
 *
 * Paths are canonicalized and must stay inside the app files dir; the
 * account selector must name exactly one provisioned SIP account. Every
 * verdict is logged as one `lab_audio_cmd` line.
 *
 * Steve's rule: lab audio is only armed for an OUTGOING call to the PBX
 * echo test 600. At adb time only what the command declares is known, so a
 * declared `callee` other than 600 or a declared direction other than
 * `outgoing` is refused here. The engine must enforce the same rule at call
 * time (a later call can be anything); see docs/LAB-WAV-AUDIO.md.
 */
class LabAudioReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // Defense in depth: the manifest entry exists only in debug builds,
        // and the registry gate refuses non-debug anyway.
        if (!BuildConfig.DEBUG) return
        val accounts = runCatching {
            (context.applicationContext as? EvenStevenApp)
                ?.sipAccountRepository
                ?.getAccounts()
                ?.map { LabAccountRef(id = it.id, username = it.username) }
        }.getOrNull().orEmpty()
        when (intent.action) {
            ACTION_SET -> onSet(context, accounts, intent)
            ACTION_CLEAR -> onClear(accounts, intent)
            ACTION_GET -> onGet(context, accounts, intent)
        }
    }

    private fun onSet(context: Context, accounts: List<LabAccountRef>, intent: Intent) {
        val selector = intent.getStringExtra(EXTRA_ACCOUNT_ID).orEmpty()
        val source = intent.getStringExtra(EXTRA_SRC_PATH).orEmpty()
        val loop = intent.getBooleanExtra(EXTRA_LOOP, true)
        val record = intent.getStringExtra(EXTRA_RECORD_PATH)?.takeIf { it.isNotBlank() }
        val calleeRaw = intent.getStringExtra(EXTRA_CALLEE)?.trim().orEmpty()
        val direction = intent.getStringExtra(EXTRA_DIRECTION)?.trim().orEmpty()
        val callee = normalizeCallee(calleeRaw)
        // Steve's rule, receiver side: refuse what the command itself makes
        // determinable. An omitted callee/direction stays unspecified here and
        // must be enforced by the engine at call time.
        if (calleeRaw.isNotEmpty() && callee != ECHO_TEST_NUMBER) {
            rejectSet(selector, source, "callee=$calleeRaw", "NOT_ECHO_600")
            return
        }
        if (direction.isNotEmpty() && !direction.equals(DIRECTION_OUTGOING, ignoreCase = true)) {
            rejectSet(selector, source, "direction=$direction", "NOT_OUTGOING")
            return
        }
        val result = LabAudioRegistry.configure(
            debugBuild = BuildConfig.DEBUG,
            filesDir = context.filesDir,
            accounts = accounts,
            accountSelector = selector,
            sourcePath = source,
            loop = loop,
            recordPath = record,
        )
        when (result) {
            is LabAudioCommandResult.Accepted -> Log.i(
                TAG,
                "lab_audio_cmd set account=${result.config.accountId} " +
                    "src=${result.config.sourcePath} loop=${result.config.loop} " +
                    "record=${result.config.recordPath ?: "-"} " +
                    "callee=${callee ?: "unspecified"} " +
                    "direction=${direction.ifEmpty { "unspecified" }} accepted=true"
            )
            is LabAudioCommandResult.Rejected -> Log.i(
                TAG,
                "lab_audio_cmd set account=$selector src=$source " +
                    "accepted=false reason=${result.reason.name}"
            )
        }
    }

    private fun rejectSet(selector: String, source: String, detail: String, reason: String) {
        Log.i(
            TAG,
            "lab_audio_cmd set account=$selector src=$source " +
                "$detail accepted=false reason=$reason"
        )
    }

    private fun onClear(accounts: List<LabAccountRef>, intent: Intent) {
        val selector = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        LabAudioRegistry.clear(selector, accounts)
        Log.i(
            TAG,
            "lab_audio_cmd clear account=${selector ?: "*"} accepted=true"
        )
    }

    /**
     * Readback for the harness: the engine-confirmed active session (if any),
     * the armed-but-not-yet-used config for one account, and the WAV files
     * currently under files/lab-audio. Configs live in memory, so after a
     * process restart only files remain.
     */
    private fun onGet(context: Context, accounts: List<LabAccountRef>, intent: Intent) {
        val selector = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        val parts = mutableListOf("lab_audio_cmd get")
        val active = LabAudioRegistry.active.value
        parts += if (active == null) {
            "active=none"
        } else {
            "active=account=${active.accountId} src=${active.sourceName} record=${active.recording}"
        }
        if (!selector.isNullOrBlank()) {
            val accountId = LabAudioGate.resolveAccountId(selector, accounts)
            if (accountId == null) {
                parts += "account=$selector resolved=-"
            } else {
                val config = LabAudioRegistry.configFor(accountId)
                parts += if (config == null) {
                    "account=$accountId armed=none"
                } else {
                    "account=$accountId armed=src=${config.sourcePath} " +
                        "loop=${config.loop} record=${config.recordPath ?: "-"}"
                }
            }
        } else {
            parts += "account=* (pass account_id to read one armed config)"
        }
        val files = File(context.filesDir, LabWav.LAB_DIR)
            .listFiles()
            ?.sortedBy { it.name }
            ?.joinToString(",") { "${it.name}:${it.length()}" }
            .orEmpty()
        parts += "files=${files.ifEmpty { "-" }}"
        Log.i(TAG, parts.joinToString(" "))
    }

    companion object {
        const val TAG = "EvenStevenLabAudio"
        const val ACTION_SET = "org.evensteven.phone.LAB_SET_AUDIO"
        const val ACTION_CLEAR = "org.evensteven.phone.LAB_CLEAR_AUDIO"
        const val ACTION_GET = "org.evensteven.phone.LAB_GET_AUDIO"
        const val EXTRA_ACCOUNT_ID = "account_id"
        const val EXTRA_SRC_PATH = "src_path"
        const val EXTRA_LOOP = "loop"
        const val EXTRA_RECORD_PATH = "record_path"
        const val EXTRA_CALLEE = "callee"
        const val EXTRA_DIRECTION = "direction"

        /** PBX echo test extension; the only callee lab audio may be armed for. */
        const val ECHO_TEST_NUMBER = "600"
        const val DIRECTION_OUTGOING = "outgoing"

        /**
         * Comparison form of a callee: lower-case, URI parameters and host
         * dropped, `tel:`/`sip:` prefixes removed, only dial digits kept.
         * `600`, `tel:600` and `sip:600@pbx;transport=tcp` all normalize to
         * `600`. Null when nothing dialable remains.
         */
        fun normalizeCallee(raw: String): String? {
            var value = raw.trim().lowercase(Locale.ROOT).substringBefore(';')
            if (value.startsWith("tel:")) value = value.removePrefix("tel:")
            if (value.startsWith("sip:")) value = value.removePrefix("sip:")
            value = value.substringBefore('@')
            val digits = value.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
            return digits.ifEmpty { null }
        }
    }
}
