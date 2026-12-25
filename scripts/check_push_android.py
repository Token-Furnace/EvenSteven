#!/usr/bin/env python3
"""Boundary check for :feature-push-android (#19 slice 2).

The Android adapter module owns the UnifiedPush receiver, the
raise-to-foreground service and the Android-only protocol helpers. It is an
Android library that may depend only on `:feature-push`: it must never reach
into `:app` or another feature module, and the app manifest must not
re-declare the components it owns.

Source checks (always, against ROOT):
  1. feature-push-android/src/main/AndroidManifest.xml declares exactly the
     moved components: UnifiedPushReceiver and RaiseToForegroundService,
     both enabled and exported, with exactly the UnifiedPush connector
     actions (MESSAGE/UNREGISTERED/NEW_ENDPOINT/REGISTRATION_FAILED for the
     receiver, RAISE_TO_FOREGROUND for the service). The service declares no
     android:foregroundServiceType, the manifest declares no permissions,
     and its <queries> holds only the UnifiedPush distributor REGISTER
     intent.
  2. build shape: com.android.library + kotlin.android, namespace
     org.evensteven.phone.push, compileSdk 36, minSdk 33, JVM 17, no Compose.
  3. dependencies: exactly one project dependency, :feature-push.
  4. wiring: settings.gradle.kts includes :feature-push-android inside the
     !shellOnly guard; app/build.gradle.kts depends on it.
  5. ownership: UnifiedPushProtocol.kt, UnifiedPushReceiver.kt,
     RaiseToForegroundService.kt and PushNotificationManager.kt exist in the
     module and are gone from the app push package; the app manifest keeps
     its permissions, Tailscale package query and Firebase removal but
     declares no push component or UnifiedPush REGISTER query.
  6. import boundary: no Kotlin source in the module imports an app-layer
     implementation package (org.evensteven.phone.{app,data,service,ui,
     network,telecom,sip}) or EvenStevenApp itself. :feature-push contracts
     (org.evensteven.phone.push.*) and :core-model types
     (org.evensteven.phone.model.*) stay allowed.
   7. exported-component confinement (#19 slice 4): every component in the
      push module manifests (feature-push-android, feature-push-google)
      declares explicit android:exported, and no component exported=true may
      sit outside the allowlist {UnifiedPushReceiver,
      RaiseToForegroundService} (exact names) -- the Google module's own
      EvenStevenFirebaseMessagingService is the only other push-owned
      component allowed to be exported.
   8. app push package anti-resurrection (#19 slice 4): under
      app/src/main/java/org/evensteven/phone/push/ only PushAppAdapters.kt
      may exist; resurrected push implementation files FAIL.
   9. app core-path import boundary (#19 slice 4, ui/ added #19 adoption): no
      Kotlin source under an app core path (service, data, network, telecom,
      sip, ui packages) may import an implementation push type
      (PushNotificationManager, UnifiedPushProtocol, UnifiedPushReceiver,
      RaiseToForegroundService classes, or org.evensteven.phone.push.*
      wildcards). The composition root (EvenStevenApp) and the push adapters
      package itself keep their legitimate references; :feature-push contracts
      stay allowed there (the settings UI legitimately uses PushMode /
      PushConfigHelper).
  10. app core-path property access (#19 adoption): no core-path source may
      touch the manager by member access (`pushNotificationManager.`), which
      the type-token import scan cannot see when reached through the app
      instance without an import line. Comments, string and char literals
      are masked (a Kotlin char literal '"' must not flip the masker,
      ccpump defect on #739); the adapters package and the composition root
      are outside the scanned packages, and both java/ and kotlin/ source
      roots are scanned (review ruling 2 on #739).

Merged-manifest check (--merged-manifest PATH, run by Android CI after the
release assembly):
  Android CI already reviews the merged release manifest with
  scripts/check_play_manifest.py. This script adds the push-owned
  assertions on the same file
  (app/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml):
  exactly one receiver and one service whose names start with
  org.evensteven.phone.push., with the source attributes and action sets,
  no foreground-service type on the raise service, the UnifiedPush REGISTER
  query and the Tailscale package query both surviving the merge, and the
  Linphone Firebase service still removed. Components are filtered by that
  package prefix so the smsRoleProof flavor's legitimately exported SMS
  receivers never trip the assertions. CI repeats the same assertions on the
  smsRoleProofDebug merged manifest after the existing flavor build
  (app/build/intermediates/merged_manifest/smsRoleProofDebug/
  processSmsRoleProofDebugMainManifest/AndroidManifest.xml); no build was
  added for it -- the flavor build already happens in CI (#19 slice 4).

Usage: python3 scripts/check_push_android.py [ROOT] [--merged-manifest PATH]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = "{http://schemas.android.com/apk/res/android}"
MODULE = Path("feature-push-android")
MANIFEST = MODULE / "src/main/AndroidManifest.xml"
BUILD = MODULE / "build.gradle.kts"
SRC = MODULE / "src/main/java/org/evensteven/phone/push"
APP_PUSH = Path("app/src/main/java/org/evensteven/phone/push")
APP_MANIFEST = Path("app/src/main/AndroidManifest.xml")
NAMESPACE = "org.evensteven.phone.push"
RECEIVER = NAMESPACE + ".UnifiedPushReceiver"
SERVICE = NAMESPACE + ".RaiseToForegroundService"
FIREBASE_SERVICE = "org.linphone.core.tools.firebase.FirebaseMessaging"
# The Google module's own FCM receive service (#670 checker fix): it
# legitimately merges into the app manifest in the -PgooglePush variant from
# its owner module, so the merged check must not flag it; every other
# FirebaseMessaging service must still fail.
OWNER_FCM_SERVICE = "org.evensteven.phone.googlepush.EvenStevenFirebaseMessagingService"
REGISTER_ACTION = "org.unifiedpush.android.distributor.REGISTER"
TAILSCALE_PACKAGE = "com.tailscale.ipn"
RECEIVER_ACTIONS = {
    "org.unifiedpush.android.connector.MESSAGE",
    "org.unifiedpush.android.connector.UNREGISTERED",
    "org.unifiedpush.android.connector.NEW_ENDPOINT",
    "org.unifiedpush.android.connector.REGISTRATION_FAILED",
}
SERVICE_ACTIONS = {"org.unifiedpush.android.connector.RAISE_TO_FOREGROUND"}
MOVED = (
    "UnifiedPushProtocol.kt",
    "UnifiedPushReceiver.kt",
    "RaiseToForegroundService.kt",
    "PushNotificationManager.kt",
)
COMPONENT_TAGS = ("activity", "service", "receiver", "provider")
CONFINEMENT_TAGS = COMPONENT_TAGS + ("activity-alias",)
PROJECT_DEP = re.compile(
    r'project\s*\(\s*(?:path\s*=\s*)?"([^"]+)"(?:\s*,\s*[^)]*)?\s*\)')
# Push-owned module manifests (#19 slice 4 exported-component confinement).
PUSH_MODULE_MANIFESTS = (
    "feature-push-android/src/main/AndroidManifest.xml",
    "feature-push-google/src/main/AndroidManifest.xml",
)
ALLOWED_EXPORTED = {RECEIVER, SERVICE, OWNER_FCM_SERVICE}
# Implementation push types that only :feature-push-android may own; app core
# paths must never import them (#19 slice 4).
IMPLEMENTATION_PUSH_TYPES = (
    "PushNotificationManager",
    "UnifiedPushProtocol",
    "UnifiedPushReceiver",
    "RaiseToForegroundService",
)
CORE_PATH_PACKAGES = ("service", "data", "network", "telecom", "sip", "ui")
# Member-access token of the manager singleton (`pushNotificationManager.`)
# outside the adapters/composition root inside a core-path package. The
# type-token import scan misses a bare member access reached through the app
# instance (no import line for the type), so this rule scans the token.
PROPERTY_ACCESS_TOKEN = "pushNotificationManager"
# App-layer implementation packages (and the Application singleton) the
# adapter module must never reach into. :feature-push contracts live in
# org.evensteven.phone.push and :core-model types in org.evensteven.phone.model.
FORBIDDEN_IMPORT_PREFIXES = (
    "org.evensteven.phone.app.",
    "org.evensteven.phone.data.",
    "org.evensteven.phone.service.",
    "org.evensteven.phone.ui.",
    "org.evensteven.phone.network.",
    "org.evensteven.phone.telecom.",
    "org.evensteven.phone.sip.",
)
FORBIDDEN_IMPORTS = {"org.evensteven.phone.EvenStevenApp"}
IMPORT = re.compile(
    r"^\s*import\s+([\w.]+(?:\.\*)?)\s*(?:as\s+[\w.]+)?\s*;?\s*(?://.*)?$")


def _parse(path, out, label):
    try:
        return ET.parse(path).getroot()
    except (ET.ParseError, OSError) as exc:
        out.append(f"{label}: unreadable or unparsable manifest {path}: {exc}")
        return None


def _actions(node):
    return {
        action.get(ANDROID + "name")
        for action in node.findall("intent-filter/action")
        if action.get(ANDROID + "name")
    }


def _intent_actions(intent):
    return {
        action.get(ANDROID + "name")
        for action in intent.findall("action")
        if action.get(ANDROID + "name")
    }


def _components(app, tag):
    return app.findall(tag) if app is not None else []


def _is_push_component(name):
    # Source app manifests may use the relative ".push." form; merged
    # manifests are always fully qualified.
    return name.startswith(NAMESPACE + ".") or name.startswith(".push.")


def _check_component(node, name, actions, out, *, source):
    label = f"manifest component {name}"
    if node.get(ANDROID + "name") != name:
        out.append(f"{label}: unexpected name {node.get(ANDROID + 'name')!r}")
    if node.get(ANDROID + "exported") != "true":
        out.append(f"{label}: must be exported=true")
    enabled = node.get(ANDROID + "enabled")
    if (source and enabled != "true") or (not source and enabled not in (None, "true")):
        out.append(f"{label}: must be enabled (got {enabled!r})")
    if _actions(node) != actions:
        out.append(
            f"{label}: action set {sorted(_actions(node))} != {sorted(actions)}"
        )
    if node.get(ANDROID + "permission"):
        out.append(f"{label}: must not declare an android:permission")
    if node.get(ANDROID + "foregroundServiceType"):
        out.append(f"{label}: must not declare android:foregroundServiceType")


def _check_source_manifest(root):
    out = []
    path = root / MANIFEST
    if not path.is_file():
        return [f"missing {MANIFEST}"]
    tree = _parse(path, out, MANIFEST.as_posix())
    if tree is None:
        return out

    names = []
    for tag in COMPONENT_TAGS:
        for node in tree.iter(tag):
            names.append(node.get(ANDROID + "name"))
    if sorted(filter(None, names)) != sorted([RECEIVER, SERVICE]):
        out.append(
            f"{MANIFEST}: expected exactly [{RECEIVER}, {SERVICE}], got {names}"
        )

    app = tree.find("application")
    receivers = [n for n in _components(app, "receiver")
                 if n.get(ANDROID + "name") == RECEIVER]
    services = [n for n in _components(app, "service")
                if n.get(ANDROID + "name") == SERVICE]
    if len(receivers) != 1:
        out.append(f"{MANIFEST}: expected exactly one {RECEIVER} receiver")
    else:
        _check_component(receivers[0], RECEIVER, RECEIVER_ACTIONS, out, source=True)
    if len(services) != 1:
        out.append(f"{MANIFEST}: expected exactly one {SERVICE} service")
    else:
        _check_component(services[0], SERVICE, SERVICE_ACTIONS, out, source=True)

    permissions = [n for n in tree if n.tag.startswith("uses-permission")]
    if permissions:
        out.append(f"{MANIFEST}: library manifests must declare no permissions")

    queries = tree.findall("queries")
    if len(queries) != 1:
        out.append(f"{MANIFEST}: expected exactly one <queries> block")
    else:
        children = list(queries[0])
        intents = [c for c in children if c.tag == "intent"]
        if len(intents) != 1 or len(children) != 1:
            out.append(
                f"{MANIFEST}: <queries> must hold only the UnifiedPush REGISTER intent"
            )
        elif _intent_actions(intents[0]) != {REGISTER_ACTION}:
            out.append(
                f"{MANIFEST}: <queries> intent actions {sorted(_intent_actions(intents[0]))} "
                f"!= {sorted({REGISTER_ACTION})}"
            )
    return out


def _dependencies_block(build_text):
    start = build_text.find("dependencies {")
    if start < 0:
        return ""
    depth = 0
    for index in range(start, len(build_text)):
        if build_text[index] == "{":
            depth += 1
        elif build_text[index] == "}":
            depth -= 1
            if depth == 0:
                return build_text[start:index + 1]
    return build_text[start:]


def _check_build(root):
    out = []
    path = root / BUILD
    if not path.is_file():
        return [f"missing {BUILD}"]
    text = path.read_text(encoding="utf-8", errors="replace")
    for required in (
        "alias(libs.plugins.android.library)",
        "alias(libs.plugins.kotlin.android)",
        'namespace = "org.evensteven.phone.push"',
        "compileSdk = 36",
        "minSdk = 33",
    ):
        if required not in text:
            out.append(f"{BUILD}: missing {required!r}")
    if "JvmTarget.JVM_17" not in text:
        out.append(f"{BUILD}: must target JVM 17")
    lowered = text.lower()
    for forbidden in ("compose", "com.android.application", "linphone"):
        if forbidden in lowered:
            out.append(f"{BUILD}: forbidden build token {forbidden!r}")

    deps = _dependencies_block(text)
    code = strip_kts_comments(text)
    project_deps = PROJECT_DEP.findall(code)
    if project_deps != [":feature-push"]:
        out.append(
            f"{BUILD}: project dependencies {project_deps} != [':feature-push']"
        )
    code_deps = _dependencies_block(code)
    # Test-scoped junit is allowed (it never ships in the AAR/APK); any
    # other test dependency - project smuggling, other coordinates, or
    # androidTest scope - still fails the boundary (v1.2.0 J2).
    test_deps = re.findall(r"testImplementation\s*\(([^)]*)\)", code_deps)
    if any(d.strip() != "libs.junit" for d in test_deps) or "androidTestImplementation" in code_deps:
        out.append(f"{BUILD}: unexpected test dependency in the adapter module")
    return out


def _mask_kts_strings_comments(text):
    """Blank // and /* */ comments plus string and char-literal contents,
    preserving offsets and newlines (for brace matching and line-aligned
    scans). A Kotlin char literal such as '"' must not flip the string
    state and blank the rest of the file (ccpump defect on #739), so '...'
    is a quoted region too, honouring \\' and \\\\ escapes; /* */ block
    comments are masked as well (noted gap on #739)."""
    out = list(text)
    i, n = 0, len(text)
    while i < n:
        if text.startswith("//", i):
            while i < n and text[i] != "\n":
                out[i] = " "
                i += 1
        elif text.startswith("/*", i):
            out[i] = " "
            if i + 1 < n:
                out[i + 1] = " "
            i += 2
            while i < n:
                if text[i] == "*" and i + 1 < n and text[i + 1] == "/":
                    out[i] = " "
                    out[i + 1] = " "
                    i += 2
                    break
                if text[i] != "\n":
                    out[i] = " "
                i += 1
        elif text[i] in ('"', "'"):
            quote = text[i]
            out[i] = " "
            i += 1
            while i < n and text[i] != quote:
                if text[i] == "\\" and i + 1 < n:
                    out[i] = " "
                    i += 1
                if i < n and text[i] != "\n":
                    out[i] = " "
                i += 1
            if i < n:
                out[i] = " "
                i += 1
        else:
            i += 1
    return "".join(out)


def _check_wiring(root):
    out = []
    settings_path = root / "settings.gradle.kts"
    settings = settings_path.read_text(encoding="utf-8", errors="replace") \
        if settings_path.is_file() else ""
    settings_code = strip_kts_comments(settings)
    include = settings_code.find('include(":feature-push-android")')
    if include < 0:
        out.append("settings.gradle.kts: missing :feature-push-android include")
    else:
        # The include must sit inside the exact negated shellOnly guard block
        # (brace-matched): substring order alone would pass an include moved
        # after the block or an inverted condition (ccpump defect on #562).
        guard_line = 'if (!providers.gradleProperty("shellOnly").isPresent) {'
        guard_at = settings.find(guard_line)
        inside = False
        if guard_at >= 0:
            masked = _mask_kts_strings_comments(settings)
            open_brace = masked.find("{", guard_at)
            if open_brace >= 0:
                depth = 0
                close_brace = -1
                for idx in range(open_brace, len(masked)):
                    if masked[idx] == "{":
                        depth += 1
                    elif masked[idx] == "}":
                        depth -= 1
                        if depth == 0:
                            close_brace = idx
                            break
                inside = close_brace >= 0 and open_brace < include < close_brace
        if not inside:
            out.append(
                "settings.gradle.kts: :feature-push-android must be inside the !shellOnly guard"
            )

    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or \
            'implementation(project(":feature-push-android"))' not in \
            strip_kts_comments(app_build.read_text(encoding="utf-8", errors="replace")):
        out.append(
            'app/build.gradle.kts: missing implementation(project(":feature-push-android"))'
        )
    return out


def _check_imports(root):
    out = []
    # Every source set, both java/ and kotlin/ roots (they all compile;
    # ccpump defect on #726), .kt and .java alike.
    sources = []
    for base in sorted((root / MODULE / "src").glob("*/java")) + \
            sorted((root / MODULE / "src").glob("*/kotlin")):
        sources += sorted(base.rglob("*.kt")) + sorted(base.rglob("*.java"))
    sources.sort()
    for path in sources:
        rel = path.relative_to(root).as_posix()
        text = strip_kts_comments(
            path.read_text(encoding="utf-8", errors="replace"))
        for n, line in enumerate(text.splitlines(), 1):
            match = IMPORT.match(line)
            if not match:
                continue
            name = match.group(1)
            forbidden = name in FORBIDDEN_IMPORTS or any(
                name == prefix.rstrip(".") or name.startswith(prefix)
                for prefix in FORBIDDEN_IMPORT_PREFIXES
            )
            if forbidden:
                out.append(
                    f"{rel}:{n}: forbidden app-layer import {name!r} "
                    "(:feature-push-android may use :feature-push contracts "
                    "and :core-model types only)"
                )
    return out


def _check_ownership(root):
    out = []
    for name in MOVED:
        if not (root / SRC / name).is_file():
            out.append(f"{SRC}/{name}: missing from :feature-push-android")
        if (root / APP_PUSH / name).is_file():
            out.append(f"{APP_PUSH}/{name}: moved file still in app")

    path = root / APP_MANIFEST
    if not path.is_file():
        return out + [f"missing {APP_MANIFEST}"]
    tree = _parse(path, out, APP_MANIFEST.as_posix())
    if tree is None:
        return out
    app = tree.find("application")
    for tag in COMPONENT_TAGS:
        for node in _components(app, tag):
            name = node.get(ANDROID + "name") or ""
            if _is_push_component(name):
                out.append(f"{APP_MANIFEST}: push component {name} still declared in app")
    register = [action for action in tree.iter("action")
                if action.get(ANDROID + "name") == REGISTER_ACTION]
    if register:
        out.append(f"{APP_MANIFEST}: UnifiedPush REGISTER query still declared in app")
    packages = [node.get(ANDROID + "name") for node in tree.iter("package")]
    if TAILSCALE_PACKAGE not in packages:
        out.append(f"{APP_MANIFEST}: Tailscale package query must stay in app")
    firebase = [node for node in _components(app, "service")
                if node.get(ANDROID + "name") == FIREBASE_SERVICE]
    if len(firebase) != 1 or firebase[0].get("{http://schemas.android.com/tools}node") != "remove":
        out.append(f"{APP_MANIFEST}: Firebase service removal entry must stay in app")
    # Google slice exact-set equivalent: no FCM messaging service may be
    # declared outside the module that owns it (the Linphone removal entry
    # itself excepted), in either build variant.
    TOOLS_NODE = "{http://schemas.android.com/tools}node"
    fcm = [node for node in _components(app, "service")
           if "FirebaseMessaging" in (node.get(ANDROID + "name") or "")
           and node.get(TOOLS_NODE) != "remove"]
    if fcm:
        out.append(
            f"{APP_MANIFEST}: FCM messaging service still declared in app: "
            f"{[n.get(ANDROID + 'name') for n in fcm]}"
        )
    return out


def _exported_confinement(root):
    """#19 slice 4: explicit android:exported everywhere in the push-owned
    manifests, and no exported=true component outside the allowlist."""
    out = []
    for rel in PUSH_MODULE_MANIFESTS:
        path = root / rel
        if not path.is_file():
            module_dir = root / Path(rel).parts[0]
            if module_dir.is_dir():
                out.append(f"missing {rel}")
            continue
        tree = _parse(path, out, rel)
        if tree is None:
            continue
        for tag in CONFINEMENT_TAGS:
            for node in tree.iter(tag):
                name = node.get(ANDROID + "name") or ""
                exported = node.get(ANDROID + "exported")
                if exported is None:
                    out.append(
                        f"{rel}: component {name or tag} without explicit "
                        "android:exported (#19 slice 4)"
                    )
                if exported == "true" and name not in ALLOWED_EXPORTED:
                    out.append(
                        f"{rel}: exported component {name!r} outside the "
                        "push allowlist {UnifiedPushReceiver, "
                        "RaiseToForegroundService, "
                        "EvenStevenFirebaseMessagingService} (#19 slice 4)"
                    )
    return out


def _check_app_push_package(root):
    """#19 slice 4 anti-resurrection: only PushAppAdapters.kt may live in an
    app push package (any source set)."""
    out = []
    # Both java/ and kotlin/ roots compile in this repo (ccpump defect on
    # #726): a resurrected file under kotlin/ must not slip past.
    bases = sorted((root / "app" / "src").glob(
        "*/java/org/evensteven/phone/push")) + sorted(
        (root / "app" / "src").glob("*/kotlin/org/evensteven/phone/push"))
    for base in bases:
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*")):
            if path.is_file() and path.name != "PushAppAdapters.kt":
                out.append(
                    f"{path.relative_to(root).as_posix()}: resurrected push "
                    "file outside allowlist (only PushAppAdapters.kt may "
                    "live in the app push package)"
                )
    return out


IMPLEMENTATION_IMPORT = re.compile(
    r"^\s*import\s+org\.evensteven\.phone\.push\.([\w.]*|\*)"
    r"\s*(?:as\s+[\w.]+)?\s*;?\s*(?://.*)?$"
)


def strip_kts_comments(text):
    """Blank // and /* */ comments outside strings, preserving line count."""
    out = []
    i, n = 0, len(text)
    quote = None
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if quote:
            out.append(c)
            if c == "\\" and nxt:
                out.append(nxt)
                i += 2
                continue
            if c == quote:
                quote = None
            i += 1
            continue
        if c in ("'", '"'):
            quote = c
            out.append(c)
            i += 1
        elif c == "/" and nxt == "/":
            while i < n and text[i] != "\n":
                out.append(" ")
                i += 1
        elif c == "/" and nxt == "*":
            out.append("  ")
            i += 2
            while i + 1 < n and text[i:i + 2] != "*/":
                out.append("\n" if text[i] == "\n" else " ")
                i += 1
            if i + 1 < n:
                out.append("  ")
                i += 2
        else:
            out.append(c)
            i += 1
    return "".join(out)


def _check_core_path_imports(root):
    """#19 slice 4: app core paths must not import implementation push types.

    :feature-push contracts stay allowed; the composition root
    (org.evensteven.phone root package, e.g. EvenStevenApp) and the push
    adapters package itself keep their legitimate manager/adapter references
    and are outside the scanned core-path packages. All source sets (main,
    debug, flavors, tests) are scanned; comments are stripped first so a
    commented-out import never trips and a sneaky semicolon never hides.
    """
    out = []
    for pkg in CORE_PATH_PACKAGES:
        # java/ and kotlin/ roots both compile (ccpump defect on #726).
        bases = sorted((root / "app" / "src").glob(
            "*/java/org/evensteven/phone/" + pkg)) + sorted(
            (root / "app" / "src").glob("*/kotlin/org/evensteven/phone/" + pkg))
        for base in bases:
            if not base.is_dir():
                continue
            for path in sorted(base.rglob("*.kt")) + \
                    sorted(base.rglob("*.java")):
                rel = path.relative_to(root).as_posix()
                raw = path.read_text(encoding="utf-8", errors="replace")
                text = strip_kts_comments(raw)
                # Inline scan runs on string-masked text so an FQN inside a
                # string literal never false-positives (ccpump defect on #726).
                masked = _mask_kts_strings_comments(raw)
                masked_lines = masked.splitlines()
                for n, line in enumerate(text.splitlines(), 1):
                    # Inline fully-qualified references bypass the import
                    # scan (checker finding on #726): flag implementation
                    # type names used without an import line too.
                    if not IMPLEMENTATION_IMPORT.match(line) and \
                            n - 1 < len(masked_lines):
                        for type_name in IMPLEMENTATION_PUSH_TYPES:
                            if re.search(
                                    r"\borg\.evensteven\.phone\.push\." +
                                    type_name + r"\b", masked_lines[n - 1]):
                                out.append(
                                    f"{rel}:{n}: core path references "
                                    f"implementation push type "
                                    f"org.evensteven.phone.push.{type_name} "
                                    "without import (#19 slice 4)"
                                )
                    # Import boundary per line (review ruling 1 on #739: this
                    # block must stay inside the line loop, or non-last-line
                    # imports pass silently, last-line imports repeat once per
                    # push type, and an empty file crashes on `line`).
                    match = IMPLEMENTATION_IMPORT.match(line)
                    if not match:
                        continue
                    name = match.group(1)
                    if name == "*":
                        out.append(
                            f"{rel}:{n}: core path imports implementation "
                            "push wildcard org.evensteven.phone.push.* "
                            "(#19 slice 4)"
                        )
                        continue
                    first = name.split(".")[0]
                    if first in IMPLEMENTATION_PUSH_TYPES:
                        out.append(
                            f"{rel}:{n}: core path imports implementation "
                            f"push type org.evensteven.phone.push.{first} "
                            "(#19 slice 4)"
                        )
                # File-level pass: a fully-qualified reference split across
                # lines (`org.evensteven.phone.push.` newline type name)
                # evades the per-line scan above (check finding on #19
                # adoption); whitespace including newlines may sit between
                # the module prefix and the type name. It runs on the same
                # string-masked text as the inline scan (review ruling 3 on
                # #739): a multi-line raw string must not false-positive, and
                # masking preserves offsets/newlines so line numbers stay
                # aligned with the source lines.
                for type_name in IMPLEMENTATION_PUSH_TYPES:
                    for match in re.finditer(
                            r"org\.evensteven\.phone\.push\.\s+" +
                            type_name + r"\b", masked):
                        line_no = masked.count("\n", 0, match.start()) + 1
                        out.append(
                            f"{rel}:{line_no}: core path references "
                            f"implementation push type "
                            f"org.evensteven.phone.push.{type_name} "
                            "without import (#19 slice 4, split-line)"
                        )
    return out


def _mask_strings(text):
    """Blank string and char-literal contents, preserving offsets and newlines.

    A Kotlin char literal such as '"' must not flip the string state and
    blank the rest of the file, hiding real member accesses behind it
    (ccpump defect on #739; real trigger SettingsSectionLogic.kt `it != '"'`),
    so '...' is a quoted region too, honouring \\' and \\\\ escapes."""
    out = list(text)
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if c in ('"', "'"):
            out[i] = " "
            i += 1
            while i < n and text[i] != c:
                if text[i] == "\\" and i + 1 < n:
                    out[i] = " "
                    i += 1
                if i < n and text[i] != "\n":
                    out[i] = " "
                i += 1
            if i < n:
                out[i] = " "
                i += 1
        else:
            i += 1
    return "".join(out)


def _check_core_path_property_access(root):
    """#19 adoption: core paths must not touch the manager by member access.

    `pushNotificationManager.` reached through EvenStevenApp.instance (or any
    receiver) carries no import line for the implementation type, so the
    type-token import scan cannot see it. The adapters package and the
    composition root keep their legitimate references and are outside the
    scanned core-path packages. Comments and string literals are masked first
    so a mention never trips and a sneaky string never hides.
    """
    out = []
    for pkg in CORE_PATH_PACKAGES:
        # java/ and kotlin/ roots both compile (ccpump defect on #726): the
        # member-access rule must scan both, in every source set.
        bases = sorted((root / "app" / "src").glob(
            "*/java/org/evensteven/phone/" + pkg)) + sorted(
            (root / "app" / "src").glob("*/kotlin/org/evensteven/phone/" + pkg))
        for base in bases:
            if not base.is_dir():
                continue
            for path in sorted(base.rglob("*.kt")) + sorted(base.rglob("*.java")):
                rel = path.relative_to(root).as_posix()
                text = _mask_strings(
                    strip_kts_comments(
                        path.read_text(encoding="utf-8", errors="replace")))
                # File-level scan: a member access split across lines
                # (`pushNotificationManager` newline `.startOrUpdate()`) evades
                # a per-line regex, so the token may be followed by any run of
                # whitespace (including newlines) before the dot.
                for match in re.finditer(
                        r"\b" + PROPERTY_ACCESS_TOKEN + r"\s*(?:!!\s*)?(?:\?\.|\.)",
                        text):
                    line = text.count("\n", 0, match.start()) + 1
                    out.append(
                        f"{rel}:{line}: core path pushNotificationManager "
                        "member access outside adapters/composition root "
                        "(#19 adoption)"
                    )
    return out


def merged_problems(merged_manifest):
    """Assertions on the merged release manifest; see the module docstring."""
    out = []
    path = Path(merged_manifest)
    if not path.is_file():
        return [f"merged manifest not found: {path}"]
    tree = _parse(path, out, "merged manifest")
    if tree is None:
        return out
    app = tree.find("application")
    if app is None:
        return out + ["merged manifest: missing <application>"]

    push_receivers = [n for n in _components(app, "receiver")
                      if (n.get(ANDROID + "name") or "").startswith(NAMESPACE + ".")]
    push_services = [n for n in _components(app, "service")
                     if (n.get(ANDROID + "name") or "").startswith(NAMESPACE + ".")]
    if [n.get(ANDROID + "name") for n in push_receivers] != [RECEIVER]:
        out.append(
            f"merged manifest: expected exactly one {RECEIVER}, got "
            f"{[n.get(ANDROID + 'name') for n in push_receivers]}"
        )
    else:
        _check_component(push_receivers[0], RECEIVER, RECEIVER_ACTIONS, out, source=False)
    if [n.get(ANDROID + "name") for n in push_services] != [SERVICE]:
        out.append(
            f"merged manifest: expected exactly one {SERVICE}, got "
            f"{[n.get(ANDROID + 'name') for n in push_services]}"
        )
    else:
        _check_component(push_services[0], SERVICE, SERVICE_ACTIONS, out, source=False)

    firebase = [n for n in _components(app, "service")
                if n.get(ANDROID + "name") == FIREBASE_SERVICE]
    if firebase:
        out.append(f"merged manifest: {FIREBASE_SERVICE} must stay removed")
    fcm_merged = [n for n in _components(app, "service")
                  if "FirebaseMessaging" in (n.get(ANDROID + "name") or "")
                  and n.get(ANDROID + "name") != OWNER_FCM_SERVICE]
    if fcm_merged:
        out.append(
            "merged manifest: FCM messaging service must not merge: "
            f"{[n.get(ANDROID + 'name') for n in fcm_merged]}"
        )

    intents = [a for a in tree.iter("action") if a.get(ANDROID + "name") == REGISTER_ACTION]
    if len(intents) != 1:
        out.append(
            f"merged manifest: expected one UnifiedPush REGISTER query action, "
            f"got {len(intents)}"
        )
    packages = [n.get(ANDROID + "name") for n in tree.iter("package")]
    if TAILSCALE_PACKAGE not in packages:
        out.append("merged manifest: Tailscale package query disappeared")
    return out


def problems(root):
    root = Path(root)
    return (
        _check_source_manifest(root)
        + _check_build(root)
        + _check_wiring(root)
        + _check_imports(root)
        + _check_ownership(root)
        + _exported_confinement(root)
        + _check_app_push_package(root)
        + _check_core_path_imports(root)
        + _check_core_path_property_access(root)
    )


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("root", nargs="?", default=".", metavar="ROOT")
    ap.add_argument(
        "--merged-manifest",
        metavar="PATH",
        help="merged release AndroidManifest.xml to verify after assembly",
    )
    args = ap.parse_args(argv)
    found = problems(args.root)
    if args.merged_manifest:
        found += merged_problems(args.merged_manifest)
    for line in found:
        print(line)
    print(f"push-android-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
