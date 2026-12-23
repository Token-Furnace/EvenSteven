package org.evensteven.phone.sip

/**
 * #750 Part B: provider video-capability verdict from the catalogue.
 *
 * - [UNSUPPORTED]: the provider is known to reject video outright (the
 *   shared [AudioOnlyProviderPolicy] audio-only rule, e.g. voip.ms).
 * - [SUPPORTED]: the provider is explicitly recorded as video-capable
 *   (none recorded yet in this slice).
 * - [UNKNOWN]: every other provider, including a blank/null domain.
 *   UNKNOWN never means unsupported: callers keep video available and let
 *   the call result decide.
 */
enum class VideoCapability { UNSUPPORTED, SUPPORTED, UNKNOWN }

/**
 * Pure, engine-neutral video-capability catalogue (issue #750 Part B, slice 2).
 *
 * One verdict function over the stored account domain. Reuses the single
 * [AudioOnlyProviderPolicy] classifier; the voip.ms rule is not copied here.
 * No Android, engine or Compose types.
 */
object VideoCapabilityPolicy {

    /**
     * Domains explicitly recorded as video-capable. Empty in this slice:
     * no provider has yet been verified as video-capable. When one is
     * recorded, [videoCapability] maps its normalized host to
     * [VideoCapability.SUPPORTED] after the audio-only check.
     */
    val supportedDomains: Set<String> = emptySet()

    /**
     * UNSUPPORTED iff [AudioOnlyProviderPolicy.isAudioOnlyProviderDomain]
     * matches (scheme/port/bracket normalization inherited from it);
     * otherwise UNKNOWN. SUPPORTED is never returned in this slice because
     * no known-capable provider is recorded yet.
     */
    fun videoCapability(domain: String?): VideoCapability = when {
        AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(domain) -> VideoCapability.UNSUPPORTED
        else -> VideoCapability.UNKNOWN
    }
}

/**
 * Issue #750 Part B: display name for a known video-unsupported provider
 * domain, or null when the domain is not a recorded audio-only provider.
 * Single shared classifier ([AudioOnlyProviderPolicy]) — no second rule.
 */
fun unsupportedVideoProviderName(domain: String?): String? =
    if (AudioOnlyProviderPolicy.isAudioOnlyProviderDomain(domain)) "VoIP.ms" else null

/**
 * Issue #750 Part B: the recorded provider answer shown for a rejected
 * video offer — the engine-neutral SIP display form of the 488 media
 * rejection, derived from [SipEndReason] rather than copied text.
 */
fun recordedVideoRejectionAnswer(): String =
    SipEndReason(code = 488, phrase = "Not Acceptable Here", server = null, raw = "").display

/**
 * Engine reason for an answered video offer whose video stream was refused.
 * RFC 3264 section 6: "To reject an offered stream, the port number in the
 * corresponding stream in the answer MUST be set to zero."
 */
const val VIDEO_ANSWER_PORT_ZERO_REASON = "video upgrade rejected: m=video port 0"

/**
 * What the other side answered when it refused video, or null when [reason]
 * is not a refusal. A refusal is 488, 415 or 606, or an answer with video
 * port 0 (RFC 3264 section 6). Timeouts, network errors, local send failures
 * and hangups are not refusals.
 */
fun videoRefusalAnswer(reason: String?): String? {
    if (reason == VIDEO_ANSWER_PORT_ZERO_REASON) return "200 OK, m=video 0"
    return SipEndReason.parse(reason.orEmpty()).takeIf { it.isMediaRejection }?.display
}

/** Visual state of the in-call video button (issue #750 Part B). */
enum class VideoButtonState { VISIBLE, GREY, HIDDEN }

/**
 * Reason cause for a [VideoButtonState.GREY] video button. Reason text
 * mapping stays UI-side in later slices; this is pure vocabulary.
 */
enum class VideoButtonReason { OFFLINE, NOT_VIDEO_LINE }

/**
 * Result of [videoButtonEligibility]: [reason] is non-null exactly when
 * [state] is [VideoButtonState.GREY].
 */
data class VideoButtonEligibility(
    val state: VideoButtonState,
    val reason: VideoButtonReason? = null,
)

/**
 * Shared pure video-button eligibility predicate (issue #750 Part B, slice 1).
 *
 * Inputs are plain booleans; sourcing them from engine/registration state is
 * slice 4. Rules:
 * - no video-enabled account at all -> [VideoButtonState.HIDDEN];
 * - a video-enabled account exists but the selected line cannot place video
 *   now -> [VideoButtonState.GREY] with [VideoButtonReason.NOT_VIDEO_LINE]
 *   (SIM or non-video SIP line) or [VideoButtonReason.OFFLINE] (selected
 *   video line offline);
 * - otherwise -> [VideoButtonState.VISIBLE].
 *
 * Precedence: when both [selectedAccountVideoCapable] and
 * [selectedAccountOnline] are false, NOT_VIDEO_LINE wins because a SIM or
 * non-video SIP line's online flag does not describe a usable video line.
 */
fun videoButtonEligibility(
    hasVideoEnabledAccount: Boolean,
    selectedAccountOnline: Boolean,
    selectedAccountVideoCapable: Boolean,
): VideoButtonEligibility {
    if (!hasVideoEnabledAccount) return VideoButtonEligibility(VideoButtonState.HIDDEN)
    if (!selectedAccountVideoCapable) {
        return VideoButtonEligibility(VideoButtonState.GREY, VideoButtonReason.NOT_VIDEO_LINE)
    }
    if (!selectedAccountOnline) {
        return VideoButtonEligibility(VideoButtonState.GREY, VideoButtonReason.OFFLINE)
    }
    return VideoButtonEligibility(VideoButtonState.VISIBLE)
}
