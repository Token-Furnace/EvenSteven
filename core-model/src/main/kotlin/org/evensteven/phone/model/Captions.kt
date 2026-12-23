package org.evensteven.phone.model

/**
 * Captions domain types (#834, DESIGN-C section 1).
 *
 * These are the UI/storage-facing shapes. The engine-facing seam types
 * (`PcmTapDirection`, `CaptionKey`, ...) live in `sip-api`; the coordinator's
 * `CaptionStore` converts engine events into these.
 *
 * Direction: [CaptionDirection.NEAR] = this device's uplink (microphone), shown
 * as "Speaker 1"; [CaptionDirection.FAR] = peer downlink, shown as
 * "Speaker 2".
 */
enum class CaptionDirection {
    NEAR,
    FAR,
}

/** One segment is either a final transcript unit or a marker of lost audio. */
enum class CaptionKind {
    FINAL,
    GAP,
}

/**
 * Immutable transcript unit.
 *
 * Invariants (DESIGN-C 1.1): [seq] is strictly increasing per call in emit
 * order; [tMs]/[endMs] are monotonic milliseconds since call connect. For a
 * [CaptionKind.FINAL], `endMs == tMs` (speech start). For a
 * [CaptionKind.GAP], `tMs..endMs` spans audio that produced no text and
 * [text] is empty.
 */
data class CaptionSegment(
    val seq: Long,
    val direction: CaptionDirection,
    val kind: CaptionKind,
    val text: String,
    val tMs: Long,
    val endMs: Long = tMs,
)

/** Live-only partial line; replaced in place by (direction, utteranceId). */
data class CaptionPartial(
    val direction: CaptionDirection,
    val utteranceId: Long,
    val text: String,
    val tMs: Long,
)

/** Live captions decoder state as published by the coordinator. */
enum class CaptionsState {
    LIVE,
    PAUSED_CANT_KEEP_UP,

    /** No caption engine could be started (or the bound one proved unavailable). */
    UNAVAILABLE,
}

/**
 * Coordinator-owned live captions snapshot. [segments] is a bounded window;
 * [partials] holds at most one live partial per direction. [pausedSides] are the
 * sides without captions right now because the phone cannot keep up; the other
 * side goes on, so [state] stays LIVE.
 */
data class LiveCaptions(
    val callKey: String,
    val state: CaptionsState,
    val segments: List<CaptionSegment>,
    val partials: Map<CaptionDirection, CaptionPartial>,
    val pausedSides: Set<CaptionDirection> = emptySet(),
    /** Order in which the store made the snapshots of one call; a higher number is newer. */
    val version: Long = 0,
) {
    /** At least one side is being captioned. */
    val decoding: Boolean
        get() = state == CaptionsState.LIVE && pausedSides.size < CaptionDirection.entries.size
}

/**
 * Per-call captions metadata persisted next to the transcript (#834,
 * DESIGN-C 3.1). [requested] is the settings value at call start, [actual] the
 * engine/mode that really ran, [fallbackReason] a typed reason when they
 * differ. [evidence] carries opaque actual-mode evidence strings from the
 * backend (for example `checkStatus=AVAILABLE`); it is never parsed for
 * display claims, only recorded. [rtfSummary] is a numeric summary such as
 * `near:n=42 audio=12.000 wall=4.200 rtf=0.350 p50=0.340 p95=0.720 max=0.980; far:...`
 * (grammar in CaptionPipeline.formatRtfSummary), never transcript text; null
 * when the backend measured no RTF.
 */
data class TranscriptMeta(
    val requested: String? = null,
    val actual: String? = null,
    val fallbackReason: String? = null,
    val evidence: String? = null,
    val rtfSummary: String? = null,
    val gapCount: Int = 0,
    val segmentCount: Int = 0,
    val truncated: Boolean = false,
    /** The user's own side when it is written up after the call. Stored per call, not in this header. */
    val nearWriteUp: NearWriteUp = NearWriteUp.NONE,
)

/** The user's own side of one saved call on a phone too slow to caption it live (#834). */
enum class NearWriteUp {
    /** Nothing was saved for later, or the user deleted it before it was written up. */
    NONE,

    /** Saved encrypted on this phone and still being written up. */
    PENDING,

    /** Written up; the audio is deleted. */
    DONE,

    /** Could not be written up; the audio is deleted and the missing part is a GAP. */
    FAILED,
}

/**
 * A finished transcript as written to (and read from) the call log: the
 * sanitized persisted segments plus their per-call metadata header.
 */
data class ClosedTranscript(
    val segments: List<CaptionSegment> = emptyList(),
    val meta: TranscriptMeta = TranscriptMeta(),
)

/**
 * User-selectable captions engine (#834, DESIGN-C 4.2).
 *
 * [AUTO] resolves by availability at call start; the concrete backends are
 * selected explicitly otherwise. This enum is persisted by name; unknown
 * stored names decode to [AUTO].
 */
enum class CaptionsEngine {
    AUTO,
    MOONSHINE,

    /** Nemotron Streaming EN 0.6B int8 on sherpa-onnx (#834, Task A). */
    NEMOTRON,
    MLKIT_BASIC,
    MLKIT_ADVANCED,
    ;

    companion object {
        /** Lenient decode: unknown/blank stored names fall back to [AUTO]. */
        fun fromStorage(raw: String?): CaptionsEngine {
            val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return AUTO
            return entries.firstOrNull { it.name == value } ?: AUTO
        }
    }
}
