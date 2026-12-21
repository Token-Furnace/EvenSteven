package org.evensteven.phone.lab

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.EvenStevenApp

/**
 * #845: adb-only control of lab file audio, declared in the DEBUG manifest
 * only (release builds have no such component).
 *
 * ```
 * adb shell am broadcast -a org.evensteven.phone.LAB_SET_AUDIO \
 *   --es account_id <uuid|sip-user> \
 *   --es src_path /data/user/0/org.evensteven.phone/files/lab-audio/source.wav \
 *   --ez loop true \
 *   --es record_path /data/user/0/org.evensteven.phone/files/lab-audio/downlink.wav
 * adb shell am broadcast -a org.evensteven.phone.LAB_CLEAR_AUDIO [--es account_id ...]
 * adb logcat -s EvenStevenLabAudio
 * ```
 *
 * Paths are canonicalized and must stay inside the app files dir; the
 * account selector must name exactly one provisioned SIP account. Every
 * verdict is logged as one `lab_audio_cmd` line.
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
        }
    }

    private fun onSet(context: Context, accounts: List<LabAccountRef>, intent: Intent) {
        val selector = intent.getStringExtra(EXTRA_ACCOUNT_ID).orEmpty()
        val source = intent.getStringExtra(EXTRA_SRC_PATH).orEmpty()
        val loop = intent.getBooleanExtra(EXTRA_LOOP, true)
        val record = intent.getStringExtra(EXTRA_RECORD_PATH)?.takeIf { it.isNotBlank() }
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
                    "record=${result.config.recordPath ?: "-"} accepted=true"
            )
            is LabAudioCommandResult.Rejected -> Log.i(
                TAG,
                "lab_audio_cmd set account=$selector src=$source " +
                    "accepted=false reason=${result.reason.name}"
            )
        }
    }

    private fun onClear(accounts: List<LabAccountRef>, intent: Intent) {
        val selector = intent.getStringExtra(EXTRA_ACCOUNT_ID)
        LabAudioRegistry.clear(selector, accounts)
        Log.i(
            TAG,
            "lab_audio_cmd clear account=${selector ?: "*"} accepted=true"
        )
    }

    companion object {
        const val TAG = "EvenStevenLabAudio"
        const val ACTION_SET = "org.evensteven.phone.LAB_SET_AUDIO"
        const val ACTION_CLEAR = "org.evensteven.phone.LAB_CLEAR_AUDIO"
        const val EXTRA_ACCOUNT_ID = "account_id"
        const val EXTRA_SRC_PATH = "src_path"
        const val EXTRA_LOOP = "loop"
        const val EXTRA_RECORD_PATH = "record_path"
    }
}
