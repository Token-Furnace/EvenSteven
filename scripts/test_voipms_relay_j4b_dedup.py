"""J4b dedup / persist-before-ack / honest-status tests for tools/voipms-mms-relay/relay.py.

Cases map to the 2026-12-21 BOSS research recommendations and Steve's
clarification (VOIPMS-SMS-RESEARCH-BOSS-20261221.md):

  1. persist before ack (message.received) + repeat acks after commit
  2. Steve case 2: same inbound id, new received_at, also after restart
  3. Steve case 3: same text, different ids -> two messages
  4. Steve case 4: same id on a different DID/line -> not a duplicate
  5. Steve case 1: outgoing body byte-identical (no appended marker)
  6. lost ACK: redelivery after commit dedups
  7. duplicate receipts idempotent
  8. stale receipt after delivered does not regress
  9. disabled recipient must not stay silently "accepted" forever
     (RED BY DESIGN on origin/main: see test_disabled_recipient_*)
 10. empty-media MMS never claims delivered without a handset receipt
 11. token removal: old token gets an explicit 401, never silent 200
 12. bounded reconcile: list retries and poll gating are bounded

RED BY DESIGN (expected to fail on origin/main, do not @Ignore):
  - test_disabled_recipient_undelivered_does_not_stay_accepted_forever
  - test_finalized_event_is_acknowledged_after_persist_and_idempotent
    (relay on main handles only message.received; the finalized
    payload shape used here mirrors the recorded received envelope
    and must be confirmed against a real voip.ms finalized sample
    before implementing — see FINDINGS.md.)
"""
import contextlib, hashlib, importlib.util, io, json, tempfile, threading, unittest, urllib.error, urllib.request
from pathlib import Path

PATH = Path(__file__).resolve().parent.parent / "tools/voipms-mms-relay/relay.py"
spec = importlib.util.spec_from_file_location("voipms_relay_j4b", PATH)
relay = importlib.util.module_from_spec(spec)
spec.loader.exec_module(relay)

DID, OTHER, PEER = "2265550100", "2265550101", "2265550199"
NOW = relay.utc("2026-12-19 08:00:00")


def row(pid, kind, text="", media=(), status=None, date="2026-12-19 07:42:22"):
    links = list(media) + [""] * (3 - len(media))
    return {"id": pid, "date": date, "type": kind, "did": DID, "contact": PEER, "message": text,
            "carrier_status": status or ("received" if kind == "1" else "Message sent"),
            "col_media1": links[0], "col_media2": links[1], "col_media3": links[2], "media": list(media)}


class Provider:
    def __init__(self):
        self.rows, self.sent, self.answer = [], [], {"status": "success", "mms": 900}

    def __call__(self, method, **kw):
        if method in ("getMMS", "getSMS"):
            rows = [r for r in self.rows if r["did"] == kw["did"]]
            return {"status": "success", "sms": rows} if rows else {"status": "no_sms"}
        self.sent.append(kw)
        if isinstance(self.answer, Exception):
            raise self.answer
        return self.answer


def alert(pid, kind="MMS", text="", media=(), to=DID, at="2026-12-19T07:42:24.000000+00:00"):
    return json.dumps({"data": {"id": pid, "event_type": "message.received", "record_type": "event", "payload": {
        "id": pid, "record_type": "message", "from": {"phone_number": PEER}, "to": [{"phone_number": to, "status": "webhook_delivered"}],
        "text": text, "received_at": at, "type": kind, "media": [{"url": u} for u in media]}}}).encode()


def finalized(pid, to_status="delivered", text="", at="2026-12-19T07:43:00.000000+00:00"):
    """Spec-shaped stand-in for a message.finalized webhook (RED test).

    Mirrors the recorded message.received envelope on main; the exact
    field voip.ms uses for the final per-recipient status in a real
    finalized payload is NOT known from main code and must be
    confirmed from a recorded sample before implementing.
    """
    return json.dumps({"data": {"id": pid, "event_type": "message.finalized", "record_type": "event", "payload": {
        "id": pid, "record_type": "message", "from": {"phone_number": DID}, "to": [{"phone_number": PEER, "status": to_status}],
        "text": text, "received_at": at, "type": "MMS", "media": []}}}).encode()


