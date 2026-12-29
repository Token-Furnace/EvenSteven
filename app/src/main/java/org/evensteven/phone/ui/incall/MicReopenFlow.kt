package org.evensteven.phone.ui.incall

/**
 * #1249mic suggestion 2: host-side microphone-sound proof for the mid-call-grant
 * capture reopen. The reopen lever running without error ([Invoked] alone) never
 * clears the notice any more — the notice clears only after microphone sound was
 * counted within the watch window.
 *
 * - [PROVEN]: sound counted host-side after the reopen lever ran; the notice may
 *   clear (Invoked + stream-proven).
 * - [UNRESOLVED]: the lever ran but sound has not been counted yet (watch window
 *   open, retry pending) — the notice stays until the watch resolves.
 * - [DEAD]: the lever ran (or was refused) but sound was not counted within the
 *   window, after one retry-reopen — the honest Option-B persisted card owns the
 *   state while unresolved; the watcher keeps observing, so later counted sound
 *   still promotes PROVEN and clears the card; until then nothing claims sound.
 */
enum class MicReopenFlow {
    PROVEN,
    UNRESOLVED,
    DEAD,
}
