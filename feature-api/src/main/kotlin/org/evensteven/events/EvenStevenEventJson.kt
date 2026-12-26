package org.evensteven.events

import java.util.Locale

/**
 * Hand-rolled canonical one-line JSON for [EvenStevenEvent] (issue #489).
 *
 * Zero third-party JSON dependency, fixed key order per event type,
 * RFC 8259 escaping via [escapeJsonString] below (quotes, backslashes,
 * control characters, lone surrogates; copied from the audit ring's
 * identical helper so this release-shipped model needs no lab-only
 * :feature-remotecontrol dependency), and plain decimal numbers only
 * (no exponent notation, no NaN/Infinity - a non-finite float is emitted as
 * `null`).
 *
 * Base key order is always `t_mono`, `t_wall`, `screen`, `type`, followed by
 * the type-specific keys in their declaration order below. The same event
 * always produces byte-identical output.
 */
object EvenStevenEventJson {

    fun toJson(event: EvenStevenEvent): String {
        val sb = StringBuilder(INITIAL_CAPACITY)
        sb.append("{\"t_mono\":").append(event.tMono)
        sb.append(",\"t_wall\":").append(event.tWall)
        sb.append(",\"screen\":").append(nullableString(event.screen))
        sb.append(",\"type\":").append(quoted(event.type))
        when (event) {
            is EvenStevenEvent.Press -> {
                sb.append(",\"tag\":").append(quoted(event.tag))
                sb.append(",\"before\":").append(nullableString(event.before))
                sb.append(",\"after\":").append(nullableString(event.after))
                sb.append(",\"key\":").append(nullableString(event.key))
            }

            is EvenStevenEvent.Text -> {
                sb.append(",\"kind\":").append(quoted(event.kind))
                sb.append(",\"text\":").append(quoted(event.text))
            }

            is EvenStevenEvent.CallState -> {
                sb.append(",\"phase\":").append(quoted(event.phase))
                sb.append(",\"previous_phase\":").append(nullableString(event.previousPhase))
                sb.append(",\"changed\":").append(nullableString(event.changed))
                sb.append(",\"reason\":").append(nullableString(event.reason))
                sb.append(",\"engine\":").append(nullableString(event.engine))
            }

            is EvenStevenEvent.Stats -> {
                sb.append(",\"engine\":").append(nullableString(event.engine))
                sb.append(",\"duration_sec\":").append(event.durationSec)
                sb.append(",\"muted\":").append(event.muted)
                sb.append(",\"audio_route\":").append(nullableString(event.audioRoute))
                sb.append(",\"video_direction\":").append(nullableString(event.videoDirection))
                sb.append(",\"video_codec\":").append(nullableString(event.videoCodec))
                sb.append(",\"audio_codec\":").append(nullableString(event.audioCodec))
                sb.append(",\"frames_sent\":").append(event.framesSent)
                sb.append(",\"frames_shown\":").append(event.framesShown)
                sb.append(",\"video_fps_sent\":").append(float(event.videoFpsSent))
                sb.append(",\"video_fps_shown\":").append(float(event.videoFpsShown))
                sb.append(",\"bitrate_kbps\":").append(float(event.bitrateKbps))
                sb.append(",\"packet_loss\":").append(event.packetLoss)
                sb.append(",\"keyframe_requests\":").append(event.keyframeRequests)
                sb.append(",\"jitter_ms\":").append(float(event.jitterMs))
                sb.append(",\"delay_ms\":").append(float(event.delayMs))
                sb.append(",\"camera_facing\":").append(nullableString(event.cameraFacing))
                sb.append(",\"camera_width\":").append(event.cameraWidth)
                sb.append(",\"camera_height\":").append(event.cameraHeight)
            }

            is EvenStevenEvent.Frame -> {
                sb.append(",\"stream\":").append(quoted(event.stream))
                sb.append(",\"kind\":").append(quoted(event.kind))
                sb.append(",\"fps\":").append(float(event.fps))
                sb.append(",\"since_ms\":").append(event.sinceMs)
            }

            is EvenStevenEvent.AudioRoute -> {
                sb.append(",\"requested\":").append(nullableString(event.requested))
                sb.append(",\"playback\":").append(nullableString(event.playback))
                sb.append(",\"capture\":").append(nullableString(event.capture))
            }

            is EvenStevenEvent.Mic -> {
                sb.append(",\"muted\":").append(event.muted)
                sb.append(",\"available\":").append(event.available)
            }

            is EvenStevenEvent.Caption -> {
                sb.append(",\"call\":").append(quoted(event.call))
                sb.append(",\"side\":").append(nullableString(event.side))
                sb.append(",\"kind\":").append(quoted(event.kind))
                sb.append(",\"utterance_id\":").append(event.utteranceId)
                sb.append(",\"text\":").append(nullableString(event.text))
                sb.append(",\"start_ms\":").append(event.startMs)
                sb.append(",\"end_ms\":").append(event.endMs)
                sb.append(",\"engine\":").append(nullableString(event.engine))
                sb.append(",\"rms_dbfs\":").append(float(event.rmsDbfs))
                sb.append(",\"dropped_ms\":").append(event.droppedMs)
                sb.append(",\"gap_count\":").append(event.gapCount)
                sb.append(",\"rtf\":").append(float(event.rtf))
                sb.append(",\"reason\":").append(nullableString(event.reason))
            }
        }
        sb.append('}')
        return sb.toString()
    }

