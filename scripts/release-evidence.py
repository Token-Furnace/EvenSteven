#!/usr/bin/env python3
"""Release-evidence manifest generator/verifier (issue #7, schema v1).

Stdlib only. Indexes existing evidence (artifact hashes, JUnit counts,
toolchain snapshot); it does not replace the gates that produced them.

Subcommands:
  snapshot-toolchain --out PATH [--ndk DIR] [--java PATH] [--go PATH]
  generate --dist DIR --test-results DIR --toolchain FILE
           --source-commit SHA --source-ref REF --workflow-run RUNID:ATTEMPT
           --gate K=V ... --out FILE [--generated-at ISO]
           [--bundle-splits FILE]
  verify MANIFEST --dist DIR --test-results DIR [--bundle-splits FILE]
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from datetime import datetime, timezone
from pathlib import Path

SCHEMA = "evensteven.release-evidence/v1"


def _warn(message):
    print(f"warning: {message}", file=sys.stderr)


def _sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _write_canonical_json(path, data):
    text = json.dumps(data, sort_keys=True, indent=2) + "\n"
    out = Path(path)
    if str(out.parent):
        out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(text, encoding="utf-8")


# --- toolchain snapshot -------------------------------------------------


def _runner_label():
    for name in (
        "RUNNER_LABEL",
        "RUNNER_NAME",
        "RUNNER_OS",
        "RUNNER_ENVIRONMENT",
        "IMAGEOS",
        "IMAGE_OS",
    ):
        value = os.environ.get(name)
        if value:
            return value
    return "unknown"


def _resolve_executable(value, default_name):
    """Resolve an explicit tool path/dir, or fall back to PATH lookup."""
    if value:
        candidate = Path(value).expanduser()
        if candidate.is_dir():
            nested = candidate / "bin" / default_name
            return str(nested) if nested.is_file() else None
        if candidate.is_file():
            return str(candidate)
        if "/" not in value and os.sep not in value:
            return shutil.which(value)
        return None
    return shutil.which(default_name)


def _run_version_output(executable, args):
    if not executable:
        return ""
    try:
        proc = subprocess.run(
            [executable, *args],
            capture_output=True,
            text=True,
            timeout=15,
        )
    except (OSError, subprocess.TimeoutExpired):
        return ""
    return (proc.stdout or "") + "\n" + (proc.stderr or "")


def _parse_jdk_version(output):
    match = re.search(r'version\s+"([^"]+)"', output) or re.search(
        r"version\s+(\S+)", output
    )
    if not match:
        return "unknown"
    version = match.group(1).strip().strip('"')
    parts = version.split(".")
    head = parts[0]
    if head == "1" and len(parts) > 1 and parts[1].isdigit():
        return parts[1]
    head = re.match(r"\d+", head)
    return head.group(0) if head else "unknown"


def _parse_go_version(output):
    match = re.search(r"go version\s+go([^\s]+)", output) or re.search(
        r"go version\s+([^\s]+)", output
    )
    if not match:
        return "unknown"
    version = match.group(1).strip()
    if version.startswith("go") and len(version) > 2 and version[2].isdigit():
        version = version[2:]
    return version if re.match(r"\d", version) else "unknown"


def _ndk_revision(ndk_value):
    candidate_value = ndk_value or os.environ.get("ANDROID_NDK_HOME")
    if not candidate_value:
        return None
    candidate = Path(candidate_value).expanduser()
    props = (candidate / "source.properties") if candidate.is_dir() else candidate
    try:
        text = props.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        key, sep, value = stripped.partition("=")
        if sep and key.strip() == "Pkg.Revision":
            return value.strip().strip('"').strip("'") or None
    return None


def _gradle_wrapper_path():
    candidates = [
        Path.cwd() / "gradle" / "wrapper" / "gradle-wrapper.properties",
        Path(__file__).resolve().parent.parent
        / "gradle"
        / "wrapper"
        / "gradle-wrapper.properties",
    ]
    seen = set()
    for candidate in candidates:
        key = str(candidate)
        if key in seen:
            continue
        seen.add(key)
        if candidate.is_file():
            return candidate
    return None


def _parse_gradle_version(text):
    match = re.search(r"gradle-(\d+(?:\.\d+)*)", text)
    return match.group(1) if match else None


def snapshot_toolchain(ndk=None, java=None, go=None):
    jdk = "unknown"
    java_exe = _resolve_executable(java, "java")
    if java_exe:
        jdk = _parse_jdk_version(_run_version_output(java_exe, ["-version"]))

    go_version = "unknown"
    go_exe = _resolve_executable(go, "go")
    if go_exe:
        go_version = _parse_go_version(_run_version_output(go_exe, ["version"]))

    wrapper_sha256 = None
    gradle_version = None
    wrapper = _gradle_wrapper_path()
    if wrapper is not None:
        try:
            wrapper_sha256 = _sha256_file(wrapper)
        except OSError:
            wrapper_sha256 = None
        try:
            wrapper_text = wrapper.read_text(encoding="utf-8", errors="replace")
            gradle_version = _parse_gradle_version(wrapper_text)
        except OSError:
            gradle_version = None

    return {
        "runner": _runner_label(),
        "jdk": jdk,
        "go": go_version,
        "ndk": _ndk_revision(ndk),
        "gradle_wrapper_sha256": wrapper_sha256,
        "gradle_version": gradle_version,
    }


def cmd_snapshot_toolchain(args):
    data = snapshot_toolchain(ndk=args.ndk, java=args.java, go=args.go)
    try:
        _write_canonical_json(args.out, data)
    except OSError as exc:
        print(f"error: cannot write toolchain snapshot: {exc}", file=sys.stderr)
        return 2
    return 0


# --- shared evidence collection -----------------------------------------


def _abis_present(path):
    try:
        with zipfile.ZipFile(path) as archive:
            names = archive.namelist()
    except Exception:  # BadZipFile, OSError, EOFError, etc.: not a zip
        return []
    abis = set()
    for name in names:
        parts = name.split("/")
        # APK entries are lib/<abi>/<lib>.so; AAB entries nest them
        # under base/lib/<abi>/<lib>.so. Scan any depth for the pair.
        for i in range(len(parts) - 2):
            if parts[i] == "lib" and parts[i + 1] and parts[i + 2].endswith(".so"):
                abis.add(parts[i + 1])
    return sorted(abis)


def _unsigned_signer():
    return {
        "kind": "unsigned",
        "signed": False,
        "scheme_versions": [],
        "cert_sha256": None,
        "upload_cert_sha256": None,
        "app_signing_cert_sha256": None,
    }


def _apksigner_path():
    resolved = _resolve_executable(os.environ.get("APKSIGNER"), "apksigner")
    if resolved:
        return resolved
    for env_name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        home = os.environ.get(env_name)
        if not home:
            continue
        candidates = sorted(
            p
            for p in Path(home).glob("build-tools/*/apksigner")
            if p.is_file() and not p.name.endswith(".bak")
        )
        if candidates:
            return str(candidates[-1])
    return None


def _signer_for(path):
    """Classify an APK's signer via apksigner when available.

    CI evidence collects unsigned distribution candidates, so the offline
    default remains the unsigned stub. When apksigner reports a certificate,
    the kind distinguishes test-signed packages from distribution-signed
    ones (matched against EVIDENCE_DISTRIBUTION_CERT_SHA256 when set);
    AABs have no apksigner verdict here and keep the unsigned stub.
    """
    if Path(path).suffix.lower() == ".aab":
        return _aab_signer(path)
    if Path(path).suffix.lower() != ".apk":
        return _unsigned_signer()
    exe = _apksigner_path()
    if not exe:
        return _unsigned_signer()
    out = _run_version_output(exe, ["verify", "--print-certs", str(path)])
    cert = None
    schemes = []
    for line in out.splitlines():
        if "certificate SHA-256 digest:" in line:
            cert = line.split("certificate SHA-256 digest:", 1)[1].strip()
        m = re.search(r"Verified using v(\d+) scheme.*:\s*true", line)
        if m:
            schemes.append(int(m.group(1)))
    if not cert:
        return _unsigned_signer()
    norm = re.sub(r"[^0-9a-fA-F]", "", cert).lower()
    dist = re.sub(
        r"[^0-9a-fA-F]", "", os.environ.get("EVIDENCE_DISTRIBUTION_CERT_SHA256") or ""
    ).lower()
    return {
        "kind": "distribution" if dist and dist == norm else "test-signed",
        "signed": True,
        "scheme_versions": sorted(set(schemes)),
        "cert_sha256": norm,
        "upload_cert_sha256": None,
        "app_signing_cert_sha256": None,
    }


def _normalize_cert_sha256(value):
    return re.sub(r"[^0-9a-fA-F]", "", value or "").lower() or None


def _aab_signer(path):
    """Read the JAR/upload signer of an AAB; never infer Play's app signer."""
    jarsigner = shutil.which("jarsigner")
    if not jarsigner:
        return _unsigned_signer()
    try:
        proc = subprocess.run(
            [jarsigner, "-verify", "-verbose", "-certs", str(path)],
            capture_output=True, text=True, timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired):
        return _unsigned_signer()
    output = (proc.stdout or "") + "\n" + (proc.stderr or "")
    if proc.returncode != 0 or "jar verified" not in output.lower():
        return _unsigned_signer()
    keytool = shutil.which("keytool")
    if not keytool:
        return _unsigned_signer()
    try:
        cert_proc = subprocess.run(
            [keytool, "-printcert", "-jarfile", str(path)],
            capture_output=True, text=True, timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired):
        return _unsigned_signer()
    output = (cert_proc.stdout or "") + "\n" + (cert_proc.stderr or "")
    # keytool renders the JAR signer certificate fingerprint as SHA256: ...
    match = re.search(r"SHA256:\s*((?:[0-9a-fA-F]{2}:?)+)", output)
    cert = _normalize_cert_sha256(match.group(1)) if match else None
    if cert_proc.returncode != 0 or not cert:
        return _unsigned_signer()
    pin = _normalize_cert_sha256(os.environ.get("EVIDENCE_UPLOAD_CERT_SHA256"))
    if pin and pin != cert:
        return {
            "kind": "signed",
            "signed": True,
            "scheme_versions": [],
            "cert_sha256": cert,
            "upload_cert_sha256": cert,
            "app_signing_cert_sha256": None,
        }
    return {
        "kind": "upload" if pin else "signed",
        "signed": True,
        "scheme_versions": [],
        "cert_sha256": cert,
        "upload_cert_sha256": cert if pin else None,
        # AABs are JAR-signed, not APK-signature-block signed; their
        # permanent Play app-signing identity is not embedded here.
        "app_signing_cert_sha256": None,
    }


