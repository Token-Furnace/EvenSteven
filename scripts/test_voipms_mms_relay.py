"""Relay tests against voip.ms answers recorded on 2026-12-19 from a test number (numbers, texts and links replaced)."""
import base64, contextlib, hashlib, http.client, importlib.util, io, json, socket, sys, tempfile, threading, time, unittest, unittest.mock, urllib.error, urllib.request
from pathlib import Path

PATH = Path(__file__).resolve().parent.parent / "tools/voipms-mms-relay/relay.py"
spec = importlib.util.spec_from_file_location("voipms_relay", PATH)
relay = importlib.util.module_from_spec(spec)
spec.loader.exec_module(relay)

sys.path.insert(0, str(PATH.parent))
sys.modules["relay"] = relay
import manage   # noqa: E402  (the relay's own manage.py)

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
            if method == "getMMS":   # recorded: this list loses emoji
                rows = [dict(r, message="".join(c for c in r["message"] if ord(c) < 0x10000)) for r in rows]
            return {"status": "success", "sms": rows} if rows else {"status": "no_sms"}
        self.sent.append(kw)
        if isinstance(self.answer, Exception):
            raise self.answer
        return self.answer


def alert(pid, kind="MMS", text="", media=(), to=DID, at="2026-12-19T07:42:24.000000+00:00"):
    """Recorded webhook call; voip.ms signs nothing."""
    return json.dumps({"data": {"id": pid, "event_type": "message.received", "record_type": "event", "payload": {
        "id": pid, "record_type": "message", "from": {"phone_number": PEER}, "to": [{"phone_number": to, "status": "webhook_delivered"}],
        "text": text, "received_at": at, "type": kind, "media": [{"url": u} for u in media]}}}).encode()


class Number:
    """voip.ms' own side of getDIDsInfo and setSMS: what is not passed on is lost, as there."""
    def __init__(self, **now):
        self.now = {"did": DID, "routing": "account:x", "sms_enabled": "1", "sms_email_enabled": "1", "sms_email": "owner@example.org",
                    "sms_sipaccount_enabled": "1", "sms_sipaccount": "x_app", "sms_url_callback_enabled": "0", "sms_url_callback": "",
                    "webhook_enabled": "0", "webhook": "", **now}
        self.before, self.busy, self.forgets = dict(self.now), 1, None

    def __call__(self, method, did, **kw):
        if method == "getDIDsInfo":
            return {"status": "success", "dids": [dict(self.now)]}
        if self.busy:
            self.busy -= 1
            return {"status": "sms_wait_message"}
        self.now.update({field: kw.get(name, "") for field, name in manage.KEPT.items() if field in self.now and field != self.forgets},
                        webhook_enabled=kw["webhook_enable"], webhook=kw["webhook"])
        if self.forgets:
            self.now[self.forgets] = ""
        return {"status": "success"}


