package org.evensteven.remotecontrol

/**
 * Wire action vocabulary for the remote-control `act` channel (#489 W3).
 * Mirrors the `es-remote act <id> tap|text|key` CLI verbs, plus SEEN
 * (capture-only) and DTMF (in-call tone keys) as first-class actions.
 */
enum class RemoteControlActionKind {
    SEEN,
    TAP,
    TEXT,
    KEY,
    DTMF,
}

/**
 * One typed action request (post envelope-verification). [targetNumber]
 * is the envelope's optional dial target, re-checked here as defense in
 * depth: the envelope guard blocks emergency targets before dispatch,
 * and this planner repeats the block so a direct in-process caller
 * cannot bypass it (see [RemoteControlActionPlanner]).
 */
data class RemoteControlActionRequest(
    val kind: RemoteControlActionKind,
    val targetId: String? = null,
    val text: String? = null,
    val key: String? = null,
    val digit: Char? = null,
    val targetNumber: String? = null,
)

/** KEY allowlist shared by the payload parser and the planner. */
internal val REMOTE_CONTROL_KEY_ALLOWLIST = setOf("back", "enter", "del")

internal val REMOTE_CONTROL_DIGITS = setOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '#')

/**
 * Canonical payload JSON for [RemoteControlActionRequest] plus a strict
 * parser for exactly that flat shape. The transport's signed payload is
 * this document (`{"action":...,"targetId":...}`); the writer is
 * deterministic (fixed key order, nulls emitted, RFC 8259 escaping via
 * the seen model's escaper) and the parser rejects anything outside the
 * shape — unknown/duplicate keys, non-string values, raw control
 * characters, bad escapes, trailing garbage — so a hand-rolled client
 * cannot smuggle a second meaning into a signed payload.
 */
object RemoteControlActionPayload {

    fun toCanonicalJson(request: RemoteControlActionRequest): String {
        val members = ArrayList<String>(6)
        members += "\"action\":" + escapeJsonString(request.kind.name.lowercase())
        members += "\"targetId\":" + nullable(request.targetId)
        members += "\"text\":" + nullable(request.text)
        members += "\"key\":" + nullable(request.key)
        members += "\"digit\":" + nullable(request.digit?.toString())
        members += "\"targetNumber\":" + nullable(request.targetNumber)
        return members.joinToString(separator = ",", prefix = "{", postfix = "}")
    }

    /**
     * Strict parse; returns null on ANY spec violation (see class doc).
     * Semantic rules: SEEN carries no target/text/key/digit; TAP needs a
     * non-blank targetId; TEXT needs targetId + non-null text (empty =
     * clear the field); KEY needs an allowlisted key; DTMF needs a valid
     * digit and no targetId.
     */
    fun parse(json: String): RemoteControlActionRequest? {
        val fields = FlatJsonParser(json).parseObject() ?: return null
        val action = fields["action"] ?: return null
        val kind = when (action) {
            "seen" -> RemoteControlActionKind.SEEN
            "tap" -> RemoteControlActionKind.TAP
            "text" -> RemoteControlActionKind.TEXT
            "key" -> RemoteControlActionKind.KEY
            "dtmf" -> RemoteControlActionKind.DTMF
            else -> return null
        }
        val targetId = fields["targetId"]
        val text = fields["text"]
        val key = fields["key"]
        val digitRaw = fields["digit"]
        val targetNumber = fields["targetNumber"]
        if (targetId != null && targetId.isBlank()) return null

        val digit: Char? = if (digitRaw == null) {
            null
        } else {
            if (digitRaw.length != 1 || digitRaw[0] !in REMOTE_CONTROL_DIGITS) return null
            digitRaw[0]
        }

        return when (kind) {
            RemoteControlActionKind.SEEN -> {
                if (targetId != null || text != null || key != null || digit != null) {
                    null
                } else {
                    RemoteControlActionRequest(kind, targetNumber = targetNumber)
                }
            }
            RemoteControlActionKind.TAP -> {
                if (targetId == null || text != null || key != null || digit != null) {
                    null
                } else {
                    RemoteControlActionRequest(
                        kind,
                        targetId = targetId,
                        targetNumber = targetNumber,
                    )
                }
            }
            RemoteControlActionKind.TEXT -> {
                if (targetId == null || text == null || key != null || digit != null) {
                    null
                } else {
                    RemoteControlActionRequest(
                        kind,
                        targetId = targetId,
                        text = text,
                        targetNumber = targetNumber,
                    )
                }
            }
            RemoteControlActionKind.KEY -> {
                if (key == null || key !in REMOTE_CONTROL_KEY_ALLOWLIST ||
                    targetId != null || text != null || digit != null
                ) {
                    null
                } else {
                    RemoteControlActionRequest(
                        kind,
                        key = key,
                        targetNumber = targetNumber,
                    )
                }
            }
            RemoteControlActionKind.DTMF -> {
                if (digit == null || targetId != null || text != null || key != null) {
                    null
                } else {
                    RemoteControlActionRequest(
                        kind,
                        digit = digit,
                        targetNumber = targetNumber,
                    )
                }
            }
        }
    }