def _parse_app_identity():
    """Application id/version from app/build.gradle.kts (issue #7 fields).

    Explicit generate args win; otherwise the repo build file is parsed so
    CI manifests always carry application id, version name and code.
    """
    identity = {"id": None, "versionName": None, "versionCode": None}
    candidates = [
        Path.cwd() / "app" / "build.gradle.kts",
        Path(__file__).resolve().parent.parent / "app" / "build.gradle.kts",
    ]
    for candidate in candidates:
        if not candidate.is_file():
            continue
        try:
            text = candidate.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        m = re.search(r'\bapplicationId\s*=\s*"([^"]+)"', text)
        if m:
            identity["id"] = m.group(1)
        m = re.search(r'\bversionName\s*=\s*"([^"]+)"', text)
        if m:
            identity["versionName"] = m.group(1)
        m = re.search(r"\bversionCode\s*=\s*(\d+)", text)
        if m:
            identity["versionCode"] = int(m.group(1))
        break
    return identity


def _collect_artifacts(dist_dir):
    dist = Path(dist_dir)
    if not dist.is_dir():
        _warn(f"dist directory not found: {dist_dir} (treating as empty)")
        return []
    artifacts = []
    try:
        entries = list(dist.iterdir())
    except OSError as exc:
        _warn(f"cannot list dist directory {dist_dir}: {exc} (treating as empty)")
        return []
    files = [
        entry
        for entry in entries
        if entry.is_file() and entry.suffix.lower() in (".apk", ".aab")
    ]
    for path in sorted(files, key=lambda entry: entry.name):
        try:
            sha256 = _sha256_file(path)
        except OSError as exc:
            _warn(f"cannot hash artifact {path}: {exc}")
            sha256 = None
        try:
            size = path.stat().st_size
        except OSError:
            size = None
        artifacts.append(
            {
                "name": path.name,
                "sha256": sha256,
                "size": size,
                "signer": _signer_for(path),
                "abis_present": _abis_present(path),
                "libraries": [],
                "native_gate": "not_checked",
            }
        )
    return artifacts


