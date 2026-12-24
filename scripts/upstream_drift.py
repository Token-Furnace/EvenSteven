#!/usr/bin/env python3
"""Report drift from our upstream (NovaDialer) and from pinned dependencies.

Prints the report; with --issue keeps one GitHub issue up to date (needs
GH_TOKEN). After upstream commits are merged or declined, move
.github/upstream-baseline to the last reviewed upstream commit.
"""
import argparse
import json
import os
import re
import sys
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
UPSTREAM = "noizemind/NovaDialer"
REPO = os.environ.get("GITHUB_REPOSITORY", "Token-Furnace/EvenSteven")
MARKER = "<!-- upstream-drift -->"
TITLE = "Upstream drift: NovaDialer and pinned dependencies"
MAVEN = (
    "https://dl.google.com/dl/android/maven2",
    "https://repo1.maven.org/maven2",
    "https://download.linphone.org/maven_repository",
    "https://plugins.gradle.org/m2",
)


def fetch(url, data=None, method=None):
    headers = {"User-Agent": "upstream-drift"}
    token = os.environ.get("GH_TOKEN")
    if token and url.startswith("https://api.github.com/"):
        headers["Authorization"] = "Bearer " + token
    body = None if data is None else json.dumps(data).encode()
    request = urllib.request.Request(url, body, headers, method=method)
    with urllib.request.urlopen(request, timeout=30) as response:
        return response.read().decode()


def api(path, data=None, method=None):
    return json.loads(fetch("https://api.github.com/" + path, data, method))


def numbers(version):
    return [int(n) for n in re.findall(r"\d+", version)]


def newest(versions):
    """Newest release; pre-releases and other odd suffixes are ignored."""
    stable = [v for v in versions if re.fullmatch(r"v?\d+(\.\d+)*", v)]
    return max(stable, key=numbers) if stable else None


def safe(text):
    """Upstream text goes into a public issue: no mentions or issue links."""
    return "`" + text.replace("`", "'")[:100] + "`"


def maven_pins(root):
    catalog = (root / "gradle/libs.versions.toml").read_text()
    versions = dict(re.findall(r'^(\w+)\s*=\s*"([^"]+)"', catalog, re.M))
    pins = {}
    for group, name, ref in re.findall(
            r'group = "([^"]+)", name = "([^"]+)", version\.ref = "(\w+)"', catalog):
        pins[(group, name)] = versions[ref]
    for plugin, ref in re.findall(r'id = "([^"]+)", version\.ref = "(\w+)"', catalog):
        pins[(plugin, plugin + ".gradle.plugin")] = versions[ref]
    for build in sorted(root.glob("*/build.gradle.kts")):
        for group, name, version in re.findall(
                r'"([\w.-]+\.[\w.-]+):([\w.-]+):(\d[\w.-]*)"', build.read_text()):
            pins[(group, name)] = version
    return pins


def go_pins(root):
    text = (root / "tailscale-bridge/go.mod").read_text()
    return dict(
        (module, version)
        for module, version, indirect in re.findall(
            r"^(?:require |\t)([\w./-]+\.[\w./-]+) (v\S+)( // indirect)?$", text, re.M)
        if not indirect)


def native_pins(root):
    text = (root / "scripts/build-baresip.sh").read_text()
    return re.findall(
        r'^clone_pinned https://github\.com/([\w.-]+/[\w.-]+)\.git \S+ (\S+)', text, re.M)


def maven_versions(group, name):
    found = []
    for base in MAVEN:
        try:
            xml = fetch("%s/%s/%s/maven-metadata.xml" % (base, group.replace(".", "/"), name))
        except OSError:
            continue
        found += re.findall(r"<version>([^<]+)</version>", xml)
    if not found:
        raise OSError("no metadata")
    return found


