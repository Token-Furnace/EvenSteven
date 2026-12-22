# Call failure codes: honest reporting mapping table (#833)

Scope: every failure code EvenSteven can receive on a failed or ended-early call, mapped to a plain-words message, retry advice and blame. Families: Telecom `DisconnectCause`, telephony `DisconnectCause` (API 31+), precise 3GPP TS 24.008 / Q.850 causes, IMS `ImsReasonInfo`, SIP final response codes, SIP `Reason` header (RFC 3326), no-final-response classes, lab PBX cases, fallback. Provider/code-neutral: no carrier or provider names in messages; codes shown exactly, never translated.

Chain precedence when several codes arrive together (SIM control observed: Telecom ERROR empty label + TelephonyCause 36 + precise -1 + ImsReasonInfo 351/500): report the deepest honest layer first - SIP final code / Reason cause over IMS code over precise cause over telephony cause over Telecom code - and show every received code in the call details. Telecom label/description may be empty (ConnectionService supplies none); never fall back to nothing.

## Rules

- Never empty: unknown code N always shows `Call failed (code N)` plus the raw data from every getter that returned a value. Never show nothing.
- Blame rule: blame network/far-end/phone/app/none exactly as the cause says; never blame the user's phone or the user network when the cause says otherwise. cause 34 = the network had no route/circuit to this destination right now, not a broken phone.
- Peer text rule: carrier reason phrases are peer free text - show the exact code plus our mapped words, never the peer phrase as fact. A SIP `Reason` header `text=...` IS the network stated cause: show it quoted and labelled as received where it arrived.
- No auto-retry or auto-redial ever; Retry is user-initiated only where retryAdvice says retry makes sense.
- Messages are single-source templates here and in `app/src/main/res/raw/call_fail_codes.json`; UI slice owns resource strings and locale parity.
- WORDING PENDING-SHRI-RULING (demoted per Steve #833 19:56Z standards + 20:03:48Z): plainMessage templates in this table and in call_fail_codes.json are secondary/class-only classification plumbing, NOT invented primary wording; wording questions route to #833 owner Shri-SMU via issue #833 and her catalogue rulings sanction any final wording. retryAdvice/blame stay classification plumbing, not displayed advisory copy.
- VERBATIM-PRIMARY DISPLAY RULE (Steve #833 20:03:48Z): primary display is verbatim, not table wording - SIM calls show the Android DisconnectCause label/description OS-localized as the OS supplied; SIP calls show the status code + reason phrase exactly as received, plus the Q.850 cause from the Reason header where present. This table serves classification / logging / debug-chain / catalogue grouping only.

## Full mapping table

| source | code(s) | meaning | plain message | retry | blame | sources |
|---|---|---|---|---|---|---|
| telecom | UNKNOWN | Disconnected because of an unknown or unspecified reason. | Call failed (code {code}) | unknown | none | R1 |
| telecom | ERROR | Disconnected because there was an error, such as a problem with the network. | Call failed (code {code}) | retry-later | network | R1 |
| telecom | LOCAL | Disconnected because of a local user-initiated action, such as hanging up. | Call ended locally (code {code}) | do-not-retry | none | R1 |
| telecom | REMOTE | Remote party hung up, or outgoing call not answered by remote party. | Call ended by remote party (code {code}) | retry-later | far-end | R1 |
| telecom | CANCELED | Disconnected because it has been canceled. | Call canceled (code {code}) | do-not-retry | none | R1 |
| telecom | MISSED | No response to an incoming call. | Call missed (code {code}) | retry-now | far-end | R1 |
| telecom | REJECTED | The user rejected an incoming call. | Call rejected (code {code}) | do-not-retry | far-end | R1 |
| telecom | BUSY | The other party was busy. | Line busy (code {code}) | retry-later | far-end | R1 |
| telecom | RESTRICTED | Restriction on placing the call, e.g. airplane mode. | Call restricted (code {code}) | do-not-retry | phone | R1 |
| telecom | OTHER | Reason not described by other disconnect codes. | Call failed (code {code}) | unknown | none | R1 |
| telecom | CONNECTION_MANAGER_NOT_SUPPORTED | Connection manager did not support the call. | Call failed (code {code}) | do-not-retry | none | R1 |
| telecom | ANSWERED_ELSEWHERE | Answered on another device where the call was ringing. | Call answered elsewhere (code {code}) | do-not-retry | none | R1 |
| telecom | CALL_PULLED | Call pulled from this device to another device. | Call pulled to another device (code {code}) | do-not-retry | none | R1 |
| telephony | NOT_VALID | The disconnect cause is not valid (Not received a disconnect cause). | Call failed (code {code}) | unknown | none | R2 |
| telephony | NOT_DISCONNECTED | Has not yet disconnected. | Call not yet disconnected (code {code}) | unknown | none | R2 |
| telephony | INCOMING_MISSED | An incoming call that was missed and never answered. | Incoming call missed (code {code}) | retry-now | far-end | R2 |
| telephony | NORMAL | Normal; Remote hangup. | Call ended remotely (code {code}) | retry-later | far-end | R2 |
| telephony | LOCAL | Disconnected because of a local user-initiated action, such as hanging up. | Call ended locally (code {code}) | do-not-retry | none | R1 |
| telephony | BUSY | The other party was busy. | Line busy (code {code}) | retry-later | far-end | R1 |
| telephony | CONGESTION | Outgoing call to congested network. | Network congested (code {code}) | retry-later | network | R2 |
| telephony | MMI | Not presently used. | Call failed (code {code}) | unknown | none | R2 |
| telephony | INVALID_NUMBER | Invalid dial string. | Invalid number (code {code}) | do-not-retry | none | R2 |
| telephony | NUMBER_UNREACHABLE | Cannot reach the peer. | Cannot reach the peer (code {code}) | retry-later | network | R2 |
| telephony | SERVER_UNREACHABLE | Cannot reach the server. | Cannot reach the server (code {code}) | retry-later | network | R2 |
| telephony | INVALID_CREDENTIALS | Invalid credentials. | Invalid credentials (code {code}) | do-not-retry | none | R2 |
| telephony | OUT_OF_NETWORK | Calling from out of network is not allowed. | Calling from out of network not allowed (code {code}) | do-not-retry | network | R2 |
| telephony | SERVER_ERROR | Server error. | Server error (code {code}) | retry-later | network | R2 |
| telephony | TIMED_OUT | Client timed out. | Call timed out (code {code}) | retry-later | none | R2 |
| telephony | LOST_SIGNAL | Client went out of network range. | Out of network range (code {code}) | retry-later | network | R2 |
| telephony | LIMIT_EXCEEDED | GSM or CDMA ACM limit exceeded. | Call limit exceeded (code {code}) | do-not-retry | none | R2 |
| telephony | INCOMING_REJECTED | An incoming call that was rejected. | Incoming call rejected (code {code}) | do-not-retry | far-end | R2 |
| telephony | POWER_OFF | Radio is turned off explicitly. | Radio powered off (code {code}) | do-not-retry | phone | R2 |
| telephony | OUT_OF_SERVICE | Out of service. | Out of service (code {code}) | retry-later | network | R2 |
| telephony | ICC_ERROR | No ICC, ICC locked, or other ICC error. | SIM/ICC error (code {code}) | do-not-retry | phone | R2 |
| telephony | CALL_BARRED | Call was blocked by call barring. | Call barred (code {code}) | retry-later | network | R2 |
| telephony | FDN_BLOCKED | Call was blocked by fixed dial number. | Fixed dial number blocked (code {code}) | do-not-retry | phone | R2 |
| telephony | CS_RESTRICTED | Call was blocked by restricted all voice access. | Voice access restricted (code {code}) | do-not-retry | phone | R2 |
| telephony | CS_RESTRICTED_NORMAL | Call was blocked by restricted normal voice access. | Normal voice access restricted (code {code}) | do-not-retry | phone | R2 |
| telephony | CS_RESTRICTED_EMERGENCY | Call was blocked by restricted emergency voice access. | Emergency voice access restricted (code {code}) | do-not-retry | phone | R2 |
| telephony | UNOBTAINABLE_NUMBER | Unassigned number. | Unassigned number (code {code}) | do-not-retry | none | R2 |
| telephony | CDMA_LOCKED_UNTIL_POWER_CYCLE | MS is locked until next power cycle. | MS locked until power cycle (code {code}) | do-not-retry | phone | R2 |
| telephony | CDMA_DROP | Drop call. | Call dropped (code {code}) | retry-later | network | R2 |
| telephony | CDMA_INTERCEPT | INTERCEPT order received, MS state idle entered. | Call intercepted (code {code}) | do-not-retry | network | R2 |
| telephony | CDMA_REORDER | MS has been redirected, call is cancelled. | Call redirected/cancelled (code {code}) | do-not-retry | network | R2 |
| telephony | CDMA_SO_REJECT | Service option rejection. | Service option rejected (code {code}) | do-not-retry | network | R2 |
| telephony | CDMA_RETRY_ORDER | Requested service is rejected, retry delay is set. | Service rejected, retry later (code {code}) | retry-later | network | R2 |
| telephony | CDMA_ACCESS_FAILURE | Unable to obtain access to the CDMA system. | CDMA access failure (code {code}) | retry-later | network | R2 |
| telephony | CDMA_PREEMPTED | Not a preempted call. | Call not preempted (code {code}) | do-not-retry | none | R2 |
| telephony | CDMA_NOT_EMERGENCY | Not an emergency call. | Not an emergency call (code {code}) | do-not-retry | none | R2 |
| telephony | CDMA_ACCESS_BLOCKED | Access Blocked by CDMA network. | CDMA access blocked (code {code}) | do-not-retry | network | R2 |
| telephony | ERROR_UNSPECIFIED | Unknown error or not specified. | Call failed (code {code}) | unknown | none | R2 |
| telephony | NO_PHONE_NUMBER_SUPPLIED | The supplied CALL Intent didn't contain a valid phone number. | No phone number supplied (code {code}) | do-not-retry | app | R2 |
| telephony | DIALED_MMI | Initial phone number was actually an MMI sequence. | Dialed MMI sequence (code {code}) | do-not-retry | app | R2 |
| telephony | VOICEMAIL_NUMBER_MISSING | Tried to call voicemail URI but no voicemail number configured. | Voicemail number missing (code {code}) | do-not-retry | phone | R2 |
| telephony | OUTGOING_FAILURE | Outgoing call failed with an unknown cause. | Outgoing call failed (code {code}) | unknown | none | R2 |
| telephony | OUTGOING_CANCELED | The outgoing call was canceled by the ConnectionService. | Outgoing call canceled (code {code}) | do-not-retry | app | R2 |
| telephony | IMS_MERGED_SUCCESSFULLY | IMS call disconnected because it merged with another call. | IMS call merged (code {code}) | do-not-retry | none | R2 |
| telephony | DIAL_MODIFIED_TO_USSD | Stk Call Control modified DIAL request to USSD request. | DIAL modified to USSD (code {code}) | do-not-retry | app | R2 |
| telephony | DIAL_MODIFIED_TO_SS | Stk Call Control modified DIAL request to SS request. | DIAL modified to SS (code {code}) | do-not-retry | app | R2 |
| telephony | DIAL_MODIFIED_TO_DIAL | Stk Call Control modified DIAL request to DIAL with modified data. | DIAL modified (code {code}) | do-not-retry | app | R2 |
| telephony | VIDEO_CALL_NOT_ALLOWED_WHILE_TTY_ENABLED | Not possible to place a video call while TTY is enabled. | Video call not allowed while TTY enabled (code {code}) | do-not-retry | phone | R2 |
| telephony | CALL_PULLED | Call pulled from this device to another device. | Call pulled to another device (code {code}) | do-not-retry | none | R1 |
| telephony | ANSWERED_ELSEWHERE | Answered on another device where the call was ringing. | Call answered elsewhere (code {code}) | do-not-retry | none | R1 |
| telephony | MAXIMUM_NUMBER_OF_CALLS_REACHED | Maximum allowable number of calls reached. | Maximum number of calls reached (code {code}) | do-not-retry | none | R2 |
| telephony | DATA_DISABLED | Call terminated because cellular data was disabled. | Cellular data disabled (code {code}) | do-not-retry | phone | R2 |
| telephony | DATA_LIMIT_REACHED | Call terminated because data policy disabled cellular data (limit reached). | Data limit reached (code {code}) | do-not-retry | phone | R2 |
| telephony | DIALED_CALL_FORWARDING_WHILE_ROAMING | Call forwarding number dialed while roaming on a carrier that does not allow this. | Call forwarding while roaming not allowed (code {code}) | do-not-retry | network | R2 |
| telephony | IMEI_NOT_ACCEPTED | Network does not accept emergency call because IMEI identification capability not supported. | IMEI not accepted (code {code}) | do-not-retry | network | R2 |
| telephony | WIFI_LOST | Call over WIFI disconnected because WIFI signal lost or too degraded. | Wi-Fi signal lost (code {code}) | retry-later | network | R2 |
| telephony | IMS_ACCESS_BLOCKED | Call failed because of access class barring. | IMS access blocked (code {code}) | do-not-retry | network | R2 |
| telephony | LOW_BATTERY | Call ended (mid-call) because device battery too low. | Battery too low (code {code}) | do-not-retry | phone | R2 |
| telephony | DIAL_LOW_BATTERY | Call not dialed because device battery too low. | Battery too low to dial (code {code}) | do-not-retry | phone | R2 |
| telephony | EMERGENCY_TEMP_FAILURE | Emergency call failed with a temporary fail cause; can be redialed on this slot. | Emergency call temporary failure (code {code}) | retry-later | network | R2 |
| telephony | EMERGENCY_PERM_FAILURE | Emergency call failed with a permanent fail cause; should not be redialed on this slot. | Emergency call permanent failure (code {code}) | do-not-retry | network | R2 |
| telephony | NORMAL_UNSPECIFIED | Used to report a normal event only when no other cause in the normal class applies. | Call ended (code {code}) | unknown | none | R2 |
| telephony | DIAL_MODIFIED_TO_DIAL_VIDEO | Stk Call Control modified DIAL request to video DIAL request. | DIAL modified to video (code {code}) | do-not-retry | app | R2 |
| telephony | DIAL_VIDEO_MODIFIED_TO_SS | Stk Call Control modified Video DIAL request to SS request. | Video DIAL modified to SS (code {code}) | do-not-retry | app | R2 |
| telephony | DIAL_VIDEO_MODIFIED_TO_USSD | Stk Call Control modified Video DIAL request to USSD request. | Video DIAL modified to USSD (code {code}) | do-not-retry | app | R2 |
| telephony | DIAL_VIDEO_MODIFIED_TO_DIAL | Stk Call Control modified Video DIAL request to DIAL request. | Video DIAL modified to DIAL (code {code}) | do-not-retry | app | R2 |
| telephony | DIAL_VIDEO_MODIFIED_TO_DIAL_VIDEO | Stk Call Control modified Video DIAL request to Video DIAL request. | Video DIAL modified (code {code}) | do-not-retry | app | R2 |
| telephony | IMS_SIP_ALTERNATE_EMERGENCY_CALL | Network reported an alternative emergency number; user must exit airplane mode. | Alternate emergency number dialed (code {code}) | do-not-retry | phone | R2 |
| telephony | ALREADY_DIALING | New outgoing call cannot be placed; another outgoing call is dialing. | Already dialing (code {code}) | do-not-retry | none | R2 |
| telephony | CANT_CALL_WHILE_RINGING | New outgoing call cannot be placed while there is a ringing call. | Cannot call while ringing (code {code}) | do-not-retry | none | R2 |
| telephony | CALLING_DISABLED | Outgoing calls disabled via ro.telephony.disable-call system property. | Calling disabled (code {code}) | do-not-retry | phone | R2 |
| telephony | TOO_MANY_ONGOING_CALLS | Ongoing foreground and background call already exist. | Too many ongoing calls (code {code}) | do-not-retry | phone | R2 |
| telephony | OTASP_PROVISIONING_IN_PROCESS | New outgoing call cannot be placed; OTASP provisioning in process. | OTASP provisioning in process (code {code}) | do-not-retry | phone | R2 |
| telephony | MEDIA_TIMEOUT | Call dropped due to RTCP inactivity / media path disruption. | Media timeout (code {code}) | retry-later | network | R2 |
| telephony | EMERGENCY_CALL_OVER_WFC_NOT_AVAILABLE | Emergency call over WFC not available in current location. | Wi-Fi calling not available here (code {code}) | do-not-retry | network | R2 |
| telephony | WFC_SERVICE_NOT_AVAILABLE_IN_THIS_LOCATION | Wi-Fi calling service not available in current location. | Wi-Fi calling not available here (code {code}) | do-not-retry | network | R2 |
| telephony | OUTGOING_EMERGENCY_CALL_PLACED | Emergency call placed, causing existing connection to be hung up. | Emergency call placed (code {code}) | do-not-retry | none | R2 |
| telephony | INCOMING_AUTO_REJECTED | Incoming call rejected by the modem before ringing. | Incoming call auto-rejected (code {code}) | do-not-retry | phone | R2 |
| telephony | SATELLITE_ENABLED | Call unable to be made because satellite modem is enabled. (Added API 35) | Satellite modem enabled (code {code}) | do-not-retry | phone | R2 |
| telephony | UNWANTED | Call missed or rejected because marked as unwanted. (Added in version 37.2) | Call marked unwanted (code {code}) | do-not-retry | none | R2 |
| precise | 1 | Unassigned (unallocated) number. | Call failed: unassigned number (cause {code}) | do-not-retry | far-end | R3,R4 |
| precise | 16 | Normal call clearing. | Call cleared normally (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 17 | User busy. | User busy (cause {code}) | retry-later | far-end | R3,R4 |
| precise | 18 | No user responding. | No user responding (cause {code}) | retry-later | far-end | R3,R4 |
| precise | 19 | No answer from user (user alerted). | No answer (cause {code}) | retry-later | far-end | R3,R4 |
| precise | 21 | Call rejected. | Call rejected (cause {code}) | do-not-retry | far-end | R3,R4 |
| precise | 27 | Destination out of order. | Destination out of order (cause {code}) | retry-later | network | R3,R4 |
| precise | 28 | Invalid number format (incomplete number). | Invalid number format (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 31 | Normal, unspecified. | Call cleared normally (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 34 | No circuit/channel available. | No circuit available (cause {code}) | retry-later | network | R3,R4 |
| precise | 38 | Network out of order. | Network out of order (cause {code}) | retry-later | network | R3,R4 |
| precise | 41 | Temporary failure. | Temporary failure (cause {code}) | retry-later | network | R3,R4 |
| precise | 42 | Switching equipment congestion. | Network congested (cause {code}) | retry-later | network | R3,R4 |
| precise | 3 | No route to destination. | No route to destination (cause {code}) | retry-later | network | R3,R4 |
| precise | 6 | Channel unacceptable. | Channel unacceptable (cause {code}) | retry-later | network | R3,R4 |
| precise | 20 | Subscriber absent. | Subscriber absent (cause {code}) | retry-later | network | R3,R4 |
| precise | 22 | Number changed. | Number changed (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 26 | Non-selected user clearing. | Non-selected user clearing (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 29 | Facility rejected. | Facility rejected (cause {code}) | do-not-retry | network | R3,R4 |
| precise | 30 | Response to STATUS ENQUIRY. | Response to status enquiry (cause {code}) | unknown | none | R3,R4 |
| precise | 43 | Access information discarded. | Access information discarded (cause {code}) | retry-later | network | R3,R4 |
| precise | 44 | Requested circuit/channel not available. | Requested circuit not available (cause {code}) | retry-later | network | R3,R4 |
| precise | 47 | Resource unavailable, unspecified. | Resource unavailable (cause {code}) | retry-later | network | R3,R4 |
| precise | 49 | Quality of service unavailable. | Quality of service unavailable (cause {code}) | retry-later | network | R3,R4 |
| precise | 50 | Facility not subscribed. | Facility not subscribed (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 57 | Bearer capability not authorized. | Bearer capability not authorized (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 58 | Bearer capability not presently available. | Bearer capability not available (cause {code}) | retry-later | network | R3,R4 |
| precise | 59 | Bearer capability not implemented. | Bearer capability not implemented (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 63 | Service or option not available, unspecified. | Service not available (cause {code}) | retry-later | network | R3,R4 |
| precise | 65 | Bearer service not implemented. | Bearer service not implemented (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 66 | Channel type not implemented. | Channel type not implemented (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 79 | Service or option not implemented, unspecified. | Service not implemented (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 88 | Incompatible destination. | Incompatible destination (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 95 | Invalid message, unspecified. | Invalid message (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 96 | Mandatory information element missing. | Mandatory IE missing (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 97 | Message type non-existent or not implemented. | Message type not implemented (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 98 | Message not compatible with call state. | Message not compatible with call state (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 99 | Information element non-existent or not implemented. | IE not implemented (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 100 | Invalid information element contents. | Invalid IE contents (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 102 | Recovery on timer expiry. | Recovery on timer expiry (cause {code}) | retry-later | network | R3,R4 |
| precise | 103 | Parameter non-existent or not implemented. | Parameter not implemented (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 111 | Protocol error, unspecified. | Protocol error (cause {code}) | do-not-retry | none | R3,R4 |
| precise | 127 | Interworking, unspecified. | Interworking error (cause {code}) | retry-later | network | R3,R4 |
| precise | -1 (unknown) | Unknown / not provided (no precise cause received). | Call failed (code {code}). No precise cause was provided. | unknown | none | R2 |
| fallback | unknown code N | No documented meaning for this code in any family. | Call failed (code {code}) | unknown | none | R1,R2 |
| sip | 100 Trying | Request received by next-hop; unspecified action in progress (e.g. DB consult). Stops INVITE retransmits; never forwarded upstream by stateful proxy. Not a final failure. | Call setup is in progress; provisional only, not a failure (code {code}). | unknown | none | R5 |
| sip | 180 Ringing | UA receiving INVITE is trying to alert the user; may initiate local ringback. Not a final failure. | The other side is ringing; provisional only, not a failure (code {code}). | unknown | far-end | R6 |
| sip | 181 Call Is Being Forwarded | Server indicates call is being forwarded to a different set of destinations. Not a final failure. | The call is being forwarded; provisional only, not a failure (code {code}). | unknown | none | R7 |
| sip | 182 Queued | Called party temporarily unavailable but server queued the call; may send multiple 182 updates. Not a final failure. | The call is queued; provisional only, not a failure (code {code}). | retry-later | far-end | R8 |
| sip | 183 Session Progress | Conveys call-progress info not otherwise classified; may carry early media/session info. Not a final failure. | Call is in progress; provisional only, not a failure (code {code}). | unknown | none | R9 |
| sip | 200 OK | Request succeeded; meaning depends on method (INVITE 2xx establishes session/dialog). Not a failure. | The call connected; not a failure (code {code}). | unknown | none | R10,R11 |
| sip | 300 Multiple Choices | Address resolved to several choices; user/UA may pick a preferred endpoint. | The call could not be completed because the number/address has multiple destinations (code {code}). | unknown | none | R12 |
| sip | 301 Moved Permanently | User no longer at Request-URI; retry at new Contact; update local directory. | The number/address has permanently moved (code {code}). | retry-later | none | R13 |
| sip | 302 Moved Temporarily | Retry request at new Contact for this attempt; Contact may be cached per expiry. | The number/address is temporarily at a different location (code {code}). | retry-now | none | R14 |
| sip | 305 Use Proxy | Requested resource must be accessed through proxy given in Contact; UAS-generated only. | The call could not be completed because a proxy is required (code {code}). | retry-later | app | R15 |
| sip | 380 Alternative Service | Call unsuccessful but alternative services possible; alternatives described in body. | The call could not be completed, but another service may be available (code {code}). | unknown | none | R16 |
| sip | 400 Bad Request | Request malformed syntax / not understood. | The call could not be completed because the request was invalid (code {code}). | do-not-retry | app | R17 |
| sip | 401 Unauthorized | Request requires user authentication (UAS/registrar); not proxy auth. | The call could not be completed because authentication is required (code {code}). | retry-later | app | R18 |
| sip | 402 Payment Required | Reserved for future use. | The call could not be completed (code {code}). | unknown | none | R19 |
| sip | 403 Forbidden | Server understood request but refuses to fulfill it; authorization will not help. | The call was refused (code {code}). | do-not-retry | far-end | R20 |
| sip | 404 Not Found | User does not exist at domain in Request-URI, or domain not handled by recipient. | The number/address was not found (code {code}). | do-not-retry | far-end | R21 |
| sip | 405 Method Not Allowed | Method understood but not allowed for Request-URI; Allow header lists valid methods. | The call could not be completed because this action is not allowed (code {code}). | do-not-retry | app | R22 |
| sip | 406 Not Acceptable | Resource can only generate responses with content characteristics not acceptable per Accept. | The call could not be completed because the requested format is not acceptable (code {code}). | do-not-retry | app | R23 |
| sip | 407 Proxy Authentication Required | Client must authenticate with proxy (proxy auth, not UAS auth). | The call could not be completed because proxy authentication is required (code {code}). | retry-later | app | R24,R25 |
| sip | 408 Request Timeout | Server could not produce response in suitable time (e.g. could not locate user in time); client may retry later without modification. | The call could not be completed because it timed out (code {code}). | retry-later | network | R26 |
| sip | 410 Gone | Resource no longer available at server and no forwarding address known; condition expected permanent. | The number/address is no longer available (code {code}). | do-not-retry | far-end | R27 |
| sip | 412 Conditional Request Failed | Conditional request failed (SIP extension; in IANA response-code registry). | The call could not be completed because a required condition was not met (code {code}). | do-not-retry | app | R28,R29 |
| sip | 413 Request Entity Too Large | Request body larger than server is willing/able to process; may Retry-After if temporary. | The call could not be completed because the request was too large (code {code}). | do-not-retry | app | R30 |
| sip | 414 Request-URI Too Long | Request-URI longer than server willing to interpret. | The call could not be completed because the number/address was too long (code {code}). | do-not-retry | app | R31 |
| sip | 415 Unsupported Media Type | Message body format not supported for requested method; Accept/Accept-Encoding/Accept-Language indicate acceptable formats. | The call could not be completed because a media format is not supported (code {code}). | do-not-retry | app | R32 |
| sip | 416 Unsupported URI Scheme | URI scheme in Request-URI unknown to server. | The call could not be completed because the address type is not supported (code {code}). | do-not-retry | app | R33 |
| sip | 417 Unknown Resource-Priority | Unknown Resource-Priority (extension; IANA registry). | The call could not be completed because the requested priority is not supported (code {code}). | do-not-retry | app | R28,R34 |
| sip | 420 Bad Extension | Protocol extension in Proxy-Require/Require not understood; Unsupported header lists unsupported extensions. | The call could not be completed because a required feature is not supported (code {code}). | do-not-retry | app | R35 |
| sip | 421 Extension Required | UAS needs a particular extension not listed in Supported; Require header lists required extensions. | The call could not be completed because a required feature is missing (code {code}). | do-not-retry | app | R36 |
| sip | 422 Session Interval Too Small | Session timer interval too small (extension). | The call could not be completed because the session timer interval is too small (code {code}). | retry-later | app | R28,R37 |
| sip | 423 Interval Too Brief | Expiration time of refreshed resource too short (e.g. registration Contact expiry too small); Min-Expires indicates minimum. | The call could not be completed because the requested interval is too short (code {code}). | retry-later | app | R38 |
| sip | 424 Bad Location Information | Bad location information (geolocation extension). | The call could not be completed because location information was invalid (code {code}). | do-not-retry | app | R28,R39 |
| sip | 428 Use Identity Header | Identity header required (STIR/SIP Identity extension). | The call could not be completed because required identity information is missing (code {code}). | do-not-retry | app | R28,R40 |
| sip | 429 Provide Referrer Identity | Referrer identity required (extension). | The call could not be completed because referrer identity is required (code {code}). | do-not-retry | app | R28,R41 |
| sip | 430 Flow Failed | Flow failed (outbound extension). | The call could not be completed because the connection flow failed (code {code}). | retry-later | network | R28,R42 |
| sip | 433 Anonymity Disallowed | Anonymity disallowed (extension). | The call could not be completed because anonymous calls are not allowed (code {code}). | do-not-retry | far-end | R28,R43 |
| sip | 436 Bad Identity Info | Bad identity info (STIR). | The call could not be completed because identity information is invalid (code {code}). | do-not-retry | network | R28,R40 |
| sip | 437 Unsupported Credential | Unsupported credential (STIR). | The call could not be completed because an identity credential is not supported (code {code}). | do-not-retry | app | R28,R40 |
| sip | 438 Invalid Identity Header | Invalid Identity header (STIR). | The call could not be completed because identity information is invalid (code {code}). | do-not-retry | network | R28,R40 |
| sip | 439 First Hop Lacks Outbound Support | First hop lacks outbound support (RFC 5626). | The call could not be completed because the connection path is not supported (code {code}). | retry-later | network | R28,R42 |
| sip | 440 Max-Breadth Exceeded | Max-Breadth exceeded (forking breadth limit). | The call could not be completed because the call routing limit was exceeded (code {code}). | do-not-retry | network | R28,R44 |
| sip | 469 Bad Info Package | Bad Info Package (INFO extension). | The call could not be completed because a required info package is not supported (code {code}). | do-not-retry | app | R28,R45 |
| sip | 470 Consent Needed | Consent needed (relay/permission). | The call could not be completed because permission is required (code {code}). | do-not-retry | far-end | R28,R46 |
| sip | 480 Temporarily Unavailable | Callee's end system contacted successfully but callee currently unavailable (not logged in / DND / not reachable at this location). May indicate better time via Retry-After; 486 may be more precise. Also used by redirect/proxy that knows user but has no valid forwarding location. | The person or number you called is temporarily unavailable (code {code}). | retry-later | far-end | R47 |
| sip | 481 Call/Transaction Does Not Exist | UAS received request that does not match any existing dialog or transaction. | The call could not be completed because the call session no longer exists (code {code}). | do-not-retry | network | R48 |
| sip | 482 Loop Detected | Server detected a loop. | The call could not be completed because of a routing loop (code {code}). | retry-later | network | R49 |
| sip | 483 Too Many Hops | Server received request with Max-Forwards value zero. | The call could not be completed because the routing limit was reached (code {code}). | retry-later | network | R50 |
| sip | 484 Address Incomplete | Request-URI incomplete; overlapped dialing use case. | The number/address is incomplete (code {code}). | do-not-retry | none | R51 |
| sip | 485 Ambiguous | Request-URI ambiguous; response may list choices in Contact. | The number/address is ambiguous (code {code}). | do-not-retry | none | R52 |
| sip | 486 Busy Here | Callee's end system contacted successfully but callee currently not willing/able to take additional calls at this end system; may indicate better time via Retry-After; 600 if no other end system will accept. | The person or number you called is busy (code {code}). | retry-later | far-end | R53 |
| sip | 487 Request Terminated | Request was terminated by a BYE or CANCEL request. Never returned for a CANCEL request itself. | The call was cancelled before it was answered (code {code}). | unknown | none | R54,R55 |
| sip | 487 Request Terminated (local CANCEL / our app timeout) | UAC/client CANCELs INVITE (e.g. no-answer timer / user hung up during ringing) -> UAS replies 487 to INVITE per CANCEL handling. Observed lab: PBX sends CANCEL at 3s/12s -> 487 = local timeout/cancel, NOT a carrier result. | The call ended because it was cancelled before it was answered (code {code}). | retry-later | none | R56,R57,R58,R54 |
| sip | 487 Request Terminated (far-end CANCEL/termination) | Far-end/proxy/network element cancelled/terminated the request (not this app's timer/user action). Same wire code 487. | The call was cancelled by the other side before it was answered (code {code}). | retry-later | far-end | R54,R55 |
| sip | 488 Not Acceptable Here | Same meaning as 606 but applies only to specific resource addressed by Request-URI; request may succeed elsewhere. May include media-capability body. | The call could not be completed because the call settings are not accepted here (code {code}). | do-not-retry | app | R59 |
| sip | 489 Bad Event | Bad Event (SUBSCRIBE/NOTIFY event package extension). | The call/request could not be completed because the event is not supported (code {code}). | do-not-retry | app | R28,R60 |
| sip | 491 Request Pending | UAS received a request that had a pending request within the same dialog (glare). | The call could not be completed because another request is already in progress (code {code}). | retry-later | app | R61 |
| sip | 493 Undecipherable | Request contained encrypted MIME body that recipient cannot/will not decrypt. | The call could not be completed because an encrypted message could not be read (code {code}). | do-not-retry | app | R62 |
| sip | 494 Security Agreement Required | Security agreement required (RFC 3329). | The call could not be completed because a security agreement is required (code {code}). | retry-later | app | R28,R63 |
| sip | 500 Server Internal Error | Server encountered unexpected condition preventing fulfillment; client may retry after several seconds. | The call could not be completed because the other network had an error (code {code}). | retry-later | network | R64 |
| sip | 501 Not Implemented | Server does not support functionality required (method not recognized/supported for any user). | The call could not be completed because a required feature is not supported (code {code}). | do-not-retry | network | R65 |
| sip | 502 Bad Gateway | Server acting as gateway/proxy received invalid response from downstream server. | The call could not be completed because of a network gateway error (code {code}). | retry-later | network | R66 |
| sip | 503 Service Unavailable | Server temporarily unable to process request due to overload/maintenance; may Retry-After; client should try alternate server and not forward others for Retry-After duration. | The call could not be completed because the service is temporarily unavailable (code {code}). Try again later. | retry-later | network | R67 |
| sip | 504 Server Time-out | Server did not receive timely response from an external server it accessed; 408 used if no response within Expires from upstream. | The call could not be completed because another server did not respond in time (code {code}). | retry-later | network | R68 |
| sip | 505 Version Not Supported | Server does not support/refuses SIP protocol version used in request. | The call could not be completed because a protocol version is not supported (code {code}). | do-not-retry | app | R69 |
| sip | 513 Message Too Large | Server unable to process request because message length exceeded capabilities. | The call could not be completed because the message was too large (code {code}). | do-not-retry | app | R70 |
| sip | 555 Push Notification Service Not Supported | Push notification service not supported (RFC 8599). | The call could not be completed because push notification is not supported (code {code}). | do-not-retry | network | R28,R71 |
| sip | 580 Precondition Failure | Precondition failure (SDP preconditions). | The call could not be completed because required call conditions were not met (code {code}). | retry-later | network | R28,R72 |
| sip | 600 Busy Everywhere | Callee's end system contacted successfully but callee busy and does not wish to take call at this time; knows no other end point will answer. May indicate better time via Retry-After. | The person you called is busy everywhere (code {code}). | retry-later | far-end | R73 |
| sip | 603 Decline | Callee's machine contacted successfully but user explicitly does not wish to or cannot participate; no other end point will answer. | The call was declined (code {code}). | do-not-retry | far-end | R74 |
| sip | 604 Does Not Exist Anywhere | Server has authoritative information that user in Request-URI does not exist anywhere. | The number/address does not exist (code {code}). | do-not-retry | far-end | R75 |
| sip | 606 Not Acceptable | User's agent contacted successfully but some aspects of session description not acceptable (media/bandwidth/addressing). May include Warning/SDP. | The call could not be completed because the call settings were not acceptable (code {code}). | do-not-retry | app | R76 |
| sip | 607 Unwanted | Call unwanted (rejected as unwanted; RFC 8197). | The call was rejected as unwanted (code {code}). | do-not-retry | far-end | R28,R77 |
| sip | 608 Rejected | Rejected (caller-ID/reputation rejection indication, RFC 8688). | The call was rejected (code {code}). | do-not-retry | far-end | R28,R78 |
| sip-class | 100 Trying only; no 180/183; no final; local timeout | Only provisional 100 seen; no alerting/progress evidence and no final response before app timeout. Observed: 30 s, CDR "NO ANSWER". | The other network didn't respond. | retry-later | network | R5,R79 |
| sip-class | 180 Ringing then timeout (no final) | 180 indicates UA is trying to alert user; if no final arrives and app times out/cancels, it's a no-answer class. | No one answered the call. | retry-later | far-end | R6,R55,R54 |
| sip-class | 183 Session Progress then final failure (e.g. 500) | 183 conveys progress/early media not otherwise classified; a later final failure still fails the call. Observed control: 183 early media 5.4 s near-silent then 500. | The call could not be completed after it started connecting (code {code}). | retry-later | network | R9,R64 |
| sip-class | 199 Early Dialog Terminated | Early dialog terminated (RFC 6228, IANA). Provisional indicator, not the final call-failure cause by itself. | Call setup ended early (code {code}). | unknown | none | R28,R80 |
| reason | Reason: Q.850;cause=<N>;text="<text>" | `Reason` may appear in any request within a dialog, any CANCEL, and any response whose status code explicitly allows it. `protocol=Q.850` means `cause` is an ITU-T Q.850 cause value in decimal; `text` is a quoted text reason. Example: `Reason: Q.850 ;cause=16 ;text="Terminated"`. | Call failed (code {code}). Network stated reason: "{cause_text}" (Q.850 cause {cause_code}). | unknown | network | R81,R82 |
| reason | Reason: SIP;cause=<sip-code>;text="<text>" | `protocol=SIP` means `cause` is a SIP status code. Example: `Reason: SIP ;cause=580 ;text="Precondition Failure"`, `Reason: SIP ;cause=600 ;text="Busy Everywhere"`. | Call failed (code {code}). Reason reported: "{cause_text}" (SIP cause {cause_code}). | unknown | none | R82 |
| reason | Reason: SIP;... , Q.850;... (or multiple Reason lines) | A SIP message MAY contain more than one Reason value but all MUST have different protocol values (e.g. one SIP and another Q.850). Ignore unknown protocol values. | Call failed (code {code}). Reported reasons: {protocol} cause {cause_code} "{cause_text}". | unknown | none | R82 |
| reason | SIP/2.0 500 Service Unavailable + Reason: Q.850;cause=34;text="No Circuit Available" | Observed control case. 500 is RFC 3261 server internal/unavailable-class final response; Reason Q.850 cause=34 carries network-stated disconnect cause "No Circuit Available" (Q.850 cause 34 name per Q.850 / mapping context). | Call failed (code {code}). The service is temporarily unavailable. Network stated reason: "{cause_text}" (Q.850 cause {cause_code}). | retry-later | network | R64,R82,R83,R28 |
| reason-q850 | Q.850 cause=1 | Unallocated (unassigned) number (Q.850). | The number or address is unassigned (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | do-not-retry | far-end | R81,R83,R28 |
| reason-q850 | Q.850 cause=16 | Normal call clearing. | The call ended normally (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | do-not-retry | none | R82,R83,R28 |
| reason-q850 | Q.850 cause=17 | User busy. | The person or number you called is busy (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | retry-later | far-end | R83,R81 |
| reason-q850 | Q.850 cause=18 | No user responding. | No one responded at the other end (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | retry-later | far-end | R83,R81 |
| reason-q850 | Q.850 cause=19 | No answer from user (user alerted). | No one answered the call (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | retry-later | far-end | R83,R81 |
| reason-q850 | Q.850 cause=21 | Call rejected. | The call was rejected (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | do-not-retry | far-end | R83,R81 |
| reason-q850 | Q.850 cause=31 | Normal, unspecified. | The call ended normally (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | do-not-retry | none | R83,R81 |
| reason-q850 | Q.850 cause=34 | No circuit/channel available. | The call could not be completed because no circuit was available to this destination right now (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | retry-later | network | R83,R81,R28 |
| reason-q850 | Q.850 cause=38 | Network out of order. | The call could not be completed because the network is out of order (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | retry-later | network | R83,R81 |
| reason-q850 | Q.850 cause=41 | Temporary failure. | The call could not be completed because of a temporary network failure (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | retry-later | network | R83,R81 |
| reason-q850 | Q.850 cause=42 | Switching equipment congestion. | The call could not be completed because the network is congested (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | retry-later | network | R83,R81 |
| reason-q850 | Q.850 cause=47 | Resource unavailable, unspecified. | The call could not be completed because a network resource was unavailable (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | retry-later | network | R83,R81 |
| reason-q850 | Q.850 cause=127 | Interworking, unspecified. | The call could not be completed because of a network interworking error (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | retry-later | network | R83,R81 |
| reason-q850 | Q.850 cause= (any other N) | ITU-T Q.850 cause value in decimal (network/signaling cause). Exact meaning requires Q.850 table lookup for N. | Call failed (Q.850 cause {cause_code}). Network stated reason: "{cause_text}" where received. | unknown | network | R81,R28 |
| fallback | {code} {reason-phrase} (any 3xx/4xx/5xx/6xx not specifically mapped, or unknown extension code) | Unknown/unmapped SIP response code. RFC 3261 defines 3xx-6xx as failure/redirect classes; unknown codes MUST still be handled by class (treat unknown 4xx as 400, 5xx as 500, 6xx as 600 per RFC 3261 §8.1.3.4/transaction behavior guidance) and MUST NOT produce empty UI. | Call failed (code {code}). Show the raw reason phrase and Reason header if received. | unknown | none | R84,R85 |
| fallback | none | No final SIP response received (provisional only or no response) before local timeout/cancel. | The call did not get a final response from the other network. | retry-later | network | R79,R55 |
| ims | CODE_UNSPECIFIED | The Reason is unspecified. | Call failed (code {code}). The reason was not specified. | unknown | none | R86 |
| ims | CODE_LOCAL_ILLEGAL_ARGUMENT | The passed argument is invalid. | Call failed (code {code}). The argument passed to the IMS operation was invalid; this is an app/device-side error. | do-not-retry | app | R87 |
| ims | CODE_LOCAL_ILLEGAL_STATE | The operation was invoked while in an invalid call state. | Call failed (code {code}). The operation was invoked in an invalid call state; this is an app/device-side error. | do-not-retry | app | R88 |
| ims | CODE_LOCAL_INTERNAL_ERROR | IMS service internal error | Call failed (code {code}). The IMS service had an internal error; retry when the service recovers. | retry-later | phone | R89 |
| ims | CODE_LOCAL_IMS_SERVICE_DOWN | ImsService has crashed (service connection is lost). | Call failed (code {code}). The IMS service crashed or its connection was lost; retry when it recovers. | retry-later | phone | R90 |
| ims | CODE_LOCAL_NO_PENDING_CALL | No pending incoming call exists | Call failed (code {code}). There was no pending incoming call to handle. | do-not-retry | none | R91 |
| ims | CODE_LOCAL_ENDED_BY_CONFERENCE_MERGE | IMS Call ended during conference merge process | Call failed (code {code}). The call ended during a conference merge; retry later if needed. | retry-later | none | R92 |
| ims | CODE_LOCAL_POWER_OFF | Service unavailable; radio power off | Call failed (code {code}). The radio was powered off; retry when the radio is back on. | retry-later | phone | R93 |
| ims | CODE_LOCAL_LOW_BATTERY | Service unavailable; low battery | Call failed (code {code}). Low battery prevented the service; retry when the battery is sufficient. | retry-later | phone | R94 |
| ims | CODE_LOCAL_NETWORK_NO_SERVICE | Service unavailable; out of service (data service state) | Call failed (code {code}). The network data/service state was out of service; retry when service returns. | retry-later | network | R95 |
| ims | CODE_LOCAL_NETWORK_NO_LTE_COVERAGE | Service unavailable; no LTE coverage (VoLTE is not supported even though IMS is registered) | Call failed (code {code}). No LTE coverage was available for VoLTE even though IMS was registered; retry when coverage returns. | retry-later | network | R96 |
| ims | CODE_LOCAL_NETWORK_ROAMING | Service unavailable; located in roaming area | Call failed (code {code}). The device was in a roaming area where service was unavailable; retry when roaming conditions allow. | retry-later | network | R97 |
| ims | CODE_LOCAL_NETWORK_IP_CHANGED | Service unavailable; IP changed | Call failed (code {code}). The network IP address changed; retry after the network updates the path. | retry-later | network | R98 |
| ims | CODE_LOCAL_SERVICE_UNAVAILABLE | Service unavailable; for an unspecified reason | Call failed (code {code}). Service was unavailable for an unspecified reason; retry later. | retry-later | network | R99 |
| ims | CODE_LOCAL_NOT_REGISTERED | Service unavailable; IMS is not registered | Call failed (code {code}). IMS was not registered; retry after registration succeeds. | retry-later | network | R100 |
| ims | CODE_LOCAL_CALL_EXCEEDED | Maximum number of simultaneous calls exceeded | Call failed (code {code}). The maximum number of simultaneous calls was exceeded; wait or end another call. | do-not-retry | none | R101 |
| ims | CODE_LOCAL_CALL_BUSY | The call is busy. | Call failed (code {code}). The call was busy; retry later. | retry-later | far-end | R102 |
| ims | CODE_LOCAL_CALL_DECLINE | The Call has been declined locally on this device. | Call failed (code {code}). The call was declined locally on this device. | do-not-retry | none | R103 |
| ims | CODE_LOCAL_CALL_VCC_ON_PROGRESSING | Can not complete call; an SRVCC is in progress. | Call failed (code {code}). An SRVCC was in progress; retry after it completes. | retry-later | none | R104 |
| ims | CODE_LOCAL_CALL_RESOURCE_RESERVATION_FAILED | Can not complete call; resource reservation is failed (QoS precondition) | Call failed (code {code}). Resource reservation for the QoS precondition failed; retry later. | retry-later | network | R105 |
| ims | CODE_LOCAL_CALL_CS_RETRY_REQUIRED | VoLTE service can't be provided by the network or remote end, retry the call. Resolve the extra code provided in (EXTRA_CODE_CALL_RETRY_\*) if the ... | Call failed (code {code}). VoLTE service could not be provided; retry now using the extraCode hint (CS/silent retry/settings/emergency). Retry stays user-initiated. | retry-now | network | R106 |
| ims | CODE_LOCAL_CALL_VOLTE_RETRY_REQUIRED | VoLTE service can't be provided by the network temporarily, retry the call. | Call failed (code {code}). VoLTE service could not be provided temporarily; retry now. | retry-now | network | R107 |
| ims | CODE_LOCAL_CALL_TERMINATED | IMS call is already terminated (in TERMINATED state). | Call failed (code {code}). The IMS call was already terminated. | do-not-retry | none | R108 |
| ims | CODE_LOCAL_HO_NOT_FEASIBLE | Call was disconnected because a handover is not feasible due to network conditions. | Call failed (code {code}). A handover was not feasible due to network conditions; retry later. | retry-later | network | R109 |
| ims | CODE_TIMEOUT_1XX_WAITING | 1xx waiting timer is expired after sending INVITE request (MO calls only) | Call failed (code {code}). The 1xx waiting timer expired after sending INVITE (MO only); retry later. | retry-later | network | R110 |
| ims | CODE_TIMEOUT_NO_ANSWER | User didn't answer during call setup operation (MO/MT) MO : 200 OK to INVITE request is not received, MT : No action from user after alerting the call | Call failed (code {code}). The user did not answer during call setup; retry later if the caller still wants to connect. | retry-later | none | R111 |
| ims | CODE_TIMEOUT_NO_ANSWER_CALL_UPDATE | User no answer during call update operation (MO/MT) MO : 200 OK to re-INVITE request is not received, MT : No action from user after alerting the call | Call failed (code {code}). The user did not answer during a call update; retry later if needed. | retry-later | none | R112 |
| ims | CODE_CALL_BARRED | The call was blocked by call barring configuration. | Call failed (code {code}). Call barring blocked the call; retry only when the barring is lifted. | retry-later | network | R113 |
| ims | CODE_FDN_BLOCKED | The operation is restricted to fixed dialing numbers only. | Call failed (code {code}). The operation is restricted to fixed-dialing numbers only. | do-not-retry | phone | R114 |
| ims | CODE_IMEI_NOT_ACCEPTED | Network rejected the emergency call request because IMEI was used as identification and this capability is not supported by the network. | Call failed (code {code}). The network rejected the emergency call because IMEI identification is not supported. | do-not-retry | network | R115 |
| ims | CODE_DIAL_MODIFIED_TO_USSD | Stk Call Control modified DIAL request to USSD request. | Call failed (code {code}). STK modified the original DIAL request into a USSD request; reissue the intended command. | do-not-retry | none | R116 |
| ims | CODE_DIAL_MODIFIED_TO_SS | Stk Call Control modified DIAL request to SS request. | Call failed (code {code}). STK modified the original DIAL request into a supplementary-service command; reissue the intended command. | do-not-retry | none | R117 |
| ims | CODE_DIAL_MODIFIED_TO_DIAL | Stk Call Control modified DIAL request to DIAL with modified data. | Call failed (code {code}). STK modified the DIAL request to DIAL with modified data; reissue the intended command. | do-not-retry | none | R118 |
| ims | CODE_DIAL_MODIFIED_TO_DIAL_VIDEO | Stk Call Control modified DIAL request to Video DIAL request. | Call failed (code {code}). STK modified the DIAL request into a video DIAL request; reissue the intended command. | do-not-retry | none | R119 |
| ims | CODE_DIAL_VIDEO_MODIFIED_TO_DIAL | Stk Call Control modified Video DIAL request to DIAL request. | Call failed (code {code}). STK modified a video DIAL request into a DIAL request; reissue the intended command. | do-not-retry | none | R120 |
| ims | CODE_DIAL_VIDEO_MODIFIED_TO_DIAL_VIDEO | Stk Call Control modified Video DIAL request to Video DIAL request. | Call failed (code {code}). STK modified a video DIAL request into a video DIAL request; reissue the intended command. | do-not-retry | none | R121 |
| ims | CODE_DIAL_VIDEO_MODIFIED_TO_SS | Stk Call Control modified Video DIAL request to SS request. | Call failed (code {code}). STK modified a video DIAL request into a supplementary-service command; reissue the intended command. | do-not-retry | none | R122 |
| ims | CODE_DIAL_VIDEO_MODIFIED_TO_USSD | Stk Call Control modified Video DIAL request to USSD request. | Call failed (code {code}). STK modified a video DIAL request into a USSD request; reissue the intended command. | do-not-retry | none | R123 |
| ims | CODE_SIP_REDIRECTED | SIP 3xx response: SIP request is redirected | Call failed (code {code}, SIP 3xx). The SIP request was redirected; retry using the alternative location/URI. | retry-later | network | R124 |
| ims | CODE_SIP_BAD_REQUEST | Sip 400 response : Bad Request | Call failed (code {code}, SIP 400). The SIP request was malformed; this is an app/device-side request error. | do-not-retry | app | R125 |
| ims | CODE_SIP_FORBIDDEN | Sip 403 response : Forbidden | Call failed (code {code}, SIP 403). The server/far-end forbidden the request; retrying the same request will not help. | do-not-retry | far-end | R126 |
| ims | CODE_SIP_NOT_FOUND | Sip 404 response : Not Found | Call failed (code {code}, SIP 404). The server/far-end had no such resource/recipient; retrying the same target will not help. | do-not-retry | far-end | R127 |
| ims | CODE_SIP_NOT_SUPPORTED | Not supported, because of one of the following: SIP response 415 : Unsupported Media Type, SIP response 416 : Unsupported URI Scheme, SIP response 420 : Bad Extension | Call failed (code {code}, SIP 415/416/420). The media/URI/extension was not supported; retrying the same offer will not help. | do-not-retry | app | R128 |
| ims | CODE_SIP_REQUEST_TIMEOUT | SIP response 408 : Request Timeout. | Call failed (code {code}, SIP 408). The request timed out waiting for the network; retry later. | retry-later | network | R129 |
| ims | CODE_SIP_TEMPRARILY_UNAVAILABLE | SIP response 480 : Temporarily Unavailable | Call failed (code {code}, SIP 480). The far-end was temporarily unavailable; retry later. | retry-later | far-end | R130 |
| ims | CODE_SIP_BAD_ADDRESS | SIP response 484 : Address Incomplete | Call failed (code {code}, SIP 484). The address/URI was incomplete; check the target and retry with a complete address. | do-not-retry | none | R131 |
| ims | CODE_SIP_BUSY | Returned a busy response, may be one of the following: SIP response 486 : Busy Here, SIP response 600 : Busy Everywhere | Call failed (code {code}, SIP 486/600). The far-end was busy; retry later. | retry-later | far-end | R132 |
| ims | CODE_SIP_REQUEST_CANCELLED | SIP response 487 : Request Terminated | Call failed (code {code}, SIP 487). The request was terminated; retrying the same request is not useful. | do-not-retry | none | R133 |
| ims | CODE_SIP_NOT_ACCEPTABLE | Received a not acceptable response, will be one of the following: SIP response 406 : Not Acceptable SIP response 488 : Not Acceptable Here SIP response 606 : Not Acceptable | Call failed (code {code}, SIP 406/488/606). The media/offering was not acceptable; place the call again with corrected settings if the other side allows it. | do-not-retry | app | R134 |
| ims | CODE_SIP_NOT_REACHABLE | Received a not acceptable response, will be one of the following: SIP response 410 : Gone SIP response 604 : Does Not Exist Anywhere | Call failed (code {code}, SIP 410/604). The target no longer exists / is gone; retrying the same target will not help. | do-not-retry | far-end | R135 |
| ims | CODE_SIP_CLIENT_ERROR | Received another unspecified error SIP response from the client. | Call failed (code {code}, other 4xx). The server/far-end returned another unspecified client-error response; retrying the same request is not useful. | do-not-retry | far-end | R136 |
| ims | CODE_SIP_TRANSACTION_DOES_NOT_EXIST | SIP response 481: Transaction Does Not Exist | Call failed (code {code}, SIP 481). The transaction/dialog did not exist; retry later with a valid transaction. | do-not-retry | network | R137 |
| ims | CODE_SIP_SERVER_INTERNAL_ERROR | SIP response 500 : Server Internal Error | Call failed (code {code}, SIP 500). The network/server had an internal error; retry later. | retry-later | network | R138 |
| ims | CODE_SIP_SERVICE_UNAVAILABLE | SIP response 503 : Service Unavailable | Call failed (code {code}, SIP 503). The network/service was temporarily unavailable; retry later. | retry-later | network | R139 |
| ims | CODE_SIP_SERVER_TIMEOUT | SIP response 504 : Server Time-out | Call failed (code {code}, SIP 504). The network/server timed out; retry later. | retry-later | network | R140 |
| ims | CODE_SIP_SERVER_ERROR | Received an unspecified SIP server error response. | Call failed (code {code}, other 5xx). The network/server returned another unspecified server-error response; retry later. | retry-later | network | R141 |
| ims | CODE_SIP_USER_REJECTED | 603 : Decline | Call failed (code {code}, SIP 603). The far-end declined the request; retrying the same request is not useful. | do-not-retry | far-end | R142 |
| ims | CODE_SIP_GLOBAL_ERROR | Unspecified 6xx error. | Call failed (code {code}, other 6xx). The network/far-end returned another unspecified 6xx response; retrying the same request is not useful. | do-not-retry | far-end | R143 |
| ims | CODE_EMERGENCY_TEMP_FAILURE | Emergency call failed in the modem with a temporary fail cause and should be redialed on this slot. | Call failed (code {code}). Emergency call failed in the modem with a temporary cause; retry on this slot. | retry-later | network | R144 |
| ims | CODE_EMERGENCY_PERM_FAILURE | Emergency call failed in the modem with a permanent fail cause and should not be redialed on this slot. If there are any other slots available for ... | Call failed (code {code}). Emergency call failed in the modem with a permanent cause; try another slot if available. | do-not-retry | network | R145 |
| ims | CODE_SIP_USER_MARKED_UNWANTED | Call failure code during hangup/reject if user marked the call as unwanted. Android Telephony will receive information whether ROBO call feature is supported by the network from modem and propagate the same to AOSP as new ImsCallProfile members. OEMs can check this information and provide an option to the user to mark the call as unwanted. | Call failed (code {code}). The user marked the call as unwanted; this is not a network failure. | do-not-retry | none | R146 |
| ims | CODE_SIP_METHOD_NOT_ALLOWED | SIP Response : 405 Method not allowed for the address in the Request URI | Call failed (code {code}, SIP 405). The method is not allowed for the URI; retrying the same method will not help. | do-not-retry | app | R147 |
| ims | CODE_SIP_PROXY_AUTHENTICATION_REQUIRED | SIP Response : 407 The request requires user authentication | Call failed (code {code}, SIP 407). Authentication is required; retry with valid credentials when available. | retry-later | app | R148 |
| ims | CODE_SIP_REQUEST_ENTITY_TOO_LARGE | SIP Response : 413 Request body too large | Call failed (code {code}, SIP 413). The request body was too large; reduce the payload or retry with a smaller request. | do-not-retry | app | R149 |
| ims | CODE_SIP_REQUEST_URI_TOO_LARGE | SIP Response : 414 Request-URI too large | Call failed (code {code}, SIP 414). The request-URI was too large; this is likely an app/device request-construction issue. | do-not-retry | app | R150 |
| ims | CODE_SIP_EXTENSION_REQUIRED | SIP Response : 421 Specific extension is required, which is not present in the HEADER | Call failed (code {code}, SIP 421). A required extension was missing; retry with the required extension. | do-not-retry | app | R151 |
| ims | CODE_SIP_INTERVAL_TOO_BRIEF | SIP Response : 422 The session expiration field too small | Call failed (code {code}, SIP 422). The session-expiration interval was too brief; retrying the same timing will not help. | retry-later | app | R152 |
| ims | CODE_SIP_CALL_OR_TRANS_DOES_NOT_EXIST | SIP Response : 481 Request received by the server does not match any dialog or transaction | Call failed (code {code}, SIP 481). The request did not match a dialog/transaction; retry later with a valid dialog/transaction. | do-not-retry | network | R153 |
| ims | CODE_SIP_LOOP_DETECTED | SIP Response : 482 Server has detected a loop | Call failed (code {code}, SIP 482). A loop was detected; retrying the same path is not useful. | retry-later | network | R154 |
| ims | CODE_SIP_TOO_MANY_HOPS | SIP Response : 483 Max-Forwards value reached | Call failed (code {code}, SIP 483). Max-Forwards was exceeded; retrying the same path is not useful. | retry-later | network | R155 |
| ims | CODE_SIP_AMBIGUOUS | SIP Response : 485 Request-URI is ambiguous | Call failed (code {code}, SIP 485). The request-URI was ambiguous; retry with an unambiguous URI. | do-not-retry | none | R156 |
| ims | CODE_SIP_REQUEST_PENDING | SIP Response : 491 Server has pending request for same dialog | Call failed (code {code}, SIP 491). The server had a pending request for the same dialog; retry later. | retry-later | app | R157 |
| ims | CODE_SIP_UNDECIPHERABLE | SIP Response : 493 The request cannot be decrypted by recipient | Call failed (code {code}, SIP 493). The request could not be decrypted; retrying the same encrypted request is not useful. | do-not-retry | app | R158 |
| ims | CODE_MEDIA_INIT_FAILED | Media resource initialization failed | Call failed (code {code}). Media resource initialization failed; retry when the media resources are available. | retry-later | phone | R159 |
| ims | CODE_MEDIA_NO_DATA | RTP timeout (no audio / video traffic in the session) | Call failed (code {code}). RTP timed out with no audio/video traffic; retry when the media path recovers. | retry-later | network | R160 |
| ims | CODE_MEDIA_NOT_ACCEPTABLE | Media is not supported; so dropped the call | Call failed (code {code}). The media was not supported and the call was dropped; adjust the media/offer. | do-not-retry | far-end | R161 |
| ims | CODE_MEDIA_UNSPECIFIED | Unspecified media related error. | Call failed (code {code}). The media-related error was unspecified; no reliable retry advice. | unknown | none | R162 |
| ims | CODE_USER_TERMINATED | User triggers the call to be terminated. | Call failed (code {code}). The user terminated the call; this is not a network failure. | do-not-retry | none | R163 |
| ims | CODE_USER_NOANSWER | No action was taken while an incoming call was ringing. | Call failed (code {code}). No action was taken while an incoming call was ringing; retry later if the caller still wants to connect. | retry-later | none | R164 |
| ims | CODE_USER_IGNORE | User ignored an incoming call. | Call failed (code {code}). The user ignored the incoming call; this is not a network failure. | do-not-retry | none | R165 |
| ims | CODE_USER_DECLINE | User declined an incoming call. | Call failed (code {code}). The user declined the incoming call; this is not a network failure. | do-not-retry | none | R166 |
| ims | CODE_LOW_BATTERY | Device declined/ended a call due to a low battery condition. | Call failed (code {code}). The device ended the call due to low battery; charge the device. | do-not-retry | phone | R167 |
| ims | CODE_BLACKLISTED_CALL_ID | Device declined a call due to a denylisted caller ID. | Call failed (code {code}). The device declined the call because the caller ID was denylisted. | do-not-retry | none | R168 |
| ims | CODE_USER_TERMINATED_BY_REMOTE | The call has been terminated by the network or remote user. | Call failed (code {code}). The call was terminated by the network or remote user. | retry-later | far-end | R169 |
| ims | CODE_USER_REJECTED_SESSION_MODIFICATION | Upgrade Downgrade request rejected by Remote user if the request is MO initiated Local user if the request is MT initiated | Call failed (code {code}). An upgrade/downgrade request was rejected by the remote/user who initiated it. | do-not-retry | none | R170 |
| ims | CODE_USER_CANCELLED_SESSION_MODIFICATION | Upgrade Downgrade request cancelled by the user who initiated it | Call failed (code {code}). An upgrade/downgrade request was cancelled by the user who initiated it. | do-not-retry | none | R171 |
| ims | CODE_UT_NOT_SUPPORTED | UT is currently not supported on this device. | Call failed (code {code}). UT is not supported on this device; this is not a voice-call failure. | do-not-retry | phone | R172 |
| ims | CODE_UT_SERVICE_UNAVAILABLE | UT services are currently not available on this device. | Call failed (code {code}). UT services are temporarily unavailable on the device; retry later. | retry-later | network | R173 |
| ims | CODE_UT_OPERATION_NOT_ALLOWED | The requested UT operation is not allowed. | Call failed (code {code}). The requested UT operation is not allowed; this is an app/policy-side error. | do-not-retry | app | R174 |
| ims | CODE_UT_NETWORK_ERROR | The UT request resulted in a network error. | Call failed (code {code}). The UT request resulted in a network error; retry later. | retry-later | network | R175 |
| ims | CODE_UT_CB_PASSWORD_MISMATCH | The password entered for UT operations does not match the stored password. | Call failed (code {code}). The UT password did not match the stored password; check the password/device configuration. | do-not-retry | phone | R176 |
| ims | CODE_UT_SS_MODIFIED_TO_DIAL | Sim Toolkit Call Control modified the UT operation to a dial command. | Call failed (code {code}). STK modified the UT operation into a dial command; reissue the intended command. | do-not-retry | none | R177 |
| ims | CODE_UT_SS_MODIFIED_TO_USSD | Sim Toolkit Call Control modified the UT operation to a USSD command. | Call failed (code {code}). STK modified the UT operation into a USSD command; reissue the intended command. | do-not-retry | none | R178 |
| ims | CODE_UT_SS_MODIFIED_TO_SS | Sim Toolkit Call Control modified the UT operation to another supplementary service command. | Call failed (code {code}). STK modified the UT operation into another supplementary-service command; reissue the intended command. | do-not-retry | none | R179 |
| ims | CODE_UT_SS_MODIFIED_TO_DIAL_VIDEO | Sim Toolkit Call Control modified the UT operation to a video call dial command. | Call failed (code {code}). STK modified the UT operation into a video-dial command; reissue the intended command. | do-not-retry | none | R180 |
| ims | CODE_ECBM_NOT_SUPPORTED | Emergency callback mode is not supported. | Call failed (code {code}). Emergency callback mode is not supported; this is a device capability issue. | do-not-retry | phone | R181 |
| ims | CODE_MULTIENDPOINT_NOT_SUPPORTED | Fail code used to indicate that Multi-endpoint is not supported by the IMS framework. | Call failed (code {code}). Multi-endpoint is not supported by the IMS framework; this is a device/framework capability issue. | do-not-retry | phone | R182 |
| ims | CODE_REGISTRATION_ERROR | IMS Registration error code | Call failed (code {code}). IMS registration failed with an error code; retry after registration succeeds. | retry-later | network | R183 |
| ims | CODE_ANSWERED_ELSEWHERE | MT call has ended due to a release from the network because the call was answered elsewhere. | Call failed (code {code}). The MT call was released because it was answered elsewhere; this is not a network failure. | do-not-retry | far-end | R184 |
| ims | CODE_CALL_PULL_OUT_OF_SYNC | For MultiEndpoint - Call Pull request has failed. | Call failed (code {code}). A multi-endpoint call-pull request failed; retry later. | retry-later | network | R185 |
| ims | CODE_CALL_END_CAUSE_CALL_PULL | For MultiEndpoint - Call has been pulled from primary to secondary. | Call failed (code {code}). The call was pulled from primary to secondary (multi-endpoint); this is a normal move, not a failure. | do-not-retry | none | R186 |
| ims | CODE_REJECTED_ELSEWHERE | For MultiEndPoint - Call was rejected elsewhere | Call failed (code {code}). The call was rejected elsewhere (multi-endpoint). | do-not-retry | far-end | R187 |
| ims | CODE_CALL_DROP_IWLAN_TO_LTE_UNAVAILABLE | CALL DROP error code for the case when a device is ePDG capable and when the user is on an active wifi call and at the edge of coverage and there is no ... | Call failed (code {code}). A call drop from IWLAN to LTE had no qualified LTE target; retry later when LTE is available. | retry-later | network | R188 |
| ims | CODE_SUPP_SVC_FAILED | Supplementary Services (HOLD/RESUME) - the command failed. | Call failed (code {code}). A supplementary-service (HOLD/RESUME) command failed; retry later. | retry-later | network | R189 |
| ims | CODE_SUPP_SVC_CANCELLED | Supplementary Services (HOLD/RESUME) - the command was cancelled. | Call failed (code {code}). A supplementary-service command was cancelled. | do-not-retry | none | R190 |
| ims | CODE_SUPP_SVC_REINVITE_COLLISION | Supplementary Services (HOLD/RESUME) - the command resulted in a re-invite collision. | Call failed (code {code}). A supplementary-service command caused a re-invite collision; retry later. | retry-later | network | R191 |
| ims | CODE_IWLAN_DPD_FAILURE | DPD Procedure received no response or send failed. | Call failed (code {code}). The IWLAN DPD procedure received no response or failed; retry later. | retry-later | network | R192 |
| ims | CODE_EPDG_TUNNEL_ESTABLISH_FAILURE | Establishment of the ePDG Tunnel Failed. | Call failed (code {code}). Establishment of the ePDG tunnel failed; retry later. | retry-later | network | R193 |
| ims | CODE_EPDG_TUNNEL_REKEY_FAILURE | Re-keying of the ePDG Tunnel Failed; may not always result in teardown. | Call failed (code {code}). Re-keying of the ePDG tunnel failed (may not always tear down); retry later. | retry-later | network | R194 |
| ims | CODE_EPDG_TUNNEL_LOST_CONNECTION | Connection to the packet gateway is lost. | Call failed (code {code}). The connection to the packet gateway was lost; retry later. | retry-later | network | R195 |
| ims | CODE_MAXIMUM_NUMBER_OF_CALLS_REACHED | The maximum number of calls allowed has been reached. Used in a multi-endpoint scenario where the number of calls across all connected devices has ... | Call failed (code {code}). The maximum number of calls across connected devices was reached (multi-endpoint). | do-not-retry | none | R196 |
| ims | CODE_REMOTE_CALL_DECLINE | Similar to CODE_LOCAL_CALL_DECLINE, except indicates that a remote device has declined the call. Used in a multi-endpoint scenario where a remote ... | Call failed (code {code}). A remote device declined the incoming call (multi-endpoint). | do-not-retry | far-end | R197 |
| ims | CODE_DATA_LIMIT_REACHED | Indicates the call was disconnected due to the user reaching their data limit. | Call failed (code {code}). The user reached the data limit; the call was disconnected by the data policy. | do-not-retry | phone | R198 |
| ims | CODE_DATA_DISABLED | Indicates the call was disconnected due to the user disabling cellular data. | Call failed (code {code}). The user disabled cellular data; the call was disconnected by that setting. | do-not-retry | phone | R199 |
| ims | CODE_WIFI_LOST | Indicates a call was disconnected due to loss of wifi signal. | Call failed (code {code}). The Wi-Fi signal was lost; retry when the Wi-Fi connection recovers. | retry-later | none | R200 |
| ims | CODE_IKEV2_AUTH_FAILURE | Indicates the registration attempt on IWLAN failed due to IKEv2 authetication failure during tunnel establishment. | Call failed (code {code}). The IWLAN registration failed due to IKEv2 authentication failure; check credentials/config. | do-not-retry | network | R201 |
| ims | CODE_RADIO_OFF | The call cannot be established because RADIO is OFF | Call failed (code {code}). The radio is off; retry when the radio is back on. | retry-later | phone | R202 |
| ims | CODE_NO_VALID_SIM | The call cannot be established because of no valid SIM | Call failed (code {code}). There is no valid SIM; check the SIM/insertion. | do-not-retry | phone | R203 |
| ims | CODE_RADIO_INTERNAL_ERROR | The failure is due internal error at modem | Call failed (code {code}). The modem had an internal error; retry when the modem recovers. | retry-later | phone | R204 |
| ims | CODE_NETWORK_RESP_TIMEOUT | The failure is due to UE timer expired while waiting for a response from network | Call failed (code {code}). The UE timer expired waiting for a network response; retry later. | retry-later | network | R205 |
| ims | CODE_NETWORK_REJECT | The failure is due to explicit reject from network | Call failed (code {code}). The network explicitly rejected the call. | do-not-retry | network | R206 |
| ims | CODE_RADIO_ACCESS_FAILURE | The failure is due to radio access failure. ex. RACH failure | Call failed (code {code}). Radio access failed (e.g. RACH failure); retry later. | retry-later | network | R207 |
| ims | CODE_RADIO_LINK_FAILURE | Call/IMS registration failed/dropped because of a RLF | Call failed (code {code}). Radio link failure occurred; retry later. | retry-later | network | R208 |
| ims | CODE_RADIO_LINK_LOST | Call/IMS registration failed/dropped because of radio link lost | Call failed (code {code}). Radio link was lost; retry later. | retry-later | network | R209 |
| ims | CODE_RADIO_UPLINK_FAILURE | The call Call/IMS registration failed because of a radio uplink issue | Call failed (code {code}). The call/registration failed because of a radio uplink issue; retry later. | retry-later | network | R210 |
| ims | CODE_RADIO_SETUP_FAILURE | Call failed because of a RRC connection setup failure | Call failed (code {code}). The RRC connection setup failed; retry later. | retry-later | network | R211 |
| ims | CODE_RADIO_RELEASE_NORMAL | Call failed/dropped because of RRC connection release from NW | Call failed (code {code}). The RRC connection was released normally by the network; this is a normal release. | do-not-retry | none | R212 |
| ims | CODE_RADIO_RELEASE_ABNORMAL | Call failed/dropped because of RRC abnormally released by modem/network | Call failed (code {code}). The RRC connection was abnormally released by the modem/network; retry later. | retry-later | network | R213 |
| ims | CODE_ACCESS_CLASS_BLOCKED | Call failed because of access class barring | Call failed (code {code}). Access class barring blocked the call. | do-not-retry | network | R214 |
| ims | CODE_NETWORK_DETACH | Call/IMS registration is failed/dropped because of a network detach | Call failed (code {code}). The call/registration failed because of a network detach; retry after re-registration. | retry-later | network | R215 |
| ims | CODE_SIP_ALTERNATE_EMERGENCY_CALL | Call failed due to SIP code 380 (Alternative Service response) while dialing an "undetected emergency number". This scenario is important in some regions where the carrier network will identify other non-emergency help numbers (e.g. mountain rescue) when attempting to dial. | Call failed (code {code}, SIP 380). The network returned an Alternative Service response while dialing an undetected emergency number; use the indicated alternative if appropriate. | unknown | none | R216 |
| ims | CODE_NO_CSFB_IN_CS_ROAM | Call failed because WiFi call could not complete and circuit switch silent redial is not allowed while roaming on another network. | Call failed (code {code}). Wi-Fi call could not complete and falling back to the mobile network is not allowed while roaming; place the call a different way. | do-not-retry | network | R217 |
| ims | CODE_SESSION_MODIFICATION_FAILED | UPGRADE DOWNGRADE operation failed This can happen due to failure from SIP/RTP/SDP generation or a Call end is triggered/received while Reinvite is in ... | Call failed (code {code}). An upgrade/downgrade operation failed (SIP/RTP/SDP or a call end during re-INVITE); retry later. | retry-later | network | R218 |
| ims | CODE_REJECT_UNKNOWN | The rejection cause is not known. Used with implicit call rejection. | Call failed (code {code}). The implicit-rejection cause is unknown; the network/far-end rejected the call. | do-not-retry | far-end | R219 |
| ims | CODE_REJECT_ONGOING_CALL_WAITING_DISABLED | Ongoing call, and call waiting is disabled. Used with implicit call rejection. | Call failed (code {code}). An ongoing call exists and call waiting is disabled (implicit rejection). | do-not-retry | none | R220 |
| ims | CODE_REJECT_CALL_ON_OTHER_SUB | A call is ongoing on another sub. Used with implicit call rejection. | Call failed (code {code}). A call is ongoing on another subscription (implicit rejection). | do-not-retry | none | R221 |
| ims | CODE_REJECT_1X_COLLISION | CDMA call collision. Used with implicit call rejection. | Call failed (code {code}). A CDMA call collision occurred; retry later. | retry-later | network | R222 |
| ims | CODE_REJECT_SERVICE_NOT_REGISTERED | IMS is not registered for service yet. Used with implicit call rejection. | Call failed (code {code}). IMS is not registered for the service yet (implicit rejection); retry after registration. | retry-later | network | R223 |
| ims | CODE_REJECT_CALL_TYPE_NOT_ALLOWED | The call type is not allowed on the current RAT. Used with implicit call rejection. | Call failed (code {code}). The call type is not allowed on the current RAT (implicit rejection). | do-not-retry | network | R224 |
| ims | CODE_REJECT_ONGOING_E911_CALL | And emergency call is ongoing. Used with implicit call rejection. | Call failed (code {code}). An emergency call is ongoing (implicit rejection). | do-not-retry | none | R225 |
| ims | CODE_REJECT_ONGOING_CALL_SETUP | Another call is in the process of being establilshed. Used with implicit call rejection. | Call failed (code {code}). Another call setup is in progress (implicit rejection); retry later. | retry-later | none | R226 |
| ims | CODE_REJECT_MAX_CALL_LIMIT_REACHED | Maximum number of allowed calls are already in progress. Used with implicit call rejection. | Call failed (code {code}). The maximum number of allowed calls is already in progress (implicit rejection). | do-not-retry | none | R227 |
| ims | CODE_REJECT_UNSUPPORTED_SIP_HEADERS | Invalid/unsupported SIP headers received. Used with implicit call rejection. | Call failed (code {code}). Invalid/unsupported SIP headers were received (implicit rejection); the far-end/app must correct them. | do-not-retry | far-end | R228 |
| ims | CODE_REJECT_UNSUPPORTED_SDP_HEADERS | Invalid/unsupported SDP headers received. Used with implicit call rejection. | Call failed (code {code}). Invalid/unsupported SDP headers were received (implicit rejection); the far-end/app must correct them. | do-not-retry | far-end | R229 |
| ims | CODE_REJECT_ONGOING_CALL_TRANSFER | A call transfer is in progress. Used with implicit call rejection. | Call failed (code {code}). A call transfer is in progress (implicit rejection); retry later. | retry-later | none | R230 |
| ims | CODE_REJECT_INTERNAL_ERROR | An internal error occured while processing the call. Used with implicit call rejection. | Call failed (code {code}). An internal error occurred while processing the call (implicit rejection); retry later. | retry-later | phone | R231 |
| ims | CODE_REJECT_QOS_FAILURE | Call failure due to lack of dedicated bearer. Used with implicit call rejection. | Call failed (code {code}). There was no dedicated bearer / QoS failure (implicit rejection); retry later. | retry-later | network | R232 |
| ims | CODE_REJECT_ONGOING_HANDOVER | A call handover is in progress. Used with implicit call rejection. | Call failed (code {code}). A call handover is in progress (implicit rejection); retry later. | retry-later | none | R233 |
| ims | CODE_REJECT_VT_TTY_NOT_ALLOWED | Video calling not supported with TTY. Used with implicit call rejection. | Call failed (code {code}). Video calling is not supported with TTY (implicit rejection); adjust the call/device settings. | do-not-retry | app | R234 |
| ims | CODE_REJECT_ONGOING_CALL_UPGRADE | A call upgrade is in progress. Used with implicit call rejection. | Call failed (code {code}). A call upgrade is in progress (implicit rejection); retry later. | retry-later | none | R235 |
| ims | CODE_REJECT_CONFERENCE_TTY_NOT_ALLOWED | Call from conference server, when TTY mode is ON. Used with implicit call rejection. | Call failed (code {code}). A conference-server call arrived with TTY mode on (implicit rejection); adjust the call/device settings. | do-not-retry | app | R236 |
| ims | CODE_REJECT_ONGOING_CONFERENCE_CALL | A conference call is ongoing. Used with implicit call rejection. | Call failed (code {code}). A conference call is ongoing (implicit rejection). | do-not-retry | none | R237 |
| ims | CODE_REJECT_VT_AVPF_NOT_ALLOWED | A video call with AVPF is not supported. Used with implicit call rejection. | Call failed (code {code}). A video call with AVPF is not supported (implicit rejection); adjust the call/device settings. | do-not-retry | app | R238 |
| ims | CODE_REJECT_ONGOING_ENCRYPTED_CALL | And encrypted call is ongoing; other calls not supported. Used with implicit call rejection. | Call failed (code {code}). An encrypted call is ongoing and other calls are not supported (implicit rejection). | do-not-retry | none | R239 |
| ims | CODE_REJECT_ONGOING_CS_CALL | A CS call is ongoing. Used with implicit call rejection. | Call failed (code {code}). A CS call is ongoing (implicit rejection). | do-not-retry | none | R240 |
| ims | CODE_NETWORK_CONGESTION | Call failed because of network congestion, resource is not available, or no circuit or channel available, etc. | Call failed (code {code}). The network is congested / no circuit or channel is available; retry later. | retry-later | network | R241 |
| ims | CODE_OEM_CAUSE_1 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R242 |
| ims | CODE_OEM_CAUSE_2 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R243 |
| ims | CODE_OEM_CAUSE_3 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R244 |
| ims | CODE_OEM_CAUSE_4 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R245 |
| ims | CODE_OEM_CAUSE_5 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R246 |
| ims | CODE_OEM_CAUSE_6 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R247 |
| ims | CODE_OEM_CAUSE_7 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R248 |
| ims | CODE_OEM_CAUSE_8 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R249 |
| ims | CODE_OEM_CAUSE_9 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R250 |
| ims | CODE_OEM_CAUSE_10 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R251 |
| ims | CODE_OEM_CAUSE_11 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R252 |
| ims | CODE_OEM_CAUSE_12 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R253 |
| ims | CODE_OEM_CAUSE_13 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R254 |
| ims | CODE_OEM_CAUSE_14 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R255 |
| ims | CODE_OEM_CAUSE_15 | OEM-specific cause (no description in reference) | Call failed (code {code}). This is an OEM-specific cause; the public documentation does not define it. | unknown | none | R256 |
| ims | any N not listed above (including 5 hidden 150/1515/1622/1623/3001 if seen on a device) | Not a documented public CODE_* constant; treat as unmapped | Call failed (code {code}). The reason is not in the public ImsReasonInfo list; raw data follows. | unknown | none | R257 |
| ims | EXTRA_CODE_CALL_RETRY_NORMAL | An extra that may be populated when the CODE_LOCAL_CALL_CS_RETRY_REQUIRED result has been returned. Try to connect the call using CS | Voice-over-LTE could not carry this call; the network suggested retrying over the regular mobile network (code 146, extra 1). Retry stays user-initiated. | retry-now | network | R258 |
| ims | EXTRA_CODE_CALL_RETRY_SILENT_REDIAL | An extra that may be populated when the CODE_LOCAL_CALL_CS_RETRY_REQUIRED result has been returned. Try to connect the call using CS and do not notify ... | Voice-over-LTE could not carry this call; the network suggested retrying quietly over the regular mobile network without telling you; any retry stays user-initiated (code 146, extra 2). | retry-now | network | R259 |
| ims | EXTRA_CODE_CALL_RETRY_BY_SETTINGS | An extra that may be populated when the CODE_LOCAL_CALL_CS_RETRY_REQUIRED result has been returned. Try to connect the call using CS by using the settings. | Voice-over-LTE could not carry this call; use the call settings to retry over the regular mobile network (code 146, extra 3). | retry-later | network | R260 |
| ims | EXTRA_CODE_CALL_RETRY_EMERGENCY | An extra that may be populated when the CODE_LOCAL_CALL_CS_RETRY_REQUIRED result has been returned. Try to connect the call using CS as emergency | Voice-over-LTE could not carry this emergency call; the network suggested retrying over the regular mobile network as an emergency call (code 146, extra 4). | retry-now | network | R261 |

Rows: 411

## Sources

- R1 https://developer.android.com/reference/android/telecom/DisconnectCause
- R2 https://developer.android.com/reference/android/telephony/DisconnectCause
- R3 https://www.rfc-editor.org/rfc/rfc3398#section-7.2.4.1
- R4 3GPP TS 24.008 clause 10.5.4.11 Cause IE
- R5 https://www.rfc-editor.org/rfc/rfc3261#section-21.1.1
- R6 https://www.rfc-editor.org/rfc/rfc3261#section-21.1.2
- R7 https://www.rfc-editor.org/rfc/rfc3261#section-21.1.3
- R8 https://www.rfc-editor.org/rfc/rfc3261#section-21.1.4
- R9 https://www.rfc-editor.org/rfc/rfc3261#section-21.1.5
- R10 https://www.rfc-editor.org/rfc/rfc3261#section-21.2.1
- R11 https://www.rfc-editor.org/rfc/rfc3261#section-13
- R12 https://www.rfc-editor.org/rfc/rfc3261#section-21.3.1
- R13 https://www.rfc-editor.org/rfc/rfc3261#section-21.3.2
- R14 https://www.rfc-editor.org/rfc/rfc3261#section-21.3.3
- R15 https://www.rfc-editor.org/rfc/rfc3261#section-21.3.4
- R16 https://www.rfc-editor.org/rfc/rfc3261#section-21.3.5
- R17 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.1
- R18 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.2
- R19 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.3
- R20 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.4
- R21 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.5
- R22 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.6
- R23 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.7
- R24 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.8
- R25 https://www.rfc-editor.org/rfc/rfc3261#section-22.3
- R26 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.9
- R27 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.10
- R28 https://www.iana.org/assignments/sip-parameters/sip-parameters.xhtml
- R29 https://www.rfc-editor.org/rfc/rfc3903
- R30 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.11
- R31 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.12
- R32 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.13
- R33 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.14
- R34 https://www.rfc-editor.org/rfc/rfc4412
- R35 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.15
- R36 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.16
- R37 https://www.rfc-editor.org/rfc/rfc4028
- R38 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.17
- R39 https://www.rfc-editor.org/rfc/rfc6442
- R40 https://www.rfc-editor.org/rfc/rfc8224
- R41 https://www.rfc-editor.org/rfc/rfc3892
- R42 https://www.rfc-editor.org/rfc/rfc5626
- R43 https://www.rfc-editor.org/rfc/rfc5079
- R44 https://www.rfc-editor.org/rfc/rfc5393
- R45 https://www.rfc-editor.org/rfc/rfc6086
- R46 https://www.rfc-editor.org/rfc/rfc5360
- R47 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.18
- R48 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.19
- R49 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.20
- R50 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.21
- R51 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.22
- R52 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.23
- R53 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.24
- R54 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.25
- R55 https://www.rfc-editor.org/rfc/rfc3261#section-9
- R56 https://www.rfc-editor.org/rfc/rfc3261#section-9.1
- R57 https://www.rfc-editor.org/rfc/rfc3261#section-9.2
- R58 https://www.rfc-editor.org/rfc/rfc3261#section-15
- R59 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.26
- R60 https://www.rfc-editor.org/rfc/rfc6665
- R61 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.27
- R62 https://www.rfc-editor.org/rfc/rfc3261#section-21.4.28
- R63 https://www.rfc-editor.org/rfc/rfc3329
- R64 https://www.rfc-editor.org/rfc/rfc3261#section-21.5.1
- R65 https://www.rfc-editor.org/rfc/rfc3261#section-21.5.2
- R66 https://www.rfc-editor.org/rfc/rfc3261#section-21.5.3
- R67 https://www.rfc-editor.org/rfc/rfc3261#section-21.5.4
- R68 https://www.rfc-editor.org/rfc/rfc3261#section-21.5.5
- R69 https://www.rfc-editor.org/rfc/rfc3261#section-21.5.6
- R70 https://www.rfc-editor.org/rfc/rfc3261#section-21.5.7
- R71 https://www.rfc-editor.org/rfc/rfc8599
- R72 https://www.rfc-editor.org/rfc/rfc3312
- R73 https://www.rfc-editor.org/rfc/rfc3261#section-21.6.1
- R74 https://www.rfc-editor.org/rfc/rfc3261#section-21.6.2
- R75 https://www.rfc-editor.org/rfc/rfc3261#section-21.6.3
- R76 https://www.rfc-editor.org/rfc/rfc3261#section-21.6.4
- R77 https://www.rfc-editor.org/rfc/rfc8197
- R78 https://www.rfc-editor.org/rfc/rfc8688
- R79 https://www.rfc-editor.org/rfc/rfc3261#section-21.1
- R80 https://www.rfc-editor.org/rfc/rfc6228
- R81 https://www.rfc-editor.org/rfc/rfc3326
- R82 https://www.rfc-editor.org/rfc/rfc3326#section-2
- R83 https://www.rfc-editor.org/rfc/rfc3398
- R84 https://www.rfc-editor.org/rfc/rfc3261#section-8.1.3
- R85 https://www.rfc-editor.org/rfc/rfc3261#section-21
- R86 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UNSPECIFIED
- R87 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_ILLEGAL_ARGUMENT
- R88 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_ILLEGAL_STATE
- R89 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_INTERNAL_ERROR
- R90 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_IMS_SERVICE_DOWN
- R91 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_NO_PENDING_CALL
- R92 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_ENDED_BY_CONFERENCE_MERGE
- R93 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_POWER_OFF
- R94 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_LOW_BATTERY
- R95 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_NETWORK_NO_SERVICE
- R96 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_NETWORK_NO_LTE_COVERAGE
- R97 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_NETWORK_ROAMING
- R98 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_NETWORK_IP_CHANGED
- R99 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_SERVICE_UNAVAILABLE
- R100 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_NOT_REGISTERED
- R101 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_CALL_EXCEEDED
- R102 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_CALL_BUSY
- R103 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_CALL_DECLINE
- R104 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_CALL_VCC_ON_PROGRESSING
- R105 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_CALL_RESOURCE_RESERVATION_FAILED
- R106 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_CALL_CS_RETRY_REQUIRED
- R107 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_CALL_VOLTE_RETRY_REQUIRED
- R108 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_CALL_TERMINATED
- R109 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOCAL_HO_NOT_FEASIBLE
- R110 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_TIMEOUT_1XX_WAITING
- R111 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_TIMEOUT_NO_ANSWER
- R112 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_TIMEOUT_NO_ANSWER_CALL_UPDATE
- R113 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_CALL_BARRED
- R114 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_FDN_BLOCKED
- R115 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_IMEI_NOT_ACCEPTED
- R116 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DIAL_MODIFIED_TO_USSD
- R117 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DIAL_MODIFIED_TO_SS
- R118 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DIAL_MODIFIED_TO_DIAL
- R119 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DIAL_MODIFIED_TO_DIAL_VIDEO
- R120 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DIAL_VIDEO_MODIFIED_TO_DIAL
- R121 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DIAL_VIDEO_MODIFIED_TO_DIAL_VIDEO
- R122 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DIAL_VIDEO_MODIFIED_TO_SS
- R123 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DIAL_VIDEO_MODIFIED_TO_USSD
- R124 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_REDIRECTED
- R125 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_BAD_REQUEST
- R126 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_FORBIDDEN
- R127 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_NOT_FOUND
- R128 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_NOT_SUPPORTED
- R129 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_REQUEST_TIMEOUT
- R130 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_TEMPRARILY_UNAVAILABLE
- R131 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_BAD_ADDRESS
- R132 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_BUSY
- R133 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_REQUEST_CANCELLED
- R134 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_NOT_ACCEPTABLE
- R135 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_NOT_REACHABLE
- R136 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_CLIENT_ERROR
- R137 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_TRANSACTION_DOES_NOT_EXIST
- R138 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_SERVER_INTERNAL_ERROR
- R139 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_SERVICE_UNAVAILABLE
- R140 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_SERVER_TIMEOUT
- R141 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_SERVER_ERROR
- R142 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_USER_REJECTED
- R143 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_GLOBAL_ERROR
- R144 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_EMERGENCY_TEMP_FAILURE
- R145 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_EMERGENCY_PERM_FAILURE
- R146 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_USER_MARKED_UNWANTED
- R147 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_METHOD_NOT_ALLOWED
- R148 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_PROXY_AUTHENTICATION_REQUIRED
- R149 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_REQUEST_ENTITY_TOO_LARGE
- R150 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_REQUEST_URI_TOO_LARGE
- R151 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_EXTENSION_REQUIRED
- R152 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_INTERVAL_TOO_BRIEF
- R153 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_CALL_OR_TRANS_DOES_NOT_EXIST
- R154 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_LOOP_DETECTED
- R155 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_TOO_MANY_HOPS
- R156 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_AMBIGUOUS
- R157 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_REQUEST_PENDING
- R158 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_UNDECIPHERABLE
- R159 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_MEDIA_INIT_FAILED
- R160 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_MEDIA_NO_DATA
- R161 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_MEDIA_NOT_ACCEPTABLE
- R162 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_MEDIA_UNSPECIFIED
- R163 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_USER_TERMINATED
- R164 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_USER_NOANSWER
- R165 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_USER_IGNORE
- R166 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_USER_DECLINE
- R167 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_LOW_BATTERY
- R168 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_BLACKLISTED_CALL_ID
- R169 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_USER_TERMINATED_BY_REMOTE
- R170 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_USER_REJECTED_SESSION_MODIFICATION
- R171 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_USER_CANCELLED_SESSION_MODIFICATION
- R172 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UT_NOT_SUPPORTED
- R173 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UT_SERVICE_UNAVAILABLE
- R174 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UT_OPERATION_NOT_ALLOWED
- R175 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UT_NETWORK_ERROR
- R176 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UT_CB_PASSWORD_MISMATCH
- R177 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UT_SS_MODIFIED_TO_DIAL
- R178 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UT_SS_MODIFIED_TO_USSD
- R179 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UT_SS_MODIFIED_TO_SS
- R180 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_UT_SS_MODIFIED_TO_DIAL_VIDEO
- R181 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_ECBM_NOT_SUPPORTED
- R182 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_MULTIENDPOINT_NOT_SUPPORTED
- R183 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REGISTRATION_ERROR
- R184 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_ANSWERED_ELSEWHERE
- R185 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_CALL_PULL_OUT_OF_SYNC
- R186 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_CALL_END_CAUSE_CALL_PULL
- R187 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECTED_ELSEWHERE
- R188 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_CALL_DROP_IWLAN_TO_LTE_UNAVAILABLE
- R189 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SUPP_SVC_FAILED
- R190 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SUPP_SVC_CANCELLED
- R191 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SUPP_SVC_REINVITE_COLLISION
- R192 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_IWLAN_DPD_FAILURE
- R193 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_EPDG_TUNNEL_ESTABLISH_FAILURE
- R194 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_EPDG_TUNNEL_REKEY_FAILURE
- R195 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_EPDG_TUNNEL_LOST_CONNECTION
- R196 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_MAXIMUM_NUMBER_OF_CALLS_REACHED
- R197 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REMOTE_CALL_DECLINE
- R198 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DATA_LIMIT_REACHED
- R199 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_DATA_DISABLED
- R200 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_WIFI_LOST
- R201 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_IKEV2_AUTH_FAILURE
- R202 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_RADIO_OFF
- R203 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_NO_VALID_SIM
- R204 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_RADIO_INTERNAL_ERROR
- R205 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_NETWORK_RESP_TIMEOUT
- R206 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_NETWORK_REJECT
- R207 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_RADIO_ACCESS_FAILURE
- R208 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_RADIO_LINK_FAILURE
- R209 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_RADIO_LINK_LOST
- R210 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_RADIO_UPLINK_FAILURE
- R211 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_RADIO_SETUP_FAILURE
- R212 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_RADIO_RELEASE_NORMAL
- R213 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_RADIO_RELEASE_ABNORMAL
- R214 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_ACCESS_CLASS_BLOCKED
- R215 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_NETWORK_DETACH
- R216 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SIP_ALTERNATE_EMERGENCY_CALL
- R217 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_NO_CSFB_IN_CS_ROAM
- R218 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_SESSION_MODIFICATION_FAILED
- R219 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_UNKNOWN
- R220 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_ONGOING_CALL_WAITING_DISABLED
- R221 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_CALL_ON_OTHER_SUB
- R222 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_1X_COLLISION
- R223 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_SERVICE_NOT_REGISTERED
- R224 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_CALL_TYPE_NOT_ALLOWED
- R225 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_ONGOING_E911_CALL
- R226 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_ONGOING_CALL_SETUP
- R227 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_MAX_CALL_LIMIT_REACHED
- R228 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_UNSUPPORTED_SIP_HEADERS
- R229 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_UNSUPPORTED_SDP_HEADERS
- R230 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_ONGOING_CALL_TRANSFER
- R231 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_INTERNAL_ERROR
- R232 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_QOS_FAILURE
- R233 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_ONGOING_HANDOVER
- R234 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_VT_TTY_NOT_ALLOWED
- R235 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_ONGOING_CALL_UPGRADE
- R236 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_CONFERENCE_TTY_NOT_ALLOWED
- R237 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_ONGOING_CONFERENCE_CALL
- R238 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_VT_AVPF_NOT_ALLOWED
- R239 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_ONGOING_ENCRYPTED_CALL
- R240 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_REJECT_ONGOING_CS_CALL
- R241 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_NETWORK_CONGESTION
- R242 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_1
- R243 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_2
- R244 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_3
- R245 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_4
- R246 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_5
- R247 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_6
- R248 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_7
- R249 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_8
- R250 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_9
- R251 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_10
- R252 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_11
- R253 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_12
- R254 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_13
- R255 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_14
- R256 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#CODE_OEM_CAUSE_15
- R257 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#any N not listed above
- R258 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#EXTRA_CODE_CALL_RETRY_NORMAL
- R259 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#EXTRA_CODE_CALL_RETRY_SILENT_REDIAL
- R260 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#EXTRA_CODE_CALL_RETRY_BY_SETTINGS
- R261 https://developer.android.com/reference/android/telephony/ims/ImsReasonInfo#EXTRA_CODE_CALL_RETRY_EMERGENCY## Classes Telecom already presents (inherited mapping, inferred from meaning overlap - unverified against a published Telecom table)

- Q.850 cause 17 (user busy) and telephony BUSY (4) surface naturally as Telecom BUSY (7); cause 18 (no user responding) / 19 (no answer) and telephony INCOMING_MISSED (1) as Telecom MISSED (5) / REMOTE (3); cause 34 / 42 / telephony CONGESTION (5) as network-congestion class ERROR/BUSY buckets; causes 1 / 28 as permanent-failure class. Marked guessed: Telecom does not publish this mapping in the developer reference; the app must still map codes itself and never rely on Telecom label/description being populated (control: ERROR arrived with empty label).

## Control evidence folded into rows (spot-check-only evidence, never the source of truth; 2026-12-21, s25-coord; DIDs masked, never full numbers)

- F1 busy (voip.ms DID ..1784, route sys:busy): SIP `486 Busy Here` + `Reason: Q.850;cause=17;text="User busy"` -> ImsReasonInfo 338 CODE_SIP_BUSY / TelephonyCause 4 / Telecom BUSY label "Line busy." tone 17. The app today shows nothing even though Telecom supplies that label: busy rows (SIP 486, SIP 600, Q.850 cause 17, ImsReasonInfo 338/CODE_LOCAL_CALL_BUSY, TelephonyCause BUSY 4, Telecom BUSY) cover the full chain; #833 covers every failure, not only unknown codes.
- F2 noservice (..4202 sys:noservice): 200 OK answered, then remote BYE ~8 s -> ImsReasonInfo 510 USER_TERMINATED_BY_REMOTE / TelephonyCause 2 NORMAL / Telecom REMOTE NORMAL. Intercept recording ("That number is no longer in service..."): NO error code reaches the phone. Honest limit: the app can only report call-ended-by-other-side-after-Ns class; rows 510 / TelephonyCause 2 / Telecom REMOTE NORMAL apply, and the answered-intercept edge note below applies. Do NOT invent detection.
- F3 disconnected (..9904 sys:disconnected): same class 510 / 2 REMOTE NORMAL intercept ("That number has been disconnected...").
- F4 human screen (..0085): 200 OK answered by a voip.ms "prove you're human" screen; caller hung up after ~25 s -> ImsReasonInfo 501 USER_TERMINATED / TelephonyCause 3 LOCAL / Telecom LOCAL. IVR intercept case; local-hangup rows apply to the hangup itself.
- ref dental control (masked ..3072): SIP `500 Service Unavailable` + `Reason: Q.850;cause=34;text="No Circuit Available"` -> ImsReasonInfo 351 CODE_SIP_SERVER_INTERNAL_ERROR extraCode 500 extraMessage "Service Unavailable" / TelephonyCause 36 ERROR_UNSPECIFIED / Telecom ERROR empty label, precise cause -1. SIM matrix identical across VoNR on/off and WFC variants; all toll-free controls connected on the same settings (cite: honest reporting must not blame the phone or the user network; the route to that destination was dead).
- SIP lab no-final (voip.ms trunk, caller ID ..5998): INVITE answered only `100 Trying` for 30 s, no 180/183, no final response; voip.ms CDR NO ANSWER. sip-class rows (only-100 timeout) apply; MUST NOT say "no answer" (no ringback/180 seen) and MUST NOT say user-busy.
- Lab PBX on-demand cases: 622=486 Busy, 623=603 Decline, 624=480 Unavailable, 621 rings forever (no-answer class), 628 far-end hangup after answer (normal end, not setup failure). lab rows cover them.
- NO-ANSWER case (480/408, cause 18/19) on a ring-never-answer target is blocked pending an es-pbx inbound target from the es-pbx owner (claude line pending). Row coverage for those codes stays as documented RFC/3GPP rows; lab verification pending-lab-PBX.

## Answered-intercept edge note (honest-reporting limit)

A short answered call (200 OK, then remote BYE after a few seconds) is indistinguishable, at the code level, from a live person answering and hanging up: no error code reaches the phone (F2/F3). The app can only report the call-ended-by-other-side-after-Ns class from the codes it has (510 / TelephonyCause 2 / Telecom REMOTE NORMAL). Do NOT invent detection; a short answered call under about 10 s is a hint, not proof, and must never be presented as a failure reason the network did not send.

## Known vs guessed

- known: official doc/RFC wording (developer.android.com reference pages, RFC 3261 sections, RFC 3326, RFC 3398 cause-name tables, IANA registries).
- guessed: retry/blame wording where the standard does not state user-facing advice; cross-family harmonization choices (busy class retry-later everywhere); lab operational mappings provided by the control runs; Q.850 cause names corroborated via RFC 3398 mapping tables where ITU-T Q.850 prose was not freely fetchable (marked per row in the seat research; the standards citations 3GPP TS 24.008 clause 10.5.4.11 / ITU-T Q.850 remain the authoritative source).
- API 34+ getters getTelephonyDisconnectCause()/getTelephonyPreciseDisconnectCause()/getImsReasonInfo() exist on android.telecom.DisconnectCause in AOSP but are @SystemApi/@hide ("only used internally by Telecom for providing extra debug information from Telephony"; AOSP telecomm/java/android/telecom/DisconnectCause.java); the public reference page does not list them and android.telecom.ImsReasonInfo 404s. The chain they expose is what the control dumpsys shows (TelephonyCause 36/-1, ImsReasonInfo {...}); the table maps those values regardless of getter plumbing.

## Journeys per Shri catalogue (standard-code grouping)

Area-1 outgoing call-failure journeys, each anchored to published standards; rows group by journey via source family + code class:
- busy journey: sip 486/600, ims 338/142, precise 17, telephony BUSY 4, telecom BUSY 7, reason-q850 cause 17 -> RFC 3261 §21.4.24/§21.6.1, RFC 3398 §7.2.4.1 (17 user busy <-> 486), Q.850 cause 17.
- no-answer / no-user-responding journey: sip-class 180-then-timeout, precise 18/19, ims 202, telephony INCOMING_MISSED, telecom MISSED/REMOTE -> RFC 3261 §21.1.2 alerting, RFC 3398 §7.2.4.1 (18/19), Q.850 causes 18/19.
- declined / rejected journey: sip 603/403, ims 361/332, precise 21, reason-q850 cause 21 -> RFC 3261 §21.6.2/§21.4.4, RFC 3398 §7.2.4.1 (21 call rejected), Q.850 cause 21.
- number-not-in-service / unassigned journey: sip 404/410/604, ims 333/341, precise 1/22/28, reason-q850 causes 1/22/28 -> RFC 3261 §21.4.5/§21.4.10/§21.6.3, RFC 3398 §7.2.4.1 (1 unallocated <-> 404), Q.850 causes 1/22/28.
- network-refused no-circuit journey (cause 34 class): sip 500/503, ims 351/352, precise 34/38/41/42/47, telecom ERROR, reason-q850 cause 34 -> RFC 3261 §21.5.1/§21.5.4, RFC 3398 §7.2.4.1 (34 no circuit <-> 503, 38/41/42/47 <-> 503), RFC 3326 §2 Q.850 cause inside Reason, Q.850 cause 34 = network had no route/circuit right now, NOT user's phone broken.
- no-final-response timeout journey: sip-class only-100 / none, ims 201, sip 408/504 class -> RFC 3261 §21.1.1 provisional non-final, §13.2.2 INVITE timeout treated 408, §8.1.3 unknown-by-class; honest message class "the other network didn't respond" (standards-grounded inference, not a live-call-only row).
- local / remote end journeys: telecom LOCAL/REMOTE, telephony LOCAL/NORMAL, ims 501/510 rows -> Android DisconnectCause constants (published reference), RFC 3261 §15 BYE normal end.
- intercept spot-check journey (answered-then-remote-BYE): codes standard (510/2/REMOTE NORMAL) anchored to Android constants; the intercept recordings themselves are spot-check-only evidence, never the source; no row derived from them.

## Spot-check-only evidence rows (flagged per Steve direction)

Rows whose operational mapping came from live calls are spot-check-only evidence, never the source of truth: the lab PBX cases (622=486, 623=603, 624=480, 621 rings-forever no-answer class, 628 far-end hangup normal end), control F1-F4, ref dental, SIP lab no-final 30 s CDR NO ANSWER. Carrier-rewrite spot-check n=2 identical (s25-coord #833 comments 7937325802 correction 7937543925 final 7937705410; two calls both ~80 s end IMS 332 CODE_SIP_FORBIDDEN / 403 Forbidden, TelephonyCause 12, tone 27, Telecom ERROR label "Call ended.", reason (403, SERVER_ERROR)): PBX 480 CONFIRMED sent (call 2 PBX record: ringing 04:47:48, SIP 480 Q.850 cause 19 sent 04:48:48 after exactly 60 s; same second voip.ms sent CANCEL answered 481 - voip.ms 60 s CANCEL timeout observed; call 1 same CANCEL/481 pattern inferred); rewrite-to-403 actor UNKNOWN (voip.ms vs carrier; the ~19 s between PBX final 480 at 60 s and S25 403 at ~80 s unaccounted); provenance stays rewrite-actor unknown voip.ms-60s-CANCEL observed; no-answer origin now evidenced (PBX 480 / Q.850 cause 19 -> IMS 403 carrier rewrite) but wording stays verbatim-first never blocked-class pending Shri catalogue class ruling (lane flag #833 comment 7937344224). Their standard-defined codes are covered by the standard rows (sip/precise/reason-q850/ims/telecom/telephony/sip-class anchored to RFC 3261 §21.x / RFC 3398 §7.2.4.1 / RFC 3326 §2 / Android constants); the former lab source rows are removed from call_fail_codes.json and live only as flagged spot-check evidence here. No row in call_fail_codes.json is derived from live calls alone; do not derive new rows from live calls.

## Cross-family harmonization notes

- ims rows that mirror a SIP status code (CODE_SIP_*) follow the sip-family retryAdvice/blame for the same status code (harmonized; 16 pairs aligned in review pass 2). Where an IMS code has IMS-specific context the row keeps it and the doc notes it.
- ims CODE_TIMEOUT_NO_ANSWER blames none (user inaction, MT-side perspective per its doc wording) while outgoing no-answer rows (precise 18/19, sip-class 180-then-timeout) blame far-end; the difference is intentional perspective (incoming alerting vs outgoing setup), documented here to avoid apparent contradiction.
- Remote-ended class (telecom REMOTE, telephony NORMAL, ims CODE_USER_TERMINATED_BY_REMOTE) harmonized retry-later / far-end.
- Local user-initiated hangup rows (telecom LOCAL, telephony LOCAL, ims CODE_USER_TERMINATED) stay do-not-retry / blame none: a user-initiated end is not a fault of phone, app, network or far end; check input without the data files expected phone there, the file-backed review pass 2 confirms none.
- Harmonized per review pass 7 medium items: call-barred class retry-later / network across telephony CALL_BARRED and ims CODE_CALL_BARRED; Wi-Fi-lost class retry-later / network across telephony WIFI_LOST and ims CODE_WIFI_LOST; max-calls class do-not-retry / none across telephony MAXIMUM_NUMBER_OF_CALLS_REACHED and ims CODE_LOCAL_CALL_EXCEEDED / CODE_MAXIMUM_NUMBER_OF_CALLS_REACHED. Mild judgment items (not-in-service blame none vs far-end, SIP-redirect blame, ANSWERED_ELSEWHERE far-end) stay per row with standards silent on advice.

## Never-empty and blame rules (summary)

See Rules above; unknown code N -> `Call failed (code N)` plus raw data, never nothing; blame exactly network/far-end/phone/app/none per cause; never blame user's phone or user network when the cause says otherwise.