BUNDLE_SPLITS_NAME = "split-inventory.json"
NATIVE_GATE_BUNDLE_PASS = "pass_16k_bundle"


def _bundle_splits_path(dist_dir, explicit=None):
    """Explicit inventory wins; else <dist>/split-inventory.json if present."""
    if explicit:
        return Path(explicit)
    candidate = Path(dist_dir) / BUNDLE_SPLITS_NAME
    return candidate if candidate.is_file() else None


def _load_bundle_splits(dist_dir, explicit=None):
    """Load the bundle-split inventory, or None (absent/unreadable: honest)."""
    path = _bundle_splits_path(dist_dir, explicit)
    if path is None:
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        _warn(f"cannot read bundle-splits inventory {path}: {exc} (treating as absent)")
        return None
    if not isinstance(data, dict):
        _warn(f"bundle-splits inventory {path} is not a JSON object (treating as absent)")
        return None
    return data


def _bundle_sha256_of(inventory):
    if not isinstance(inventory, dict):
        return None
    sha = inventory.get("bundle_sha256")
    if not sha and isinstance(inventory.get("bundle"), dict):
        sha = inventory["bundle"].get("sha256")
    return sha or None


def _bundle_splits_pass(inventory, artifacts):
    """True only for a passing inventory bound to an artifact by SHA-256.

    Fail closed: an absent inventory, a failed verdict, an ungraded or
    failing graded split, a bad library/zipalign entry, or a bundle hash
    that matches no collected artifact all stay at the prior honest
    native_gate ("not_checked").
    """
    if not isinstance(inventory, dict) or inventory.get("verdict_ok") is not True:
        return False
    apks = inventory.get("apks")
    if not isinstance(apks, list) or not apks:
        return False
    graded = [a for a in apks if isinstance(a, dict) and a.get("status") == "graded"]
    if not graded:
        return False
    for apk in graded:
        if apk.get("ok") is False or apk.get("zipalign_ok") is False:
            return False
        for lib in apk.get("libraries") or ():
            if not isinstance(lib, dict):
                return False
            if lib.get("elf_ok") is not True or lib.get("relro_ok") is not True:
                return False
    bundle_sha = _bundle_sha256_of(inventory)
    if not bundle_sha:
        return False
    return any(a.get("sha256") == bundle_sha for a in artifacts)