def dependency_rows(root):
    rows, unchecked = [], []

    def check(label, current, lookup):
        try:
            latest = lookup()
        except (OSError, ValueError, KeyError):
            unchecked.append(label)
            return
        if latest and numbers(latest) > numbers(current):
            rows.append((label, current, latest))

    for (group, name), version in sorted(maven_pins(root).items()):
        check("%s:%s" % (group, name), version,
              lambda: newest(maven_versions(group, name)))
    for module, version in sorted(go_pins(root).items()):
        check(module, version, lambda: json.loads(
            fetch("https://proxy.golang.org/%s/@latest" % module))["Version"])
    go = re.search(r"^go (\S+)$", (root / "tailscale-bridge/go.mod").read_text(), re.M)
    check("Go toolchain", go.group(1), lambda: fetch(
        "https://go.dev/VERSION?m=text").split()[0][2:])
    wrapper = (root / "gradle/wrapper/gradle-wrapper.properties").read_text()
    check("Gradle wrapper", re.search(r"gradle-([\d.]+)-", wrapper).group(1),
          lambda: json.loads(fetch("https://services.gradle.org/versions/current"))["version"])
    for repo, tag in native_pins(root):
        prefix, current = re.fullmatch(r"(\D*)([\d.]+)", tag).groups()

        def tags(series=None, repo=repo, prefix=prefix):
            refs = api("repos/%s/git/matching-refs/tags/%s" % (repo, prefix or "v"))
            names = [r["ref"].rsplit("/", 1)[1][len(prefix):] for r in refs]
            return newest([n for n in names
                           if series is None or numbers(n)[:2] == series])

        check(repo + " (same series)", current, lambda: tags(numbers(current)[:2]))
        check(repo + " (newest)", current, tags)
    return rows, unchecked


def upstream_commits(baseline):
    """{branch: (ahead count, [(sha, subject)])} for branches ahead of baseline."""
    result = {}
    for branch in api("repos/%s/branches?per_page=100" % UPSTREAM):
        compare = api("repos/%s/compare/%s...%s" % (UPSTREAM, baseline, branch["commit"]["sha"]))
        if compare["ahead_by"]:
            result[branch["name"]] = (compare["ahead_by"], [
                (c["sha"][:9], c["commit"]["message"].splitlines()[0] if c["commit"]["message"] else "")
                for c in compare["commits"][-50:]])
    return result


def render(baseline, commits, rows, unchecked):
    heads = ",".join(sorted(c[-1][0] for _, c in commits.values() if c))
    out = [MARKER, "<!-- upstream-heads: %s -->" % heads,
           "## NovaDialer since `%s`" % baseline[:9], ""]
    if not commits:
        out.append("No new commits on any upstream branch.")
    for branch, (ahead, listed) in sorted(commits.items()):
        out += ["### %s: %d commit(s)" % (safe(branch), ahead), ""]
        out += ["- [`%s`](https://github.com/%s/commit/%s) %s" % (sha, UPSTREAM, sha, safe(subject))
                for sha, subject in listed]
        out.append("")
    out += ["", "## Pinned dependencies behind their latest release", ""]
    if rows:
        out += ["| Dependency | Ours | Latest |", "|---|---|---|"]
        out += ["| %s | %s | %s |" % row for row in rows]
    else:
        out.append("None found.")
    if unchecked:
        out += ["", "**Could not check:** " + ", ".join(unchecked)]
    out += ["", "Merge or decline upstream commits, then move `.github/upstream-baseline`. "
            "This issue is rewritten by `.github/workflows/upstream-drift.yml`."]
    return "\n".join(out) + "\n"


def update_issue(body, has_drift):
    mine = api("repos/%s/issues?state=all&creator=github-actions%%5Bbot%%5D&per_page=100" % REPO)
    issue = next((i for i in mine if MARKER in (i.get("body") or "")), None)
    if issue is None:
        if has_drift:
            api("repos/%s/issues" % REPO, {"title": TITLE, "body": body}, "POST")
        return
    heads = re.compile(r"<!-- upstream-heads: (.*?) -->")
    old = heads.search(issue["body"])
    new = heads.search(body).group(1)
    news = bool(new) and (old is None or old.group(1) != new)
    change = {"body": body}
    if news:
        change["state"] = "open"
    api("repos/%s/issues/%d" % (REPO, issue["number"]), change, "PATCH")
    if news:
        api("repos/%s/issues/%d/comments" % (REPO, issue["number"]),
            {"body": "NovaDialer has new commits; the list above is updated."}, "POST")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--issue", action="store_true")
    args = parser.parse_args()
    baseline = (ROOT / ".github/upstream-baseline").read_text().strip()
    # An upstream lookup failure raises: a red run, never a false "no drift".
    commits = upstream_commits(baseline)
    rows, unchecked = dependency_rows(ROOT)
    body = render(baseline, commits, rows, unchecked)
    print(body)
    if args.issue:
        update_issue(body, bool(commits or rows or unchecked))
    return 1 if unchecked else 0


if __name__ == "__main__":
    sys.exit(main())
