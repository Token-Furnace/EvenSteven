"""Offline F-Droid recipe + CI release-policy validator (stdlib only, read-only).
Checks recipe (fdroid/org.evensteven.phone.yml) against app/build.gradle.kts,
LICENSE, .github/workflows/android-ci.yml and scripts/build-tailscale-bridge.sh
in a checkout tree. Verdict READY iff no FAIL checks; `disable:` is a WARN."""

import json
import re
import sys
from pathlib import Path


def top_scalar(text, key):
    m = re.search(rf"^{re.escape(key)}:\s*(.+?)\s*$", text, re.M)
    return m.group(1) if m else None


def build_field(text, field):
    m = re.search(rf"^\s+-?\s*{re.escape(field)}:\s*(.+?)\s*$", text, re.M)
    return m.group(1) if m else None


def validate(root):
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
    for p in (recipe_p, gradle_p, ci_p, lic_p):
        ok(f"exists:{p.relative_to(root)}", p.is_file())
    if not all(c["ok"] for c in checks):
        return {"verdict": "FAIL", "checks": checks, "warnings": warns}
    recipe = recipe_p.read_text()
    gradle = gradle_p.read_text()
    ci = ci_p.read_text()
    lic = lic_p.read_text()
    bridge = bridge_p.read_text() if bridge_p.is_file() else ""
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
    ok(
        "autoupdate_version_tags",
        top_scalar(recipe, "AutoUpdateMode") == "Version"
        and top_scalar(recipe, "UpdateCheckMode") == "Tags",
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
        "repo_is_git_wikisteven",
        top_scalar(recipe, "RepoType") == "git"
        and repo == "https://github.com/WikiSteve/EvenSteven.git",
        repo,
    )
    for k in ("SourceCode", "IssueTracker", "Changelog"):
        ok(
            f"{k.lower()}_same_owner",
            (top_scalar(recipe, k) or "").startswith(
                "https://github.com/WikiSteve/EvenSteven"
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
        "gradle_reads_fdroid_property",
        'gradleProperty("fdroidWithoutAmr")' in gradle and '== "true"' in gradle,
    )
    ok(
        "gradle_skips_amr_requirement_when_fdroid",
        "!fdroidWithoutAmr" in gradle
        and "--require-lib" in gradle
        and "libmsamr.so" in gradle,
    )
    # no forbidden prebuilt downloads in recipe build/prebuild
    ok("no_download_tools", not re.search(r"\b(curl|wget)\b", recipe))
    ok("srclibs_pinned", "go@go1.27.4" in recipe and "linphone-sdk@5.4.129" in recipe)
    ok(
        "linphone_head_pinned_and_tested",
        "8121d3ba2e0e00a3a900d2efc5f2d3e2e235d665" in recipe
        and "git rev-parse HEAD" in recipe,
    )
    # gomobile pin identical across recipe, CI, bridge script
    pins = set()
    for t in (recipe, ci, bridge):
        pins |= set(re.findall(r"gomobile@v([0-9A-Za-z.\-]+)", t))
    ok("gomobile_pin_consistent", len(pins) == 1, str(sorted(pins)))
    # gomobile records the module path, so every builder needs the same staging path.
    bridge_commands = [
        line.strip() for line in recipe.splitlines()
        if line.lstrip().startswith("- ") and "build-tailscale-bridge.sh" in line
    ]
    ok(
        "recipe_bridge_staging_reproducible",
        bridge_commands == ["- bash ../scripts/build-tailscale-bridge.sh --reproducible"],
        str(bridge_commands),
    )
    ok(
        "bridge_stage_canonical_exclusive",
        "stage=/tmp/evensteven" in bridge
        and 'mkdir -m 700 "$stage" || exit 1' in bridge
        and "trap 'rm -rf -- \"$stage\"' EXIT" in bridge
        and 'cp -R "$module" "$stage/tailscale-bridge"' in bridge,
        "stage=/tmp/evensteven + mkdir -m 700 + EXIT trap + cp -R",
    )
    # CI artifact policy: standard release requires AMR; fdroid-policy step drops it only there
    ok("ci_release_gate_requires_amr", "--require-lib libmsamr.so" in ci)
    ok("ci_fdroid_step_removes_amr", "rm -f app/src/main/jniLibs/*/libmsamr.so" in ci)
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
    }


if __name__ == "__main__":
    root = sys.argv[1] if len(sys.argv) > 1 else "."
    r = validate(root)
    print(json.dumps(r, indent=1, sort_keys=True))
    sys.exit(0 if r["verdict"] == "READY" else 1)
