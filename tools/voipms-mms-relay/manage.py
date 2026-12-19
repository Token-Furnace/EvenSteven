#!/usr/bin/env python3
"""Setup commands of the relay (relay.py), run beside the running relay on the same CONFIG.json:

  manage.py CONFIG pair DID                     a QR code for the app: server address and a code for this ONE number,
                                               good once and for ten minutes. A new phone replaces the old one.
  manage.py CONFIG unpair DID                   the paired phone loses its access at once
  manage.py CONFIG alerts DID show|on|off       the number's SMS/MMS webhook at voip.ms. "on" shows what it will change and
                                               asks first; "off" puts the old webhook setting back. Nothing else of the
                                               number changes: email forwarding, SIP delivery and the rest are read
                                               before, passed on, and compared afterwards.
"""
import json, re, shutil, subprocess, sys, time, urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import relay as relay_module

# voip.ms' name in getDIDsInfo -> its name in setSMS. setSMS writes all of them, so all are passed back.
KEPT = {"sms_enabled": "enable", "sms_email_enabled": "email_enabled", "sms_email": "email_address",
        "sms_forward_enabled": "sms_forward_enable", "sms_forward": "sms_forward",
        "sms_url_callback_enabled": "url_callback_enable", "sms_url_callback": "url_callback", "sms_url_callback_retry": "url_callback_retry",
        "sms_sipaccount_enabled": "sms_sipaccount_enabled", "sms_sipaccount": "sms_sipaccount",
        "smpp_enabled": "smpp_enabled", "smpp_url": "smpp_url", "smpp_user": "smpp_user", "smpp_pass": "smpp_pass"}


class Alerts:
    def __init__(self, relay, did, public_url, wait=time.sleep):
        self.relay, self.did, self.wait = relay, did, wait
        self.ours = f"{public_url.rstrip('/')}/hook/{relay.hook_secret(did)}"

    def api(self, method, **kw):
        for _ in range(4):
            status = (answer := self.relay.api(method, did=self.did, **kw)).get("status")
            if status != "sms_wait_message":   # voip.ms: a change so soon after the last one
                break
            self.wait(20)
        if status != "success":
            raise SystemExit("voip.ms: " + re.sub(r"[^a-z_]", "", str(status))[:40])
        return answer

    def settings(self):
        found = [d for d in self.api("getDIDsInfo")["dids"] if str(d["did"]) == self.did]
        if len(found) != 1:
            raise SystemExit("this number is not in the account")
        return found[0]

    def put(self, now, enabled, url):
        """Change only the webhook, and prove it."""
        self.api("setSMS", **{name: now.get(field) or "" for field, name in KEPT.items() if field in now},
                 webhook_enable=enabled, webhook_enabled=enabled, webhook=url)
        after = self.settings()
        lost = sorted(k for k in now if k not in ("webhook", "webhook_enabled") and after.get(k) != now[k])
        if lost:
            raise SystemExit("STOP: voip.ms also changed " + ", ".join(lost) + ". Please check this number in the voip.ms portal.")
        if (str(after.get("webhook_enabled")), after.get("webhook") or "") != (enabled, url):
            raise SystemExit("voip.ms did not take the new webhook setting")

    def show(self):
        now = self.settings()
        on = str(now.get("webhook_enabled")) == "1"
        whose = "none" if not now.get("webhook") else "this relay" if now["webhook"] == self.ours else "another address"
        yes = lambda field: "on" if str(now.get(field)) == "1" else "off"
        print(f"{self.did}: webhook {'on' if on else 'off'} ({whose}), texts {yes('sms_enabled')}, email forwarding {yes('sms_email_enabled')}, "
              f"SIP delivery {yes('sms_sipaccount_enabled')}")
        return now, whose

    def on(self, agree):
        now, whose = self.show()
        if whose == "this relay" and str(now["webhook_enabled"]) == "1":
            return print("nothing to change")
        if whose == "another address":
            print("ATTENTION: the webhook now goes to another address, which will no longer get this number's messages.")
        if not agree("Change: the webhook of this number goes to this relay. Everything else stays. Type yes: "):
            return print("nothing changed")
        saved = self.relay.db.execute("SELECT 1 FROM meta WHERE k=?", ("before" + self.did,)).fetchone()
        if whose != "this relay" or not saved:
            self.relay.db.execute("INSERT OR REPLACE INTO meta VALUES(?,?)",
                                  ("before" + self.did, json.dumps([str(now.get("webhook_enabled") or "0"), now.get("webhook") or ""])))
        self.put(now, "1", self.ours)
        print("done. Undo with: alerts", self.did, "off")

    def off(self):
        now, whose = self.show()
        if whose != "this relay":
            return print("not ours, nothing changed")
        saved = self.relay.db.execute("SELECT v FROM meta WHERE k=?", ("before" + self.did,)).fetchone()
        if saved:
            before = json.loads(saved[0])
        elif now.get("webhook") == self.ours:
            # Hand-set in the portal with no saved row: keep our address,
            # only switch it off, so off never wipes the relay's own URL.
            before = ("0", self.ours)
        else:
            before = ("0", "")
        self.put(now, *before)
        self.relay.db.execute("DELETE FROM meta WHERE k=?", ("before" + self.did,))
        print("the old webhook setting is back")


def pair(relay, did, public_url):
    query = urllib.parse.urlencode({"u": public_url.rstrip("/"), "d": did, "c": relay.pairing_code(did)})
    link = "evensteven-pair:?" + query
    if shutil.which("qrencode"):
        subprocess.run(["qrencode", "-t", "ANSIUTF8"], input=link.encode(), check=True)
    print("Scan this in EvenSteven, or paste the text. Good once, for ten minutes:\n" + link)


def main(args):
    if args[1:2] not in (["pair"], ["unpair"], ["alerts"]) or len(args) != (4 if args[1] == "alerts" else 3) or args[3:] not in ([], ["show"], ["on"], ["off"]):
        sys.exit(__doc__)
    config, did = json.load(open(args[0])), args[2]
    url = config.get("public_url", "")
    if did not in [line["did"] for line in config["lines"]] or urllib.parse.urlsplit(url).scheme != "https":
        sys.exit("CONFIG needs this number in lines and an https public_url")
    relay = relay_module.Relay(config["db"], relay_module.login(config) if args[1] == "alerts" else None)
    if args[1] == "pair":
        pair(relay, did, url)
    elif args[1] == "unpair":
        relay.unpair(did)
        print("access removed")
    elif not relay.api:
        sys.exit("this needs the voip.ms login files in CONFIG; without them set the webhook by hand in the portal")
    else:
        alerts = Alerts(relay, did, url)
        {"show": alerts.show, "off": alerts.off, "on": lambda: alerts.on(lambda q: input(q).strip() == "yes")}[args[3]]()


if __name__ == "__main__":
    main(sys.argv[1:])
