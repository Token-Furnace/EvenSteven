"""Offline F-Droid recipe + CI release-policy validator (stdlib only, read-only).
Checks recipe (fdroid/org.evensteven.phone.yml) against app/build.gradle.kts,
engine-linphone/build.gradle.kts (Linphone SDK AAR excludes),
settings.gradle.kts, app/src/main/AndroidManifest.xml, LICENSE,
.github/workflows/android-ci.yml and scripts/build-tailscale-bridge.sh
in a checkout tree. Verdict READY iff no FAIL checks; `disable:` is a WARN."""

import json
import re
import subprocess
import sys
import tomllib
from pathlib import Path


def top_scalar(text, key):
    m = re.search(rf"^{re.escape(key)}:\s*(.+?)\s*$", text, re.M)
    return m.group(1) if m else None


def _comment_string_spans(text):
    """(start, end) spans of Kotlin comments (nesting-aware /* */, //) and
    string/char literals. A needle only counts when an occurrence starts
    outside every span, so commented-out or in-string excludes cannot
    satisfy the firebase/gms test (ccpump #813 c2 + bc2191e3 review)."""
    spans = []
    n = len(text)
    i = 0
    while i < n:
        ch = text[i]
        if ch == '"':
            if text.startswith('"""', i):
                j = text.find('"""', i + 3)
                j = n if j == -1 else j + 3
            else:
                j = i + 1
                while j < n:
                    if text[j] == "\\":
                        j += 2
                        continue
                    if text[j] == '"':
                        j += 1
                        break
                    j += 1
            spans.append((i, min(j, n)))
            i = j
            continue
        if ch == "'" and i + 1 < n:
            j = i + 1
            if text[j] == "\\":
                j += 2
            else:
                j += 1
            if j < n and text[j] == "'":
                spans.append((i, j + 1))
                i = j + 1
                continue
        if text.startswith("//", i):
            j = text.find("\n", i)
            j = n if j == -1 else j
            spans.append((i, j))
            i = j
            continue
        if text.startswith("/*", i):
            depth = 1
            j = i + 2
            while j < n and depth:
                if text.startswith("/*", j):
                    depth += 1
                    j += 2
                    continue
                if text.startswith("*/", j):
                    depth -= 1
                    j += 2
                    continue
                j += 1
            spans.append((i, min(j, n)))
            i = j
            continue
        i += 1
    return spans


def _needle_outside_spans(text, needle, spans):
    start = 0
    while True:
        i = text.find(needle, start)
        if i == -1:
            return False
        if not any(s <= i < e for s, e in spans):
            return True
        start = i + 1


def build_field(text, field):
    m = re.search(rf"^\s+-?\s*{re.escape(field)}:\s*(.+?)\s*$", text, re.M)
    return m.group(1) if m else None


def _source_version(gradle):
    name = re.search(r'versionName\s*=\s*"([^"]+)"', gradle)
    code = re.search(r"versionCode\s*=\s*(\d+)", gradle)
    return (name.group(1) if name else None, int(code.group(1)) if code else None)


def _git_text(root, ref, path):
    result = subprocess.run(
        ["git", "-C", str(root), "show", f"{ref}:{path}"],
        capture_output=True, text=True,
    )
    return result.stdout if result.returncode == 0 else None


def _release_baseline(root, base_ref):
    base = _git_text(root, base_ref, "app/build.gradle.kts")
    if base is None:
        return None, None, f"cannot read {base_ref}:app/build.gradle.kts"
    base_name, base_code = _source_version(base)
    if base_code is None:
        return None, None, f"cannot read versionCode at {base_ref}"
    tags = subprocess.run(
        ["git", "-C", str(root), "tag", "--list", "v*"],
        capture_output=True, text=True,
    )
    if tags.returncode != 0:
        return None, None, "cannot list release tags"
    finals = []
    for tag in tags.stdout.splitlines():
        if re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", tag):
            finals.append((tuple(map(int, tag[1:].split("."))), tag))
    last_tag = max(finals)[1] if finals else None
    tag_code = None
    if last_tag:
        tagged = _git_text(root, last_tag, "app/build.gradle.kts")
        if tagged is None:
            return None, None, f"cannot read {last_tag}:app/build.gradle.kts"
        _name, tag_code = _source_version(tagged)
        if tag_code is None:
            return None, None, f"cannot read versionCode at {last_tag}"
    return (base_name, base_code), tag_code, last_tag or "no final tag"


