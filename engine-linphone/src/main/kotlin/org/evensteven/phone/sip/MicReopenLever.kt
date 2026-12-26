package org.evensteven.phone.sip

/**
 * #1249mic2 lever selection seam (luna-pipe patch, test+seam only): which
 * reopen lever rebuilds capture after a mid-call RECORD_AUDIO grant.
 *
 * Selection (verbatim per the relayed patch):
 * - !streaming -> NONE (nothing to reopen; the pre-stream Invoked-noop path
 *   already handles it before the lever is consulted)
 * - API 30 (Android-11 floor, per the Android-11 support order) -> PAUSE_RESUME
 *   regardless of an alternate capture device — PAUSE_RESUME is the
 *   device-proven lever (hold+resume re-creates the capture reader and re-runs
 *   the permission check with the grant in place; owner runs: S25 hand
 *   hold+resume 828 packets, Android-11 OnePlus Nord N10 hold+resume 586/565
 *   packets vs 0 packets after Allow alone, 2 of 2)
 * - API 31+ -> DEVICE_SWITCH when an alternate record-capable capture device
 *   exists, else REINVITE as the fallback.
 *
 * Composition with the hold-resume rebuild (issues-b repair-round-2 head
 * 8315e8195): the PAUSE_RESUME branch runs the proven hold/resume pair
 * [rebuildCaptureByHoldResume] — hold then resume within the same call through
 * the same pause()/resume() primitives the hold/resume path uses, exactly once
 * per reopen, with the lab-audio skip, held-state skip and restore-on-refusal
 * guards; the DEVICE_SWITCH / REINVITE branches run the round-1 switch-and-back
 * helper [switchInputDeviceAndBack], which switches to another record-capable
 * device and back (stop+start #1/#2) when an alternate exists and falls back to
 * the re-INVITE re-offer (call.update(params)) when it does not.
 */
enum class MicReopenLever {
    NONE,
    PAUSE_RESUME,
    DEVICE_SWITCH,
    REINVITE,
}

/**
 * Pure-seam selection: [streaming] media running, [sdkInt] the device API level,
 * [hasAlternateCaptureDevice] whether a record-capable capture device other than
 * the current input exists. Below the Android-11 floor (API 30) the device is
 * outside the support floor; the proven PAUSE_RESUME lever is selected there
 * too rather than an API-gated surface.
 */
fun micReopenLever(
    streaming: Boolean,
    sdkInt: Int,
    hasAlternateCaptureDevice: Boolean,
): MicReopenLever {
    if (!streaming) return MicReopenLever.NONE
    // Android-11 floor (API 30) per the Android-11 support order: the proven
    // lever regardless of an alternate device.
    if (sdkInt <= 30) return MicReopenLever.PAUSE_RESUME
    return if (hasAlternateCaptureDevice) MicReopenLever.DEVICE_SWITCH
    else MicReopenLever.REINVITE
}
