package org.evensteven.phone.network

import org.json.JSONException
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * The tsnet node state file (`tailscaled.state` in the state dir): a JSON object whose values are
 * all base64 (Tailscale's FileStore). An install that never signed in has only `_machinekey`.
 * A signed-in one also has `_current-profile`, which names the entry holding that profile's
 * prefs, and in those prefs `Config.PrivateNodeKey`, the node's identity (issue #783).
 *
 * The check is structural, so a damaged or foreign file is refused before anything is written.
 * Whether the server still accepts the node only shows when it connects. Never log the content.
 */
object TailscaleNodeState {
    const val FILE_NAME = "tailscaled.state"

    /** Generous cap: a real signed-in state is about 3 KB. */
    const val MAX_BYTES = 64 * 1024

    private const val PRIVKEY_PREFIX = "privkey:"

    /** True when [bytes] is a well-formed state of an install that is signed in. */
    fun isSignedInState(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return false
        return try {
            val root = JSONObject(String(bytes, StandardCharsets.UTF_8))
            if (!isPrivateKey(entry(root, "_machinekey"))) return false
            val current = entry(root, "_current-profile")
            if (current.isBlank()) return false
            val prefs = JSONObject(entry(root, current))
            !prefs.optBoolean("LoggedOut", false) &&
                isPrivateKey(prefs.optJSONObject("Config")?.optString("PrivateNodeKey").orEmpty())
        } catch (_: JSONException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: StackOverflowError) {
            false
        }
    }

    private fun entry(root: JSONObject, key: String): String =
        String(Base64.getDecoder().decode(root.optString(key)), StandardCharsets.UTF_8)

    /** An all-zero key is Tailscale's "no key yet". */
    private fun isPrivateKey(value: String): Boolean =
        value.startsWith(PRIVKEY_PREFIX) && value.drop(PRIVKEY_PREFIX.length).any { it != '0' }
}
