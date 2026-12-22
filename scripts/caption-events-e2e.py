#!/usr/bin/env python3
"""caption-events-e2e: authenticated events.poll subscriber + checker (#834).

Subscribes to the EvenSteven remote-control API as an authenticated client and
records the live event stream during an emulator call, then checks the caption
events against the known sentences played into each leg and measures the
speech -> partial/final latency.

It NEVER places a call and never injects audio itself: the call and the known
sentences are driven by the existing emulator call harness (emu-real audio in
container 311, `call-proof.sh` style). The audio driver writes marks.jsonl when
each sentence starts/ends; this script only observes.

Reuse, not a second client: signing, framing and transport come from the
existing scripts/es-remote (loaded as a module), the same client the
conformance battery uses.

Usage:
  # during a coordinated emulator call (adb serial of the emulator):
  scripts/caption-events-e2e.py capture --serial emulator-5554 --seconds 120 \
      --out /tmp/caption-e2e

  # after the call, with marks written by the audio driver:
  scripts/caption-events-e2e.py check --dir /tmp/caption-e2e        # exit 0 = PASS

marks.jsonl (one JSON object per line, host wall clock, written by the driver):
  {"side":"near","mark":"speech_start","t_wall_ms":1700000000000,"text":"hello world"}
  {"side":"near","mark":"speech_end","t_wall_ms":1700000001500}
  side is near (phone mic, what the caller says) or far (peer audio, what the
  caller hears). The text is the known sentence.

Output: events.jsonl (one line per received event with host receive times),
report.txt (latency table + PASS/FAIL), and the check's exit code.
"""

from __future__ import annotations

import argparse
import importlib.machinery
import importlib.util
import json
import os
import statistics
import sys
import time
import uuid
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
ES_REMOTE = SCRIPT_DIR / "es-remote"

# Poll cadence: after a page, immediately poll again; an idle long-poll is the
# server side wait, so no extra sleep is needed between requests.
DEFAULT_WAIT_MS = 5000
DEFAULT_MAX_EVENTS = 200
DEFAULT_DEVICE_PORT = 8477