def _apply_bundle_splits(inventory, artifacts):
    """Set native_gate on the artifact(s) the inventory's bundle hash names."""
    if not _bundle_splits_pass(inventory, artifacts):
        return
    bundle_sha = _bundle_sha256_of(inventory)
    for artifact in artifacts:
        if artifact.get("sha256") == bundle_sha:
            artifact["native_gate"] = NATIVE_GATE_BUNDLE_PASS


def _collect_checksum_files(dist_dir):
    dist = Path(dist_dir)
    result = {}
    for name in ("SHA256SUMS", "commit.txt"):
        candidate = dist / name
        if candidate.is_file():
            try:
                result[name] = _sha256_file(candidate)
            except OSError:
                result[name] = None
        else:
            result[name] = None
    return result


def _int_attr(element, name):
    raw = element.get(name)
    if raw is None:
        return 0
    try:
        return int(raw)
    except ValueError:
        try:
            return int(float(raw))
        except (ValueError, OverflowError):
            return 0


def _local_tag(element):
    tag = element.tag
    if not isinstance(tag, str):
        return None
    return tag.rsplit("}", 1)[-1]


def _junit_sums(test_results_dir):
    totals = {"total": 0, "failed": 0, "errors": 0, "skipped": 0}
    root = Path(test_results_dir)
    if not root.is_dir():
        _warn(
            f"test-results directory not found: {test_results_dir} "
            "(treating as empty)"
        )
        return _with_passed(totals)
    try:
        xml_files = sorted(
            entry
            for entry in root.rglob("*")
            if entry.is_file() and entry.suffix.lower() == ".xml"
        )
    except OSError as exc:
        _warn(f"cannot list test-results {test_results_dir}: {exc} (treating as empty)")
        return _with_passed(totals)
    for xml_path in xml_files:
        try:
            payload = xml_path.read_bytes()
        except OSError as exc:
            _warn(f"cannot read JUnit XML {xml_path}: {exc} (skipping)")
            continue
        # Strip NULs so UTF-16LE/BE DOCTYPEs (BOM or declared), whose
        # "<!doctype" bytes are interleaved with NULs, are caught too.
        if b"<!doctype" in payload.replace(b"\x00", b"").lower():
            # The salvaged Kotlin parser sets disallow-doctype-decl and
            # expand-entity-references=false. Reject the document rather than
            # let expat resolve entities (XXE / entity expansion).
            _warn(
                f"cannot parse JUnit XML {xml_path}: "
                "DOCTYPE is not allowed (skipping)"
            )
            continue
        try:
            document = ET.fromstring(payload)
        except (ET.ParseError, LookupError) as exc:
            _warn(f"cannot parse JUnit XML {xml_path}: {exc} (skipping)")
            continue
        # Count actual <testcase> elements: suite attributes can be truncated
        # or inflated and must not lie when nodes are present.
        for element in document.iter():
            if _local_tag(element) != "testcase":
                continue
            has_failure = False
            has_skipped = False
            has_error = False
            for child in element:
                child_tag = _local_tag(child)
                if child_tag in ("failure", "error"):
                    has_failure = True
                    if child_tag == "error":
                        has_error = True
                elif child_tag == "skipped":
                    has_skipped = True
            totals["total"] += 1
            # A testcase counts once: failure (and error) wins over skipped.
            if has_failure:
                totals["failed"] += 1
            elif has_skipped:
                totals["skipped"] += 1
            # errors stays a subset of failed for schema compatibility.
            if has_error:
                totals["errors"] += 1
        # Suites with no <testcase> nodes at all keep the old attribute
        # semantics (older fixtures emit report-only suites).
        for element in document.iter():
            if _local_tag(element) != "testsuite":
                continue
            if any(_local_tag(node) == "testcase" for node in element.iter()):
                continue
            totals["total"] += _int_attr(element, "tests")
            totals["failed"] += _int_attr(element, "failures") + _int_attr(
                element, "errors"
            )
            totals["errors"] += _int_attr(element, "errors")
            totals["skipped"] += _int_attr(element, "skipped")
    return _with_passed(totals)


