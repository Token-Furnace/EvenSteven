package org.evensteven.phone.ui.incall

import org.evensteven.events.EvenStevenEvent
import org.evensteven.events.EvenStevenEventDispatcher
import org.evensteven.events.EvenStevenTextDeduper

/**
 * One place for the in-call UI's event decisions (issue #489), so the
 * exactly-once and redaction rules are unit-testable without a device.
 *
 * Press policy: each physical press produces exactly ONE press event, emitted
 * by exactly one layer - the shared wrapper ([pressTile], [pressDtmf]) for
 * things that have one, otherwise the individual handler ([pressButton]).
 * State summaries carry only control state (active/enabled/stateDescription),
 * never caller identity. The AFTER state is deliberately null: Compose
 * handlers cannot read the post-recomposition value synchronously; the
 * following call_state event carries the transition.
 */
object InCallEventSites {

    const val SCREEN: String = "incall"

    const val TAG_TILE_FALLBACK: String = "incall_tile"

    /** Short, non-personal before-state for a control tile. */
    fun tileState(active: Boolean, enabled: Boolean, stateDescription: String?): String {
        val sb = StringBuilder("active=").append(active).append(";enabled=").append(enabled)
        if (stateDescription != null) sb.append(";state=").append(stateDescription)
        return sb.toString()
    }

    /**
     * Press of an in-call control tile. The tile
     * wrapper calls this exactly once; individual tile call sites must NOT
     * emit again.
     */
    fun pressTile(
        dispatcher: EvenStevenEventDispatcher,
        tag: String?,
        active: Boolean,
        enabled: Boolean,
        stateDescription: String?,
    ): EvenStevenEvent? {
        if (!enabled) return null
        return dispatcher.press(
            tag = tag ?: TAG_TILE_FALLBACK,
            screen = SCREEN,
            before = tileState(active, enabled, stateDescription),
        )
    }

    /**
     * Press of one in-call DTMF key. Carries the literal key
     * [EvenStevenEvent.Press.DTMF_KEY] and never the dialed digit.
     */
    fun pressDtmf(dispatcher: EvenStevenEventDispatcher): EvenStevenEvent? =
        dispatcher.press(
            tag = "incall_dtmf_key",
            screen = SCREEN,
            key = EvenStevenEvent.Press.DTMF_KEY,
        )

    /** Press of a single-purpose button/row/opener; [before] is a phase/enabled summary. */
    fun pressButton(
        dispatcher: EvenStevenEventDispatcher,
        tag: String,
        before: String? = null,
    ): EvenStevenEvent? = dispatcher.press(tag = tag, screen = SCREEN, before = before)

    /**
     * Distinct-value text emission for a surface: the deduper key remembers the
     * last displayed value, so a 500 ms timer that redraws the same string does
     * not flood the stream. Timer digits must never be part of [text].
     */
    fun textShown(
        dispatcher: EvenStevenEventDispatcher,
        deduper: EvenStevenTextDeduper,
        key: String,
        kind: String,
        text: String,
        screen: String = SCREEN,
    ): EvenStevenEvent? {
        if (!deduper.shouldEmit(key, text)) return null
        return dispatcher.text(kind = kind, text = text, screen = screen)
    }
}

/**
 * Stable catalog ids for in-call press events (issue #489). Where a real
 * `testTag` exists on the control it is the same string; the rest are
 * synthetic site ids following the #502 catalog naming
 * (`incall_<control>_<role>`). These are event tags only - no new semantics
 * tags are added to the UI in this slice.
 */
object InCallTags {
    const val KEYPAD = "incall_keypad"
    const val MUTE = "incall_mute"
    const val AUDIO_ROUTE = "incall_audio_route"
    const val MERGE = "incall_merge"
    const val HOLD = "incall_hold"
    const val VIDEO = "incall_video"
    const val SWITCH_CAMERA = "incall_switch_camera"

