package org.evensteven.phone.remote

import org.evensteven.phone.BuildConfig
import org.evensteven.phone.model.AudioRoute
import org.json.JSONObject

/**
 * Test-bench switch: moves the live call's audio to or from the Bluetooth headset on a signed request, so two phones
 * can share one headset (the laptop's radio). Setup and use: docs/BENCH-BLUETOOTH.md.
 *
 * It exists only in debug builds made with `-PbenchPublicKey=<Ed25519 public key>`. Without a key, and in every release
 * build, [publicKey] is empty and `bench.*` is refused. The normal remote-control pipeline checks the signature, the
 * timestamp and replays first. The key ID [KEY_ID] is reserved for this key, and it may do nothing except `bench.*`.
 */
internal object BenchAudioSwitch {
    const val KEY_ID = "bench"
    const val ACTION = "bench.audio"

    /** X.509 DER of the bench key, or null when this build has none (or a malformed one): then the switch is inert. */
    val publicKey: ByteArray? = keyFor(BuildConfig.DEBUG, BuildConfig.BENCH_PUBLIC_KEY)

    enum class Op { TAKE, RELEASE, STATUS }

    internal fun keyFor(debug: Boolean, encoded: String): ByteArray? =
        if (debug && encoded.isNotBlank()) RemoteControlKeyLoader.decodePublicKeyToDer(encoded) else null

    /**
     * Keys the verifier may use. [enrolled] keys count only while the user has remote control on: the bench key keeps
     * the loopback listener answering, and that must not switch other people's keys back on.
     */
    fun verifierKeys(
        remoteControlOn: Boolean,
        enrolled: () -> Map<String, ByteArray>,
        bench: ByteArray? = publicKey,
    ): Map<String, ByteArray> {
        val others = if (remoteControlOn) enrolled() else emptyMap()
        return if (bench == null) others else others + (KEY_ID to bench)
    }

    /** null = go on; otherwise the reason to refuse. Runs after the signature check. */
    fun refusal(keyId: String, action: String, hasBenchKey: Boolean = publicKey != null): String? {
        val benchAction = action.startsWith("bench.")
        return when {
            benchAction && !hasBenchKey -> "this build has no bench key"
            benchAction && keyId != KEY_ID -> "bench actions need the bench key"
            !benchAction && hasBenchKey && keyId == KEY_ID -> "the bench key may only use bench actions"
            else -> null
        }
    }

    fun parse(payload: String): Op? = when (runCatching { JSONObject(payload).optString("op") }.getOrNull()) {
        "take" -> Op.TAKE
        "release" -> Op.RELEASE
        "status" -> Op.STATUS
        else -> null
    }

    /** Release goes to the earpiece or a wired headset, never to the loudspeaker. */
    fun routeFor(op: Op, available: Set<AudioRoute>): AudioRoute? = when (op) {
        Op.TAKE -> AudioRoute.BLUETOOTH
        Op.RELEASE ->
            if (AudioRoute.WIRED_HEADSET in available) AudioRoute.WIRED_HEADSET else AudioRoute.EARPIECE
        Op.STATUS -> null
    }
}
