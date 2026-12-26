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
 10. empty-media MMS never claims delivered without a handset receipt
 11. token removal: old token gets an explicit 401, never silent 200
 12. bounded reconcile: list retries and poll gating are bounded

The shape of message.finalized used here mirrors the recorded message.received
envelope; no real finalized alert has been recorded yet.
"""
import contextlib, hashlib, importlib.util, io, json, sqlite3, tempfile, threading, time, unittest, unittest.mock, urllib.error, urllib.request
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


def finalized(pid, to_status="delivered", text="", at="2026-12-19T07:43:00.000000+00:00", errors=(), sender=DID):
    """Stand-in for a message.finalized alert, not a recorded one."""
    return json.dumps({"data": {"id": pid, "event_type": "message.finalized", "record_type": "event", "payload": {
        "id": pid, "record_type": "message", "from": {"phone_number": sender}, "to": [{"phone_number": PEER, "status": to_status}],
        "text": text, "received_at": at, "type": "MMS", "media": [], "errors": list(errors)}}}).encode()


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
        for carrier_status, told in (("undelivered", {"status": "unknown", "reason": "undelivered"}), ("Message sent", {"status": "accepted"})):
            self.provider.rows = [row("900", "0", text, status=carrier_status)]
            seen = self.fetch()
            self.assertNotIn("delivered", [s["status"] for s in seen["statuses"]])
            self.assertEqual(self.send(text=text)[1], told)
        self.assertEqual(relay.carrier_state({"carrier_status": "undelivered"}), "unknown")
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

    # ---- Disabled recipient honesty ----
    def test_disabled_recipient_undelivered_does_not_stay_accepted_forever(self):
        """A number that takes no texts stays "undelivered" in voip.ms' list; "accepted" after days is a silent failure."""
        self.assertEqual(self.send()[1], {"status": "accepted"})
        self.provider.rows = [row("900", "0", "x" * 300, status="undelivered")]
        self.fetch()
        self.now += 2 * 86400
        self.fetch()
        self.now += 2 * 86400
        self.fetch()
        status = self.send()[1]
        self.assertIn(status["status"], ("unknown", "refused"))

    # ---- Finalized event type ----
    def test_finalized_event_is_acknowledged_after_persist_and_idempotent(self):
        self.assertEqual(self.send()[1], {"status": "accepted"})
        self.assertTrue(self.relay.alert(DID, finalized(900, to_status="delivered")))
        seen = self.fetch()
        self.assertIn({"ref": "ref-00000001", "status": "delivered"}, seen["statuses"])
        self.assertTrue(self.relay.alert(DID, finalized(900, to_status="delivered")))
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [])

    REF = "ref-00000001"

    def undelivered(self):
        """Sent, listed as undelivered, and past the time in which receipts are asked for."""
        self.send()
        self.provider.rows = [row("900", "0", "x" * 300, status="undelivered")]
        self.fetch()
        self.now += relay.RECEIPT_SECONDS

    def test_undelivered_is_unknown_with_the_reason_first_and_a_failure_when_the_receipt_window_ends(self):
        self.send()
        self.provider.rows = [row("900", "0", "x" * 300, status="undelivered")]
        seen = self.fetch()
        self.assertEqual(seen["statuses"], [{"ref": self.REF, "status": "accepted"},
                                            {"ref": self.REF, "status": "unknown", "reason": "undelivered"}])
        self.now = NOW + relay.RECEIPT_SECONDS - relay.POLL_SECONDS - 1
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [])
        seen = self.fetch(seen["cursor"])
        self.assertEqual(seen["statuses"], [{"ref": self.REF, "status": "refused", "reason": "undelivered"}])
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [])
        self.assertEqual(self.send()[1], {"status": "refused", "reason": "undelivered"})
        self.assertEqual(len(self.provider.sent), 1)   # asking again is not sending again

    def test_accepted_without_a_failure_report_stays_accepted(self):
        self.send()
        self.provider.rows = [row("900", "0", "x" * 300)]
        self.fetch()
        self.now += 2 * 86400
        self.fetch()
        self.assertEqual(self.send()[1], {"status": "accepted"})

    def test_receipt_that_corrects_undelivered_is_seen_after_an_outage(self):
        """The correction is asked for back to the day of the message, however long the relay was off."""
        self.send()
        self.provider.rows = [row("900", "0", "x" * 300, status="undelivered")]
        seen = self.fetch()
        self.now += 5 * 86400
        self.relay.db.execute("UPDATE meta SET v=? WHERE k=?", (str(self.now - 60), "polled" + DID))
        self.provider.rows[0]["carrier_status"] = "Message delivered to handset."
        asked, answer = [], self.relay.api
        self.relay.api = lambda method, **kw: asked.append(kw["from"]) or answer(method, **kw)
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [{"ref": self.REF, "status": "delivered"}])
        self.assertLessEqual(asked[0], "2026-12-19")

    def test_late_receipt_corrects_a_reported_failure(self):
        self.undelivered()
        seen = self.fetch()
        self.provider.rows[0]["carrier_status"] = "Message delivered to handset."
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [{"ref": self.REF, "status": "delivered"}])

    def test_only_an_explicit_retry_sends_an_undelivered_message_again(self):
        self.undelivered()
        self.fetch()
        self.provider.answer = {"status": "success", "mms": 950}
        self.assertEqual(self.send()[1]["status"], "refused")
        self.assertEqual(len(self.provider.sent), 1)
        self.assertEqual(self.relay.send(DID, self.REF, PEER, "x" * 300, [], retry=True)[1], {"status": "accepted"})
        self.assertEqual(len(self.provider.sent), 2)
        # The old failure, never read by the phone, is not the outcome of the new try.
        self.assertEqual(self.fetch()["statuses"], [{"ref": self.REF, "status": "accepted"}])
        self.relay.send(DID, self.REF, PEER, "x" * 300, [], retry=True)
        self.assertEqual(len(self.provider.sent), 2)

    def retry(self):
        return self.relay.send(DID, self.REF, PEER, "x" * 300, [], retry=True)[1]

    def test_finalized_failure_is_not_confirmed_first_and_a_failure_when_the_receipt_window_ends(self):
        self.send()
        self.provider.rows = [row("900", "0", "x" * 300, status="Message sent")]   # the list is behind the alert
        failed = finalized(900, "delivery_failed", errors=[{"code": "40008", "title": "Undeliverable", "detail": "Number\ncannot receive texts"}])
        self.assertTrue(self.relay.alert(DID, failed))
        self.assertTrue(self.relay.alert(DID, failed))
        why = {"reason": "Number\ncannot receive texts"}
        seen = self.fetch()
        self.assertEqual(seen["statuses"], [{"ref": self.REF, "status": "accepted"}, {"ref": self.REF, "status": "unknown", **why}])
        self.assertEqual(self.retry(), {"status": "unknown", **why})
        self.assertEqual(len(self.provider.sent), 1)
        self.now = NOW + relay.RECEIPT_SECONDS - relay.POLL_SECONDS - 1
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [])
        seen = self.fetch(seen["cursor"])
        self.assertEqual(seen["statuses"], [{"ref": self.REF, "status": "refused", **why}])
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [])

    def test_receipt_in_the_list_corrects_a_finalized_failure(self):
        self.send()
        self.relay.alert(DID, finalized(900, "undelivered"))
        self.provider.rows = [row("900", "0", "x" * 300, status="Message delivered to handset.")]
        self.assertEqual(self.fetch()["statuses"][-1], {"ref": self.REF, "status": "delivered"})
        self.now += relay.RECEIPT_SECONDS
        self.assertEqual(self.retry(), {"status": "delivered"})
        self.assertEqual(len(self.provider.sent), 1)

    def when(self, at):
        return time.strftime("%Y-%m-%d %H:%M:%S", time.gmtime(at))

    def unanswered(self, method, **kw):
        if method == "sendMMS":
            self.provider(method, **kw)
            raise relay.ProviderDown("timeout")
        return self.provider(method, **kw)

    def test_report_about_the_first_try_never_marks_the_retry_failed(self):
        """Try 1 fails, the answer to the retry is lost, and the retry arrives: a third copy must not be possible."""
        self.send()
        self.now += 10
        self.relay.alert(DID, finalized(900, "delivery_failed"))
        self.now += 20
        self.relay.api = self.unanswered
        self.retry()
        if len(self.provider.sent) == 1:   # no retry is possible before the receipt window ends
            self.now = NOW + relay.RECEIPT_SECONDS + 1
            self.fetch()
            self.assertEqual(self.retry(), {"status": "pending"})
        self.relay.alert(DID, finalized(900, "delivery_failed"))   # late, and about try 1
        self.provider.rows = [row("900", "0", "x" * 300, status="undelivered", date=self.when(NOW)),
                              row("901", "0", "x" * 300, status="Message delivered to handset.", date=self.when(self.now))]
        self.assertEqual(self.fetch()["statuses"], [{"ref": self.REF, "status": "delivered"}])
        self.assertEqual(self.retry(), {"status": "delivered"})
        self.assertEqual(len(self.provider.sent), 2)

    def test_a_retry_is_never_matched_to_the_id_of_an_earlier_try(self):
        """Also when voip.ms' clock puts both tries within the tolerance, and before the retry itself is listed."""
        self.undelivered()
        self.fetch()
        self.provider.rows[0]["date"] = self.when(self.now)
        self.relay.api = self.unanswered
        self.assertEqual(self.retry(), {"status": "pending"})
        self.assertEqual(self.fetch()["statuses"], [])
        self.assertEqual(self.send()[1], {"status": "pending"})
        self.now += relay.UNKNOWN_AFTER
        self.assertEqual(self.fetch()["statuses"], [{"ref": self.REF, "status": "unknown"}])
        self.now += relay.RECEIPT_SECONDS
        self.fetch()
        self.retry()
        self.assertEqual(len(self.provider.sent), 2)

    def test_other_failure_words_in_the_list_are_not_shown_as_sent(self):
        for words in ("Delivery failed", "Rejected", "Message expired"):
            self.assertEqual(relay.carrier_state({"carrier_status": words}), "unknown", words)
        self.assertEqual(relay.carrier_state({"carrier_status": "Message sent"}), "accepted")

    def test_the_previous_relay_can_still_send_on_this_database(self):
        """Its statement for a new message, which names no columns."""
        self.undelivered()
        self.fetch()
        self.relay.db.execute("INSERT OR REPLACE INTO outbox VALUES(?,?,?,?,?,?,?,'unknown','')", (DID, self.REF, "", PEER, "hi", 0, self.now))
        self.assertEqual(self.relay.db.execute("SELECT state, reason FROM sent WHERE ref=?", (self.REF,)).fetchone(), ("unknown", ""))

    def test_finalized_before_the_send_is_answered_is_applied_then(self):
        def api(method, **kw):
            if method == "sendMMS":
                self.assertTrue(self.relay.alert(DID, finalized(900, "undelivered")))
            return self.provider(method, **kw)
        self.relay.api = api
        self.assertEqual(self.send()[1], {"status": "unknown", "reason": "undelivered"})

    def test_finalized_without_a_verdict_claims_nothing(self):
        self.send()
        self.assertTrue(self.relay.alert(DID, finalized(900, "delivery_unconfirmed")))
        self.assertEqual(self.send()[1], {"status": "accepted"})
        self.assertTrue(self.relay.alert(DID, finalized(900, "delivered")))
        self.assertTrue(self.relay.alert(DID, finalized(900, "delivery_failed")))
        self.assertEqual(self.send()[1], {"status": "delivered"})

    def test_finalized_of_another_sender_or_without_status_is_not_accepted(self):
        self.assertFalse(self.relay.alert(DID, finalized(900, sender=OTHER)))
        with self.assertRaises((KeyError, IndexError)):
            self.relay.alert(DID, finalized(900).replace(b'"status"', b'"other"'))
        self.assertEqual(self.relay.db.execute("SELECT COUNT(*) FROM finals").fetchone()[0], 0)

    def test_finalized_is_not_acknowledged_when_it_could_not_be_stored(self):
        self.send()
        def broken(*args):
            raise ValueError("store down")
        with unittest.mock.patch.object(self.relay, "settle", broken), self.assertRaises(ValueError):
            self.relay.alert(DID, finalized(900))
        self.assertEqual(self.relay.db.execute("SELECT COUNT(*) FROM finals").fetchone()[0], 0)
        self.assertTrue(self.relay.alert(DID, finalized(900)))
        self.assertEqual(self.send()[1], {"status": "delivered"})

    def test_undelivered_wakes_the_phone(self):
        woken = []
        self.relay.wake = woken.append
        self.relay.pair(self.relay.pairing_code(DID))
        self.relay.push(DID, "https://push.example/1")
        self.undelivered()
        self.relay.wake_phones()
        self.assertEqual(woken, [])
        self.fetch()
        self.relay.wake_phones()
        self.relay.wake_phones()
        self.assertEqual(woken, ["https://push.example/1"])

    def test_database_of_the_previous_version_is_taken_over(self):
        with tempfile.TemporaryDirectory() as folder:
            db = sqlite3.connect(folder + "/relay.db")
            db.execute("CREATE TABLE outbox(did TEXT, ref TEXT, digest TEXT, peer TEXT, text TEXT, media INT, started REAL,"
                       " state TEXT, provider_id TEXT, PRIMARY KEY(did, ref))")
            db.execute("INSERT INTO outbox VALUES(?,?,'',?,'hi',0,?,'accepted','900')", (DID, self.REF, PEER, self.now))
            db.commit()
            db.close()
            for _ in range(2):   # and opening it a second time changes nothing
                self.relay = relay.Relay(folder + "/relay.db", self.provider, clock=lambda: self.now)
                self.addCleanup(self.relay.db.close)
                self.addCleanup(self.relay.inbox.close)
            self.assertTrue(self.relay.alert(DID, finalized(900, "undelivered")))
            self.assertEqual(self.fetch()["statuses"], [{"ref": self.REF, "status": "unknown", "reason": "undelivered"}])


if __name__ == "__main__":
    unittest.main()
