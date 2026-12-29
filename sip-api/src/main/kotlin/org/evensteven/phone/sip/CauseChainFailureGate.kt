package org.evensteven.phone.sip

/**
 * #833 slice b consumer-side failure-class gate (review B2 repair).
 *
 * Pure Kotlin (no android.* imports) so it is host-testable on the JVM and
 * safe to call from the UI consumer (MainActivity). Mirrors slice c's
 * [SipCallTransitions.classifyEnded] outgoing failed computation where the
 * [CauseChain] fields allow it, plus the B2 outgoing-attempt clauses below.
 *
 * A [CauseChain] is in the failure class (show the CallFailureDialog) iff it
 * is an outgoing call that failed, i.e. ALL of the guards pass and one of
 * the clauses fires:
 *
 * Guards (never shown when tripped):
 *   - incoming ([CauseChain.isIncoming]) - #833: no message for incoming calls;
 *   - locally ended (telecomCode LOCAL(2) = our hangup, REJECTED(6) = our
 *     decline, per the UCC rule locallyEnded = cause == LOCAL || REJECTED;
 *     CANCELED(4) = outgoing call cancelled on this phone before it was
 *     placed, AOSP Telephony OUTGOING_CANCELED) -
 *     user-cancelled / own-decline never shows.
 *
 * Clauses:
 *   1. peer final SIP 3xx-6xx (sipStatus in 300..699, RFC 3261 §7.2 status
 *      line: a 3xx-6xx code is a final response, never a 1xx provisional),
 *      or a SIP-protocol Reason cause in 300..699 (RFC 3326 §2:
 *      `Reason: SIP;cause=<sip-code>` - the cause IS a SIP status code).
 *      A Q.850-protocol Reason cause is NOT a SIP final code: RFC 3326 §2
 *      carries the ITU-T Q.850 cause value (1..127 class, e.g. 34) in the
 *      same parameter syntax, and RFC 3398 §7.2.4.1 only *maps* such causes
 *      to SIP codes - so a Q.850 cause alone never qualifies here, and is
 *      never derived from or substituted for the SIP code. It still reaches
 *      the small line via sipReasonCause when a peer final SIP code exists.
 *   2. telecomCode ERROR(1)/BUSY(7) class (incl. media-lost ERROR ends).
 *   3. no-final timeout class (provisionalOnly == true / classKey noFinal-*),
 *      published only by the svc-e producer after its own outgoing +
 *      never-connected + !locallyEnded + !mediaLost checks.
 *   4. outgoing, never connected ([CauseChain.neverConnected]): the attempt
 *      was placed and ended before connecting without our own hangup, so
 *      ANY remaining telecomCode (UNKNOWN(0), REMOTE(3) remote decline,
 *      MISSED(5) no-answer, RESTRICTED(8), OTHER(9)) is a
 *      failed outgoing call (busy / no answer / declined / unavailable /
 *      refused / unknown). This is the clause review B2 found missing:
 *      before it, only ERROR/BUSY cellular ends ever showed.
 *   5. a real (non-defaulted) numeric telephony / precise / IMS cause on a
 *      non-REMOTE end: telephonyCause/preciseCause that did NOT come from
 *      the ConnectionService ctor defaults (AOSP 36 / 65535, see the
 *      *Defaulted flags), or an imsCode/imsExtra. REMOTE(3) is excluded
 *      here because it is also the normal far-end hangup code after
 *      answer; an outgoing REMOTE *before* connect is already clause 4.
 *
 * Never shown, even though a chain may be published:
 *   - normal-end REMOTE(3) after answer (neverConnected == false)
 *   - user-cancel LOCAL(2) / CANCELED(4), user decline REJECTED(6)
 *   - answered-intercept REMOTE NORMAL short-call
 *   - every incoming end (guard above), incl. incoming 603/ERROR
 *
 * Total: null chain -> false.
 *
 * Capture privacy rule: telecomLabel / telecomDescription / telecomReason /
 * imsExtraText are debug-view-only free text and must NOT drive
 * classification; only the numeric codes and the boolean capture facts
 * above are used.
 *
 * ---------------------------------------------------------------------------
 * Fields the chain carries (honest mapping)
 * ---------------------------------------------------------------------------
 * (a) direction / isIncoming - MAPPED since the B2 repair:
 *     [CauseChain.isIncoming] defaults false (legacy/hand-built chains keep
 *     the old direction-agnostic behaviour) and every production publisher
 *     sets it: VoipConnection (its isIncoming), CellularCallManager
 *     (Call.Details.callDirection API 29+, tracked state below that),
 *     the coordinator conn==null carry (endedInfo.isIncoming), and the
 *     svc-e no-final producer (outgoing-only, false).
 *
 * (b) neverConnected - MAPPED since the B2 repair:
 *     [CauseChain.neverConnected] defaults false and every production
 *     publisher sets it: VoipConnection (connection state not ACTIVE/
 *     HOLDING), CellularCallManager (details.connectTimeMillis == 0),
 *     the coordinator carry (endedInfo.connectedAtMs == 0), and the
 *     no-final producer (true - isProvisionalOnlyEnd requires it).
 *     Clause 4 is the only clause that needs it; answered-then-ended
 *     chains carry false and stay silent unless clause 1/2/5 fires.
 *
 * (c) mediaLost - MAPPED, not a field: the chain has no mediaLost flag; a
 *     media-lost "Connection lost" end is carried as telecomCode ERROR(1)
 *     and is covered by clause 2 (the same lossy mapping slice c uses).
 *
 * (d) locallyEnded - MAPPED, not a field: derived as telecomCode LOCAL(2) or
 *     REJECTED(6) per UnifiedCallCoordinator (locallyEnded = cause == LOCAL
 *     || cause == REJECTED), plus CANCELED(4) for SIM calls. It is a guard here: it suppresses every clause,
 *     so our own hangup/decline (incl. an incoming decline publishing
 *     REJECTED(6)) shows NO failure message.
 *
 * DisconnectCause numeric constants (public API 23+):
 *   UNKNOWN=0 ERROR=1 LOCAL=2 REMOTE=3 CANCELED=4 MISSED=5 REJECTED=6
 *   BUSY=7 RESTRICTED=8 OTHER=9
 * Used as literals so this file stays free of android.* imports.
 */
