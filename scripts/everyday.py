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
    return json.loads(subprocess.check_output(cmd, input=json.dumps(fields).encode() if fields else None))


def releases():
    pages = subprocess.check_output(["gh", "api", "--paginate", "--slurp",
                                     f"repos/{REPO}/releases?per_page=100"])
    return [r for page in json.loads(pages) for r in page if TAG.fullmatch(r["tag_name"])]


def plan(rows, channel, sha):
    require(channel == "alpha", "invalid test channel")
    live = [r for r in rows if not r["draft"] and "-alpha." in r["tag_name"]]
    require(all(r["prerelease"] for r in live), "unexpected stable release")
    previous = max(live, key=lambda r: r["published_at"], default=None)
    if previous and previous["target_commitish"] == sha:
        return None
    if not previous:
        require(channel == "alpha", "publish alpha.1 first")
    numbers = [int(m[2]) for r in live if (m := TAG.fullmatch(r["tag_name"])) and m[1] == channel]
    return f"v1.2.0-{channel}.{max(numbers, default=0)+1}", previous


def current(sha):
    require(os.environ["GITHUB_REPOSITORY"] == REPO and os.environ["GITHUB_REF"] == "refs/heads/main"
            and re.fullmatch("[0-9a-f]{40}", sha), "only original main")
    require(api("commits/main")["sha"] == sha, "main moved")
    green(sha)


def green(sha):
    runs = api(f"actions/workflows/android-ci.yml/runs?branch=main&event=push&head_sha={sha}")["workflow_runs"]
    require(runs and runs[0]["head_sha"] == sha and runs[0]["conclusion"] == "success",
            "no successful Android CI push for this main")


def publish(rows, tag, previous, sha):
    require(tag == os.environ["EXPECTED_TAG"] and TAG.fullmatch(tag), "plan changed")
    first = next(r for r in rows if r["tag_name"] == FIRST)
    prefix, marker, _ = first["body"].partition("## Install and verify")
    require(marker and "Help wanted" in prefix and "Security issues" in prefix and "WARNING" in prefix,
            "missing approved notes")
    apk = Path(f"evensteven-{tag}.apk")
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    require(digest == os.environ["SMOKED_SHA256"], "different APK after smoke")
    start = previous["tag_name"] if previous else "2288b43081a9e3501e24213ee75f8376ff56d76c"
    require(api(f"compare/{start}...{sha}?per_page=1")["status"] == "ahead", "not a main advance")
    changes = api("releases/generate-notes", "POST", tag_name=tag, target_commitish=sha,
                  **({"previous_tag_name": start} if previous else {}))["body"]
    body = prefix + f"""## Install and verify

Download `{apk.name}`. **EvenSteven Alpha** (`org.evensteven.phone.alpha`) installs separately.
Keep your usual phone and messaging defaults. This test certificate cannot upgrade the regular app.

- APK SHA-256 `{digest}`
- Test certificate SHA-256 `{CERT}`
- Source `{sha}`
- [Known issues](https://github.com/{REPO}/issues)

## Changes

{changes}
[Compare source](https://github.com/{REPO}/compare/{start}...{sha})
"""
    stage(rows, tag, sha, apk, digest, body, current)


def stage(rows, tag, sha, apk, digest, body, gate):
    draft = next((r for r in rows if r["tag_name"] == tag), None)
    require(not draft or (draft["draft"] and draft["prerelease"]), "unexpected release")
    fields = dict(tag_name=tag, target_commitish=sha, name=f"EvenSteven {tag} (testing only)",
                  draft=True, prerelease=True, body=body)
    if draft:
        require(not draft["assets"] or draft["target_commitish"] == sha, "reconcile stale draft assets")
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
    require(not any(ref["ref"] == f"refs/tags/{tag}" for ref in api(f"git/matching-refs/tags/{tag}")),
            "tag already exists")
    result = api(path, "PATCH", draft=False, prerelease=True, make_latest="false")
    require(result["prerelease"] and not result["draft"] and api(f"commits/{tag}")["sha"] == sha,
            "release readback failed")
    print(result["html_url"], digest)


CASES = frozenset(
    [f"J36-{n:02d}" for n in (1, 2, 4, 5, 6, 7, 8, 9)] +
    ["J05-01 SIM", "J05-10 SIP", "J09-01 SIM", "J09-05 SIP", "J27-01 SIM",
     "J31-01 SIM", "J31-01 SIP", "J31-04 SIM", "J37-01 SIP", "J31-09"]
)


def evidence(receipts, sha, digest, previous_digest):
    """Only the independent Furnace collector can write the protected receipt variable."""
    require(set(receipts) == CASES | {"upgrade"}, "incomplete or unexpected suite")
    for case, pair in receipts.items():
        run, check = pair["run"], pair["check"]
        for result in (run, check):
            require(re.fullmatch(r"[0-9]+-[a-zA-Z0-9_-]+-[0-9]+", result["seat_job"])
                    and re.fullmatch("[a-f0-9]{64}", result["receipt_sha256"])
                    and result["case"] == case and result["commit"] == sha and result["apk"] == digest
                    and result["route"] == "furnace-h seat" and result["free"] is True
                    and result["target"] == "emulator" and result["black_box"] is True,
                    f"invalid seat receipt for {case}")
        require(run["seat_job"] != check["seat_job"] and run["worker"] and check["worker"]
                and run["worker"] != check["worker"] and run["verdict"] == "PASS"
                and check["verdict"] == "AGREE" and check["checked_sha256"] == run["receipt_sha256"]
                and check["receipt_sha256"] != run["receipt_sha256"], f"missing independent pass for {case}")
        if case == "upgrade":
            require(run["previous_apk"] == previous_digest and previous_digest != digest
                    and run["data_retained"] is True and run["in_place"] is True, "upgrade not proved")


def beta_gate(sha):
    green(sha)
    require(api("labels/beta%3A%20blocker")["name"] == "beta: blocker", "missing beta label")
    require(not api("issues?state=open&labels=beta%3A%20blocker&per_page=1"), "open beta blocker")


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
    require(f"Signer #1 certificate SHA-256 digest: {CERT}" in signer.splitlines(), "unexpected signer")
    body = source["body"].replace("**ALPHA.", "**BETA.").replace(asset["name"], apk.name)
    body += f"\nPromoted unchanged from {source['tag_name']} after the emulator suite and upgrade check. The installed version still identifies that alpha.\n"
    stage(rows, tag, sha, apk, digest, body, beta_gate)


def main():
    sha = os.environ["GITHUB_SHA"]
    if sys.argv[1] == "promote":
        return promote(releases())
    current(sha)
    rows = releases()
    choice = plan(rows, os.environ["CHANNEL"], sha)
    if sys.argv[1] == "plan":
        with open(os.environ["GITHUB_OUTPUT"], "a") as out:
            print("tag=" + (choice[0] if choice else ""), file=out)
    elif sys.argv[1] == "publish" and choice:
        publish(rows, *choice, sha)
    else:
        raise SystemExit("invalid or stale request")


if __name__ == "__main__":
    main()
