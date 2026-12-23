package org.evensteven.phone.model

/**
 * Presentation of a remote identity as reported by Telecom for one field of a
 * cellular call: the handle (number) and, separately, the caller display name.
 *
 * This type is deliberately Android-free. Mapping Telecom's integer
 * presentation constants to this enum happens only at the boundary in
 * `CellularCallManager`; unknown integers map to [UNKNOWN] there.
 */
enum class CallerPresentation {
    ALLOWED,
    RESTRICTED,
    UNKNOWN,
    PAYPHONE,
    UNAVAILABLE,
}

/** Stable label key (#20 slice 2): null when the caller carries no presentation label (ALLOWED); app-side resolver maps [labelKey] to the localized string resource. */
val CallerPresentation.labelKey: String?
    get() = if (this == CallerPresentation.ALLOWED) null else name

/**
 * What may be shown (and looked up) for one remote identity.
 *
 * [showNumber] / [showName] gate the corresponding populated value before it
 * is rendered or fed to any name merge; [allowLookup] gates the contacts
 * lookup itself, so a restricted/unknown number is never used as a lookup
 * oracle and a cached contact for it must be forgotten by the caller.
 * The caller additionally gates the contact photo on `showName && allowLookup`
 * (photo follows the name; see [presentationAllowsIdentity]).
 */
data class CallerPresentationDecision(
    val showNumber: Boolean,
    val showName: Boolean,
    val allowLookup: Boolean,
)

/**
 * Single-place policy for issue #29 (D1). Flip behaviour here only.
 *
 * Implemented exactly as:
 * - `showNumber = numberPres != RESTRICTED && numberPres != UNAVAILABLE`
 * - `showName = namePres == ALLOWED || namePres == UNKNOWN`
 *   (so `namePres == PAYPHONE` / `UNAVAILABLE` — and RESTRICTED — never show a name)
 * - `allowLookup = numberPres == ALLOWED`
 *
 * Full table (`showNumber/showName/allowLookup`), columns are the name
 * presentation in enum order ALLOWED, RESTRICTED, UNKNOWN, PAYPHONE,
 * UNAVAILABLE:
 *
 * | number \ name | ALLOWED    | RESTRICTED | UNKNOWN    | PAYPHONE   | UNAVAILABLE |
 * |----------------|------------|------------|------------|------------|-------------|
 * | ALLOWED        | true/true/true | true/false/true | true/true/true | true/false/true | true/false/true |
 * | RESTRICTED     | false/true/false | false/false/false | false/true/false | false/false/false | false/false/false |
 * | UNKNOWN        | true/true/false | true/false/false | true/true/false | true/false/false | true/false/false |
 * | PAYPHONE       | true/true/false | true/false/false | true/true/false | true/false/false | true/false/false |
 * | UNAVAILABLE    | false/true/false | false/false/false | false/true/false | false/false/false | false/false/false |
 *
 * Notes:
 * - ALLOWED/ALLOWED is the legacy path: show and look up, unchanged.
 * - RESTRICTED on either field hides only that field; lookup is allowed
 *   only when the number itself is ALLOWED (even if the name is restricted,
 *   the cached name/photo are then suppressed by the caller via showName).
 * - PAYPHONE as a *name* presentation hides the name; as a *number*
 *   presentation the number is shown but no lookup runs.
 * - UNAVAILABLE as a *number* presentation hides the number even if a
 *   handle value is populated; as a *name* presentation it hides the name.
 *   No lookup runs for it.
 * - UNKNOWN fails open for display of populated values (some carriers
 *   report UNKNOWN for ordinary callers) but never runs a contact lookup.
 */
fun presentationAllowsIdentity(
    numberPres: CallerPresentation,
    namePres: CallerPresentation,
): CallerPresentationDecision = CallerPresentationDecision(
    showNumber = numberPres != CallerPresentation.RESTRICTED &&
        numberPres != CallerPresentation.UNAVAILABLE,
    // PAYPHONE, UNAVAILABLE (and RESTRICTED) name presentations fall through to false.
    showName = namePres == CallerPresentation.ALLOWED || namePres == CallerPresentation.UNKNOWN,
    allowLookup = numberPres == CallerPresentation.ALLOWED,
)
