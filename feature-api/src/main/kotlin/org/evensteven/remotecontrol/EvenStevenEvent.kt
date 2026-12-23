package org.evensteven.remotecontrol

/**
 * EvenSteven live-call event stream (issue #489, Steve priority; #624 HOLD rework).
 *
 * One compact, canonical, one-line JSON record per observed UI, call, media or
 * renderer fact. This is a PURE JVM model: no `android.*` types, no I/O, no
 * third-party JSON dependency. The Android emitter
 * (`org.evensteven.phone.diagnostics.EvenStevenEvents`) stamps the clocks and
 * writes one `Log.i("EvenStevenEvent", ...)` line per event while the runtime
 * master switch is on - one app, one build, OFF by default - and emits
 * nothing while it is off, in every variant.
 *
 * Privacy contract: the schema has NO password, token, key or message-body
 * field. Free text is redacted by [EvenStevenEventSanitizer] before it is put
 * into an event, and DTMF presses never carry the dialed digit. The one
 * exception is [Caption.text]: it is the transcript itself, kept verbatim only
 * for the authenticated transport - the logcat form drops it entirely
 * ([EvenStevenEventSanitizer.redactForLog]) and [Caption.toString] never
 * prints it.
 *
 * [tMono] is a monotonic clock in milliseconds (e.g. `SystemClock.elapsedRealtime`
 * on Android, a fake clock in tests); [tWall] is epoch milliseconds. Both are
 * caller-supplied so the model stays clock-free and deterministic.
 */
sealed interface EvenStevenEvent {
    val tMono: Long
    val tWall: Long

    /** Emitting surface, e.g. "incall", "main", "settings", "coordinator". Never personal data. */
    val screen: String?

    /** Stable event type token written as the JSON `type` field. */
    val type: String

    /** Copy of this event with the caller's clock readings applied. */
    fun withTimestamps(tMono: Long, tWall: Long): EvenStevenEvent

    /**
     * A physical press on a UI control.
     *
     * [tag] is a stable catalog id (testTag where one exists, else a synthetic
     * site id). [before]/[after] are short, already-sanitized state summaries
     * (active/enabled/stateDescription); [after] is null when the handler
     * cannot know the new state synchronously - the following call_state event
     * carries the transition. [key] is the literal "key" for DTMF presses: the
     * dialed digit is deliberately never part of the event.
     */
    data class Press(
        override val tMono: Long,
        override val tWall: Long,
        override val screen: String?,
        val tag: String,
        val before: String? = null,
        val after: String? = null,
        val key: String? = null,
    ) : EvenStevenEvent {
        override val type: String get() = TYPE
        override fun withTimestamps(tMono: Long, tWall: Long): EvenStevenEvent =
            copy(tMono = tMono, tWall = tWall)

        companion object {
            const val TYPE: String = "press"

            /** DTMF presses carry this literal key, never the digit. */
            const val DTMF_KEY: String = "key"
        }
    }

    /**
     * User-shown text (toast, dialog title/body, banner, status line), already
     * redacted by the sanitizer. [kind] names the surface class, e.g. "toast",
     * "dialog", "banner", "status_line".
     */
    data class Text(
        override val tMono: Long,
        override val tWall: Long,
        override val screen: String?,
        val kind: String,
        val text: String,
    ) : EvenStevenEvent {
        override val type: String get() = TYPE
        override fun withTimestamps(tMono: Long, tWall: Long): EvenStevenEvent =
            copy(tMono = tMono, tWall = tWall)

        companion object {
            const val TYPE: String = "text"
        }
    }

    /**
     * One observed call-state transition. [phase] is an enum name (never a
     * localized label); [changed] names the model field that moved and
     * [reason] is a sanitized enum-like token (never raw exception text).
     */
    data class CallState(
        override val tMono: Long,
        override val tWall: Long,
        override val screen: String?,
        val phase: String,
        val previousPhase: String? = null,
        val changed: String? = null,
        val reason: String? = null,
        val engine: String? = null,
    ) : EvenStevenEvent {
        override val type: String get() = TYPE
        override fun withTimestamps(tMono: Long, tWall: Long): EvenStevenEvent =
            copy(tMono = tMono, tWall = tWall)

        companion object {
            const val TYPE: String = "call_state"
        }
    }

    /**
     * Periodic (1 s) media snapshot while a call is active (runtime-mode stream). Every field beyond [engine] is nullable:
     * null means "the engine/port cannot report this", never a fabricated
     * zero. See `SipCallStatsSnapshot` for which engine fills what.
     */
    data class Stats(
        override val tMono: Long,
        override val tWall: Long,
        override val screen: String?,
        val engine: String? = null,
        val durationSec: Long? = null,
        val muted: Boolean? = null,
        val audioRoute: String? = null,
        val videoDirection: String? = null,
        val videoCodec: String? = null,
        val audioCodec: String? = null,
        val framesSent: Long? = null,
        val framesShown: Long? = null,
        val videoFpsSent: Float? = null,
        val videoFpsShown: Float? = null,
        val bitrateKbps: Float? = null,
        val packetLoss: Int? = null,
        val keyframeRequests: Long? = null,
        val jitterMs: Float? = null,
        val delayMs: Float? = null,
        val cameraFacing: String? = null,
        val cameraWidth: Int? = null,
        val cameraHeight: Int? = null,
    ) : EvenStevenEvent {
        override val type: String get() = TYPE
        override fun withTimestamps(tMono: Long, tWall: Long): EvenStevenEvent =
            copy(tMono = tMono, tWall = tWall)

        companion object {
            const val TYPE: String = "stats"
        }
    }

