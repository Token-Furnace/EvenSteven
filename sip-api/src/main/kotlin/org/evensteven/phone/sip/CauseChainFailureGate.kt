package org.evensteven.phone.sip

/**
 * #833 slice b consumer-side failure-class gate.
 *
 * Pure Kotlin (no android.* imports) so it is host-testable on the JVM and
 * safe to call from the UI consumer (MainActivity). Mirrors slice c's
 * [SipCallTransitions.classifyEnded] outgoing failed computation exactly where
 * the [CauseChain] fields allow it; the chain has no direction field, so the
 * mirror is direction-agnostic (see "Fields the chain cannot carry" below).
 *
 * A [CauseChain] is in the failure class (show the CallFailureDialog) iff the
 * chain carries a failure-class end, i.e. one of:
 *   1. peer final SIP 3xx-6xx, not locally ended
 *        (sipStatus or Reason-header cause in 300..699;
 *         locally-ended <=> telecomCode LOCAL(2)/REJECTED(6) per UCC rule)
 *   2. telecomCode ERROR(1)/BUSY(7) class (slice-c-strict; REJECTED(6) is our own
 *        decline and shows via nothing - an incoming decline must show NO message)
 *   3. media-lost "Connection lost" end (Telecom ERROR media-loss; carried as
 *        telecomCode ERROR(1) - CauseChain has no separate mediaLost field)
 *   4. no-final timeout class (provisionalOnly == true / classKey noFinal-*),
 *        not locally ended (slice-c-strict mirror)
 *
 * Never shown, even though a chain may be published:
 *   - normal-end REMOTE(3) after answer
 *   - user-cancel LOCAL(2)
 *   - user decline REJECTED(6) (incoming-call decline included)
 *   - answered-intercept REMOTE NORMAL short-call
 *
 * Total: null chain -> false.
 *
 * Capture privacy rule: telecomLabel / telecomDescription / telecomReason are
 * debug-view-only free text and must NOT drive classification; only the
 * numeric codes above are used.
 *
 * ---------------------------------------------------------------------------
 * Fields the chain cannot carry (honest mapping; no silent assumption)
 * ---------------------------------------------------------------------------
 * CauseChain carries numeric cause codes only. It has NO direction/isIncoming
 * field, NO connectedAtMs/neverConnected flag, NO mediaLost flag and NO
 * locallyEnded flag. The gate therefore filters on the chain's codes only and
 * maps every absent/implicit field as follows:
 *
 * (a) direction / isIncoming - UNMAPPED (no field exists).
 *     The gate is direction-agnostic: it applies clauses 1-4 to the chain's
 *     codes, without a direction guard. Documented misfire class (not a bug
 *     introduced here): an incoming call whose captured end carries a failure
 *     code can qualify and render the dialog:
 *       - incoming cellular disconnect ERROR(1)/BUSY(7):
 *         CellularCallManager.captureDisconnectCause (:304) fires for every
 *         tracked call (onCallAdded :181 registers incoming RINGING calls;
 *         onStateChanged/onDetailsChanged capture on DISCONNECTED), and the
 *         coordinator onCellularCallFailure wiring (:189-195) has no direction
 *         gate, so the chain lands in _lastCallFailure and the dialog shows
 *         (an incoming REJECTED(6) decline no longer qualifies: clause 2 is
 *         ERROR||BUSY slice-c-strict);
 *       - incoming SIP peer-final 603 decline (sipStatus=603, telecomCode
 *         REMOTE(3)): clause 1 is true (peer final, locallyEnded false) ->
 *         dialog;
 *       - incoming unaccepted createFailedConnection(ERROR): VoipConnection
 *         publishes ERROR(1) when sipCallId is non-blank (:320) -> clause 2
 *         -> dialog;
 *       - incoming provisionalOnly=true chain: clause 4 -> dialog (see (b)
 *         for the svc-e publish guarantee that normally keeps this outgoing).
 *     Slice c's classifyEnded sets failed = false for every incoming call and
 *     CallDirection.FAILED's KDoc says "outgoing"; this gate cannot copy that
 *     guard because CauseChain has no direction. That is a documented
 *     deviation of the mirror, not a logic change in this slice.
 *     Outgoing-only scoping needs a direction/isIncoming field on CauseChain
 *     (or direction gating at capture/publish in svc-e). That is the svc-e
 *     capture-publish open item, flagged to the lane lead exactly like the
 *     #532 coexistence flag; this slice must NOT change capture publish (the
 *     _lastCallFailure slot is process-lifetime most-recent, any transport,
 *     any direction).
 *
 * (b) neverConnected / connectedAtMs - UNMAPPED (no field exists; the chain
 *     has endedAtMs only). Clause 1 (peer final) requires neither: slice c's
 *     peerFinalResponse is isFinalResponse && !locallyEnded, so it also
 *     applies to answered-then-final ends (no neverConnected precondition).
 *     Clauses 2-3 likewise carry no connection precondition. The
 *     provisionalOnly / noFinal-* clause DOES require, in the svc-e producer,
 *     outgoing SIP transport, connectedAtMs == 0, !locallyEnded, !mediaLostEnd
 *     and no final code (300..699) before provisionalOnly=true / classKey=
 *     noFinal-* is published: SipCallTransitions.isProvisionalOnlyEnd
 *     (app/src/main/java/org/evensteven/phone/service/SipCallTransitions.kt
 *     :1149 in slice-c tip 57ba607; the brief cites :1016-1032 in its
 *     snapshot) followed by causeChainForNoFinalResponse (:1173 there; brief
 *     cites :1040-1052). That producer-side guarantee is why a consumer-side
 *     re-check is unnecessary for svc-e-published chains; a hand-built
 *     provisionalOnly=true chain outside that guarantee is OUT OF CONTRACT
 *     for this gate. Conversely, a chain with provisionalOnly=false and
 *     classKey=null simply does not show the no-final clause, which is the
 *     conservative direction.
 *
 * (c) mediaLost - MAPPED, not a field: the chain has no mediaLost flag; a
 *     media-lost "Connection lost" end is carried as telecomCode ERROR(1) and
 *     is covered by clause 2 (the same lossy mapping slice c uses). This is
 *     intended: any other ERROR(1) end is indistinguishable at chain level,
 *     and both are failure-class ends.
 *
 * (d) locallyEnded - MAPPED, not a field: derived as telecomCode LOCAL(2) or
 *     REJECTED(6) per UnifiedCallCoordinator.kt:3075
 *     (locallyEnded = cause == LOCAL || cause == REJECTED). It suppresses
 *     clauses 1 and 4 (slice-c-strict mirror; slice c telecomFailure is
 *     ERROR||BUSY only and noFinalResponse requires !locallyEnded). REJECTED(6)
 *     is our own decline: an incoming-call decline publishes
 *     CauseChain(telecomCode=REJECTED(6)) (onReject -> declineSipCall ->
 *     requestSipEnd(REJECTED) -> markDisconnected(REJECTED), sipConnections
 *     registered non-blank sipCallId) and must show NO failure message (user
 *     cancel), so REJECTED(6) is NOT in the show class (check 134-ember
 *     DISAGREE ground, repaired). LOCAL(2) and REJECTED(6) suppress clause 1
 *     and show via nothing.
 *
 * DisconnectCause numeric constants (public API 23+):
 *   UNKNOWN=0 ERROR=1 LOCAL=2 REMOTE=3 CANCELED=4 MISSED=5 REJECTED=6
 *   BUSY=7 RESTRICTED=8 OTHER=9
 * Used as literals so this file stays free of android.* imports.
 */