    /**
     * `{"v":1,"first":F,"next":N,"lost":L,"events":[<event>,...]}` - one
     * page of ring events for the authenticated `events.poll` action.
     * [EvenStevenEventRingBuffer.EventPage.firstIndex] is the absolute ring
     * index of `events[0]`, `next` the cursor to send on the next poll and
     * `lost` how many events the caller missed (evicted) since its cursor.
     *
     * The page is additionally capped by [maxBytes] of event JSON (the
     * documented 16 KiB envelope: one event is always included so a poll can
     * make progress). When the cap truncates, `next` points at the first
     * omitted event, not at the end of the ring.
     */
    fun pageToJson(
        page: EvenStevenEventRingBuffer.EventPage,
        maxBytes: Int = DEFAULT_PAGE_MAX_BYTES,
    ): String {
        val rendered = ArrayList<String>(page.events.size)
        var used = 0
        for (event in page.events) {
            val json = toJson(event)
            if (rendered.isNotEmpty() && used + json.length > maxBytes) break
            rendered.add(json)
            used += json.length + 1
        }
        val next = if (rendered.size == page.events.size) page.nextIndex else page.firstIndex + rendered.size
        val sb = StringBuilder(INITIAL_CAPACITY)
        sb.append("{\"v\":1,\"first\":").append(page.firstIndex)
        sb.append(",\"next\":").append(next)
        sb.append(",\"lost\":").append(page.lost)
        sb.append(",\"events\":[")
        var first = true
        for (json in rendered) {
            if (!first) sb.append(',')
            first = false
            sb.append(json)
        }
        sb.append("]}")
        return sb.toString()
    }

    /** Page byte budget under the documented 16 KiB envelope. */
    const val DEFAULT_PAGE_MAX_BYTES: Int = 12_000

    private fun quoted(value: String): String = escapeJsonString(value)

    /**
     * RFC 8259 string escaping, including lone-surrogate defense (a lone
     * surrogate emitted raw would be invalid UTF-8 on the wire; escaped it
     * stays well-formed). Byte-identical to the lab audit ring's helper.
     */
    private fun escapeJsonString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        var i = 0
        val n = value.length
        while (i < n) {
            val c = value[i]
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\b' -> sb.append("\\b")
                c == '\t' -> sb.append("\\t")
                c == '\n' -> sb.append("\\n")
                c == '' -> sb.append("\\f")
                c == '\r' -> sb.append("\\r")
                c < ' ' -> { // other control chars U+0000..U+001F
                    sb.append("\\u")
                    appendLowercaseHex4(sb, c.code)
                }
                c.isHighSurrogate() && (i + 1 >= n || !value[i + 1].isLowSurrogate()) -> {
                    // lone high surrogate: escape as-is to keep output well-formed
                    sb.append("\\u")
                    appendLowercaseHex4(sb, c.code)
                }
                c.isLowSurrogate() && (i == 0 || !value[i - 1].isHighSurrogate()) -> {
                    // lone low surrogate: escape as-is
                    sb.append("\\u")
                    appendLowercaseHex4(sb, c.code)
                }
                else -> sb.append(c)
            }
            i++
        }
        sb.append('"')
        return sb.toString()
    }

    private fun appendLowercaseHex4(sb: StringBuilder, code: Int) {
        // Appends ONLY the 4 lowercase hex digits; callers have already
        // emitted the "\u" escape prefix.
        sb.append(HEX_DIGITS[(code shr 12) and 0xF])
        sb.append(HEX_DIGITS[(code shr 8) and 0xF])
        sb.append(HEX_DIGITS[(code shr 4) and 0xF])
        sb.append(HEX_DIGITS[code and 0xF])
    }

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    private fun nullableString(value: String?): String =
        if (value == null) "null" else quoted(value)

    /**
     * Plain decimal JSON number for a float: at most two fraction digits,
     * trailing zeros trimmed; non-finite values become `null`. Never uses
     * exponent notation (RFC 8259 allows it, but a fixed form is easier to
     * read and diff).
     */
    internal fun float(value: Float?): String {
        if (value == null || !value.isFinite()) return "null"
        val fixed = String.format(Locale.US, "%.2f", value)
        val trimmed = if (fixed.contains('.')) fixed.trimEnd('0').trimEnd('.') else fixed
        return if (trimmed == "-0") "0" else trimmed
    }

    private const val INITIAL_CAPACITY = 256
}
