package org.evensteven.phone.screening

/**
 * Per-texts spam-list choice (ES-SMS23, ScamCallCheck extension to texts).
 * Declared weakest-first so the enum's natural (ordinal) order is the
 * strength order: OFF < WARN < MOVE_TO_BLOCKED.
 */
enum class TextsListChoice { OFF, WARN, MOVE_TO_BLOCKED }

/**
 * The strongest action a texts-channel spam-list match may ask for.
 * App-side (SLICE B) maps the matching lists' choices through
 * [strongestTextsAction] and passes the resulting action into
 * [SmsScreeningCoordinator.onIncomingSms] as `textsListAction`; null (the
 * default) is the legacy no-list behaviour.
 */
sealed interface TextsListAction {
    data object MoveToBlocked : TextsListAction
    data object Warn : TextsListAction
}

/**
 * Strongest action per channel, deterministic: MOVE_TO_BLOCKED when any
 * entry is MOVE_TO_BLOCKED, else WARN when any entry is WARN, else null.
 */
fun strongestTextsAction(matching: List<TextsListChoice>): TextsListAction? = when {
    TextsListChoice.MOVE_TO_BLOCKED in matching -> TextsListAction.MoveToBlocked
    TextsListChoice.WARN in matching -> TextsListAction.Warn
    else -> null
}

/**
 * Name of a strongest-choice list, deterministic: among the entries whose
 * choice equals the strongest choice present, the FIRST in list order
 * (stable input order). Used for ONE notice only; empty [matching] has no
 * name (null).
 */
fun chooseListName(matching: List<Pair<String, TextsListChoice>>): String? {
    if (matching.isEmpty()) return null
    val strongest = matching.maxOf { it.second }
    return matching.firstOrNull { it.second == strongest }?.first
}