def _with_passed(totals):
    result = dict(totals)
    # errors are already folded into failed; subtracting them again here
    # would double-count them.
    # Clamp: inconsistent suite attributes (fallback mode) can sum
    # failed/skipped past total; passed must never go negative.
    result["passed"] = max(0, result["total"] - result["failed"] - result["skipped"])
    return {
        "name": "gradle-jvm",
        "total": result["total"],
        "passed": result["passed"],
        "failed": result["failed"],
        "errors": result["errors"],
        "skipped": result["skipped"],
    }


# --- generate ------------------------------------------------------------


def _gate_pair(value):
    key, sep, val = value.partition("=")
    if not sep or not key:
        raise argparse.ArgumentTypeError(f"gate must be K=V, got: {value!r}")
    return (key, val)


def _parse_workflow_run(value):
    if not value:
        return None, None
    if ":" in value:
        run_id, attempt = value.rsplit(":", 1)
    else:
        run_id, attempt = value, None
    if attempt is None:
        return (run_id or None), None
    try:
        attempt_value = int(attempt)
    except ValueError:
        attempt_value = attempt
    return (run_id or None), attempt_value


def cmd_generate(args):
    toolchain = {}
    try:
        loaded = json.loads(Path(args.toolchain).read_text(encoding="utf-8"))
        toolchain = loaded
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        _warn(f"cannot read toolchain file {args.toolchain}: {exc} (using {{}})")

    run_id, run_attempt = _parse_workflow_run(args.workflow_run)
    generated_at = args.generated_at or datetime.now(timezone.utc).strftime(
        "%Y-%m-%dT%H:%M:%SZ"
    )

    artifacts = _collect_artifacts(args.dist)
    bundle_splits = _load_bundle_splits(
        args.dist, getattr(args, "bundle_splits", None)
    )
    _apply_bundle_splits(bundle_splits, artifacts)
    parsed_identity = _parse_app_identity()
    application = {
        "id": getattr(args, "application_id", None) or parsed_identity["id"],
        "versionName": getattr(args, "version_name", None)
        or parsed_identity["versionName"],
        "versionCode": getattr(args, "version_code", None)
        if getattr(args, "version_code", None) is not None
        else parsed_identity["versionCode"],
    }
    variant = getattr(args, "variant", None)
    if not variant:
        names = " ".join(a["name"] for a in artifacts)
        variant = "release" if "-release" in names else "debug" if "-debug" in names else None

    manifest = {
        "schema": SCHEMA,
        "generated_at": generated_at,
        "workflow": {
            "run_id": run_id,
            "run_attempt": run_attempt,
            "event": os.environ.get("GITHUB_EVENT_NAME") or None,
            "ref": os.environ.get("GITHUB_REF") or None,
        },
        "source": {
            "commit": args.source_commit,
            "ref": args.source_ref,
            "dirty": False,
        },
        "application": application,
        "variant": variant,
        "toolchain": toolchain,
        "artifacts": artifacts,
        "bundle_splits": bundle_splits,
        "checksum_files": _collect_checksum_files(args.dist),
        "tests": {
            "runs": [_junit_sums(args.test_results)],
            "instrumentation": "not-run",
        },
        "gates": dict(args.gate or []),
    }
    try:
        _write_canonical_json(args.out, manifest)
    except OSError as exc:
        print(f"error: cannot write manifest: {exc}", file=sys.stderr)
        return 2
    return 0


