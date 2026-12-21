# voip.ms attachment delivery tests

Last tested 2026-12-20. Results older than 90 days are shown as "not recently tested".
Carrier named generically: a Canadian mobile carrier. Provider message ids are marked
`provider_message_id` and may stay; they are what voip.ms support needs.

Every row comes from a recorded test cell. Tiers: works (arrived every send), unreliable
(delivered some sends), fails (0 delivered, at least 5 sends, at least 2 days apart).
Below the fails threshold a 0-delivery row is inconclusive and warns nothing.

## Audio

| Attachment | Tier | Result | Provider statuses seen | Tested |
|---|---|---|---|---|
| MP3 40 KB | unreliable | delivered 3 of 6 times in our tests | could-not-download-media (`provider_message_id` 11195370), undelivered (`provider_message_id` 11195456) | 2026-12-20 |
| MP3 81 KB stereo | inconclusive (single send, below threshold) | 0 of 1 arrived | destination-rejected-message-size-invalid (`provider_message_id` 11195531) | 2026-12-20 |
| WAV | works | arrived | none recorded | 2026-12-20 |
| 3GP audio | works | arrived | none recorded | 2026-12-20 |

amr / m4a / ogg are covered by the same intermittent audio warning; they have no own rows.
Pictures and video rows are pending batch logs; no rows are invented here.
