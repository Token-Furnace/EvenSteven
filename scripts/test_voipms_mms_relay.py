"""Relay tests against voip.ms answers recorded on 2026-12-19 from a test number (numbers, texts and links replaced)."""
import base64, hashlib, importlib.util, json, threading, unittest, urllib.error, urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

PATH = Path(__file__).resolve().parent.parent / "tools/voipms-mms-relay/relay.py"
spec = importlib.util.spec_from_file_location("voipms_relay", PATH)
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
            if method == "getMMS":   # recorded: this list loses emoji
                rows = [dict(r, message="".join(c for c in r["message"] if ord(c) < 0x10000)) for r in rows]
            return {"status": "success", "sms": rows} if rows else {"status": "no_sms"}
        self.sent.append(kw)
        if isinstance(self.answer, Exception):
            raise self.answer
        return self.answer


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
        self.assertEqual(seen["statuses"], [{"ref": "ref-00000001", "status": "accepted"}])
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

    def test_an_error_answer_is_not_an_empty_list(self):
        self.provider.rows = [1]
        self.relay.api = lambda method, **kw: {"status": "invalid_credentials"}
        with self.assertRaises(relay.ProviderDown):
            self.fetch()

    def test_http_token_is_tied_to_one_number(self):
        self.provider.rows = [row("11", "1", "hello")]
        hashes = [{"did": d, "token_sha256": hashlib.sha256(d.encode()).hexdigest()} for d in (DID, OTHER)]
        server = ThreadingHTTPServer(("127.0.0.1", 0), relay.handler(self.relay, hashes))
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
