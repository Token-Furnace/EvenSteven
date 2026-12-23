package org.evensteven.phone.model

/** Result of the on-device speed check (#834). Never derived from a device name. */
enum class CaptionSpeed { UNKNOWN, FAST, SLOW }

/**
 * What is remembered about this phone; [callsBehind] counts calls in which captions fell behind (#834).
 *
 * [oneSideTooSlow] is the Nemotron check's finer verdict stored beside
 * [speed]: true only when even one side alone was too slow, so
 * [CaptionSpeed.SLOW] (both sides together too slow, one side still usable)
 * stays the one-side path while this flag is what demotes the phone to
 * Moonshine. Moonshine's check never sets it.
 */
data class CaptionSpeedRecord(
    val speed: CaptionSpeed = CaptionSpeed.UNKNOWN,
    val callsBehind: Int = 0,
    val oneSideTooSlow: Boolean = false,
)

/** What the user wants when the phone is too slow to caption both sides live (#834). */
enum class SlowPhoneCaptions {
    /** Not chosen yet: show the popup. Nothing is stored before the user answers. */
    ASK,

    /** Other person live; own side is recorded encrypted and written up after the call. */
    MY_SIDE_LATER,

    /** Other person live; own side is neither captioned nor stored. */
    OTHER_PERSON_ONLY,

    /** No captions while the phone is too slow. */
    OFF,
    ;

    companion object {
        /** Unknown or damaged values ask again: never assume consent to store audio. */
        fun fromStorage(raw: String?): SlowPhoneCaptions = entries.firstOrNull { it.name == raw } ?: ASK
    }
}

/** What happens to the user's own side in one call (#834). */
enum class NearCaptions { LIVE, SAVE_FOR_LATER, NONE }

/** How one call is captioned, from the speed and the remembered choice (#834). */
data class CaptionPlan(val far: Boolean, val near: NearCaptions, val ask: Boolean) {
    companion object {
        /** [CaptionSpeed.UNKNOWN] tries both sides live; falling behind re-judges it as SLOW. */
        fun of(speed: CaptionSpeed, choice: SlowPhoneCaptions): CaptionPlan = when {
            speed != CaptionSpeed.SLOW -> CaptionPlan(far = true, near = NearCaptions.LIVE, ask = false)
            choice == SlowPhoneCaptions.MY_SIDE_LATER ->
                CaptionPlan(far = true, near = NearCaptions.SAVE_FOR_LATER, ask = false)
            choice == SlowPhoneCaptions.OFF -> CaptionPlan(far = false, near = NearCaptions.NONE, ask = false)
            else -> CaptionPlan(far = true, near = NearCaptions.NONE, ask = choice == SlowPhoneCaptions.ASK)
        }
    }
}
