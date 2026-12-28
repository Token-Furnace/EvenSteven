"""Plan and publish test APKs only. Run in a serialized GitHub Actions workflow."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

REPO = "Token-Furnace/EvenSteven"
FIRST = "v1.2.0-alpha.1"
TAG = re.compile(r"v1\.2\.0-(alpha|beta)\.([1-9][0-9]*)")
CERT = "41013095aba11ae364d98137c98e1dc0313eb729b3523d7642e76be8cb786039"


def require(ok, error):
    if not ok:
        raise SystemExit(error)


def api(path, method="GET", **fields):
    cmd = ["gh", "api", f"repos/{REPO}/{path}", "-X", method]
    if fields:
        cmd += ["--input", "-"]
    data = subprocess.check_output(cmd, input=json.dumps(fields).encode() if fields else None)
    return json.loads(data) if data else None


def releases():
    rows = []
    page = 1
    while True:
        batch = api(f"releases?per_page=100&page={page}")
        rows.extend(r for r in batch if TAG.fullmatch(r["tag_name"]))
        if len(batch) < 100:
            return rows
        page += 1


def alpha_tags():
    prefix = "refs/tags/"
    return [r["ref"][len(prefix):] for r in api("git/matching-refs/tags/v1.2.0-alpha.")
            if r["ref"].startswith(prefix)]


def plan(rows, channel, sha, tags=()):
    require(channel == "alpha", "invalid test channel")
    live = [r for r in rows if not r["draft"] and "-alpha." in r["tag_name"]]
    require(all(r["prerelease"] for r in live), "unexpected stable release")
    previous = max(live, key=lambda r: r["published_at"], default=None)
    if previous and previous["target_commitish"] == sha:
        return None
    if not previous:
        require(channel == "alpha", "publish alpha.1 first")
    names = [r["tag_name"] for r in live] + list(tags)
    numbers = [int(m[2]) for name in names if (m := TAG.fullmatch(name)) and m[1] == channel]
    return f"v1.2.0-{channel}.{max(numbers, default=0)+1}", previous


def on_main(sha):
    require(re.fullmatch("[0-9a-f]{40}", sha), "invalid source")
    return api(f"compare/{sha}...main?per_page=1")["status"] in ("ahead", "identical")


def newest_green():
    page = 1
    seen = set()
    while True:
        runs = api("actions/workflows/android-ci.yml/runs?branch=main&event=push"
                   f"&per_page=100&page={page}")["workflow_runs"]
        for run in runs:
            sha = run["head_sha"]
            if sha in seen:
                continue
            seen.add(sha)
            if run["conclusion"] == "success" and on_main(sha):
                return sha
        require(len(runs) == 100, "no green main commit")
        page += 1


def current(sha):
    require(on_main(sha), "source left main")


def green(sha):
    runs = api(f"actions/workflows/android-ci.yml/runs?branch=main&event=push&head_sha={sha}")["workflow_runs"]
    require(runs and runs[0]["head_sha"] == sha and runs[0]["conclusion"] == "success",
            "no successful Android CI push for this main")


def publish(rows, tag, previous, sha):
    require(tag == os.environ["EXPECTED_TAG"] and TAG.fullmatch(tag), "plan changed")
    first = next((r for r in rows if r["tag_name"] == FIRST), None)
    require(first and first["prerelease"] and first.get("body"), "missing approved alpha.1 template")
    prefix, marker, _ = first["body"].partition("## Install and verify")
    require(marker and "Help wanted" in prefix and "Security issues" in prefix and "WARNING" in prefix,
            "missing approved notes")
    apk = Path(f"evensteven-{tag}.apk")
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    require(digest == os.environ["SMOKED_SHA256"], "different APK after smoke")
    start = previous["tag_name"] if previous else "2288b43081a9e3501e24213ee75f8376ff56d76c"
    require(api(f"compare/{start}...{sha}?per_page=1")["status"] == "ahead", "not a main advance")
    # Omitting previous_tag_name would request the repository's entire history.
    changes = ""
    if previous:
        changes = api("releases/generate-notes", "POST", tag_name=tag, target_commitish=sha,
                      previous_tag_name=start)["body"]
    body = prefix + f"""## Install and verify