# --- verify --------------------------------------------------------------


def cmd_verify(args):
    try:
        raw = Path(args.manifest).read_text(encoding="utf-8")
        manifest = json.loads(raw)
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        print(
            f"error: cannot read manifest {args.manifest}: {exc}",
            file=sys.stderr,
        )
        return 2
    if not isinstance(manifest, dict):
        print(f"error: manifest is not a JSON object: {args.manifest}", file=sys.stderr)
        return 2

    mismatches = []

    if "schema" in manifest and manifest["schema"] != SCHEMA:
        mismatches.append(
            f"schema: manifest={manifest['schema']!r} expected={SCHEMA!r}"
        )

    expected_bundle_splits = _load_bundle_splits(
        args.dist, getattr(args, "bundle_splits", None)
    )

    manifest_artifacts = manifest.get("artifacts")
    if not isinstance(manifest_artifacts, list):
        mismatches.append("artifacts: missing or not a list in manifest")
    else:
        fresh_artifacts = _collect_artifacts(args.dist)
        _apply_bundle_splits(expected_bundle_splits, fresh_artifacts)
        recomputed = {a["name"]: a for a in fresh_artifacts}
        in_manifest = {}
        for entry in manifest_artifacts:
            if not isinstance(entry, dict) or not isinstance(entry.get("name"), str):
                mismatches.append(f"artifacts: malformed entry in manifest: {entry!r}")
                continue
            if entry["name"] in in_manifest:
                mismatches.append(f"artifacts[{entry['name']}]: duplicate in manifest")
            in_manifest[entry["name"]] = entry
        for name in sorted(in_manifest):
            if name not in recomputed:
                mismatches.append(
                    f"artifacts[{name}]: present in manifest but missing in dist"
                )
        for name in sorted(recomputed):
            if name not in in_manifest:
                mismatches.append(
                    f"artifacts[{name}]: present in dist but missing in manifest"
                )
        for name in sorted(set(in_manifest) & set(recomputed)):
            entry = in_manifest[name]
            fresh = recomputed[name]
            if name.lower().endswith(".aab"):
                pin = _normalize_cert_sha256(
                    os.environ.get("EVIDENCE_UPLOAD_CERT_SHA256")
                )
                observed = fresh.get("signer", {}).get("upload_cert_sha256")
                if pin and observed != pin:
                    mismatches.append(
                        f"artifacts[{name}].signer.upload_cert_sha256: "
                        f"manifest={observed} expected={pin}"
                    )
            for field in ("sha256", "size", "abis_present"):
                if field not in entry:
                    mismatches.append(f"artifacts[{name}].{field}: missing in manifest")
                elif entry[field] != fresh[field]:
                    mismatches.append(
                        f"artifacts[{name}].{field}: "
                        f"manifest={entry[field]!r} recomputed={fresh[field]!r}"
                    )
            # native_gate is recomputed from the bundle-split inventory;
            # pre-inventory manifests without the field stay readable.
            if "native_gate" in entry and entry["native_gate"] != fresh.get("native_gate"):
                mismatches.append(
                    f"artifacts[{name}].native_gate: "
                    f"manifest={entry['native_gate']!r} recomputed={fresh.get('native_gate')!r}"
                )

    if "bundle_splits" in manifest and manifest["bundle_splits"] != expected_bundle_splits:
        mismatches.append(
            "bundle_splits: manifest does not match the recomputed inventory"
        )

    if "checksum_files" in manifest:
        manifest_checksums = manifest["checksum_files"]
        if not isinstance(manifest_checksums, dict):
            mismatches.append("checksum_files: not an object in manifest")
        else:
            fresh_checksums = _collect_checksum_files(args.dist)
            for key in ("SHA256SUMS", "commit.txt"):
                if key not in manifest_checksums:
                    mismatches.append(f"checksum_files.{key}: missing in manifest")
                elif manifest_checksums[key] != fresh_checksums[key]:
                    mismatches.append(
                        f"checksum_files.{key}: "
                        f"manifest={manifest_checksums[key]!r} "
                        f"recomputed={fresh_checksums[key]!r}"
                    )

    if "tests" in manifest:
        manifest_tests = manifest["tests"]
        if not isinstance(manifest_tests, dict):
            mismatches.append("tests: not an object in manifest")
        else:
            runs = manifest_tests.get("runs")
            run = None
            if isinstance(runs, list):
                for entry in runs:
                    if isinstance(entry, dict) and entry.get("name") == "gradle-jvm":
                        run = entry
                        break
            if run is None:
                mismatches.append("tests.runs[gradle-jvm]: missing in manifest")
            else:
                fresh_run = _junit_sums(args.test_results)
                for field in ("total", "passed", "failed", "errors", "skipped"):
                    if field not in run:
                        mismatches.append(
                            f"tests.runs[gradle-jvm].{field}: missing in manifest"
                        )
                    elif run[field] != fresh_run[field]:
                        # Pre-#587 manifests stored failed excluding errors
                        # (same schema string). Accept that convention too;
                        # generate always writes the new one.
                        if not (
                            field == "failed"
                            and isinstance(run[field], int)
                            and not isinstance(run[field], bool)
                            and run[field]
                            == fresh_run["failed"] - fresh_run["errors"]
                        ):
                            mismatches.append(
                                f"tests.runs[gradle-jvm].{field}: "
                                f"manifest={run[field]!r} recomputed={fresh_run[field]!r}"
                            )

    commit_path = Path(args.dist) / "commit.txt"
    if commit_path.is_file():
        try:
            commit_txt = commit_path.read_text(
                encoding="utf-8", errors="replace"
            ).strip()
        except OSError as exc:
            mismatches.append(f"source.commit: cannot read commit.txt: {exc}")
        else:
            source = manifest.get("source")
            expected = source.get("commit") if isinstance(source, dict) else None
            if commit_txt != expected:
                mismatches.append(
                    f"source.commit: manifest={expected!r} commit.txt={commit_txt!r}"
                )

    if mismatches:
        for mismatch in mismatches:
            print(f"MISMATCH: {mismatch}")
        return 1
    print("OK: manifest matches dist and test-results")
    return 0


