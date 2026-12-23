package org.evensteven.phone.model

/** Result of the on-device speed check (#834). Never derived from a device name. */
enum class CaptionSpeed { UNKNOWN, FAST, SLOW }

/** What is remembered about this phone; [callsBehind] counts calls in which captions fell behind (#834). */
data class CaptionSpeedRecord(val speed: CaptionSpeed = CaptionSpeed.UNKNOWN, val callsBehind: Int = 0)

/** What the user wants when the phone is too slow to caption both sides live (#834). */
enum class SlowPhoneCaptions {
    /** Not chosen yet: show the popup. Nothing is stored before the user answers. */
    ASK,

    MY_SIDE_LATER,
    THEIR_SIDE_LATER,
    OTHER_PERSON_ONLY,
    MY_SIDE_ONLY,
    OFF,
    ;

    val recordsOtherPerson: Boolean get() = this == THEIR_SIDE_LATER
    val savesAudio: Boolean get() = this == MY_SIDE_LATER || this == THEIR_SIDE_LATER

    companion object {
        /** Unknown or damaged values ask again: never assume consent to store audio. */
        fun fromStorage(raw: String?): SlowPhoneCaptions = entries.firstOrNull { it.name == raw } ?: ASK
    }
}

enum class SideCaptions { LIVE, SAVE_FOR_LATER, NONE }

data class CaptionPlan(val far: SideCaptions, val near: SideCaptions, val ask: Boolean) {
    companion object {
        fun of(speed: CaptionSpeed, choice: SlowPhoneCaptions): CaptionPlan {
            fun plan(far: SideCaptions, near: SideCaptions) = CaptionPlan(far, near, ask = false)
            val live = SideCaptions.LIVE
            val later = SideCaptions.SAVE_FOR_LATER
            val none = SideCaptions.NONE
            if (speed != CaptionSpeed.SLOW) return plan(live, live)
            return when (choice) {
                SlowPhoneCaptions.ASK -> CaptionPlan(live, none, ask = true)
                SlowPhoneCaptions.MY_SIDE_LATER -> plan(live, later)
                SlowPhoneCaptions.THEIR_SIDE_LATER -> plan(later, live)
                SlowPhoneCaptions.OTHER_PERSON_ONLY -> plan(live, none)
                SlowPhoneCaptions.MY_SIDE_ONLY -> plan(none, live)
                SlowPhoneCaptions.OFF -> plan(none, none)
            }
        }
    }
}

enum class WriteUpFailure { NO_MODEL, ENGINE_FAILED, AUDIO_DAMAGED, KEY_LOST, TOO_OLD }

enum class WriteUpWait { NONE, IN_CALL, HOT, BATTERY_LOW }

data class WriteUpInfo(
    val state: NearWriteUp,
    val side: CaptionDirection = CaptionDirection.NEAR,
    val failure: WriteUpFailure? = null,
)