Download `{apk.name}`. EvenSteven Alpha is a separate app. It installs beside the regular EvenSteven and does not replace it. Your settings and history do not move between them on their own.
Keep your usual phone and messaging defaults. This test certificate cannot upgrade the regular app.

- APK SHA-256 `{digest}`
- Test certificate SHA-256 `{CERT}`
- Source `{sha}`
- [Known issues](https://github.com/{REPO}/issues)

## Changes

[Compare source](https://github.com/{REPO}/compare/{start}...{sha})
"""
    # Preserve the comparison link, verification details and room for beta credits.
    room = 119_900 - len(body.encode())
    require(room > 0, "approved template too long")
    if len(changes.encode()) > room:
        changes = changes.encode()[:room].decode(errors="ignore").rpartition("\n")[0]
        changes += "\n… See the full comparison above."
    stage(rows, tag, sha, apk, digest, body + changes, current)


def check_tag(tag, sha):
    require(TAG.fullmatch(tag), "test tags only")
    refs = api(f"git/matching-refs/tags/{tag}")
    for ref in refs:
        if ref["ref"] == f"refs/tags/{tag}":
            require(ref["object"]["type"] == "commit" and ref["object"]["sha"] == sha,
                    "immutable tag conflict")


def stage(rows, tag, sha, apk, digest, body, gate):
    check_tag(tag, sha)
    draft = next((r for r in rows if r["tag_name"] == tag), None)
    require(not draft or (draft["draft"] and draft["prerelease"]), "unexpected release")
    fields = dict(tag_name=tag, target_commitish=sha, name=f"EvenSteven {tag} (testing only)",
                  draft=True, prerelease=True, body=body + "\n<!-- everyday-test -->")
    if draft:
        draft = api(f"releases/{draft['id']}")
        require(draft["draft"] and draft["prerelease"] and draft["tag_name"] == tag, "draft changed")
        if draft["assets"]:
            require(len(draft["assets"]) == 1, "unexpected extra assets")
            asset = draft["assets"][0]
            require(asset["name"] == apk.name and asset["uploader"]["login"] == "github-actions[bot]"
                    and "<!-- everyday-test -->" in draft["body"], "not a workflow asset")
            if asset.get("digest") != "sha256:" + digest or draft["target_commitish"] != sha:
                gate(sha)
                api(f"releases/assets/{asset['id']}", "DELETE")
        draft = api(f"releases/{draft['id']}", "PATCH", **fields)
    else:
        draft = api("releases", "POST", **fields)
    path = f"releases/{draft['id']}"
    require(draft["target_commitish"] == sha and draft["draft"], "wrong draft target")
    if not draft["assets"]:
        subprocess.run(["gh", "release", "upload", tag, str(apk), "--repo", REPO], check=True)
    assets = api(path)["assets"]
    require(len(assets) == 1 and assets[0]["name"] == apk.name and
            assets[0]["digest"] == "sha256:" + digest, "unexpected draft bytes")
    gate(sha)
    check_tag(tag, sha)
    result = api(path, "PATCH", draft=False, prerelease=True, make_latest="false")
    require(result["prerelease"] and not result["draft"] and api(f"commits/{tag}")["sha"] == sha,
            "release readback failed")
    print(result["html_url"], digest)


CASES = frozenset("""
J36-01-APP J36-02-APP J36-04-APP J36-05-APP J36-06-APP J36-07-APP J36-08-SIM J36-09-APP
J05-01-SIM J05-10-SIP J09-01-SIM J09-05-SIP J27-01-SIM J31-01-SIM J31-01-SIP
J31-04-SIM J37-01-SIP J31-09-SIM
""".split())


def evidence(receipts, sha, digest, previous_digest):
    """Only the independent Furnace collector can write the protected receipt variable."""
    require(set(receipts) == CASES | {"upgrade"}, "incomplete or unexpected suite")
    for case, pair in receipts.items():
        run, check = pair["run"], pair["check"]
        for result in (run, check):
            require(re.fullmatch(r"(?:3[0-5]\d|[4-7]\d\d)-[a-z0-9]+-\d+", result["seat_job"])
                    and result["worker"] == result["seat_job"].split("-")[1]
                    and re.fullmatch("[a-f0-9]{64}", result["receipt_sha256"])
                    and result["case"] == case and result["commit"] == sha and result["apk"] == digest
                    and result["route"] == "furnace-h seat" and result["free"] is True
                    and result["target"] == "emulator" and result["black_box"] is True,
                    f"invalid seat receipt for {case}")
        require(run["seat_job"][:3] != check["seat_job"][:3]
                and check["checked_job"] == run["seat_job"]
                and run["worker"] != check["worker"] and run["verdict"] == "PASS"
                and check["verdict"] == "AGREE" and check["checked_sha256"] == run["receipt_sha256"]
                and check["receipt_sha256"] != run["receipt_sha256"], f"missing independent pass for {case}")
        if case == "upgrade":
            require(run["previous_apk"] == previous_digest and previous_digest != digest
                    and run["data_retained"] is True and run["in_place"] is True, "upgrade not proved")


def collect(h, jobs, routes):
    """Controller only. Job IDs are pointers, never worker-supplied verdicts."""
    cache = {}

    def seat(job):
        if job in cache:
            return cache[job]
        require(h.JOB.fullmatch(job) and h.is_ct(job[:3]), "expected a Furnace seat job")
        root = h.H / "jobs" / job
        launch = json.loads((root / "launch.json").read_bytes())
        model = job.split("-")[1]
        require(launch["kind"] == "ct" and launch["needs"].startswith("emulator")
                and not launch.get("source") and not launch.get("luna")
                and (root / "seen").read_text().strip() == "exit 0", "ineligible or unfinished seat")
        require(not h.job_overlap(job), "ambiguous seat attribution")
        calls = [json.loads(line) for line in (root / "door.jsonl").read_text().splitlines()]
        used = {c["route"] for c in calls if c["state"] == "ok"}
        require(used and used <= set(routes[model]["free"]) - {"subq"}
                and all(c["model"] == "furnace/" + model for c in calls if c["state"] == "ok"),
                "free worker route not established")
        vm, _, start = job.split("-")
        end, how = h.job_end(job)
        require(how == "seen", "incomplete accounting window")
        usage = h.pve(f"tokens {int(start)} {int(end)} {vm} {h.DOORNAME.get(model, model)}", 60)
        lines = usage.stdout.splitlines()
        require(not usage.returncode and lines[-1:] == ["@@END"], "no usage receipt")
        ledger = json.loads(lines[0])
        require(ledger["calls"] > 0 and ledger["by"]
                and all(row.get("cost") in (0, None) for row in ledger["by"].values()),
                "charged or empty seat")
        require(h.saved_dir(job).is_dir(), "wait for completed collection")
        files, why = h.check_inputs(job)
        require(files is not None, why)
        metadata = dict(worker=model, seat_job=job, target="emulator", route="furnace-h seat", free=True)
        cache[job] = files, metadata
        return files, metadata

    results = {}
    for case, check in jobs.items():
        _, reviewer = seat(check)
        job = h.checked_job(check)
        require(job and h.check_verdict(check)[0] == "AGREE", "no counted independent agreement")
        files, tester = seat(job)
        require(not h.checked_job(job), "expected a test job")
        _, report, digest, _ = files["theirs/beta-results.json"]
        raw = report.read_bytes()
        require(hashlib.sha256(raw).hexdigest() == digest, "report changed")
        result = json.loads(raw)[case]
        require(result["case"] == case and result["verdict"] == "PASS" and result["black_box"] is True,
                "missing black-box result")
        proof = files["theirs/" + result["proof"]]
        require(proof[2] == result["proof_sha256"] and proof[3] > 0, "missing measured evidence")
        review = h._job_text(check, "CHECK.md")
        require(review and digest.encode() in review and case.encode() in review,
                "checker must identify the case and report digest")
        base = dict(case=case, commit=result["commit"], apk=result["apk"], black_box=True)
        run = dict(base, **tester, verdict="PASS", receipt_sha256=digest)
        if case == "upgrade":
            for field in ("previous_apk", "data_retained", "in_place"):
                run[field] = result[field]
        results[case] = dict(run=run, check=dict(base, **reviewer, verdict="AGREE",
                              receipt_sha256=hashlib.sha256(review).hexdigest(),
                              checked_sha256=digest, checked_job=job))
    return results


def export():
    # Run this mode only from the reviewed copy on the independent seat controller.
    sys.path.insert(0, "/opt/leads")
    import h
    packet = json.load(sys.stdin)
    require(set(packet["jobs"]) == CASES | {"upgrade"}, "expected one checker job per case")
    require(TAG.fullmatch(packet["alpha"]) and "-alpha." in packet["alpha"], "expected alpha")
    results = collect(h, packet["jobs"], h.snapshot()["routes"])
    evidence(results, packet["commit"], packet["apk"], packet["previous_apk"])
    print(json.dumps(dict(alpha=packet["alpha"], cases=results), separators=(",", ":")))


def beta_gate(sha):
    green(sha)
    require(api("labels/beta%3A%20blocker")["name"] == "beta: blocker", "missing beta label")
    require(not api("issues?state=open&labels=beta%3A%20blocker&per_page=1"), "open beta blocker")


def verify_signer(output):
    lines = [line for line in output.splitlines() if "certificate SHA-256 digest:" in line]
    require(len(lines) == 1 and re.fullmatch(
        r"(?:Signer #1|V[0-9]+(?:[.][0-9]+)? Signer:) certificate SHA-256 digest: " + CERT, lines[0]),
        "unexpected signer: " + repr(lines))


def promote(rows):
    # Dispatch is only a wake-up. Never accept evidence supplied by the caller.
    receipt = json.loads(os.environ["FURNACE_EVIDENCE"])
    alphas = sorted((r for r in rows if not r["draft"] and "-alpha." in r["tag_name"]),
                    key=lambda r: r["published_at"])
    require(len(alphas) >= 2, "no previous test build")
    prior, source = alphas[-2:]
    sha = source["target_commitish"]
    require(re.fullmatch("[0-9a-f]{40}", sha) and receipt["alpha"] == source["tag_name"]
            and source["prerelease"] and prior["prerelease"], "not latest published alpha")
    betas = [r for r in rows if "-beta." in r["tag_name"] and not r["draft"]]
    if any(r["target_commitish"] == sha for r in betas):
        return
    beta_gate(sha)
    require(api(f"commits/{source['tag_name']}")["sha"] == sha, "alpha tag mismatch")
    asset, = source["assets"]
    older, = prior["assets"]
    digest = asset["digest"].removeprefix("sha256:")
    old = older["digest"].removeprefix("sha256:")
    require(all(re.fullmatch("[a-f0-9]{64}", d) for d in (old, digest)), "missing APK digest")
    evidence(receipt["cases"], sha, digest, old)
    tag = "v1.2.0-beta." + str(1 + max([int(TAG.fullmatch(r["tag_name"])[2]) for r in betas] or [0]))
    apk = Path(f"evensteven-{tag}.apk")
    require(asset["name"] == f"evensteven-{source['tag_name']}.apk", "unexpected alpha asset")
    subprocess.run(["gh", "release", "download", source["tag_name"], "--repo", REPO,
                    "--pattern", asset["name"], "--output", str(apk)], check=True)
    require(hashlib.sha256(apk.read_bytes()).hexdigest() == digest, "alpha digest mismatch")
    signer = subprocess.check_output([os.environ["APKSIGNER"], "verify", "--print-certs", str(apk)], text=True)
    verify_signer(signer)
    body = source["body"].replace("**ALPHA.", "**BETA.").replace(asset["name"], apk.name)
    body += f"\nPromoted unchanged from {source['tag_name']} after the emulator suite and upgrade check. The installed version still identifies that alpha.\n"
    stage(rows, tag, sha, apk, digest, body, beta_gate)


def main():
    if sys.argv[1] == "collect":
        return export()
    require(os.environ["GITHUB_REPOSITORY"] == REPO and os.environ["GITHUB_REF"] == "refs/heads/main",
            "only original main")
    if sys.argv[1] == "promote":
        raise SystemExit("beta disabled pending verification of signed Furnace evidence")
    sha = newest_green() if sys.argv[1] == "plan" else os.environ["SOURCE_SHA"]
    current(sha)
    rows = releases()
    choice = plan(rows, os.environ["CHANNEL"], sha, alpha_tags())
    if sys.argv[1] == "plan":
        with open(os.environ["GITHUB_OUTPUT"], "a") as out:
            print("source=" + sha, file=out)
            print("tag=" + (choice[0] if choice else ""), file=out)
    elif sys.argv[1] == "publish" and choice:
        publish(rows, *choice, sha)
    else:
        raise SystemExit("invalid or stale request")


if __name__ == "__main__":
    main()
