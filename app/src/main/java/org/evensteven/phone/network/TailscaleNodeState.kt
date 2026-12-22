package org.evensteven.phone.network

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * The tsnet node state file (`tailscaled.state` in the state dir): one JSON object holding
 * the machine key and the signed-in profiles. A never-signed-in install carries only the
 * machine key (~119 bytes); a signed-in one also carries the current profile whose prefs
 * hold the node's private key (issue #783 follow-up).
 *
 * Validation is structural only — size cap, JSON shape, machine key, a current profile
 * that exists and carries a private key — so a damaged or foreign file is refused before
 * anything is written, without needing a Tailscale parser dependency. Content is never
 * logged.
 */
object TailscaleNodeState {
    const val FILE_NAME = "tailscaled.state"

    /** Generous cap: a real signed-in state is a few KiB; anything near this is not ours. */
    const val MAX_BYTES = 64 * 1024

    private const val KEY_MACHINE = "_machinekey"
    private const val KEY_CURRENT_PROFILE = "_current-profile"
    private const val KEY_PRIVATE_NODE_KEY = "PrivateNodeKey"
    private const val PRIVKEY_PREFIX = "privkey:"

    /** True when [bytes] is a well-formed state of an install that really signed in. */
    fun isSignedInState(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return false
        val root = try {
            JSONObject(String(bytes, StandardCharsets.UTF_8))
        } catch (_: Exception) {
            return false
        }
        if (root.optString(KEY_MACHINE).isBlank()) return false
        val current = root.optString(KEY_CURRENT_PROFILE)
        if (current.isBlank()) return false
        val profileText = profilePrefsText(root.optString(current)) ?: return false
        val prefs = try {
            JSONObject(profileText)
        } catch (_: Exception) {
            return false
        }
        return prefs.optString(KEY_PRIVATE_NODE_KEY).startsWith(PRIVKEY_PREFIX)
    }

    /**
     * A profile entry is stored either as a JSON string or base64-encoded JSON, depending
     * on the store writer; accept both, refuse anything else.
     */
    private fun profilePrefsText(value: String): String? {
        if (value.isBlank()) return null
        val trimmed = value.trim()
        if (trimmed.startsWith("{")) return trimmed
        return try {
            String(Base64.getDecoder().decode(trimmed), StandardCharsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
