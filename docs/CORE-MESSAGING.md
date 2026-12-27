# :core-messaging — dependency direction

SIP conversation policy for VoIP text messages lives in the pure-JVM
`:core-messaging` module (issue #18). It is a plain `java-library` whose
only dependency is `:core-model`: no Android, AndroidX, Compose, app `R`,
or SIP-engine types, and no transport dispatch of its own.

Direction (consumers → `:core-messaging`):

- `:app` → `:core-messaging`

Nothing in `:core-messaging` depends back on `:app` or on any engine
module. The module holds the transport-free persistence contract and the
conversation/delivery policy:

- `VoipMessageStore` — transport-free contract (`recordIncoming` /
  `recordOutgoing` / `updateStatus` / `markThreadRead` /
  `getMessagesForThread` / delete / `migrateThreadsForAccountDomain` /
  `conversationList` / `unreadTotal`), plus the pure `VoipMessageFactory`
  constructors.
- `VoipMessageThreading` — account-scoped thread keys
  (`"${accountId}|…"`), unread counting and conversation ordering.
- `VoipMessageGateway` — the transport adapter interface the app binds to
  a concrete SIP engine.
- `VoipMessageRecordMapper` — pure row/record mapping.

The boundary is enforced by `scripts/check_core_messaging.py` (with
mutation-tested cases in `scripts/test_check_core_messaging.py`): source
purity (forbidden Android/engine/app imports), build shape, module
wiring, anti-resurrection of moved types in `:app`, and the storage
contract pins below. Module unit tests (`:core-messaging:test`) run in
CI.

What intentionally stays in `:app`: the storage adapter.
`VoipMessageRepository` (app) implements `VoipMessageStore`, stores rows
and publishes conversation snapshots, and is backed by the encrypted
Room/SQLCipher store in `:eventlog` (`VoipMessagesDatabase` /
`VoipMessageDao` / `VoipMessagesKeyManager`, #851 Store B) after a
one-time import of the legacy plaintext database. Conversation policy
(thread keys, record construction, row mapping) stays transport-free in
`:core-messaging`; the adapter keeps the status-honesty rules and the
quarantine behaviour (key loss sets the database aside, never silently
resets it). Whether the SQLite/Room storage implementation itself must
additionally move out of `:app` is recorded on issue #18; this page
describes the split as built.

Instrumented coverage of the store (populated-database reopen, legacy
import survival) lives in
`app/src/androidTest/java/org/evensteven/phone/messaging/VoipMessageEncryptedStoreInstrumentedTest.kt`
(reopen regression first added by #493).

## Prerequisite PRs (all merged)

| PR | Title | Merged |
| --- | --- | --- |
| #226 | refactor(messaging): pure VoipMessageRecordMapper for row mapping (#18 slice) | 2026-12-17 |
| #330 | refactor(messaging): #18 slice create :core-messaging with gateway, mapper, threading policy | 2026-12-18 |
| #412 | test(messaging): #18 direct VoipMessageThreading tests in :core-messaging | 2026-12-18 |
| #493 | test(voip): reopen populated message DB regression (#18) | 2026-12-19 |
| #614 | refactor(messaging): #18 storage contract in :core-messaging, SQLite adapter in :app | 2026-12-19 |
| #641 | fix(scripts): #18 harden core-messaging checker pins against comment evasion | 2026-12-19 |
