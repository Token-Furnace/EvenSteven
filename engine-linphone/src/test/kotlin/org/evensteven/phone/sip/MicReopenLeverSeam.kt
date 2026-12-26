package org.evensteven.phone.sip

/**
 * #1249mic2 lever selection seam (luna-pipe patch lineage) — RECONCILED, moved
 * to TEST source per the corrective decision: the production reopen lever is
 * the A 8315e8195 PAUSE_RESUME-universal rebuild ([rebuildCaptureByHoldResume]
 * wiring in LinphoneEngine.reopenMicCapture) and this assertion helper has ZERO
 * production callers, so it lives here in test source only (MicReopenLeverSeam)
 * — no redundant mirror in src/main.
 *
 * Floor-pin (documented, per the Android-11 support order Steve Dec25 and the
 * device evidence): PAUSE_RESUME is the device-proven lever at the Android-11
 * floor (API 30) AND above it — hold+resume re-creates the capture reader and
 * re-runs the permission check with the grant in place (owner runs: S25 hand
 * hold+resume 828 packets; Android-11 OnePlus Nord N10 hold+resume 586/565
 * packets vs 0 packets after Allow alone, 2 of 2; issue #1221 comment
 * 8076019723). The round-1 device switch-and-back did NOT rebuild on device
 * (S25 FAIL 3-of-3 then final 2-of-2 on head eadf8e3c1: after Allow the notice
 * cleared wrongly, PBX 0 packets, nearEnq=0; Android-11 0 packets 2-of-2), so
 * the DEVICE_SWITCH-when-alternate and REINVITE-fallback branches are REJECTED
 * per device evidence and removed: no lever may select them on any API level.
 *
 * Kept ONLY as an API-independent assertion helper (no branch selection): the
 * reopen lever wiring is the PAUSE_RESUME-universal rebuild
 * [rebuildCaptureByHoldResume] on every Android version (A 8315e8195 content),
 * and this seam asserts API-independence — the same proven lever regardless of
 * [sdkInt] / [hasAlternateCaptureDevice]. Below the Android-11 floor (API 30)
 * the device is outside the support floor; the proven PAUSE_RESUME lever is
 * selected there too rather than an API-gated surface.
 */
enum class MicReopenLever {
    NONE,
    PAUSE_RESUME,
}

/**
 * Pure-seam API-independent selection: [streaming] media running decides the
 * lever only — !streaming -> NONE (nothing to reopen; the pre-stream
 * Invoked-noop path already handles it before the lever is consulted);
 * streaming -> PAUSE_RESUME on every API level and every alternate-device
 * state (the arguments [sdkInt] and [hasAlternateCaptureDevice] are accepted
 * for the assertion surface and deliberately ignored: the lever is
 * API-independent per the floor-pin above).
 */
fun micReopenLever(
    streaming: Boolean,
    sdkInt: Int,
    hasAlternateCaptureDevice: Boolean,
): MicReopenLever {
    if (!streaming) return MicReopenLever.NONE
    return MicReopenLever.PAUSE_RESUME
}
