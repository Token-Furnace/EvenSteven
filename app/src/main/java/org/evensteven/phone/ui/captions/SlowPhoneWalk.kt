package org.evensteven.phone.ui.captions

import org.evensteven.phone.model.SlowPhoneCaptions

/** The screens of the slow-phone walkthrough (#834). */
internal enum class SlowPhoneStep { SIDES, WHICH_LIVE, CONFIRM_RECORD_OTHER }

/** What the user can tap on those screens. */
internal enum class SlowPhonePick { BOTH, ONE_SIDE, OFF, OTHER_PERSON_LIVE, ME_LIVE, RECORD_OTHER_PERSON }

/**
 * Where the user is in the walkthrough. [both] remembers the first answer:
 * with it, the side that is not live is recorded. Pure, nothing is stored here.
 */
internal data class SlowPhoneWalk(
    val step: SlowPhoneStep = SlowPhoneStep.SIDES,
    val both: Boolean = false,
) {
    /** [choice] is set only by the last tap of a path; before that nothing may be stored. */
    data class Next(val walk: SlowPhoneWalk, val choice: SlowPhoneCaptions? = null)

    fun pick(pick: SlowPhonePick): Next = when {
        step == SlowPhoneStep.SIDES && pick == SlowPhonePick.BOTH ->
            Next(SlowPhoneWalk(SlowPhoneStep.WHICH_LIVE, both = true))
        step == SlowPhoneStep.SIDES && pick == SlowPhonePick.ONE_SIDE ->
            Next(SlowPhoneWalk(SlowPhoneStep.WHICH_LIVE, both = false))
        step == SlowPhoneStep.SIDES && pick == SlowPhonePick.OFF -> Next(this, SlowPhoneCaptions.OFF)
        step == SlowPhoneStep.WHICH_LIVE && pick == SlowPhonePick.OTHER_PERSON_LIVE -> Next(
            this,
            if (both) SlowPhoneCaptions.MY_SIDE_LATER else SlowPhoneCaptions.OTHER_PERSON_ONLY,
        )
        step == SlowPhoneStep.WHICH_LIVE && pick == SlowPhonePick.ME_LIVE ->
            // Recording the other person needs one more, explicit, yes.
            if (both) Next(copy(step = SlowPhoneStep.CONFIRM_RECORD_OTHER))
            else Next(this, SlowPhoneCaptions.MY_SIDE_ONLY)
        step == SlowPhoneStep.CONFIRM_RECORD_OTHER && pick == SlowPhonePick.RECORD_OTHER_PERSON ->
            Next(this, SlowPhoneCaptions.THEIR_SIDE_LATER)
        else -> Next(this)
    }

    /** The screen before this one; null on the first. */
    fun back(): SlowPhoneWalk? = when (step) {
        SlowPhoneStep.SIDES -> null
        SlowPhoneStep.WHICH_LIVE -> SlowPhoneWalk()
        SlowPhoneStep.CONFIRM_RECORD_OTHER -> copy(step = SlowPhoneStep.WHICH_LIVE)
    }
}