    /**
     * Renderer-derived frame observation. [stream] is "sent" (preview texture
     * cadence) or "shown" (remote texture cadence); [kind] is one of
     * "first_frame", "no_frame_2s", "running_again", "fps".
     */
    data class Frame(
        override val tMono: Long,
        override val tWall: Long,
        override val screen: String?,
        val stream: String,
        val kind: String,
        val fps: Float? = null,
        val sinceMs: Long? = null,
    ) : EvenStevenEvent {
        override val type: String get() = TYPE
        override fun withTimestamps(tMono: Long, tWall: Long): EvenStevenEvent =
            copy(tMono = tMono, tWall = tWall)

        companion object {
            const val TYPE: String = "frame"
        }
    }

    /** Audio route actually in use / requested / confirmed capture. Route class names only. */
    data class AudioRoute(
        override val tMono: Long,
        override val tWall: Long,
        override val screen: String?,
        val requested: String? = null,
        val playback: String? = null,
        val capture: String? = null,
    ) : EvenStevenEvent {
        override val type: String get() = TYPE
        override fun withTimestamps(tMono: Long, tWall: Long): EvenStevenEvent =
            copy(tMono = tMono, tWall = tWall)

        companion object {
            const val TYPE: String = "audio_route"
        }
    }

    /**
     * Microphone request state. [muted] is the app's REQUEST state, not a
     * measured confirmation (no engine exposes actual mic state);
     * [available] is false when the engine cannot apply mute at all.
     */
    data class Mic(
        override val tMono: Long,
        override val tWall: Long,
        override val screen: String?,
        val muted: Boolean,
        val available: Boolean? = null,
    ) : EvenStevenEvent {
        override val type: String get() = TYPE
        override fun withTimestamps(tMono: Long, tWall: Long): EvenStevenEvent =
            copy(tMono = tMono, tWall = tWall)

        companion object {
            const val TYPE: String = "mic"
        }
    }

    /**
     * One live-call caption fact (#834): the JSON view of exactly what the
     * caption store accepted (partial/final/gap) plus the engine-health
     * signals (speech_no_text/engine_stalled). It is not a second
     * transcription path - every event mirrors one store or detector
     * emission, in emission order.
     *
     * Fields:
     *  - [call] opaque call key, bounded token form (never a phone number);
     *  - [side] "near" (this device's uplink) or "far" (peer downlink), null
     *    for engine-wide facts that belong to neither leg;
     *  - [kind] one of [KIND_PARTIAL], [KIND_FINAL], [KIND_GAP],
     *    [KIND_SPEECH_NO_TEXT], [KIND_ENGINE_STALLED];
     *  - [utteranceId] the store's local per-direction utterance id;
     *  - [text] partial/final transcript text (present in the transport
     *    payload only; the logcat sink redacts it);
     *  - [startMs]/[endMs] call-relative milliseconds (store tMs origin);
     *  - [engine] bound backend id token (MOONSHINE, MLKIT_BASIC, ...);
     *    actual-mode honesty stays in the persisted transcript metadata;
     *  - [rmsDbfs] measured audio level of the alarm window (16-bit FS);
     *  - [droppedMs]/[gapCount] audio loss next to the event (not proof of
     *    causality);
     *  - [rtf] real-time factor when a backend reports one (null today);
     *  - [reason] short category token for gap/stall events.
     */
    data class Caption(
        override val tMono: Long,
        override val tWall: Long,
        override val screen: String?,
        val call: String,
        val kind: String,
        val side: String? = null,
        val utteranceId: Long? = null,
        val text: String? = null,
        val startMs: Long? = null,
        val endMs: Long? = null,
        val engine: String? = null,
        val rmsDbfs: Float? = null,
        val droppedMs: Long? = null,
        val gapCount: Int? = null,
        val rtf: Float? = null,
        val reason: String? = null,
    ) : EvenStevenEvent {
        override val type: String get() = TYPE
        override fun withTimestamps(tMono: Long, tWall: Long): EvenStevenEvent =
            copy(tMono = tMono, tWall = tWall)

        /**
         * Never print transcript text: the data class toString would otherwise
         * put a full caption into any crash breadcrumb or assertion message.
         * Metadata stays for debugging.
         */
        override fun toString(): String =
            "Caption(call=$call, side=$side, kind=$kind, utteranceId=$utteranceId, " +
                "text=${if (text == null) "null" else "[redacted]"}, startMs=$startMs, endMs=$endMs, " +
                "engine=$engine, rmsDbfs=$rmsDbfs, droppedMs=$droppedMs, gapCount=$gapCount, " +
                "rtf=$rtf, reason=$reason)"

        companion object {
            const val TYPE: String = "caption"

            const val KIND_PARTIAL: String = "partial"
            const val KIND_FINAL: String = "final"
            const val KIND_GAP: String = "gap"
            const val KIND_SPEECH_NO_TEXT: String = "speech_no_text"
            const val KIND_ENGINE_STALLED: String = "engine_stalled"

            const val SIDE_NEAR: String = "near"
            const val SIDE_FAR: String = "far"
        }
    }
}