# --- CLI -----------------------------------------------------------------


def main(argv=None):
    parser = argparse.ArgumentParser(
        prog="release-evidence.py",
        description="Release-evidence manifest generator/verifier (issue #7).",
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    p_snapshot = subparsers.add_parser(
        "snapshot-toolchain", help="snapshot the build toolchain to JSON"
    )
    p_snapshot.add_argument("--out", required=True)
    p_snapshot.add_argument("--ndk", default=None)
    p_snapshot.add_argument("--java", default=None)
    p_snapshot.add_argument("--go", default=None)
    p_snapshot.set_defaults(func=cmd_snapshot_toolchain)

    p_generate = subparsers.add_parser(
        "generate", help="generate a release-evidence manifest"
    )
    p_generate.add_argument("--dist", required=True)
    p_generate.add_argument("--test-results", required=True)
    p_generate.add_argument("--toolchain", required=True)
    p_generate.add_argument("--source-commit", required=True)
    p_generate.add_argument("--source-ref", required=True)
    p_generate.add_argument("--workflow-run", required=True)
    p_generate.add_argument("--gate", action="append", type=_gate_pair, default=[])
    p_generate.add_argument("--application-id", default=None)
    p_generate.add_argument("--version-name", default=None)
    p_generate.add_argument("--version-code", type=int, default=None)
    p_generate.add_argument("--variant", default=None)
    p_generate.add_argument("--bundle-splits", default=None,
                            help="split-inventory.json (default: <dist>/split-inventory.json if present)")
    p_generate.add_argument("--out", required=True)
    p_generate.add_argument("--generated-at", default=None)
    p_generate.set_defaults(func=cmd_generate)

    p_verify = subparsers.add_parser("verify", help="verify a manifest")
    p_verify.add_argument("manifest")
    p_verify.add_argument("--dist", required=True)
    p_verify.add_argument("--test-results", required=True)
    p_verify.add_argument("--bundle-splits", default=None,
                          help="split-inventory.json (default: <dist>/split-inventory.json if present)")
    p_verify.set_defaults(func=cmd_verify)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
