#!/usr/bin/env python3
"""Packaged-class guard for the engine-free cellular base (issue #12 residual).

Companion to the static Gradle dependency guard (scripts/check_dep_guard.py):
that checker proves the base *dependency graph* declares no engine artifact;
this one opens the *built* artifact and proves no engine class was packaged
anyway (transitive AAR/JAR, stale build output, opaque local .aar, ...).

Engine package roots are derived from this tree, not invented:
  * linphone: ``org/linphone/``. :engine-linphone sources import
    ``org.linphone.core.*``
    (engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt:11-25,65);
    the catalog coordinate is
    ``org.linphone:linphone-sdk-android`` (gradle/libs.versions.toml).
  * baresip: ``org/evensteven/phone/sip/baresip/``. Package declarations in
    engine-baresip/src/main/kotlin/org/evensteven/phone/sip/baresip/*.kt:1 and
    app/src/engineFull/java/org/evensteven/phone/sip/baresip/*.kt:1; native
    payloads ``libbaresip*`` (BaresipNativePort.kt:19 binds libbaresip).
  * tailscale-bridge: ``org/evensteven/tsbridge/``.
    app/src/withTailscale/java/org/evensteven/phone/network/BundledTailnetBridge.kt:4-6
    imports ``org.evensteven.tsbridge.Tsbridge``/``StatusCallback``; the Go
    module is ``org.evensteven/tsbridge`` (tailscale-bridge/go.mod) bound with
    ``-javapkg=org.evensteven`` (scripts/build-tailscale-bridge.sh:61).

SMS proof package roots are also derived from this tree (same scan, same
ceiling semantics; forbidden in the engine-free cellular base):
  * smsinbound: ``org/evensteven/smsinbound/``. Package declarations in
    sms-inbound/src/main/kotlin/org/evensteven/smsinbound/InboundSmsAssembly.kt:1
    (and other files under sms-inbound/src/main/kotlin/org/evensteven/smsinbound/).
  * smsprovider: ``org/evensteven/smsprovider/``. Package declarations in
    sms-provider/src/main/kotlin/org/evensteven/smsprovider/SmsProviderBoundary.kt:1
    and API contracts in
    feature-api/src/main/kotlin/org/evensteven/smsprovider/SmsProviderContracts.kt:1
    (same package, declared across sms-provider and feature-api).

Artifacts: anything ``zipfile`` can open - .apk/.aab/.zip/.jar/.aar. Inspected
class entries are ``.class`` entries (including nested ``classes.jar`` or
other ``.jar`` entries inside an AAR) and ``classes*.dex`` type descriptors
(APK/AAB, including ``base/dex/classes*.dex``). The DEX scan is lexical
(distinct ``L<engine-root>...;`` descriptors), the same tradeoff as
scripts/check_shell.py; there is no DEX parser here. Native payloads are only
graded for families that declare them (baresip); the general native inventory
is scripts/check_base_modules.py's job.

Ceiling: ENGINE_CEILINGS below is the explicit allowlist ceiling for the
engine-free base, 0 per family today. It is a ceiling, not a requirement:
raising it is a migration-budget decision, never a way to make a build pass.
``--ceiling FAMILY=N`` overrides one family for an experiment and
``--allow FAMILY=PREFIX`` exempts matching engine entries from the count.

Output is category counts only; class names are never printed, including on
success. On violation the offending engine package roots are listed (capped).
Exit: 0 pass, 1 over ceiling, 2 input missing/unreadable/unverifiable
(never a fake pass).

Usage:
  python3 scripts/check_packaged_classes.py [--ceiling FAMILY=N]... \
      [--allow FAMILY=PREFIX]... ARTIFACT...

CI hook: the "Verify the standalone shell" workflow step already hands the
built shell APK to scripts/check_shell.py, so the same artifact is passed to
this checker there (no new build is needed).
"""

import argparse
import io
import re
import sys
import zipfile
from pathlib import Path