private const val TELECOM_ERROR = 1
private const val TELECOM_LOCAL = 2
private const val TELECOM_REMOTE = 3
private const val TELECOM_CANCELED = 4
private const val TELECOM_REJECTED = 6
private const val TELECOM_BUSY = 7

/** SIP final-response range (peer reject / busy / decline / remote cancel). */
private const val SIP_FINAL_LOW = 300
private const val SIP_FINAL_HIGH = 699

/** Class key prefix published by svc-e for the no-final-response timeout class. */
private const val NO_FINAL_CLASS_KEY_PREFIX = "noFinal-"

/**
 * Returns true when [chain] is a failed OUTGOING call-end that the consumer
 * must surface as the CallFailureDialog. False for null chains, every
 * incoming chain, every locally-ended (user-cancelled / own-decline) chain,
 * and every normally answered/ended chain.
 */
fun isFailureClass(chain: CauseChain?): Boolean {
    val c = chain ?: return false

    // Guards: incoming calls and our own hangup/decline never show (#833).
    if (c.isIncoming) return false
    val telecomCode = c.telecomCode
    // locally-ended <=> our own hangup/decline (LOCAL / REJECTED) per UCC rule,
    // or a SIM call cancelled before it was placed (CANCELED).
    val locallyEnded = telecomCode == TELECOM_LOCAL || telecomCode == TELECOM_REJECTED ||
        telecomCode == TELECOM_CANCELED
    // #833 90s no-answer (Shri 27 Dec): the app's own ringing-limit end of an
    // unanswered internet call is still a failure the user must see ("No
    // answer"), so the own-hangup guard never silences exactly that end; every
    // other locally-ended chain (user tap End, own decline) stays silent.
    if (locallyEnded && c.appEndedRingingLimit != true) return false

    // 1. peer final SIP 3xx-6xx. A Reason-header cause only counts as a SIP
    // final code when its protocol is not Q.850 (RFC 3326 §2: SIP-protocol
    // cause is a SIP status code; Q.850 cause is a PSTN cause value mapped
    // to SIP only by RFC 3398 §7.2.4.1, never a final code by itself).
    val sipProtocolReasonFinal = c.sipReasonCause != null &&
        c.sipReasonCause in SIP_FINAL_LOW..SIP_FINAL_HIGH &&
        !c.sipReasonProtocol.equals("Q.850", ignoreCase = true)
    val peerFinalResponse = (c.sipStatus != null && c.sipStatus in SIP_FINAL_LOW..SIP_FINAL_HIGH) ||
        sipProtocolReasonFinal
    val showPeerFinal = peerFinalResponse

    // 2. telecomCode ERROR / BUSY class (covers media-loss ERROR ends).
    // REJECTED(6) never reaches here (locally-ended guard above).
    val showTelecom = telecomCode == TELECOM_ERROR || telecomCode == TELECOM_BUSY

    // 4. no-final timeout class published by svc-e (producer guarantees
    // outgoing + never-connected + !locallyEnded + !mediaLost; guards above
    // re-check isIncoming/locallyEnded on the chain itself).
    val showNoFinal = c.provisionalOnly == true ||
        (c.classKey != null && c.classKey.startsWith(NO_FINAL_CLASS_KEY_PREFIX))

    // 5. B2: placed outgoing, never connected, not locally ended -> failed
    // attempt whatever the remaining telecom code (incl. UNKNOWN(0)).
    val showOutgoingNeverConnected = c.neverConnected

    // 6. B2: real numeric telephony/IMS cause (ctor-defaulted values are
    // flagged defaulted and never qualify). REMOTE(3) excluded: it is the
    // normal answered far-end hangup code; a pre-connect REMOTE decline is
    // already clause 5 above.
    val hasRealNumericCause =
        (c.telephonyCause != null && !c.telephonyCauseDefaulted) ||
            (c.preciseCause != null && !c.preciseCauseDefaulted) ||
            c.imsCode != null || c.imsExtra != null
    val showNumericCause = hasRealNumericCause && telecomCode != TELECOM_REMOTE

    return showPeerFinal || showTelecom || showNoFinal ||
        showOutgoingNeverConnected || showNumericCause
}

/**
 * The unread failure after a call ended with [ended]: a new failure replaces
 * [pending]; a normal, missed or own-ended call leaves it for the user to close.
 */
fun pendingFailureAfter(pending: CauseChain?, ended: CauseChain): CauseChain? =
    if (isFailureClass(ended)) ended else pending