private const val TELECOM_UNKNOWN = 0
private const val TELECOM_ERROR = 1
private const val TELECOM_LOCAL = 2
private const val TELECOM_REMOTE = 3
private const val TELECOM_REJECTED = 6
private const val TELECOM_BUSY = 7

/** SIP final-response range (peer reject / busy / decline / remote cancel). */
private const val SIP_FINAL_LOW = 300
private const val SIP_FINAL_HIGH = 699

/** Class key prefix published by svc-e for the no-final-response timeout class. */
private const val NO_FINAL_CLASS_KEY_PREFIX = "noFinal-"

/**
 * Returns true when [chain] is a failure-class call-end that the consumer
 * must surface as the CallFailureDialog. False for null chains and for every
 * normal-end / user-cancel / answered-intercept chain.
 *
 * The chain has no direction/isIncoming field, so this is direction-agnostic;
 * incoming failure-class chains can qualify (see "Fields the chain cannot
 * carry" above and the svc-e capture-publish open item).
 */
fun isFailureClass(chain: CauseChain?): Boolean {
    val c = chain ?: return false

    val telecomCode = c.telecomCode
    // locally-ended <=> our own hangup/decline (LOCAL / REJECTED) per UCC rule.
    val locallyEnded = telecomCode == TELECOM_LOCAL || telecomCode == TELECOM_REJECTED

    // 1. peer final SIP 3xx-6xx that is not our own locally-initiated end.
    val peerFinalResponse = (c.sipStatus != null && c.sipStatus in SIP_FINAL_LOW..SIP_FINAL_HIGH)
        || (c.sipReasonCause != null && c.sipReasonCause in SIP_FINAL_LOW..SIP_FINAL_HIGH)
    val showPeerFinal = peerFinalResponse && !locallyEnded

    // 2. telecomCode ERROR / BUSY class, slice-c-strict (covers media-loss ERROR
    // ends). REJECTED(6) is deliberately NOT in the show class: it is our own
    // decline (locally-ended per UCC :3075) - an incoming-call decline publishes
    // CauseChain(telecomCode=REJECTED(6)) via onReject -> declineSipCall ->
    // requestSipEnd(REJECTED) -> markDisconnected(REJECTED) and must show NO
    // failure message (user cancel), the same mis-fire class this slice removes.
    val showTelecom = telecomCode == TELECOM_ERROR
        || telecomCode == TELECOM_BUSY

    // 3. media-lost Connection lost end: carried as telecomCode ERROR(1),
    //    already included in [showTelecom]; no separate mediaLost field exists.

    // 4. no-final timeout class published by svc-e; exact slice-c mirror adds
    // !locallyEnded (slice c noFinalResponse requires !locallyEnded && neverConnected
    // && !mediaLost; the svc-e producer guarantees the rest, the chain cannot carry
    // neverConnected/mediaLost - see KDoc (b)). svc-e no-final chains carry
    // telecomCode UNKNOWN(0) so locallyEnded=false and still show.
    val showNoFinal = !locallyEnded && (
        c.provisionalOnly == true
            || c.classKey != null && c.classKey.startsWith(NO_FINAL_CLASS_KEY_PREFIX)
        )

    return showPeerFinal || showTelecom || showNoFinal
}