class ManageTest(unittest.TestCase):
    def alerts(self, number):
        return manage.Alerts(relay.Relay(":memory:", number), DID, "https://relay.example/r", wait=lambda seconds: None)

    def quiet(self, work, *args):
        with contextlib.redirect_stdout(io.StringIO()) as out:
            work(*args)
        return out.getvalue()

    def test_on_and_off_change_only_the_webhook(self):
        for number in (Number(), Number(webhook_enabled="1", webhook="https://other.example/x")):
            alerts = self.alerts(number)
            self.assertIn("nothing changed", self.quiet(alerts.on, lambda question: False))
            self.assertEqual(number.now, number.before)
            said = self.quiet(alerts.on, lambda question: True)
            self.assertEqual("ATTENTION" in said, bool(number.before["webhook"]))
            self.assertEqual(number.now, {**number.before, "webhook_enabled": "1", "webhook": alerts.ours})
            self.assertTrue(alerts.ours.startswith("https://relay.example/r/hook/"))
            self.assertNotIn(alerts.ours.rsplit("/", 1)[1], said)
            self.assertNotIn("owner@example.org", said)
            self.quiet(alerts.on, lambda question: self.fail("already on"))
            self.quiet(alerts.off)
            self.assertEqual(number.now, number.before)

    def test_off_also_restores_our_own_address_that_was_switched_off(self):
        number = Number()
        alerts = self.alerts(number)
        number.now["webhook"] = number.before["webhook"] = alerts.ours
        self.quiet(alerts.on, lambda question: True)
        self.assertEqual(number.now["webhook_enabled"], "1")
        self.quiet(alerts.off)
        self.assertEqual(number.now, number.before)

    def test_off_never_wipes_a_hand_set_webhook_of_ours(self):
        number = Number(webhook_enabled="1", webhook="https://relay.example/r/hook/x")
        alerts = self.alerts(number)
        number.now["webhook"] = alerts.ours
        self.quiet(alerts.off)
        self.assertEqual(number.now["webhook_enabled"], "0")
        self.assertEqual(number.now["webhook"], alerts.ours)

    def test_wrong_commands_explain_themselves(self):
        for args in ([], ["c"], ["c", "alerts", DID], ["c", "alerts", DID, "maybe"], ["c", "pair"], ["c", "pair", DID, "x"]):
            with self.assertRaises(SystemExit) as stop:
                manage.main(args)
            self.assertIn("manage.py CONFIG pair", str(stop.exception))

    def test_a_lost_setting_is_reported(self):
        number = Number()
        number.forgets = "sms_email"
        with self.assertRaises(SystemExit) as stop:
            self.quiet(self.alerts(number).on, lambda question: True)
        self.assertIn("sms_email", str(stop.exception))