class RelayJ4bTest(unittest.TestCase):
    def setUp(self):
        self.provider, self.now = Provider(), NOW
        self.relay = relay.Relay(":memory:", self.provider, media=lambda url: b"bytes of " + url.encode(), clock=lambda: self.now)

    def fetch(self, after="", did=DID):
        self.now += relay.POLL_SECONDS + 1
        return self.relay.messages(did, after)

    def send(self, ref="ref-00000001", text="x" * 300, media=(), to=PEER):
        return self.relay.send(DID, ref, to, text, list(media))

    # ---- Steve case 2: same id, rewritten received_at, one message ----
    def test_same_id_new_received_at_is_one_message(self):
        self.assertTrue(self.relay.alert(DID, alert(12, text="hello", at="2026-12-19T07:42:24.000000+00:00")))
        self.assertTrue(self.relay.alert(DID, alert(12, text="hello", at="2026-12-19T07:59:59.000000+00:00")))
        messages = self.fetch()["messages"]
        self.assertEqual([m["id"] for m in messages], ["12"])
        self.assertEqual(messages[0]["time"], relay.utc("2026-12-19 07:42:24"))
        self.assertEqual(self.relay.db.execute(
            "SELECT COUNT(*) FROM events WHERE kind='in'").fetchone()[0], 1)

    def test_same_id_replay_after_restart_is_still_one_message(self):
        with tempfile.TemporaryDirectory() as folder:
            db = folder + "/relay.db"
            first = relay.Relay(db, self.provider, media=lambda url: b"x", clock=lambda: self.now)
            self.assertTrue(first.alert(DID, alert(12, text="hello")))
            first.inbox.close()
            first.db.close()

            second = relay.Relay(db, self.provider, media=lambda url: b"x", clock=lambda: self.now)
            self.assertTrue(second.alert(DID, alert(12, text="hello", at="2026-12-19T09:00:00.000000+00:00")))
            second.api = None
            self.assertEqual([m["id"] for m in second.messages(DID, "")["messages"]], ["12"])
            second.inbox.close()
            second.db.close()

    # ---- Steve case 3: same text, different ids -> two messages ----
    def test_same_text_different_ids_are_two_messages(self):
        self.assertTrue(self.relay.alert(DID, alert(12, text="identical")))
        self.assertTrue(self.relay.alert(DID, alert(13, text="identical")))
        self.assertEqual([m["id"] for m in self.fetch()["messages"]], ["12", "13"])

    def test_same_text_different_ids_via_poll_are_two_messages(self):
        self.provider.rows = [row("12", "1", "identical"), row("13", "1", "identical")]
        self.assertEqual([m["id"] for m in self.fetch()["messages"]], ["12", "13"])

    # ---- Steve case 4: same id, different DID/line -> not a duplicate ----
    def test_same_id_on_another_did_is_not_a_duplicate(self):
        self.assertTrue(self.relay.alert(DID, alert(12, text="for one line")))
        self.assertTrue(self.relay.alert(OTHER, alert(12, text="for one line", to=OTHER)))
        self.assertEqual([m["id"] for m in self.fetch(did=DID)["messages"]], ["12"])
        self.assertEqual([m["id"] for m in self.fetch(did=OTHER)["messages"]], ["12"])

    # ---- Steve case 1: outgoing body byte-identical ----
    def test_outgoing_body_reaches_provider_byte_identical(self):
        authored = ' hi "there" \\ \nemoji \U0001F600 zwsp\u200b end '
        self.assertEqual(self.send(text=authored)[1], {"status": "accepted"})
        self.assertEqual(self.provider.sent[0]["message"], authored)
        self.assertEqual(self.provider.sent[0]["dst"], PEER)
        stored = self.relay.db.execute("SELECT text FROM outbox WHERE ref='ref-00000001'").fetchone()[0]
        self.assertEqual(stored, authored)
        self.assertNotIn("ref-00000001", stored)

    # ---- Lost ACK: redelivery after durable commit dedups ----
    def test_redelivery_after_commit_dedups_single_message(self):
        body = alert(12, text="hello")
        self.assertTrue(self.relay.alert(DID, body))   # ack lost on the wire after this
        self.assertTrue(self.relay.alert(DID, body))   # provider redelivers
        self.assertEqual([m["id"] for m in self.fetch()["messages"]], ["12"])

    # ---- Duplicate receipts idempotent; stale after delivered ----
    def test_duplicate_receipts_emit_one_transition(self):
        self.assertEqual(self.send()[1], {"status": "accepted"})
        self.provider.rows = [row("900", "0", "x" * 300, status="Message delivered to handset.")]
        seen = self.fetch()
        self.assertEqual(seen["statuses"], [{"ref": "ref-00000001", "status": "accepted"},
                                            {"ref": "ref-00000001", "status": "delivered"}])
        for _ in range(3):
            self.assertEqual(self.fetch(seen["cursor"])["statuses"], [])
            seen = self.fetch(seen["cursor"])
        self.assertEqual(self.send()[1], {"status": "delivered"})
        self.assertEqual(len(self.provider.sent), 1)

    def test_stale_receipt_after_delivered_does_not_regress(self):
        self.assertEqual(self.send()[1], {"status": "accepted"})
        self.provider.rows = [row("900", "0", "x" * 300, status="Message delivered to handset.")]
        seen = self.fetch()
        self.assertEqual(self.send()[1], {"status": "delivered"})

        # An out-of-order older row (what voip.ms shows first) arrives late.
        self.provider.rows = [row("900", "0", "x" * 300, status="undelivered")]
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [])
        self.assertEqual(self.send()[1], {"status": "delivered"})
        self.assertEqual(len(self.provider.sent), 1)

    # ---- Empty-media MMS: never a delivered claim without handset receipt ----
    def test_empty_media_mms_stays_accepted_never_delivered(self):
        text = "x" * 300   # long text, no media: the empty-media MMS route
        self.assertEqual(self.send(text=text)[1], {"status": "accepted"})
        for carrier_status in ("undelivered", "Message sent"):
            self.provider.rows = [row("900", "0", text, status=carrier_status)]
            seen = self.fetch()
            self.assertNotIn("delivered", [s["status"] for s in seen["statuses"]])
            self.assertEqual(self.send(text=text)[1], {"status": "accepted"})
        self.assertEqual(relay.carrier_state({"carrier_status": "undelivered"}), "accepted")
        self.assertEqual(relay.carrier_state({"carrier_status": "Message sent"}), "accepted")

    # ---- Persist-before-ack over HTTP: store failure is not acked ----
    def test_http_hook_acks_only_after_durable_store(self):
        server = relay.Server(("127.0.0.1", 0), relay.handler(self.relay, [{"did": DID}]))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        secret = self.relay.hook_secret(DID)

        def post(body):
            request = urllib.request.Request(
                f"http://127.0.0.1:{server.server_port}/hook/{secret}", data=body, method="POST")
            try:
                with urllib.request.urlopen(request, timeout=5) as answer:
                    return answer.status, answer.read()
            except urllib.error.HTTPError as error:
                return error.code, error.read()

        original = self.relay.incoming

        def broken(*args):
            raise ValueError("store down")
        self.relay.incoming = broken
        self.assertEqual(post(alert(12, text="hello"))[0], 400)
        self.assertEqual(self.relay.db.execute("SELECT COUNT(*) FROM incoming").fetchone()[0], 0)

        self.relay.incoming = original
        self.assertEqual(post(alert(12, text="hello")), (200, b"ok"))
        self.assertEqual(post(alert(12, text="hello")), (200, b"ok"))   # redelivery: still one row
        self.assertEqual(self.relay.db.execute("SELECT COUNT(*) FROM incoming").fetchone()[0], 1)
        self.assertEqual([m["id"] for m in self.fetch()["messages"]], ["12"])

    # ---- Token removal: explicit 401 for the removed token ----
    def test_removed_token_is_refused_explicitly(self):
        server = relay.Server(("127.0.0.1", 0), relay.handler(self.relay, [{"did": DID}]))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        paired = self.relay.pair(self.relay.pairing_code(DID))
        token = paired["token"]

        def ask(method, path, body=None):
            request = urllib.request.Request(
                f"http://127.0.0.1:{server.server_port}{path}", data=body, method=method,
                headers={"Authorization": "Bearer " + token})
            try:
                with urllib.request.urlopen(request, timeout=5) as answer:
                    return answer.status
            except urllib.error.HTTPError as error:
                return error.code

        self.assertEqual(ask("GET", "/v1/messages"), 200)
        self.relay.unpair(DID)
        self.assertEqual(ask("GET", "/v1/messages"), 401)
        self.assertEqual(ask("POST", "/v1/messages", b'{"ref": "ref-00000001", "to": "2265550199", "text": "x", "media": []}'), 401)

    # ---- Bounded reconcile ----
    def test_listed_retries_are_bounded(self):
        calls = []

        def down(method, **kw):
            calls.append(method)
            raise relay.ProviderDown("timeout")
        self.relay.api = down
        self.relay.pause = lambda seconds: None
        with self.assertRaises(relay.ProviderDown):
            self.relay.listed("getMMS", DID, self.now)
        self.assertEqual(calls, ["getMMS", "getMMS", "getMMS"])

    def test_poll_is_gated_within_its_window(self):
        asked = []
        self.relay.api = lambda method, **kw: asked.append(method) or {"status": "no_sms"}
        for _ in range(10):
            self.relay.poll(DID)
        self.assertEqual(asked, ["getMMS"])

    # ---- RED BY DESIGN: disabled recipient honesty ----
    def test_disabled_recipient_undelivered_does_not_stay_accepted_forever(self):
        """RED on origin/main (relay.py carrier_state:103-106 + poll:341-363).

        A row whose carrier_status stays "undelivered" (the disabled-
        number evidence) is reported "accepted" (app: SENT) forever:
        poll only expires *pending* to unknown, never *accepted*.
        The honest terminal states the app can show are unknown
        (uncertain) or refused (explicit failure) — either is
        acceptable here; "accepted" after days is a silent success.
        """
        self.assertEqual(self.send()[1], {"status": "accepted"})
        self.provider.rows = [row("900", "0", "x" * 300, status="undelivered")]
        self.fetch()
        self.now += 2 * 86400
        self.fetch()
        self.now += 2 * 86400
        self.fetch()
        status = self.send()[1]
        self.assertIn(status["status"], ("unknown", "refused"))

    # ---- RED BY DESIGN: finalized event type ----
    def test_finalized_event_is_acknowledged_after_persist_and_idempotent(self):
        """RED on origin/main (relay.py alert:211 accepts only
        message.received; any other event_type returns False, the hook
        answers 400 and the provider retries).

        Expected: a finalized event for an outgoing message is
        persisted, acked, applied once, and repeats ack without a
        second status event. Payload shape: see FINDINGS.md NEED.
        """
        self.assertEqual(self.send()[1], {"status": "accepted"})
        self.assertTrue(self.relay.alert(DID, finalized(900, to_status="delivered")))
        seen = self.fetch()
        self.assertIn({"ref": "ref-00000001", "status": "delivered"}, seen["statuses"])
        self.assertTrue(self.relay.alert(DID, finalized(900, to_status="delivered")))
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [])


if __name__ == "__main__":
    unittest.main()