def load_es_remote():
    loader = importlib.machinery.SourceFileLoader("es_remote", str(ES_REMOTE))
    spec = importlib.util.spec_from_loader("es_remote", loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


def now_ms() -> int:
    return int(time.time() * 1000)


class Subscriber:
    """One authenticated events.poll subscription over a persistent adb forward."""

    def __init__(self, es, *, serial: str | None, key_path: Path, device_port: int, timeout: float):
        self.es = es
        self.key = es.load_key(key_path)
        self.seed = es.load_seed(self.key)
        self.serial = serial
        self.device_port = device_port
        self.timeout = timeout
        self.host, self.port, self.forward_spec = es.adb_forward(serial, device_port)

    def close(self) -> None:
        if self.forward_spec:
            try:
                self.es.adb_forward_remove(self.serial, self.forward_spec)
            except Exception:
                pass

    def poll(self, after: int, *, max_events: int, wait_ms: int) -> dict:
        request_id = uuid.uuid4().hex
        envelope = self.es.build_envelope(
            request_id=request_id,
            timestamp_ms=now_ms(),
            nonce=uuid.uuid4().hex,
            key_id=self.key["keyId"],
            action="events.poll",
            target_number=None,
            payload_obj={"after": after, "max": max_events, "waitMs": wait_ms},
            seed=self.seed,
        )
        resp = self.es._send_frame_to(self.host, self.port, self.timeout, envelope)
        if not isinstance(resp, dict):
            raise RuntimeError("malformed response (not a JSON object)")
        if "error" in resp and isinstance(resp["error"], dict):
            raise RuntimeError(f"events.poll refused: {resp['error'].get('code')} {resp['error'].get('message')}")
        result = resp.get("result")
        if not isinstance(result, dict):
            raise RuntimeError("events.poll response has no result object")
        return result


def cmd_capture(args: argparse.Namespace) -> int:
    es = load_es_remote()
    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    events_path = out_dir / "events.jsonl"
    sub = Subscriber(
        es,
        serial=args.serial,
        key_path=Path(args.key).expanduser(),
        device_port=args.device_port,
        timeout=args.timeout,
    )
    cursor = args.after
    deadline = time.time() + args.seconds
    total = 0
    lost_total = 0
    print(f"subscribing events.poll after={cursor} for {args.seconds}s -> {events_path}")
    try:
        with events_path.open("w", encoding="utf-8") as f:
            while time.time() < deadline:
                page = sub.poll(cursor, max_events=args.max_events, wait_ms=args.wait_ms)
                first = int(page.get("first", cursor))
                nxt = int(page.get("next", cursor))
                lost = int(page.get("lost", 0))
                if lost:
                    lost_total += lost
                    print(f"WARN {lost} event(s) lost since cursor {cursor}", file=sys.stderr)
                events = page.get("events") or []
                for i, event in enumerate(events):
                    index = first + i
                    rec = {
                        "index": index,
                        "recv_wall_ms": now_ms(),
                        "recv_mono_ms": time.monotonic_ns() // 1_000_000,
                        "event": event,
                    }
                    f.write(json.dumps(rec, separators=(",", ":"), ensure_ascii=False) + "\n")
                    total += 1
                    print(json.dumps(rec["event"], separators=(",", ":"), ensure_ascii=False))
                f.flush()
                cursor = nxt
    finally:
        sub.close()
    summary = {"events": total, "lost": lost_total, "next": cursor}
    (out_dir / "capture-summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(f"captured {total} event(s), lost {lost_total}, next cursor {cursor}")
    return 0


def _norm(s: str) -> str:
    return " ".join("".join(c.lower() if c.isalnum() else " " for c in s).split())


def _matches(expected: str, actual: str) -> bool:
    """Loose containment: the whole expected sentence appears in the actual text."""
    e, a = _norm(expected), _norm(actual)
    return bool(e) and e in a


def _pct(values: list[int], p: float) -> int | None:
    if not values:
        return None
    ordered = sorted(values)
    k = max(0, min(len(ordered) - 1, int(round((p / 100.0) * (len(ordered) - 1)))))
    return ordered[k]


def cmd_check(args: argparse.Namespace) -> int:
    work = Path(args.dir)
    events = [json.loads(line) for line in (work / "events.jsonl").read_text(encoding="utf-8").splitlines() if line.strip()]
    marks_path = Path(args.marks) if args.marks else work / "marks.jsonl"
    marks = [json.loads(line) for line in marks_path.read_text(encoding="utf-8").splitlines() if line.strip()]

    captions = [(r, r["event"]) for r in events if r["event"].get("type") == "caption"]
    starts = [m for m in marks if m.get("mark") == "speech_start"]
    ends = {(m.get("side"), m.get("text")): m for m in marks if m.get("mark") == "speech_end"}

    report: list[str] = []
    failures: list[str] = []
    latency: dict[tuple[str, str], list[int]] = {}

    for mark in starts:
        side = mark.get("side")
        text = mark.get("text") or ""
        t0 = int(mark["t_wall_ms"])
        end_mark = ends.get((side, text))
        window_end = int(end_mark["t_wall_ms"]) + args.grace_ms if end_mark else t0 + 15000
        window = [
            (r, e) for (r, e) in captions
            if e.get("side") == side and t0 <= r["recv_wall_ms"] <= window_end
        ]
        partial = next((r for (r, e) in window if e.get("kind") == "partial"), None)
        final = next(
            ((r, e) for (r, e) in window if e.get("kind") == "final" and _matches(text, e.get("text") or "")),
            None,
        )
        line = f"side={side} sentence={text!r}: "
        if partial is None:
            failures.append(f"no partial for {side} {text!r}")
            line += "partial=MISSING "
        else:
            d = partial["recv_wall_ms"] - t0
            latency.setdefault((side, "partial"), []).append(d)
            line += f"partial={d}ms "
        if final is None:
            failures.append(f"no matching final for {side} {text!r}")
            line += "final=MISSING"
        else:
            d = final[0]["recv_wall_ms"] - t0
            latency.setdefault((side, "final"), []).append(d)
            line += f"final={d}ms"
        report.append(line)

    # Audio-health alarms on clean scripted audio are a finding, not a pass.
    alarms = [e for (_, e) in captions if e.get("kind") == "speech_no_text"]
    stalls = [e for (_, e) in captions if e.get("kind") == "engine_stalled"]
    gaps = [e for (_, e) in captions if e.get("kind") == "gap"]
    if alarms:
        failures.append(f"{len(alarms)} speech_no_text alarm(s) on scripted clean audio")
    for key in (("near", "partial"), ("near", "final"), ("far", "partial"), ("far", "final")):
        values = latency.get(key, [])
        report.append(
            f"latency {key[0]}-{key[1]}: n={len(values)} "
            f"p50={_pct(values, 50)}ms p95={_pct(values, 95)}ms"
        )
    report.append(f"alarms speech_no_text={len(alarms)} engine_stalled={len(stalls)} gap={len(gaps)}")
    report.append("VERDICT: " + ("PASS" if not failures else "FAIL"))
    for failure in failures:
        report.append(f"FAIL: {failure}")
    text = "\n".join(report) + "\n"
    print(text)
    (work / "report.txt").write_text(text, encoding="utf-8")
    return 0 if not failures else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="cmd", required=True)

    cap = sub.add_parser("capture", help="subscribe to events.poll and record events.jsonl")
    cap.add_argument("--serial", help="adb serial of the emulator (or --tailnet via es-remote)")
    cap.add_argument("--key", default=os.environ.get("ES_REMOTE_KEY") or str(Path.home() / ".config" / "es-remote" / "key.json"))
    cap.add_argument("--device-port", type=int, default=DEFAULT_DEVICE_PORT)
    cap.add_argument("--timeout", type=float, default=20.0)
    cap.add_argument("--seconds", type=int, default=120)
    cap.add_argument("--after", type=int, default=0, help="initial cursor (0 = whole current ring)")
    cap.add_argument("--max-events", type=int, default=DEFAULT_MAX_EVENTS)
    cap.add_argument("--wait-ms", type=int, default=DEFAULT_WAIT_MS)
    cap.add_argument("--out", default="/tmp/caption-e2e")
    cap.set_defaults(func=cmd_capture)

    chk = sub.add_parser("check", help="check events.jsonl against marks.jsonl and measure latency")
    chk.add_argument("--dir", default="/tmp/caption-e2e")
    chk.add_argument("--marks", help="marks file (default: <dir>/marks.jsonl)")
    chk.add_argument("--grace-ms", type=int, default=3000, help="extra window after a sentence end mark")
    chk.set_defaults(func=cmd_check)

    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