    const val ANSWER = "incall_answer_button"
    const val ANSWER_VIDEO = "incall_answer_video_button"
    const val DECLINE = "incall_decline_button"
    const val HANGUP = "incall_hangup_button"

    const val ENCRYPTION_CHIP = "incall_encryption_chip"
    const val STATS = "incall_stats_button"
    const val ZRTP_BANNER = "incall_zrtp_banner"
    const val ZRTP_VERIFY_ACTION = "incall_zrtp_verify_action"
    const val VIDEO_UPGRADE_DECLINE = "incall_video_upgrade_decline"
    const val VIDEO_UPGRADE_ANSWER = "incall_video_upgrade_answer"
    const val SECONDARY_BANNER = "incall_secondary_banner"
    const val SECONDARY_SWAP = "incall_secondary_swap"
    // #827: SIM call-waiting card over a live SIP call.
    const val CALL_WAITING_ANSWER = "incall_call_waiting_answer"
    const val CALL_WAITING_DECLINE = "incall_call_waiting_decline"
    const val PARTICIPANT_HANGUP = "incall_participant_hangup"
    const val RECORDING = "incall_recording_button"
    const val CAPTIONS = "incall_captions_toggle"
    const val CAMERA_PIP = "incall_camera_pip"
    const val HIDE_SELF_VIEW = "incall_hide_self_view"

    const val ROTATE_BUTTON = "incall_rotate_button"
    const val ROTATE_POPUP = "incall_rotate_popup"
    const val ROTATE_YES = "incall_rotate_yes"
    const val ROTATE_NO = "incall_rotate_no"

    const val ZRTP_DIALOG_CONFIRM = "incall_zrtp_dialog_confirm"
    const val ZRTP_DIALOG_REJECT = "incall_zrtp_dialog_reject"
    const val STATS_DIALOG_CLOSE = "incall_stats_dialog_close"
    const val AUDIO_ROUTE_ROW = "incall_audio_route_row"
    const val AUDIO_DIALOG_CLOSE = "incall_audio_dialog_close"

    const val RECORDING_CONSENT_START = "incall_recording_consent_start"
    const val RECORDING_CONSENT_CANCEL = "incall_recording_consent_cancel"

    // #1221: mic-missing notice on the in-call screen (card + Allow button).
    const val MIC_NOTICE = "incall_mic_notice"
    const val MIC_NOTICE_ALLOW = "incall_mic_notice_allow"
    const val MIC_NOTICE_MORE = "incall_mic_notice_more"

    // BT-FIX: headset "Try headset" notice button.
    const val BT_HEADSET_TRY = "incall_bt_headset_try"

    const val DTMF_KEY = "incall_dtmf_key"

    /** Every press tag the in-call UI can emit; the unit test drives each once. */
    val ALL: List<String> = listOf(
        KEYPAD, MUTE, AUDIO_ROUTE, MERGE, HOLD, VIDEO, SWITCH_CAMERA,
        ANSWER, ANSWER_VIDEO, DECLINE, HANGUP,
        ENCRYPTION_CHIP, STATS, ZRTP_BANNER, ZRTP_VERIFY_ACTION,
        VIDEO_UPGRADE_DECLINE, VIDEO_UPGRADE_ANSWER,
        SECONDARY_BANNER, SECONDARY_SWAP, CALL_WAITING_ANSWER, CALL_WAITING_DECLINE,
        PARTICIPANT_HANGUP,
        RECORDING, CAMERA_PIP, HIDE_SELF_VIEW,
        ROTATE_BUTTON, ROTATE_YES, ROTATE_NO,
        ZRTP_DIALOG_CONFIRM, ZRTP_DIALOG_REJECT, STATS_DIALOG_CLOSE,
        AUDIO_ROUTE_ROW, AUDIO_DIALOG_CLOSE,
        RECORDING_CONSENT_START, RECORDING_CONSENT_CANCEL,
        MIC_NOTICE_ALLOW,
        BT_HEADSET_TRY,
        MIC_NOTICE_MORE,
        DTMF_KEY,
    )
}