    private fun nullable(value: String?): String =
        value?.let { escapeJsonString(it) } ?: "null"
}

/** Strict scanner for a flat `{string: string|null}` JSON object. */
private class FlatJsonParser(private val input: String) {
    private var pos = 0

    fun parseObject(): Map<String, String?>? {
        val out = LinkedHashMap<String, String?>()
        skipWhitespace()
        if (!consume('{')) return null
        skipWhitespace()
        if (consume('}')) return finish(out)
        while (true) {
            skipWhitespace()
            val key = parseString() ?: return null
            if (out.containsKey(key)) return null
            if (key !in ALLOWED_KEYS) return null
            skipWhitespace()
            if (!consume(':')) return null
            skipWhitespace()
            val value: String? = if (peekIsNull()) {
                pos += 4
                null
            } else {
                parseString() ?: return null
            }
            out[key] = value
            skipWhitespace()
            if (consume(',')) continue
            if (consume('}')) break
            return null
        }
        return finish(out)
    }

    private fun finish(out: Map<String, String?>): Map<String, String?>? {
        // Strict: anything after the closing brace (including whitespace)
        // is trailing garbage — canonical payloads end exactly at '}'.
        return if (pos == input.length) out else null
    }

    private fun parseString(): String? {
        if (!consume('"')) return null
        val sb = StringBuilder()
        while (pos < input.length) {
            val c = input[pos++]
            when {
                c == '"' -> return sb.toString()
                c == '\\' -> {
                    if (pos >= input.length) return null
                    when (val esc = input[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            val code = parseHex4() ?: return null
                            sb.append(code.toChar())
                        }
                        else -> return null
                    }
                }
                c < ' ' -> return null
                else -> sb.append(c)
            }
        }
        return null
    }

    private fun parseHex4(): Int? {
        if (pos + 4 > input.length) return null
        var value = 0
        repeat(4) {
            val c = input[pos++]
            val digit = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> return null
            }
            value = value * 16 + digit
        }
        return value
    }

    private fun peekIsNull(): Boolean =
        input.startsWith("null", pos) &&
            (pos + 4 >= input.length || input[pos + 4] !in 'a'..'z' && input[pos + 4] !in 'A'..'Z')

    private fun consume(c: Char): Boolean {
        if (pos < input.length && input[pos] == c) {
            pos++
            return true
        }
        return false
    }

    private fun skipWhitespace() {
        while (pos < input.length && input[pos] in " \t\n\r") pos++
    }

    private companion object {
        val ALLOWED_KEYS = setOf("action", "targetId", "text", "key", "digit", "targetNumber")
    }
}

/**
 * The result of planning a request against a captured snapshot: either
 * a ready-to-execute step for the app-side semantics executor, or a
 * fail-closed rejection. Planning never throws on malformed requests.
 */
sealed class RemoteControlActionPlan {
    data object Seen : RemoteControlActionPlan()
    data class Tap(val nodeId: String) : RemoteControlActionPlan()
    data class SetText(val nodeId: String, val text: String) : RemoteControlActionPlan()
    data class KeyPress(val key: String) : RemoteControlActionPlan()
    data class Dtmf(val nodeId: String, val digit: Char) : RemoteControlActionPlan()
    data class Rejected(val reason: Reason) : RemoteControlActionPlan()

    enum class Reason {
        EMERGENCY_NUMBER,
        TARGET_NOT_FOUND,
        TARGET_NOT_CLICKABLE,
        TARGET_NOT_EDITABLE,
        INVALID_REQUEST,
    }
}

/**
 * Pure planner: snapshot + request -> [RemoteControlActionPlan].
 *
 * Order is deliberate: emergency hard-block runs BEFORE any node lookup
 * (so an emergency-armed dialpad reports EMERGENCY_NUMBER even when the
 * call button is currently absent), then shape checks, then node-state
 * checks against the snapshot. The live executor re-validates against
 * the real semantics tree at dispatch time.
 *
 * Emergency rule (Steve's only #489 rule): besides the envelope guard's
 * targetNumber block, this planner also blocks (a) TEXT that would put
 * an emergency number into a field, and (b) TAP on a dialpad call
 * button while the seen dialpad number field holds an emergency
 * number — the tap that would actually place the call.
 */
object RemoteControlActionPlanner {

    /** Catalog dialpad call-button ids whose tap places a call. */
    internal val DIALPAD_CALL_BUTTON_IDS = setOf(
        "dialpad_single_pill_call_button",
        "dialpad_single_circular_call_button",
        "dialpad_dual_sim_call_button",
        "dialpad_dual_sip_audio_button",
        "dialpad_dual_sip_video_button",
        "dialpad_sip_audio_button",
        "dialpad_sip_video_button",
    )

