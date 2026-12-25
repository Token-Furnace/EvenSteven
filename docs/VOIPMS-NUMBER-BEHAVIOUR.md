# voip.ms behaviour per lab number

Measured behaviour differs per number; this table records what was
actually measured, per lab number (role labels only — never full
numbers). Tracking issue: #1146. Owner hypothesis to test: the US
lab number is the most robust.

## Rules for every measurement

- Lab numbers only. No phone SIM texts to the US number yet — US
  legs run emulator/SIP ↔ voip.ms only until the owner lifts this.
- voip.ms API cap 100 messages/day: count API calls per run here,
  prefer SIP legs where the case allows, stop at the cap.
- One message per case; SIM legs (non-US) through the lab text
  guard; build named per leg (`es-ship fresh` BUILD line).
- A cell is only filled when measured; otherwise "unmeasured".

## Known so far

| Case | US lab | CA lab | Other lab numbers |
|---|---|---|---|
| 57 chars, plain, SIM → voip.ms line | over SIP, complete (#1125) | unmeasured | unmeasured |
| 398 chars, plain, SIM → voip.ms line | held complete as MMS; **not** over SIP; mailbox complete (#1125) | unmeasured | unmeasured |
| 998 chars, plain, SIM → voip.ms line | held complete as MMS; **not** over SIP; mailbox complete, shown in thread (#1125) | unmeasured | unmeasured |
| Long incoming text, SIP line without relay | cut at ~640 chars in pieces (TEXTING-MATRIX row 6, R3, 2026-12-20) | unmeasured | unmeasured |
| 160 / 161 / 306 / 307 chars | arrival complete at 161/307 as MMS (TEXTING-MATRIX R7/R8); SIP-only delivery unmeasured per length | unmeasured | unmeasured |

## To measure (per number, US first)

Lengths 57/160/161/398/998/2048 (plain and accents/emoji); piece
sizes and the exact 640-cut behaviour including empty pieces; one
picture with text; several pictures (≤3); picture over the size
limit; token route on/off; mailbox on/off; non-Latin-1 fidelity
through the voip.ms list vs mailbox (TEXTING-MATRIX L3).

Record per run: date, build, leg, API calls spent, result per case.
Update TEXTING-MATRIX rows 3–6 and 9 from the results.