class RelayTest(unittest.TestCase):
    def setUp(self):
        self.provider, self.now = Provider(), NOW
        self.relay = relay.Relay(":memory:", self.provider, media=lambda url: b"bytes of " + url.encode(), clock=lambda: self.now)

    def fetch(self, after="", did=DID):
        self.now += relay.POLL_SECONDS + 1
        return self.relay.messages(did, after)

    def send(self, ref="ref-00000001", text="x" * 300, media=(), to=PEER):
        return self.relay.send(DID, ref, to, text, list(media))

    def test_long_text_and_picture_arrive_once_and_in_order(self):
        self.provider.rows = [row("12", "1", "", ["https://voip.ms/mms/a.png"]),
                              row("11", "1", "long " * 90, date="2026-12-19 04:13:14")]
        first = self.fetch()
        self.assertEqual([m["id"] for m in first["messages"]], ["11", "12"])
        self.assertEqual(first["messages"][1]["media"], [{"ref": "12/0", "type": "image/png"}])
        self.assertEqual(first["messages"][0]["time"], relay.utc("2026-12-19 04:13:14"))
        self.assertEqual(self.fetch(first["cursor"])["messages"], [])
        self.provider.rows.append(row("10", "1", "late row with a lower id"))
        self.assertEqual([m["id"] for m in self.fetch(first["cursor"])["messages"]], ["10"])

    def test_emoji_survive(self):
        self.provider.rows = [row("11", "1", "y" * 160 + "\U0001F600")]
        self.assertEqual(self.fetch()["messages"][0]["text"], "y" * 160 + "\U0001F600")

    def test_links_never_leave_the_relay(self):
        self.provider.rows = [row("12", "1", "", ["https://voip.ms/mms/a.png"])]
        self.assertNotIn("voip.ms", json.dumps(self.fetch()))
        self.assertEqual(self.relay.attachment(DID, "12", 0), b"bytes of https://voip.ms/mms/a.png")
        self.assertIsNone(self.relay.attachment(OTHER, "12", 0))
        for url in ("http://voip.ms/a", "https://example.org/a", "file:///etc/passwd", "https://notvoip.ms/a"):
            with self.assertRaises(relay.ProviderDown):
                relay.fetch_media(url)

    def test_statuses_only_say_what_voipms_said(self):
        self.assertEqual(self.send(), (200, {"status": "accepted"}))
        self.provider.rows = [row("900", "0", "x" * 300, status="undelivered")]   # what voip.ms says before the receipt
        seen = self.fetch()
        self.assertEqual(seen["statuses"], [{"ref": "ref-00000001", "status": "accepted"},
                                            {"ref": "ref-00000001", "status": "unknown", "reason": "undelivered"}])
        self.provider.rows[0]["carrier_status"] = "Message delivered to handset."
        self.assertEqual(self.fetch(seen["cursor"])["statuses"], [{"ref": "ref-00000001", "status": "delivered"}])
        self.assertEqual(self.send()[1], {"status": "delivered"})
        self.assertEqual(len(self.provider.sent), 1)

    def test_repeating_a_ref_never_sends_twice(self):
        self.send()
        self.assertEqual(self.send(), (200, {"status": "accepted"}))
        self.assertEqual(len(self.provider.sent), 1)
        self.assertEqual(self.send(text="another")[0], 409)

    def test_no_answer_is_settled_from_the_list_not_by_sending_again(self):
        self.provider.answer = relay.ProviderDown("timeout")
        self.assertEqual(self.send()[1], {"status": "pending"})
        self.assertEqual(self.send()[1], {"status": "pending"})
        self.provider.rows = [row("901", "0", "x" * 300, date="2026-12-19 08:00:05")]
        self.assertEqual(self.send()[1], {"status": "accepted"})
        self.assertEqual(len(self.provider.sent), 1)

    def test_no_answer_and_never_listed_is_unknown(self):
        self.provider.answer = relay.ProviderDown("timeout")
        self.send()
        self.now += relay.UNKNOWN_AFTER
        self.assertEqual(self.fetch()["statuses"], [{"ref": "ref-00000001", "status": "unknown"}])
        self.assertEqual(self.send()[1], {"status": "unknown"})
        self.assertEqual(len(self.provider.sent), 1)

    def test_a_refusal_says_why_and_may_be_retried(self):
        self.provider.answer = {"status": "limit_reached"}
        self.assertEqual(self.send()[1], {"status": "refused", "reason": "limit_reached"})
        words = "Refusé: Limit 5  reached.\n" + "x" * 200
        self.provider.answer = {"status": words}
        self.assertEqual(self.send()[1], {"status": "refused", "reason": words})
        self.assertEqual(relay.carrier_reason("é" * 5000), "é" * relay.MAX_REASON)
        self.provider.answer = {"status": "success", "mms": 902}
        self.assertEqual(self.send()[1], {"status": "accepted"})

    def test_limits(self):
        picture = {"type": "image/jpeg", "data": base64.b64encode(b"x" * 700_000).decode()}
        self.assertEqual(self.send(text="", media=[picture])[0], 200)
        self.assertTrue(self.provider.sent[0]["media1"].startswith("data:image/jpeg;base64,"))
        self.assertEqual(self.send("ref-00000002", media=[picture, picture])[0], 422)
        self.assertEqual(self.send("ref-00000003", text="x" * 2049)[0], 422)
        self.assertEqual(self.send("ref-00000004", to="911")[0], 400)
        self.assertEqual(self.send("ref-00000005", text="")[0], 422)

    def test_an_empty_answer_is_asked_again(self):
        answers, pauses = [relay.ProviderDown("JSONDecodeError"), {"status": "success", "mms": [row("11", "1", "here")]}], []
        self.relay.pause = pauses.append

        def flaky(method, **kw):
            answer = answers.pop(0) if answers else {"status": "no_sms"}
            if isinstance(answer, Exception):
                raise answer
            return answer
        self.relay.api = flaky
        self.assertEqual([m["id"] for m in self.fetch()["messages"]], ["11"])
        self.assertEqual(len(pauses), 1)

    def test_an_error_answer_is_not_an_empty_list(self):
        self.provider.rows = [1]
        self.relay.api = lambda method, **kw: {"status": "invalid_credentials"}
        with self.assertRaises(relay.ProviderDown):
            self.fetch()

    def test_an_alert_alone_is_enough_without_any_login(self):
        self.relay.api = None
        self.assertTrue(self.relay.alert(DID, alert(12, text="Bild \U0001F600 it's \"x\"", media=["https://voip.ms/media/t/media.png"])))
        self.assertEqual(self.relay.download(), 0)
        self.relay.media = None   # the picture is already here, so an expired link does not matter
        message = self.fetch()["messages"][0]
        self.assertEqual((message["id"], message["peer"], message["text"]), ("12", PEER, "Bild \U0001F600 it's \"x\""))
        self.assertEqual((message["time"], message["media"]), (relay.utc("2026-12-19 07:42:24"), [{"ref": "12/0", "type": "image/png"}]))
        self.assertEqual(self.relay.attachment(DID, "12", 0), b"bytes of https://voip.ms/media/t/media.png")
        self.assertEqual(self.send()[1], {"status": "refused", "reason": "no_login"})

    def test_alert_repeats_and_list_give_one_message(self):
        for _ in range(2):
            self.assertTrue(self.relay.alert(DID, alert(12, text="long " * 90)))
        self.provider.rows = [row("12", "1", "long " * 90), row("11", "1", "missed while off")]
        self.now += relay.CATCH_UP_SECONDS
        self.assertEqual([m["id"] for m in self.fetch()["messages"]], ["12", "11"])

    def test_short_texts_only_where_sip_does_not_bring_them(self):
        self.assertTrue(self.relay.alert(DID, alert(12, "SMS", "short")))
        self.assertEqual(self.fetch()["messages"], [])
        self.relay.all_texts.add(DID)
        self.relay.alert(DID, alert(13, "SMS", "short"))
        self.assertEqual([m["id"] for m in self.fetch()["messages"]], ["13"])

    def test_alerts_are_not_trusted(self):
        self.assertFalse(self.relay.alert(DID, alert(12, to=OTHER)))
        self.assertFalse(self.relay.alert(DID, alert("1; DROP")))
        self.relay.alert(DID, alert(13, at="2036-01-01T00:00:00", media=["https://example.org/a.png", "http://voip.ms/a", "https://voip.ms@example.org/a", 5]))
        message = self.fetch()["messages"][0]
        self.assertEqual((message["media"], message["time"]), ([], NOW))

    def test_a_lost_picture_is_fetched_again_with_the_fresh_link(self):
        def gone(url):
            raise relay.ProviderDown("HTTPError")
        self.relay.media = gone
        self.relay.alert(DID, alert(12, media=["https://voip.ms/media/old/media.png"]))
        self.assertEqual(self.relay.download(), 1)
        self.provider.rows = [row("12", "1", "", ["https://voip.ms/media/new/media.png"])]
        self.relay.media = lambda url: url.encode()
        self.now += relay.CATCH_UP_SECONDS
        self.fetch()
        self.assertEqual(self.relay.download(), 0)
        self.assertEqual(self.relay.attachment(DID, "12", 0), b"https://voip.ms/media/new/media.png")

    def test_with_alerts_the_list_is_only_asked_rarely(self):
        asked = []
        self.relay.api = lambda method, **kw: asked.append(method) or {"status": "no_sms"}
        self.relay.alert(DID, alert(12))
        for _ in range(6):
            self.fetch()
        self.assertEqual(asked, ["getMMS"])

    def test_an_alert_does_not_wait_for_a_slow_send(self):
        sending, answered = threading.Event(), threading.Event()

        def slow(method, **kw):
            sending.set()
            answered.wait(10)
            return {"status": "success", "mms": 900}
        with tempfile.TemporaryDirectory() as folder:
            busy = relay.Relay(folder + "/relay.db", slow, clock=lambda: self.now)
            thread = threading.Thread(target=busy.send, args=(DID, "ref-00000001", PEER, "x" * 300, []))
            thread.start()
            sending.wait(5)
            try:
                stored = []
                alerting = threading.Thread(target=lambda: stored.append(busy.alert(DID, alert(12))))
                alerting.start()
                alerting.join(3)
                self.assertEqual(stored, [True])
            finally:
                answered.set()
                thread.join()
            busy.api = None
            self.assertEqual([m["id"] for m in busy.messages(DID, "")["messages"]], ["12"])
            busy.inbox.close()
            busy.db.close()

    def test_old_messages_are_forgotten(self):
        self.relay.alert(DID, alert(12, media=["https://voip.ms/media/t/media.png"]))
        self.relay.download()
        self.now += (relay.KEEP_DAYS + 1) * 86400
        self.relay.forget_old()
        self.assertEqual([self.relay.db.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0] for t in ("incoming", "pictures", "events")], [0, 0, 0])

    def test_http_alert_needs_the_secret_and_never_logs_it(self):
        server = relay.Server(("127.0.0.1", 0), relay.handler(self.relay, [{"did": DID, "token_sha256": "0" * 64}]))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        secret = self.relay.hook_secret(DID)

        def post(path, body):
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{server.server_port}{path}", body, timeout=5) as answer:
                    return answer.status, answer.read()
            except urllib.error.HTTPError as error:
                with error:
                    return error.code, error.read()
        with contextlib.redirect_stdout(io.StringIO()) as log:
            self.assertEqual(post("/hook/" + secret, alert(12)), (200, b"ok"))
            self.assertEqual(post("/hook/" + secret, b"[]")[0], 400)
            self.assertEqual(post("/hook/" + secret, b"x" * (relay.MAX_ALERT + 1))[0], 413)
            codes = [post("/hook/wrong", alert(13))[0] for _ in range(relay.PER_MINUTE["unauthorized"] + 1)]
            self.assertEqual((codes[0], codes[-1]), (401, 429))
            self.assertEqual(post("/hook/" + secret, alert(14))[0], 200)
        self.assertNotIn(secret, log.getvalue())
        self.assertEqual([m["id"] for m in self.fetch()["messages"]], ["12", "14"])

    def test_a_pairing_code_works_once_and_replaces_the_old_phone(self):
        code = self.relay.pairing_code(DID)
        self.assertIsNone(self.relay.pair("wrong"))
        first = self.relay.pair(code)
        self.assertEqual((first["did"], self.relay.phones()), (DID, [(relay.sha(first["token"]), DID)]))
        self.assertIsNone(self.relay.pair(code))
        second = self.relay.pair(self.relay.pairing_code(DID))
        self.assertEqual(self.relay.phones(), [(relay.sha(second["token"]), DID)])
        late = self.relay.pairing_code(DID)
        self.now += relay.PAIR_SECONDS
        self.assertIsNone(self.relay.pair(late))
        self.relay.unpair(DID)
        self.assertEqual(self.relay.phones(), [])

    def test_the_phone_is_woken_once_per_news_and_again_after_a_failure(self):
        woken = []
        self.relay.wake = woken.append
        self.relay.pair(self.relay.pairing_code(DID))
        self.assertEqual(self.relay.push(DID, "http://push.example/x")[0], 400)
        self.relay.push(DID, "https://push.example/x")
        self.assertEqual(self.relay.wake_phones(), 0)
        self.relay.alert(DID, alert(12))
        self.relay.alert(DID, alert(13))
        self.relay.wake_phones()
        self.relay.wake_phones()
        self.assertEqual(woken, ["https://push.example/x"])

        def down(endpoint):
            raise OSError
        self.relay.wake = down
        self.relay.alert(DID, alert(14))
        with contextlib.redirect_stdout(io.StringIO()):
            self.relay.wake_phones()
        self.relay.wake = woken.append
        self.assertEqual(self.relay.wake_phones(), 0)
        self.now += 11
        self.relay.wake_phones()
        self.assertEqual(len(woken), 2)

    def test_odd_answers_never_stop_the_background_work(self):
        def odd(*args):
            raise http.client.BadStatusLine("x")
        self.relay.wake = odd
        self.relay.pair(self.relay.pairing_code(DID))
        self.relay.push(DID, "https://push.example/x")
        self.relay.alert(DID, alert(12))
        rounds = []

        def wait(seconds):
            rounds.append(seconds)
            if len(rounds) == 3:
                raise KeyboardInterrupt   # ends the endless loop, only here
        self.relay.work.wait = wait
        with contextlib.redirect_stdout(io.StringIO()) as log, self.assertRaises(KeyboardInterrupt):
            self.relay.download = lambda: odd() if len(rounds) == 1 else 0
            self.relay.run([DID])
        self.assertIn("wake BadStatusLine", log.getvalue())
        self.assertIn("background BadStatusLine", log.getvalue())

    def test_a_cut_or_odd_picture_answer_is_not_a_picture(self):
        class Answer(io.BytesIO):
            headers = {"Content-Length": "10"}

        class Opener:
            def __init__(self, result):
                self.result = result

            def open(self, request, timeout):
                if isinstance(self.result, Exception):
                    raise self.result
                return self.result
        for result, good in ((Answer(b"x" * 10), True), (Answer(b"x" * 9), False), (http.client.IncompleteRead(b"x"), False)):
            with unittest.mock.patch.object(relay.urllib.request, "build_opener", lambda *handlers: Opener(result)):
                if good:
                    self.assertEqual(relay.fetch_media("https://voip.ms/media/t/a.png"), b"x" * 10)
                else:
                    with self.assertRaises(relay.ProviderDown):
                        relay.fetch_media("https://voip.ms/media/t/a.png")

    def test_http_bad_length_gets_an_answer_and_connections_are_limited(self):
        server = relay.Server(("127.0.0.1", 0), relay.handler(self.relay, [{"did": DID}]))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)

        def ask(path):
            with socket.create_connection(("127.0.0.1", server.server_port), timeout=5) as raw:
                raw.sendall(f"POST {path} HTTP/1.1\r\nHost: x\r\nContent-Length: xyz\r\n\r\n".encode())
                return raw.recv(100)
        with contextlib.redirect_stdout(io.StringIO()):
            for path in ("/v1/pair", "/hook/wrong", "/hook/" + self.relay.hook_secret(DID)):
                self.assertTrue(ask(path).startswith(b"HTTP/1.0 4"), path)
            idle = [socket.create_connection(("127.0.0.1", server.server_port), timeout=5) for _ in range(relay.MAX_CONNECTIONS)]
            try:
                while server.free._value:
                    time.sleep(0.01)
                with socket.create_connection(("127.0.0.1", server.server_port), timeout=5) as extra:
                    self.assertEqual(extra.recv(10), b"")
            finally:
                for connection in idle:
                    connection.close()
            while server.free._value < relay.MAX_CONNECTIONS:
                time.sleep(0.01)
            self.assertTrue(ask("/v1/pair").startswith(b"HTTP/1.0 4"))

    def test_the_relay_never_wakes_an_address_in_the_home_network(self):
        for address in ("https://127.0.0.1/x", "https://10.0.0.5/x", "https://[::1]/x", "http://1.1.1.1/x"):
            with self.assertRaises(ValueError):
                relay.wake_phone(address)

    def test_http_token_is_tied_to_one_number(self):
        self.provider.rows = [row("11", "1", "hello")]
        hashes = [{"did": d, "token_sha256": hashlib.sha256(d.encode()).hexdigest()} for d in (DID, OTHER)]
        server = relay.Server(("127.0.0.1", 0), relay.handler(self.relay, hashes))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)

        def get(token):
            request = urllib.request.Request(f"http://127.0.0.1:{server.server_port}/v1/messages", headers={"Authorization": "Bearer " + token})
            return json.load(urllib.request.urlopen(request, timeout=5))["messages"]
        self.assertEqual(len(get(DID)), 1)
        self.assertEqual(get(OTHER), [])
        with self.assertRaises(urllib.error.HTTPError) as refused:
            get("wrong")
        self.assertEqual(refused.exception.code, 401)
        refused.exception.close()


if __name__ == "__main__":
    unittest.main()
