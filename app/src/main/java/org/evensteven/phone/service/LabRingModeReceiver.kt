package org.evensteven.phone.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.evensteven.phone.BuildConfig
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.RingSettingsRepository
import org.evensteven.phone.ring.LabRingExpansion
import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingAccountKeys
import org.evensteven.phone.ui.ring.RingSettingsCodec
import org.evensteven.phone.ui.ring.RingTone

/**
 * Thin lab/adb hook for per-account ring settings (#844), so harnesses can
 * silence lab accounts without tapping through the UI (Steve's S20 case:
 * lab lines silent, personal line rings).
 *
 * Explicit broadcast only (no implicit-broadcast delivery), honored in DEBUG
 * builds only - a release build logs and ignores it. All work is delegated
 * to [org.evensteven.phone.data.RingSettingsRepository].
 *
 * Set:
 *   adb shell am broadcast -a org.evensteven.phone.LAB_SET_RING_MODE \
 *     -n org.evensteven.phone/.service.LabRingModeReceiver \
 *     --es account_key all --es mode silent
 *
 * Extras: account_key = exact key ("sip:<id>", "sim:<subId>", ...), or
 * "all"/"all-lab". mode = default|silent|vibrate-only|vibrate|custom (custom
 * also needs --es path).
 *
 * Selectors (see [org.evensteven.phone.ring.LabRingExpansion]):
 * - "all" is an explicit operator choice: every SIP account and SIM line
 *   (including stored keys of removed lines).
 * - "all-lab" addresses SIP accounts ONLY - never a SIM line, so a lab packet
 *   can never silence Steve's personal cell line. No explicit lab flag exists
 *   in the account data, so it cannot be narrowed further; every all-lab
 *   broadcast logs `lab_ring_all_lab_sip_only`. Use explicit `sip:<uuid>` /
 *   `sim:<subId>` keys to scope one line.
 *
 * Every expansion logs one `lab_ring_expand key=<selector> -> sip=[...]
 * sim=[...]` line (account keys only, no numbers or names).
 *
 * Read back:
 *   adb shell am broadcast -a org.evensteven.phone.LAB_GET_RING_MODE \
 *     -n org.evensteven.phone/.service.LabRingModeReceiver
 * prints one `lab_ring_mode account=... value=...` logcat line per stored
 * account (tag EvenStevenLabRing) and writes the same lines to
 * filesDir/lab_ring_mode.txt (readable with run-as in debug builds).
 */
class LabRingModeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) {
            Log.w(TAG, "lab_ring ignored: release build")
            return
        }
        val app = EvenStevenApp.instance
        val repository = app.ringSettingsRepository
        when (intent.action) {
            ACTION_SET -> {
                val requestedKey = intent.getStringExtra(EXTRA_ACCOUNT_KEY)?.trim().orEmpty()
                val mode = intent.getStringExtra(EXTRA_MODE)?.trim()?.lowercase().orEmpty()
                if (requestedKey.isEmpty() || mode.isEmpty()) {
                    Log.w(TAG, "lab_ring ignored: missing account_key or mode")
                    return
                }
                val expansion = expandKeys(app, repository, requestedKey)
                if (expansion.keys.isEmpty()) {
                    Log.w(TAG, "lab_ring ignored: no accounts for key=$requestedKey")
                    return
                }
                for (key in expansion.keys) {
                    val updated = applyMode(repository.get(key), mode, intent.getStringExtra(EXTRA_PATH))
                    if (updated == null) {
                        Log.w(TAG, "lab_ring ignored: unknown mode=$mode")
                        return
                    }
                    repository.set(key, updated)
                    Log.i(TAG, "lab_ring_mode account=$key value=${RingSettingsCodec.encode(updated)}")
                }
            }
            ACTION_GET -> Unit // handled below for every stored account
            else -> {
                Log.w(TAG, "lab_ring ignored: unknown action")
                return
            }
        }
        dumpAll(context, repository.all())
    }

    private fun expandKeys(
        app: EvenStevenApp,
        repository: RingSettingsRepository,
        requested: String,
    ): LabRingExpansion.Result {
        val expansion = LabRingExpansion.expand(
            requested = requested,
            sipKeys = app.sipAccountRepository.getAccounts().map { RingAccountKeys.sip(it.id) },
            simKeys = app.simRepository.inventory.value.bindings.map { binding ->
                RingAccountKeys.sim(
                    subscriptionId = binding.subscriptionId,
                    slotIndex = binding.descriptor.slotIndex,
                    handleId = binding.handle.id,
                )
            },
            // Existing stored keys stay addressable even when the account/line
            // is currently absent (e.g. a SIM removed after being configured).
            storedKeys = repository.all().keys,
        )
        Log.i(
            TAG,
            "lab_ring_expand key=$requested -> scope=${expansion.scope.token} " +
                "sip=${expansion.sipKeys} sim=${expansion.simKeys}"
        )
        if (expansion.sipOnlyWarning) {
            Log.w(
                TAG,
                "lab_ring_all_lab_sip_only key=all-lab touches SIP accounts only " +
                    "(no lab flag in account data); SIM lines are never addressed"
            )
        }
        return expansion
    }

    private fun applyMode(current: AccountRingSettings, mode: String, path: String?): AccountRingSettings? =
        when (mode) {
            MODE_DEFAULT -> AccountRingSettings.DEFAULT
            MODE_SILENT -> current.copy(silent = true, vibrateOnly = false)
            MODE_VIBRATE_ONLY -> current.copy(silent = false, vibrate = true, vibrateOnly = true)
            MODE_VIBRATE -> current.copy(vibrate = true)
            MODE_CUSTOM -> path?.trim()?.takeIf { it.isNotEmpty() }?.let {
                current.copy(tone = RingTone.Custom(it), silent = false)
            }
            else -> null
        }

    private fun dumpAll(context: Context, all: Map<String, AccountRingSettings>) {
        val lines = if (all.isEmpty()) {
            listOf("lab_ring_mode account=- value=default (no stored accounts)")
        } else {
            all.toSortedMap().map { (key, value) ->
                "lab_ring_mode account=$key value=${RingSettingsCodec.encode(value)}"
            }
        }
        lines.forEach { Log.i(TAG, it) }
        runCatching {
            context.filesDir.resolve(READBACK_FILE).writeText(lines.joinToString("\n") + "\n")
        }
    }

    companion object {
        const val ACTION_SET = "org.evensteven.phone.LAB_SET_RING_MODE"
        const val ACTION_GET = "org.evensteven.phone.LAB_GET_RING_MODE"
        const val EXTRA_ACCOUNT_KEY = "account_key"
        const val EXTRA_MODE = "mode"
        const val EXTRA_PATH = "path"

        const val ALL = LabRingExpansion.ALL
        const val ALL_LAB = LabRingExpansion.ALL_LAB

        const val MODE_DEFAULT = "default"
        const val MODE_SILENT = "silent"
        const val MODE_VIBRATE_ONLY = "vibrate-only"
        const val MODE_VIBRATE = "vibrate"
        const val MODE_CUSTOM = "custom"

        private const val TAG = "EvenStevenLabRing"
        private const val READBACK_FILE = "lab_ring_mode.txt"
    }
}