# Engine/SMS-proof families with the REAL package roots of this tree. A root
# is a path prefix of a packaged class entry (jar/zip/AAR) or of a DEX type
# descriptor (APK/AAB). Native prefixes match the file basename under lib/<abi>/.
ENGINE_FAMILIES = {
    "linphone": {
        "roots": ("org/linphone/",),
        "native": (),
        "allow": (),
        "reason": "Linphone engine classes are packaged in the cellular base",
    },
    "baresip": {
        "roots": ("org/evensteven/phone/sip/baresip/",),
        "native": ("libbaresip",),
        "allow": (),
        "reason": "baresip engine/native port is packaged in the cellular base",
    },
    "tailscale-bridge": {
        "roots": ("org/evensteven/tsbridge/",),
        "native": ("libgojni",),
        "allow": (),
        "reason": "embedded Tailscale bridge is packaged in the cellular base",
    },
    # SMS proof packages (issue #12 next slice): forbidden in the engine-free
    # cellular base. Declared in sms-inbound/src/main/kotlin/org/evensteven/
    # smsinbound/InboundSmsAssembly.kt:1 (and siblings in that package).
    "smsinbound": {
        "roots": ("org/evensteven/smsinbound/",),
        "native": (),
        "allow": (),
        "reason": "SMS inbound proof classes are packaged in the cellular base",
    },
    # SMS provider proof/API package (issue #12 next slice): forbidden in the
    # engine-free cellular base. Declared in sms-provider/src/main/kotlin/
    # org/evensteven/smsprovider/SmsProviderBoundary.kt:1 and in feature-api/
    # src/main/kotlin/org/evensteven/smsprovider/SmsProviderContracts.kt:1
    # (same package, declared across sms-provider and feature-api).
    "smsprovider": {
        "roots": ("org/evensteven/smsprovider/",),
        "native": (),
        "allow": (),
        "reason": "SMS provider proof classes are packaged in the cellular base",
    },
}

# Explicit allowlist ceiling for the engine-free cellular base: maximum
# packaged engine entries per family. 0 today; a ceiling, not a requirement.
ENGINE_CEILINGS = {family: 0 for family in ENGINE_FAMILIES}

MAX_ROOT_DETAILS = 6
MAX_NESTED_JAR_DEPTH = 2
_CLASS = ".class"
_DEX = re.compile(r"(?:^|/)classes[0-9]*\.dex$")
_DESCRIPTOR_LIMIT = 200


class InputError(Exception):
    """Artifact missing/unreadable/unverifiable; maps to exit code 2."""


def _family_of_class(unit):
    for family, spec in ENGINE_FAMILIES.items():
        if unit.startswith(spec["roots"]):
            return family
    return None


def _family_of_native(entry):
    base = entry.rsplit("/", 1)[-1].lower()
    for family, spec in ENGINE_FAMILIES.items():
        if any(base.startswith(prefix) for prefix in spec["native"]):
            return family
    return None


def _dex_descriptors(text, root):
    pattern = (r"L" + re.escape(root)
               + r"[^;\x00\r\n]{0,%d};" % _DESCRIPTOR_LIMIT)
    return set(re.findall(pattern, text))


def _scan_archive(archive, stats, counters, depth=0):
    for info in archive.infolist():
        name = info.filename
        low = name.lower()
        if low.endswith(_CLASS):
            counters["class_units"] += 1
            unit = name[:-len(_CLASS)]
            family = _family_of_class(unit)
            if family:
                stats[family]["classes"].add(unit)
            continue
        if _DEX.search(low):
            counters["class_units"] += 1
            text = archive.read(info).decode("latin-1")
            for family, spec in ENGINE_FAMILIES.items():
                for root in spec["roots"]:
                    stats[family]["classes"].update(
                        _dex_descriptors(text, root))
            continue
        if low.endswith(".jar") and depth < MAX_NESTED_JAR_DEPTH:
            try:
                nested = zipfile.ZipFile(io.BytesIO(archive.read(info)))
            except zipfile.BadZipFile as exc:
                raise InputError(
                    f"unreadable nested jar {name}: {exc}") from exc
            with nested:
                _scan_archive(nested, stats, counters, depth + 1)
        family = _family_of_native(name)
        if family:
            stats[family]["native"].add(name.rsplit("/", 1)[-1])


def _root_detail(unit):
    name = unit[1:].rstrip(";") if unit.startswith("L") else unit
    if "/" in name:
        return name.rsplit("/", 1)[0] + "/"
    return name + "/"