    internal const val DIALPAD_NUMBER_FIELD_ID = "dialpad_number_textfield"

    fun plan(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): RemoteControlActionPlan {
        if (emergencyBlocked(snapshot, request)) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER)
        }
        return when (request.kind) {
            RemoteControlActionKind.SEEN -> RemoteControlActionPlan.Seen
            RemoteControlActionKind.KEY -> {
                val key = request.key
                if (key == null || key !in REMOTE_CONTROL_KEY_ALLOWLIST) {
                    RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
                } else {
                    RemoteControlActionPlan.KeyPress(key)
                }
            }
            RemoteControlActionKind.DTMF -> planDtmf(snapshot, request)
            RemoteControlActionKind.TAP -> planTap(snapshot, request)
            RemoteControlActionKind.TEXT -> planText(snapshot, request)
        }
    }

    private fun emergencyBlocked(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): Boolean {
        if (request.kind == RemoteControlActionKind.SEEN) return false
        if (RemoteControlEnvelopeGuard.isEmergencyTarget(request.targetNumber)) return true
        if (request.kind == RemoteControlActionKind.TEXT &&
            RemoteControlEnvelopeGuard.isEmergencyTarget(request.text)
        ) {
            return true
        }
        if (request.kind == RemoteControlActionKind.TAP &&
            request.targetId in DIALPAD_CALL_BUTTON_IDS
        ) {
            val dialedNode = snapshot.findByTestTag(DIALPAD_NUMBER_FIELD_ID)
            // Keyboard mode exposes EditableText (value); T9 mode renders
            // the number as plain Text — both must arm the block. An
            // empty-field hint is not an emergency number, so reading
            // text as fallback is safe.
            val dialed = dialedNode?.value ?: dialedNode?.text
            if (RemoteControlEnvelopeGuard.isEmergencyTarget(dialed)) return true
        }
        return false
    }

    private fun planTap(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): RemoteControlActionPlan {
        val targetId = request.targetId?.takeIf { it.isNotBlank() }
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        val node = snapshot.findByTestTag(targetId) ?: snapshot.findByNodeId(targetId)
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND)
        if (!node.clickable || !node.enabled) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE)
        }
        return RemoteControlActionPlan.Tap(node.nodeId)
    }

    private fun planText(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): RemoteControlActionPlan {
        val targetId = request.targetId?.takeIf { it.isNotBlank() }
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        val text = request.text
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        val node = snapshot.findByTestTag(targetId) ?: snapshot.findByNodeId(targetId)
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND)
        if (!node.editable) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE)
        }
        return RemoteControlActionPlan.SetText(node.nodeId, text)
    }

    private fun planDtmf(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): RemoteControlActionPlan {
        val digit = request.digit
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        if (digit !in REMOTE_CONTROL_DIGITS) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        }
        val node = snapshot.findByTestTag(dtmfTagFor(digit))
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND)
        if (!node.clickable || !node.enabled) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE)
        }
        return RemoteControlActionPlan.Dtmf(node.nodeId, digit)
    }

    /** Catalog DTMF key id for [digit] (`incall_dtmf_key_0` ... `_star`/`_hash`). */
    internal fun dtmfTagFor(digit: Char): String = when (digit) {
        '*' -> "incall_dtmf_key_star"
        '#' -> "incall_dtmf_key_hash"
        else -> "incall_dtmf_key_$digit"
    }
}

/**
 * Maps a plan + dispatch outcome onto the audit ring taxonomy
 * ([RemoteControlAuditOutcome]) 1:1, for the transport pipeline:
 * emergency refusals are REJECTED_EMERGENCY; INVALID_REQUEST is
 * REJECTED_MALFORMED (the request itself was not well-formed);
 * node-state refusals (not found / not clickable / not editable) are
 * REJECTED_CONFLICT (well-formed request, current screen conflicts);
 * a ready plan whose executor failed is also REJECTED_CONFLICT (plan
 * and live tree disagreed); performed/seen captures are ACCEPTED.
 */
object RemoteControlActionAudit {

    fun auditOutcomeFor(plan: RemoteControlActionPlan, dispatched: Boolean): RemoteControlAuditOutcome =
        when (plan) {
            is RemoteControlActionPlan.Rejected -> when (plan.reason) {
                RemoteControlActionPlan.Reason.EMERGENCY_NUMBER ->
                    RemoteControlAuditOutcome.REJECTED_EMERGENCY
                RemoteControlActionPlan.Reason.INVALID_REQUEST ->
                    RemoteControlAuditOutcome.REJECTED_MALFORMED
                else -> RemoteControlAuditOutcome.REJECTED_CONFLICT
            }
            else -> if (dispatched) {
                RemoteControlAuditOutcome.ACCEPTED
            } else {
                RemoteControlAuditOutcome.REJECTED_CONFLICT
            }
        }
}