def validate(root, tailscale=None, release_check=False, base_ref="origin/main"):
    if tailscale not in (None, "bundled", "aarless"):
        raise ValueError(f"tailscale must be bundled|aarless|None, got {tailscale!r}")
    root = Path(root)
    checks = []
    warns = []

    def ok(name, cond, detail=""):
        checks.append({"check": name, "ok": bool(cond), "detail": detail})
        return cond

    recipe_p = root / "fdroid/org.evensteven.phone.yml"
    gradle_p = root / "app/build.gradle.kts"
    ci_p = root / ".github/workflows/android-ci.yml"
    lic_p = root / "LICENSE"
    bridge_p = root / "scripts/build-tailscale-bridge.sh"
    settings_p = root / "settings.gradle.kts"
    manifest_p = root / "app/src/main/AndroidManifest.xml"
    for p in (recipe_p, gradle_p, ci_p, lic_p, bridge_p, settings_p, manifest_p):
        ok(f"exists:{p.relative_to(root)}", p.is_file())
    if not all(c["ok"] for c in checks):
        return {"verdict": "FAIL", "checks": checks, "warnings": warns}
    recipe = recipe_p.read_text()
    # fdroid rewritemeta folds long shell commands onto continuation lines.
    # Use the same command text for semantic checks without changing the
    # canonical YAML bytes that the fork CI verifies.
    folded_recipe = re.sub(r"\n        (?=\S)", " ", recipe)
    gradle = gradle_p.read_text()
    catalog_p = root / "gradle/libs.versions.toml"
    go_mod_p = root / "tailscale-bridge/go.mod"
    module_gradle_p = root / "engine-linphone/build.gradle.kts"
    module_gradle = module_gradle_p.read_text() if module_gradle_p.is_file() else ""
    ci = ci_p.read_text()
    lic = lic_p.read_text()
    bridge = bridge_p.read_text() if bridge_p.is_file() else ""
    settings = settings_p.read_text()
    manifest = manifest_p.read_text()
    # package identity
    app_id = (re.search(r'applicationId\s*=\s*"([^"]+)"', gradle) or [None, None])[1]
    ok(
        "recipe_filename_is_application_id",
        recipe_p.name == f"{app_id}.yml",
        str(app_id),
    )
    # versions: gradle defaultConfig vs recipe build vs Current*
    gv_code = re.search(r"versionCode\s*=\s*(\d+)", gradle)
    gv_name = re.search(r'versionName\s*=\s*"([^"]+)"', gradle)
    gradle_code = gv_code.group(1) if gv_code else None
    gradle_name = gv_name.group(1) if gv_name else None
    ok("exists:gradle/libs.versions.toml", catalog_p.is_file())
    ok("exists:tailscale-bridge/go.mod", go_mod_p.is_file())
    catalog = tomllib.loads(catalog_p.read_text()) if catalog_p.is_file() else {}
    linphone_version = catalog.get("versions", {}).get("linphone")
    go_mod = go_mod_p.read_text() if go_mod_p.is_file() else ""
    go_match = re.search(r"(?m)^go ([0-9]+\.[0-9]+(?:\.[0-9]+)?)$", go_mod)
    go_version = go_match.group(1) if go_match else None
    linphone_refs = re.findall(r"(?m)^\s+- linphone-sdk@([^\s]+)$", recipe)
    aar_path_versions = re.findall(r"linphone-sdk-android/([0-9]+\.[0-9]+\.[0-9]+)", recipe)
    aar_file_versions = re.findall(r"linphone-sdk-android-([0-9]+\.[0-9]+\.[0-9]+)\.aar", recipe)
    ok(
        "linphone_build_pin_matches_catalog",
        linphone_version is not None
        and linphone_refs == [linphone_version]
        and aar_path_versions == [linphone_version]
        and aar_file_versions == [linphone_version]
        and "libs.versions.linphone.get()" in gradle,
        f"catalog={linphone_version} srclib={linphone_refs} aar_dir={aar_path_versions} aar={aar_file_versions}",
    )
    go_refs = re.findall(r"(?m)^\s+- go@go([^\s]+)$", recipe)
    ok(
        "go_build_pin_matches_module",
        go_version is not None and go_refs == [go_version]
        and f'head -n 1 ../VERSION)" = go{go_version}' in recipe,
        f"go.mod={go_version} srclib={go_refs}",
    )
    ndk_pin = build_field(recipe, "ndk")
    ok(
        "ndk_build_pin_matches_source_selection",
        ndk_pin == "27.2.12479018"
        and 'export ANDROID_NDK_HOME="$$NDK$$"' in recipe
        and 'it.startsWith("Pkg.Revision")' in gradle
        and "ndkVersion = revision" in gradle,
        f"recipe ndk={ndk_pin}",
    )
    # first (defaultConfig) occurrence only: recipe build entries
    entries = re.findall(r"versionName:\s*(\S+)\s*\n\s*versionCode:\s*(\d+)", recipe)
    ok("single_build_entry", len(entries) == 1, str(entries))
    if entries:
        ok(
            "recipe_version_matches_gradle",
            entries[0] == (gradle_name, gradle_code),
            f"{entries[0]} vs {(gradle_name, gradle_code)}",
        )
    cur_name, cur_code = (
        top_scalar(recipe, "CurrentVersion"),
        top_scalar(recipe, "CurrentVersionCode"),
    )
    ok(
        "current_version_matches_gradle",
        (cur_name, cur_code) == (gradle_name, gradle_code),
        f"{cur_name}/{cur_code}",
    )
    if release_check:
        baseline, tag_code, tag_name = _release_baseline(root, base_ref)
        ok("release_baseline_readable", baseline is not None, str(tag_name))
        if baseline is not None and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", gradle_name or ""):
            if gradle_name != baseline[0]:
                floor = max(base for base in (baseline[1], tag_code) if base is not None)
                ok(
                    "release_version_code_bumped",
                    gradle_code is not None and int(gradle_code) > floor,
                    f"candidate={gradle_code} base={baseline[1]} last_final={tag_name}:{tag_code}",
                )
                changelog = root / f"fastlane/metadata/android/en-US/changelogs/{gradle_code}.txt"
                ok("release_changelog_present", changelog.is_file(), str(changelog.relative_to(root)))
    commit_val = build_field(recipe, "commit")
    ok(
        "recipe_commit_immutable_sha",
        commit_val is not None and re.fullmatch(r"[0-9a-f]{40}", commit_val) is not None,
        str(commit_val),
    )
    ok(
        "autoupdate_version_tags",
        top_scalar(recipe, "AutoUpdateMode") == "Version"
        and top_scalar(recipe, "UpdateCheckMode")
        == r"Tags ^(v[0-9]+\.[0-9]+\.[0-9]+|v1\.2\.0-alpha\.1)$",
    )
    # UpdateCheckData actually extracts the current values from gradle
    ucd = top_scalar(recipe, "UpdateCheckData") or ""
    parts = ucd.split("|")
    ok(
        "updatecheckdata_targets_gradle",
        parts and parts[0].strip() == "app/build.gradle.kts",
        ucd,
    )

    def rx_extract(pat):
        m = re.search(pat, gradle)
        return m.group(1) if m and m.lastindex else None

    code_pat = parts[1] if len(parts) > 1 else ""
    name_pat = parts[3] if len(parts) > 3 else ""
    try:
        ok(
            "updatecheckdata_extracts_versions",
            rx_extract(code_pat) == gradle_code and rx_extract(name_pat) == gradle_name,
            f"{code_pat!r} {name_pat!r}",
        )
    except re.error:
        ok("updatecheckdata_extracts_versions", False, "bad regex")
    # license / repo consistency
    ok(
        "license_gpl3_only",
        top_scalar(recipe, "License") == "GPL-3.0-only" and "Version 3" in lic,
    )
    repo = top_scalar(recipe, "Repo") or ""
    ok(
        "repo_is_git_token_furnace",
        top_scalar(recipe, "RepoType") == "git"
        and repo == "https://github.com/Token-Furnace/EvenSteven.git",
        repo,
    )
    for k in ("SourceCode", "IssueTracker", "Changelog"):
        ok(
            f"{k.lower()}_same_owner",
            (top_scalar(recipe, k) or "").startswith(
                "https://github.com/Token-Furnace/EvenSteven"
            ),
            top_scalar(recipe, k) or "",
        )
    # AMR removal + property wiring, order-sensitive
    rm_pos = recipe.find("rm -f src/main/jniLibs/*/libmsamr.so")
    echo_pos = recipe.find("fdroidWithoutAmr=true >> ../gradle.properties")
    ok("amr_removed_in_prebuild", rm_pos >= 0)
    ok("fdroid_property_set_in_prebuild", echo_pos >= 0)
    ok("amr_removal_before_property", 0 <= rm_pos < echo_pos)
    ok(
        "fdroid_version_suffix_off",
        recipe.count("echo versionSuffix=off >> ../gradle.properties") == 1,
        "the normal F-Droid APK must use the declared versionName",
    )
    ndk_path_line = "            ndkPath = ndkHome"
    ndk_recipe_needles = [
        'grep -Fxc \'            ndkPath = ndkHome\' build.gradle.kts)" = 1',
        "sed -i '/^            ndkPath = ndkHome$/d' build.gradle.kts",
        'grep -Fxc \'            ndkPath = ndkHome\' build.gradle.kts)" = 0',
    ]
    ok(
        "fdroid_clears_ndk_path_conflict",
        all(needle in recipe for needle in ndk_recipe_needles)
        and gradle.count(ndk_path_line) == 1,
        f"guard/removal/postcondition present; source ndkPath count={gradle.count(ndk_path_line)}",
    )
    # G.729: the prebuilt plugin goes, the source-built SDK carries the codec.
    ok(
        "g729_built_from_source",
        "rm -f src/main/jniLibs/*/libmsbcg729.so" in recipe and "-DENABLE_G729=ON" in recipe,
    )
    guard = root / "linphone-patch/msbcg729/g729-payload-guard.patch"
    guard_text = guard.read_text() if guard.is_file() else ""
    submodules = recipe.find("git submodule update --init --recursive --jobs 4")
    guard_hash = recipe.find(
        "8e5af2679daef4cff32a4b23bd0826464ce36f15221a92aa6c6a870d0fa808a5  "
        "mediastreamer2/src/audiofilters/g729.c'"
    )
    guard_verify = recipe.find("| sha256sum -c -", guard_hash)
    guard_patch = recipe.find('patch --batch --forward --no-backup-if-mismatch -p1 < "$g729_guard"')
    sdk_build = recipe.find("cmake --preset=android-sdk")
    ok(
        "g729_payload_guard_applied",
        "g729_guard=$PWD/../linphone-patch/msbcg729/g729-payload-guard.patch" in recipe
        and 0 <= submodules < guard_hash < guard_verify < guard_patch < sdk_build
        and "MSBCG729Dec: dropping malformed payload" in guard_text,
        "guard the pinned decoder source before compiling the SDK",
    )
    ok(
        "gradle_reads_fdroid_property",
        'gradleProperty("fdroidWithoutAmr")' in gradle and '== "true"' in gradle,
    )
    ok(
        "fdroid_builds_have_no_npu_captions",
        re.search(r"(?m)^val npuCaptions = !engineFree && !fdroidWithoutAmr$", gradle) is not None,
        "F-Droid builds must never bundle the Qualcomm runtime files (#834)",
    )
    ok(
        "gradle_skips_amr_requirement_when_fdroid",
        "!fdroidWithoutAmr" in gradle
        and "--require-lib" in gradle
        and "libmsamr.so" in gradle,
    )
    # recipe Firebase strip, Maven redirect, Tailscale build (issue #24 F1)
    firebase_needles = [
        "rm -r liblinphone/wrappers/java/classes/org/linphone/core/tools/firebase",
        "sed -i -e '/import com.google.firebase.FirebaseApp/d' "
        "-e '/FirebaseApp.initializeApp/d' "
        "liblinphone/wrappers/java/classes/org/linphone/core/tools/PushNotificationUtils.java",
        "sed -i '/com.google.firebase/d' cmake/Android/gradle/build.gradle.cmake",
    ]
    firebase_missing = [n for n in firebase_needles if n not in folded_recipe]
    ok(
        "recipe_firebase_stripped",
        not firebase_missing,
        f"fdroid/org.evensteven.phone.yml "
        f"{len(firebase_needles) - len(firebase_missing)}/{len(firebase_needles)} "
        f"missing={firebase_missing}",
    )
    maven_url = 'url = uri("https://download.linphone.org/maven_repository/")'
    maven_recipe_needles = [
        "grep -Fq 'https://download.linphone.org/maven_repository/' "
        "../settings.gradle.kts",
        "s|^        maven {\\n            url = uri("
        '"https://download[.]linphone[.]org/maven_repository/")$|'
        "        mavenLocal {|",
    ]
    maven_recipe_missing = [n for n in maven_recipe_needles if n not in folded_recipe]
    maven_url_count = settings.count(maven_url)
    ok(
        "recipe_maven_redirect",
        not maven_recipe_missing and maven_url_count >= 1,
        f"fdroid/org.evensteven.phone.yml "
        f"{len(maven_recipe_needles) - len(maven_recipe_missing)}/"
        f"{len(maven_recipe_needles)} missing={maven_recipe_missing}; "
        f"settings.gradle.kts url count={maven_url_count} needle={maven_url!r}",
    )
    # Issue #23: recipe tailscale mode (bundled = bridge built from source;
    # aarless = -PwithoutEmbeddedTailscale=true baked into gradle.properties
    # and no bridge build). Auto = inferred from the recipe; explicit
    # --tailscale must match, and both-present is always inconsistent.
    tailscale_needle = "bash ../scripts/build-tailscale-bridge.sh"
    build_count = recipe.count(tailscale_needle)
    prop_needle = "echo withoutEmbeddedTailscale=true >> ../gradle.properties"
    prop_present = prop_needle in recipe
    if tailscale is None:
        mode = "aarless" if prop_present and not build_count else "bundled"
    else:
        mode = tailscale
    ok(
        "recipe_tailscale_mode_consistent",
        not (build_count and prop_present),
        f"bridge_builds={build_count} property={prop_present}",
    )
    ok(
        "recipe_tailscale_mode_matches",
        (mode == "bundled" and build_count >= 1 and not prop_present)
        or (mode == "aarless" and prop_present and build_count == 0),
        f"mode={mode} bridge_builds={build_count} property={prop_present}",
    )
    ok(
        "recipe_builds_tailscale",
        build_count >= 1 if mode == "bundled" else not build_count,
        f"fdroid/org.evensteven.phone.yml "
        f"count={build_count} needle={tailscale_needle!r} mode={mode}",
    )
    gradle_exclude_needles = [
        'exclude(group = "com.google.firebase")',
        'exclude(group = "com.google.android.gms")',
    ]
    # The Linphone SDK AAR moved module-side (:engine-linphone owns
    # libs.linphone.sdk and its firebase/gms excludes), so the excludes are
    # pinned on engine-linphone/build.gradle.kts, not app/build.gradle.kts.
    module_spans = _comment_string_spans(module_gradle)
    gradle_exclude_missing = [
        n for n in gradle_exclude_needles
        if not _needle_outside_spans(module_gradle, n, module_spans)
    ]
    manifest_needles = [
        'android:name="org.linphone.core.tools.firebase.FirebaseMessaging"\n'
        '            tools:node="remove" />'
    ]
    manifest_missing = [n for n in manifest_needles if n not in manifest]
    ok(
        "gradle_excludes_firebase_gms",
        not gradle_exclude_missing and not manifest_missing,
        f"engine-linphone/build.gradle.kts "
        f"{len(gradle_exclude_needles) - len(gradle_exclude_missing)}/"
        f"{len(gradle_exclude_needles)} missing={gradle_exclude_missing}; "
        f"app/src/main/AndroidManifest.xml "
        f"{len(manifest_needles) - len(manifest_missing)}/{len(manifest_needles)} "
        f"missing={manifest_missing}",
    )
    # no forbidden prebuilt downloads in recipe build/prebuild
    ok("no_download_tools", not re.search(r"\b(curl|wget)\b", recipe))
    ok(
        "srclibs_pinned",
        "linphone-sdk@5.5.52" in recipe
        and (mode == "aarless" or "go@go1.27.4" in recipe),
        f"mode={mode}",
    )
    ok(
        "linphone_head_pinned_and_tested",
        "40a0da77344ad3a25e2d71dd72154239ba4cb4fe" in recipe
        and "git rev-parse HEAD" in recipe,
    )
    log_command = re.search(
        r"(?m)^      - (cmake --build build-android --parallel 6 > "
        r"build-android/compile\.log 2>&1)\n"
        r"        (\|\| \{ (?P<status>[A-Za-z_][A-Za-z0-9_]*)=\$\?; tail -n 100 "
        r'build-android/compile\.log; exit "\$(?P=status)"; \})$',
        recipe,
    )
    ok("linphone_build_logs_bounded_on_failure", log_command is not None)
    # gomobile and gobind pins identical across recipe, CI, bridge script;
    # the two tools must stay on the same pseudo-version or the bridge
    # bind is built from mismatched halves.
    pins = set()
    for t in (recipe, ci, bridge):
        pins |= set(re.findall(r"(?:gomobile|gobind)@v([0-9A-Za-z.\-]+)", t))
    ok("gomobile_pin_consistent", len(pins) == 1, str(sorted(pins)))
    # CI artifact policy: standard release requires AMR (both the release
    # APK gate and the bundle-split gate); fdroid-policy step drops it only there
    ok(
        "ci_release_gate_requires_amr",
        ci.count("--require-lib libmsamr.so")
        + ci.count("--require-lib arm64-v8a/libmsamr.so")
        >= 2,
    )
    # Issue #5: every engine-full verify block requires liblinphone in the
    # matching form -- bare for the --abi arm64-v8a APK gates, ABI-qualified
    # for the bundle-split gates (two bare sites: captionsrelease loop,
    # verify-release-16k release APK; two qualified sites: apks bundle
    # splits, verify-release-16k bundle splits). The SMS splits the removed
    # sms-proof job verified are the normal release artifacts now (#1299
    # merge), so their gates are these. The engine-free job must require
    # neither form: engine-free drops Linphone by design, so requiring it
    # would fail a correct build.
    linphone_bare = "--require-lib liblinphone.so"
    linphone_abi = "--require-lib arm64-v8a/liblinphone.so"
    job_headers = [(m.start(), m.end()) for m in re.finditer(r"(?m)^  [a-zA-Z0-9-]+:\s*$", ci)]
    ef_span = None
    for i, (s, e) in enumerate(job_headers):
        if ci[s:e].strip().startswith("enginefree:"):
            ef_span = (s, job_headers[i + 1][0] if i + 1 < len(job_headers) else len(ci))
            break
    enginefree_block = ci[ef_span[0]:ef_span[1]] if ef_span else ""
    full_blocks = ci[:ef_span[0]] + ci[ef_span[1]:] if ef_span else ci
    ok(
        "ci_release_gate_requires_linphone",
        full_blocks.count(linphone_bare) >= 2 and full_blocks.count(linphone_abi) >= 2,
        f"engine-full bare={full_blocks.count(linphone_bare)} abi={full_blocks.count(linphone_abi)}",
    )
    ok(
        "ci_enginefree_requires_no_linphone",
        ef_span is not None
        and linphone_bare not in enginefree_block
        and linphone_abi not in enginefree_block,
        f"enginefree bare={enginefree_block.count(linphone_bare)} abi={enginefree_block.count(linphone_abi)}",
    )
    ok("ci_fdroid_step_removes_amr", "rm -f app/src/main/jniLibs/*/libmsamr.so" in ci)
    ok("ci_fdroid_checks_enforced", "python3 scripts/fdroid_checks.py . --release-check" in ci)
    ok(
        "ci_fdroid_step_sets_property",
        "-PfdroidWithoutAmr=true" in ci and "verifyRelease16kNativeInputs" in ci,
    )
    ci_rm = ci.find("rm -f app/src/main/jniLibs/*/libmsamr.so")
    ci_verify = ci.find("-PfdroidWithoutAmr=true")
    ok("ci_fdroid_removal_before_verify", 0 <= ci_rm < ci_verify)
    if build_field(recipe, "disable"):
        warns.append("build_disabled:" + build_field(recipe, "disable"))
    verdict = "READY" if all(c["ok"] for c in checks) else "FAIL"
    return {
        "verdict": verdict,
        "checks": checks,
        "warnings": warns,
        "gradle_version": [gradle_name, gradle_code],
        "application_id": app_id,
        "tailscale_mode": mode,
    }


if __name__ == "__main__":
    argv = sys.argv[1:]
    tailscale = None
    release_check = False
    base_ref = "origin/main"
    positional = []
    i = 0
    while i < len(argv):
        a = argv[i]
        if a == "--tailscale" and i + 1 < len(argv):
            tailscale = argv[i + 1]
            i += 2
            continue
        if a.startswith("--tailscale="):
            tailscale = a.split("=", 1)[1]
            i += 1
            continue
        if a == "--release-check":
            release_check = True
            i += 1
            continue
        if a == "--base-ref" and i + 1 < len(argv):
            base_ref = argv[i + 1]
            i += 2
            continue
        positional.append(a)
        i += 1
    if tailscale not in (None, "bundled", "aarless"):
        print(f"error: --tailscale must be bundled|aarless, got {tailscale!r}", file=sys.stderr)
        sys.exit(2)
    root = positional[0] if positional else "."
    r = validate(root, tailscale=tailscale, release_check=release_check, base_ref=base_ref)
    print(json.dumps(r, indent=1, sort_keys=True))
    sys.exit(0 if r["verdict"] == "READY" else 1)