def check(path, ceilings=None, allow=None):
    """Inspect one artifact.

    Returns {"class_units": int, "families": {family: {...}},
    "violations": [one-line reason]}. Raises InputError when the artifact is
    missing, unreadable, not a zip, or has no class entries to verify.
    """
    path = Path(path)
    if not path.exists():
        raise InputError(f"artifact not found: {path}")
    if not path.is_file():
        raise InputError(f"artifact is not a regular file: {path}")
    try:
        archive = zipfile.ZipFile(path)
    except (zipfile.BadZipFile, OSError) as exc:
        raise InputError(
            f"not a readable zip/archive: {path}: {exc}") from exc

    stats = {family: {"classes": set(), "native": set()}
             for family in ENGINE_FAMILIES}
    counters = {"class_units": 0}
    try:
        with archive:
            _scan_archive(archive, stats, counters)
    except (OSError, zipfile.BadZipFile) as exc:
        raise InputError(f"unreadable archive entry in {path}: {exc}") from exc

    if counters["class_units"] == 0 and not any(
            stats[family]["native"] for family in stats):
        raise InputError(
            "no class entries found (cannot verify engine-free packaging): "
            f"{path}")

    ceilings = dict(ENGINE_CEILINGS, **(ceilings or {}))
    allow = allow or {}
    families, violations = {}, []
    for family, spec in ENGINE_FAMILIES.items():
        allowed = tuple(spec["allow"]) + tuple(allow.get(family, ()))

        def _is_allowed(unit, _allowed=allowed):
            if unit.startswith(_allowed):
                return True
            # DEX descriptors are L<path>; — accept path-form prefixes too
            # (ccpump #813 c2-r1 defect 4).
            return unit.startswith("L") and unit.endswith(";") and unit[1:-1].startswith(_allowed)

        classes = {unit for unit in stats[family]["classes"]
                   if not _is_allowed(unit)}
        native = {unit for unit in stats[family]["native"]
                  if not _is_allowed(unit)}
        total = len(classes) + len(native)
        ceiling = ceilings.get(family, ENGINE_CEILINGS[family])
        roots = sorted({_root_detail(unit) for unit in classes}
                       | {f"native:{unit}" for unit in native})
        over = total > ceiling
        families[family] = {
            "classes": len(classes),
            "native": len(native),
            "total": total,
            "ceiling": ceiling,
            "over": over,
        }
        if over:
            shown = roots[:MAX_ROOT_DETAILS]
            extra = len(roots) - len(shown)
            detail = ", ".join(shown)
            if extra > 0:
                detail += f" (+{extra} more)"
            violations.append(
                f"{family}: {total} engine entries > ceiling {ceiling} "
                f"[{detail}] -- {spec['reason']}")
    return {
        "class_units": counters["class_units"],
        "families": families,
        "violations": violations,
    }


def _parse_ceilings(values):
    ceilings = {}
    for value in values:
        family, sep, raw = value.partition("=")
        if not sep or family not in ENGINE_FAMILIES:
            raise InputError(
                "--ceiling expects FAMILY=N for one of "
                f"{', '.join(ENGINE_FAMILIES)}: {value!r}")
        try:
            number = int(raw)
        except ValueError:
            raise InputError(f"--ceiling N must be an integer: {value!r}")
        if number < 0:
            raise InputError(f"--ceiling N must be >= 0: {value!r}")
        ceilings[family] = number
    return ceilings


def _parse_allow(values):
    allow = {}
    for value in values:
        family, sep, prefix = value.partition("=")
        if not sep or family not in ENGINE_FAMILIES or not prefix:
            raise InputError(
                "--allow expects FAMILY=PREFIX for one of "
                f"{', '.join(ENGINE_FAMILIES)}: {value!r}")
        allow.setdefault(family, []).append(prefix)
    return allow


def main(argv=None):
    parser = argparse.ArgumentParser(
        description=__doc__.splitlines()[0], allow_abbrev=False)
    parser.add_argument("--ceiling", action="append", default=[],
                        metavar="FAMILY=N",
                        help="override one engine family's ceiling")
    parser.add_argument("--allow", action="append", default=[],
                        metavar="FAMILY=PREFIX",
                        help="exempt engine entries under PREFIX from counts")
    parser.add_argument("artifacts", nargs="+", type=Path,
                        help="built APK/AAB/AAR/JAR/ZIP to inspect")
    args = parser.parse_args(argv)
    try:
        ceilings = _parse_ceilings(args.ceiling)
        allow = _parse_allow(args.allow)
    except InputError as exc:
        print(f"packaged-class-guard: ERROR {exc}", file=sys.stderr)
        return 2

    violations = errors = 0
    for artifact in args.artifacts:
        try:
            result = check(artifact, ceilings, allow)
        except InputError as exc:
            errors += 1
            print(f"packaged-class-guard: ERROR {exc}", file=sys.stderr)
            continue
        print(f"packaged-class-guard: artifact={artifact} "
              f"class_units={result['class_units']}")
        for family in ENGINE_FAMILIES:
            entry = result["families"][family]
            print(f"  {family}: {entry['classes']} class(es), "
                  f"{entry['native']} native, ceiling {entry['ceiling']}")
        for violation in result["violations"]:
            violations += 1
            print(f"VIOLATION {violation}")
    if violations:
        print(f"packaged-class-guard: FAIL {violations} engine category "
              "violation(s)")
        return 1
    if errors:
        print(f"packaged-class-guard: ERROR {errors} input problem(s)")
        return 2
    print("packaged-class-guard: PASS 0 engine entries over ceiling")
    return 0


if __name__ == "__main__":
    sys.exit(main())
