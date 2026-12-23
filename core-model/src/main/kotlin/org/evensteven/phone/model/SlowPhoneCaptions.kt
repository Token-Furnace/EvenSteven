package org.evensteven.phone.model

/** Result of the on-device speed check (#834). Never derived from a device name. */
enum class CaptionSpeed { UNKNOWN, FAST, SLOW }

/** What is remembered about this phone; [callsBehind] counts calls in which captions fell behind (#834). */
data class CaptionSpeedRecord(val speed: CaptionSpeed = CaptionSpeed.UNKNOWN, val callsBehind: Int = 0)

/**
 * What the user wants when the phone is too slow to caption both sides live (#834).
 *
 * The two `*_LATER` choices record one side encrypted during the call and
 * caption it after the call; the other side stays live.
 */
enum class SlowPhoneCaptions(
    /** True only for [THEIR_SIDE_LATER]: the other person's side is the recorded one. */
    val recordsOtherPerson: Boolean,
    /** True for the two `*_LATER` choices: audio is saved during the call. */
    val savesAudio: Boolean,
) {
    /** Not chosen yet: show the popup. Nothing is stored before the user answers. */
    ASK(recordsOtherPerson = false, savesAudio = false),

    /** Other person live; own side is recorded encrypted and written up after the call. */
    MY_SIDE_LATER(recordsOtherPerson = false, savesAudio = true),

    /** Own side live; the other person's side is recorded encrypted and written up after the call. */
    THEIR_SIDE_LATER(recordsOtherPerson = true, savesAudio = true),

    /** Other person live; own side is neither captioned nor stored. */
    OTHER_PERSON_ONLY(recordsOtherPerson = false, savesAudio = false),

    /** Own side live; the other person's side is neither captioned nor stored. */
    MY_SIDE_ONLY(recordsOtherPerson = false, savesAudio = false),

    /** No captions while the phone is too slow. */
    OFF(recordsOtherPerson = false, savesAudio = false),
    ;

    companion object {
        /** Unknown or damaged values ask again: never assume consent to store audio. */
        fun fromStorage(raw: String?): SlowPhoneCaptions = entries.firstOrNull { it.name == raw } ?: ASK
    }
}

/** What happens to one side of a call on a phone too slow for both live (#834). */
enum class SideCaptions { LIVE, SAVE_FOR_LATER, NONE }

/** How one call is captioned, from the speed and the remembered choice (#834). */
data class CaptionPlan(val far: SideCaptions, val near: SideCaptions, val ask: Boolean) {
    /** What happens to [direction] in this plan. */
    fun side(direction: CaptionDirection): SideCaptions = when (direction) {
        CaptionDirection.NEAR -> near
        CaptionDirection.FAR -> far
    }

    /** The side saved for later, or null when nothing is saved. */
    val savedSide: CaptionDirection?
        get() = when {
            far == SideCaptions.SAVE_FOR_LATER -> CaptionDirection.FAR
            near == SideCaptions.SAVE_FOR_LATER -> CaptionDirection.NEAR
            else -> null
        }

    /** At least one side is captioned live right now. */
    val anyLive: Boolean
        get() = far == SideCaptions.LIVE || near == SideCaptions.LIVE

    companion object {
        /**
         * [CaptionSpeed.UNKNOWN] tries both sides live; falling behind re-judges it as SLOW.
         * [SlowPhoneCaptions.ASK] keeps the original behaviour: the other person live,
         * the own side off, nothing saved, and the question still to ask.
         */
        fun of(speed: CaptionSpeed, choice: SlowPhoneCaptions): CaptionPlan = when {
            speed != CaptionSpeed.SLOW ->
                CaptionPlan(far = SideCaptions.LIVE, near = SideCaptions.LIVE, ask = false)

            choice == SlowPhoneCaptions.MY_SIDE_LATER ->
                CaptionPlan(far = SideCaptions.LIVE, near = SideCaptions.SAVE_FOR_LATER, ask = false)

            choice == SlowPhoneCaptions.THEIR_SIDE_LATER ->
                CaptionPlan(far = SideCaptions.SAVE_FOR_LATER, near = SideCaptions.LIVE, ask = false)

            choice == SlowPhoneCaptions.MY_SIDE_ONLY ->
                CaptionPlan(far = SideCaptions.NONE, near = SideCaptions.LIVE, ask = false)

            choice == SlowPhoneCaptions.OFF ->
                CaptionPlan(far = SideCaptions.NONE, near = SideCaptions.NONE, ask = false)

            else -> CaptionPlan(
                far = SideCaptions.LIVE,
                near = SideCaptions.NONE,
                ask = choice == SlowPhoneCaptions.ASK,
            )
        }
    }
}

/** Why a saved side could not be written up (#834). Null while pending or done. */
enum class WriteUpFailure { NO_MODEL, ENGINE_FAILED, AUDIO_DAMAGED, KEY_LOST, TOO_OLD }

/** Why a pending write-up is waiting right now (#834). [NONE] when it could run. */
enum class WriteUpWait { NONE, IN_CALL, HOT, BATTERY_LOW }

/**
 * Per-call write-up state as the UI sees it (#834): the [state], which
 * [side] was saved for later, and why it [failure]d when it did.
 */
data class WriteUpInfo(
    val state: NearWriteUp,
    val side: CaptionDirection = CaptionDirection.NEAR,
    val failure: WriteUpFailure? = null,
)
