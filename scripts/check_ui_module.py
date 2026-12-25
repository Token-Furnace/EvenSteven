#!/usr/bin/env python3
"""Boundary check for :ui, the reusable main-screen UI module (#20).

:ui owns the pure presentation state, events and navigation extracted from
:app's ui package. Screens that still reach app-only packages stay in :app
until those packages move down (docs/UI-SPLIT.md); this guard pins the
module boundary so a screen slice cannot silently drag app couplings into
:ui ahead of its prerequisite moves.

Checks (hardened against adversarial bypass shapes: nested/indented
resurrection, indented imports, fully-qualified engine references without
imports, dynamic project()/apply(from:) dep injection, resource leaks,
manifest content, app/src/main/kotlin resurrection):
  1. source purity: no import (indented included) of app-only packages/
     symbols and no org.evensteven.* import outside the allowlist
     {org.evensteven.phone.model, org.evensteven.phone.ui} in ui/src/main/**/*.kt
  2. SIP-SDK/engine absence: no linphone/baresip/engine-module import or
     fully-qualified reference anywhere in ui/src/main/**/*.kt
  3. no resources: ui/src/main/res must not exist (module stays resource-free)
  4. manifest content: ui/src/main/AndroidManifest.xml must not declare
     permissions/services/receivers/activities/providers
  5. build shape: ui/build.gradle.kts declares only the seam allowlist
     project() deps (:core-model, :feature-api, :telecom-sim) literal exact,
     no dynamic project()/apply(from:), no engine artifact
  6. wiring: settings.gradle.kts includes :ui; app/build.gradle.kts
     depends on :ui (uncommented implementation line)
  7. anti-resurrection: the moved declarations are absent from app's ui
     package (java and kotlin source roots, indented/nested included,
     fun interface included)
  8. presence: each moved declaration exists in :ui
  9. anti-reintroduction: no app-side `.labelRes`/`.nameRes`/`.wordRes`
     extension or resolver fun for the de-resourced enums (comments exempt)
 10. app-only fully-qualified references: no
     org.evensteven.phone.{diagnostics,service,remote,ring,sms,i18n}.* token
     in ui/src/main/**/*.kt comment-stripped (// and /* */ string-aware)
 11. seam anti-resurrection: the seam interfaces and moved pure seam decls
     are absent from app/src/main (java and kotlin roots, indented/nested
     included, fun interface included)
 12. seam import allowlist: org.evensteven.* imports outside
     {org.evensteven.phone.model, org.evensteven.phone.ui} pass only when
     the exact fully-qualified symbol is seam-allowlisted
  13. screen-event-sink seam: migrated screens (app ui package, comment-stripped)
      carry no direct EvenStevenEvents reference; emission goes through the
      injected EvenStevenEventSinkSeam (#20 slice 4)
  14. EvenStevenApp provider seam: migrated settings-family screens (app ui
      package, comment-stripped) carry no EvenStevenApp reference; the provider
      seam impls are injected at the composition root. Hosts keep
      EvenStevenApp.instance (composition-root ownership) and are exempt:
      MainActivity.kt, incall/InCallActivity.kt, CallIntentActivity.kt,
      EmergencyFallbackActivity.kt (main-side emergency host);
      messages/MessagesTab.kt, messages/MessagesConversation.kt and the
      rebase-brought counter-join messages/CounterJoinOfferDialog.kt stay
      out-of-scope blockers this slice. Impl-object hops are banned the same
      way: any org.evensteven.phone.appseam reference in a migrated screen
      (import, fully-qualified or typealias right-hand side; hosts exempt,
      comments exempt) and any EvenStevenApp typealias anywhere in
      app/src/main (java and kotlin roots, comment-stripped), so an alias hop
      cannot route around the token ban.

Usage: python3 scripts/check_ui_module.py [--root ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

UI = Path("ui")
# Both roots compile in this repo (kotlin/ is the common one): scan both
# (ccpump #888 defect 1).
UI_SRC_ROOTS = (UI / "src/main/java", UI / "src/main/kotlin")
APP_UI_JAVA = Path("app/src/main/java/org/evensteven/phone/ui")
APP_UI_KOTLIN = Path("app/src/main/kotlin/org/evensteven/phone/ui")

ALLOWED_ORG = ("org.evensteven.phone.model", "org.evensteven.phone.ui")
FORBIDDEN_APP_ONLY = (
    "org.evensteven.phone.diagnostics",
    "org.evensteven.phone.service",
    "org.evensteven.phone.remote",
    "org.evensteven.phone.ring",
    "org.evensteven.phone.sms",
    "org.evensteven.phone.i18n",
)
FORBIDDEN_SYMBOLS = (
    "org.evensteven.phone.R",
    "org.evensteven.phone.EvenStevenApp",
    "org.evensteven.phone.BuildConfig",
)
ENGINE_MARKERS = ("linphone", "baresip", "LinphoneEngine", "BaresipEngine")

# Slice 3 seam boundary (#20): :ui now hosts the seam interfaces plus the pure
# decls moved out of app-only packages. project() deps outside this literal
# allowlist resurrect the app coupling (check 5). :telecom-sim lands with the
# slice3 integration commit (SeamNotificationTarget's cellularActionUri) and
# :feature-api carries RemoteControlSessionSeam's indicator state.
SEAM_PROJECTS = (":core-model", ":feature-api", ":telecom-sim")
# Exact fully-qualified symbols :ui seam files may import outside
# {phone.model, phone.ui} (check 12) — RemoteControlSessionSeam's indicator
# state lives in :feature-api (fakes import it too) and SeamNotificationTarget
# imports telecom-sim's cellularActionUri.
SEAM_ALLOWED_IMPORTS = (
    "org.evensteven.phone.rcseam.RcIndicatorState",
    "org.evensteven.phone.rcseam.EvenStevenPress",
    "org.evensteven.phone.rcseam.EvenStevenEvent",
    "org.evensteven.phone.rcseam.EvenStevenEventDispatcher",
    "org.evensteven.phone.rcseam.EvenStevenTextDeduper",
    "org.evensteven.remotecontrol.RemoteControlSessionIndicatorState",
    "org.evensteven.remotecontrol.EvenStevenEvent",
    "org.evensteven.remotecontrol.EvenStevenEventDispatcher",
    "org.evensteven.remotecontrol.EvenStevenTextDeduper",
    "org.evensteven.phone.telecom.cellularActionUri",
)
SEAM_IFACES = (
    "ForegroundServiceStarter",
    "CanUseFullScreenIntent",
    "MoonshineBundledFlag",
    "CallActionKeys",
    "NotificationTargetSeam",
    "RemoteControlKillSwitch",
    "RemoteControlSessionSeam",
    "EvenStevenEventSinkSeam",
    "SipAccountSeam",
    "ProviderMessagesSeam",
    "SettingsSeam",
    "PushUiSeam",
    "RingSettingsSeam",
    "CallCoordinatorSeam",
    "RemoteControlKeySeam",
    "SpamListsSeam",
    "BackupSeam",
)
# Pure decls moved into :ui alongside the seams (ring/sms/call placement/
# notification target); funs (customToneLabel, notificationTarget,
# SeamFsi.shouldShowFsiExplainer) stay movable app-side, only class/interface/
# object names are pinned.
SEAM_MOVED_DECLS = (
    "NotificationTarget",
    "CallPlacementResult",
    "Placed",
    "Blocked",
    "AccountRingSettings",
    "RingTone",
    "SystemDefault",
    "Preinstalled",
    "Custom",
    "RingAccountKeys",
    "RingPolicy",
    "RingSettingsCodec",
    "SmsRoleAction",
)
SEAM_RESURRECT_NAMES = SEAM_IFACES + SEAM_MOVED_DECLS
# Pre-existing app-side declarations that share a moved name but predate the
# move (issue #41 outcome enum) — same-name collision, not a resurrection.
SEAM_RESURRECT_EXEMPT = {
    ("app/src/main/java/org/evensteven/phone/messaging/CarrierSmsSendGateway.kt", "Blocked"),
    # #41 MessagesSimLoss.Blocked is an unrelated top-level gate verdict type
    # (same simple name as CallPlacementResult.Blocked nested in :ui).
    ("app/src/main/java/org/evensteven/phone/ui/messages/MessagesSimLoss.kt", "Blocked"),
}
APP_ONLY_FQ_RE = re.compile(
    r"(?<!\w)org\.evensteven\.phone\.(?:diagnostics|service|remote|ring|sms|i18n)"
    r"\.[A-Za-z_$][\w.$]*")

# #20 slice 6 check 14 hosts: composition-root activities keep EvenStevenApp.
# Path-exact suffixes (not basenames) so same-named files elsewhere stay scanned.
ALLOWED_HOSTS = (
    "/org/evensteven/phone/ui/MainActivity.kt",
    "/org/evensteven/phone/ui/incall/InCallActivity.kt",
    "/org/evensteven/phone/ui/CallIntentActivity.kt",
    # main-side emergency activity host (rebase base 1d2113cef chain) keeps
    # EvenStevenApp.instance.callCoordinator as composition-root ownership.
    "/org/evensteven/phone/ui/EmergencyFallbackActivity.kt",
)

# #20 slice 6 check 14 out-of-scope blockers this slice: main-side screens that
# keep direct EvenStevenApp uses outside the settings-family cut. Path-exact
# suffixes so same-named files elsewhere stay scanned. CounterJoinOfferDialog
# is the rebase-brought main-side counter-join #747 blocker (messages family,
# the slice-7 cut) exempted beside MessagesTab/MessagesConversation so the
# clean-tree check passes after the slice5-ship rebase.
OUT_OF_SCOPE_SCREENS = (
    "/messages/MessagesTab.kt",
    "/messages/MessagesConversation.kt",
    "/messages/CounterJoinOfferDialog.kt",
)

MOVED = {
    "MainNavigationState.kt": (
        "MainTab", "RecentsFilter", "PendingLinePick", "MainFabAction",
        "MainNavigationState", "MainNavigationDefaults",
    ),
    "MainIntentRouting.kt": (
        "IncomingIntentEvent", "MainIntentSnapshot", "MainIntentRoute",
        "MainIntentRouter",
    ),
    "MainShellFeatureBoundaries.kt": ("MainShellPlan", "MainShellFeatureBoundaries"),
    "MainPermissionDecisions.kt": ("MainPermissionDecisions",),
    "contacts/ContactActions.kt": (
        "ContactEditAction", "SmsAction", "CopyNumberAction", "FavoriteAction",
        "ContactActionMapping",
    ),
    "contacts/ContactCardPresentation.kt": (
        "ContactEditMode", "ContactLineKind", "ContactLineOption",
        "ContactHistoryEntry", "ContactCardUiState", "ContactHistoryLookup",
        "ContactCardPresentation",
    ),
    "contacts/ContactDirectoryState.kt": ("ContactDirectoryState",),
    "incall/InCallEventSites.kt": ("InCallEventSites", "InCallTags"),
}

DECL_RE = re.compile(
    r"(?m)^[ \t]*(?:public |internal |private )?(?:data |enum |sealed |fun )?"
    r"(?:class|interface|object) (\w+)\b")


def kt_files(root):
    root = Path(root)
    out = []
    for d in UI_SRC_ROOTS:
        base = root / d
        if base.is_dir():
            out += sorted(base.rglob("*.kt"))
    return out


def _strip_line_comment(line):
    """Line with any // trailing comment blanked (string-literal aware)."""
    in_str = False
    i = 0
    while i < len(line):
        c = line[i]
        if in_str:
            if c == "\\":
                i += 2
                continue
            if c == '"':
                in_str = False
        elif c == '"':
            in_str = True
        elif line.startswith("//", i):
            return line[:i]
        i += 1
    return line


def _strip_block_comments(text):
    """/* */ regions blanked string-aware; newlines kept so line numbers hold."""
    out = []
    i = 0
    n = len(text)
    in_str = False
    while i < n:
        c = text[i]
        if in_str:
            out.append(c)
            if c == "\\":
                if i + 1 < n:
                    out.append(text[i + 1])
                    i += 2
                    continue
            elif c == '"':
                in_str = False
            i += 1
            continue
        if c == '"':
            in_str = True
            out.append(c)
            i += 1
            continue
        if text.startswith("/*", i):
            j = text.find("*/", i + 2)
            end = n if j == -1 else j + 2
            out.append("".join(ch if ch == "\n" else " " for ch in text[i:end]))
            i = end
            continue
        out.append(c)
        i += 1
    return "".join(out)


def problems(root):
    root = Path(root)
    out = []

    # 1+2 source purity and SIP-SDK absence in ui/src/main (indented imports)
    for p in kt_files(root):
        text = p.read_text(encoding="utf-8", errors="replace")
        rel = str(p.relative_to(root))
        for m in re.finditer(r"(?m)^[ \t]*import (.+)$", text):
            imp = m.group(1).rstrip(";").strip()
            base = imp.split(" as ")[0].strip()
            if base.startswith(FORBIDDEN_APP_ONLY):
                out.append(f"{rel}: import of app-only package {base!r}")
            if base in FORBIDDEN_SYMBOLS:
                out.append(f"{rel}: import of app-only symbol {base!r}")
            # 12 seam import allowlist: org.evensteven.* outside
            # {phone.model,phone.ui} passes only for exact seam-allowlisted
            # fully-qualified symbols (:feature-api indicator state).
            if (
                base.startswith("org.evensteven.")
                and not base.startswith(ALLOWED_ORG)
                and base not in SEAM_ALLOWED_IMPORTS
            ):
                out.append(f"{rel}: org.evensteven import outside allowlist {base!r}")
        low = text.lower()
        for marker in ENGINE_MARKERS:
            if marker.lower() in low:
                out.append(f"{rel}: SIP-SDK/engine reference {marker!r}")

    # 3 no resources
    res = root / UI / "src/main/res"
    if res.is_dir():
        out.append("ui/src/main/res exists: :ui must stay resource-free")

    # 4 manifest content
    manifest = root / UI / "src/main/AndroidManifest.xml"
    if manifest.is_file():
        mtext = manifest.read_text(encoding="utf-8", errors="replace")
        for tag in ("uses-permission", "<service", "<receiver", "<activity", "<provider", "<application"):
            if tag in mtext:
                out.append(f"ui/src/main/AndroidManifest.xml declares {tag}")

    # 5 build shape
    build = root / UI / "build.gradle.kts"
    if not build.is_file():
        out.append("missing ui/build.gradle.kts")
    else:
        btext = build.read_text(encoding="utf-8")
        projects = re.findall(r'project\(\s*"([^"]+)"\s*\)', btext)
        for pr in projects:
            if pr not in SEAM_PROJECTS:
                out.append(f"ui/build.gradle.kts: project dep outside allowlist {pr}")
        if re.search(r"project\(\s*[A-Za-z_$]", btext):
            out.append("ui/build.gradle.kts: dynamic project() dep")
        if re.search(r"(?m)^[ \t]*apply\s*\(", btext):
            out.append("ui/build.gradle.kts: apply(from:) dep injection")
        if re.search(r"linphone|baresip", btext, re.I):
            out.append("ui/build.gradle.kts: engine artifact declared")

    # 6 wiring
    settings = root / "settings.gradle.kts"
    stext = settings.read_text(encoding="utf-8") if settings.is_file() else ""
    if not re.search(r'(?m)^[ \t]*include\([^)]*":ui"', stext):
        out.append("settings.gradle.kts: :ui not included")
    appbuild = root / "app/build.gradle.kts"
    atext = appbuild.read_text(encoding="utf-8") if appbuild.is_file() else ""
    if not re.search(r'(?m)^[ \t]*implementation\(project\(":ui"\)\)', atext):
        out.append("app/build.gradle.kts: :ui dependency missing")

    # 7 anti-resurrection in app's ui package (java + kotlin roots, nested)
    for appui in (root / APP_UI_JAVA, root / APP_UI_KOTLIN):
        resurrect = []
        if appui.is_dir():
            for p in appui.rglob("*.kt"):
                text = p.read_text(encoding="utf-8", errors="replace")
                for names in MOVED.values():
                    for name in names:
                        if re.search(
                            r"(?m)^[ \t]*(?:public |internal |private )?(?:data |enum |sealed |fun )?"
                            r"(?:class|interface|object) " + re.escape(name) + r"\b",
                            text,
                        ):
                            resurrect.append(
                                f"{p.relative_to(root)}: moved declaration {name!r} resurrected")
        out += resurrect[:20]

    # 8 presence in :ui
    home = root / UI / "src/main/java/org/evensteven/phone/ui"
    for fname, names in MOVED.items():
        path = home / fname
        if not path.is_file():
            out.append(f"ui/src/main/java/org/evensteven/phone/ui/{fname}: missing home file")
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        for name in names:
            if not re.search(r"(?m)\b" + re.escape(name) + r"\b", text):
                out.append(f"{fname}: missing declaration {name!r}")

    # 9 anti-reintroduction of the de-resourced labelRes extensions (#20 slice 2):
    # the shared enums now carry a de-resourced labelKey in their home module and
    # app-side resolvers (model/LabelRes.kt) map key -> R.string. Reintroducing an
    # app-side `.labelRes`/`.nameRes`/`.wordRes` extension property or function for
    # those enums recreates the app-only coupling that blocks the :ui screen moves.
    app_main = root / "app/src/main"
    for p in sorted(app_main.rglob("*.kt")):
        text = p.read_text(encoding="utf-8", errors="replace")
        rel = str(p.relative_to(root))
        if rel.endswith("model/LabelRes.kt"):
            continue
        for n, line in enumerate(text.splitlines(), 1):
            # Strip // trailing comments (string-aware enough for label
            # lines) so comments mentioning old names stay clean, and
            # exempt only the FailureCategory.labelRes occurrence itself —
            # not the whole line (ccpump #892 c3 defect 2).
            code = _strip_line_comment(line)
            probe = code.replace("FailureCategory.labelRes", "")
            if re.search(r"(?m)\.(labelRes|nameRes|wordRes)\b", probe):
                out.append(f"{rel}:{n}: app-side labelRes/nameRes/wordRes reintroduction: {line.strip()[:120]}")
            # Tolerate any Kotlin modifier/annotation prefix before fun
            # (suspend/override/protected/tailrec/inline/@StringRes ...)
            # (ccpump #892 c3 defect 1).
            if re.search(r"(?m)^[ \t]*(?:@\w+(?:\([^)]*\))?[ \t]*)*(?:(?:public|private|internal|protected|override|suspend|tailrec|inline|operator|external|infix)[ \t]+)*fun[ \t]+(?:[A-Za-z_][\w.<>, ?]*\.)?\w*(LabelRes|NameRes|WordRes)\w*\(", code):
                out.append(f"{rel}:{n}: app-side *LabelRes/*NameRes/*WordRes resolver-function reintroduction: {line.strip()[:120]}")
            if re.search(r"(?m)\b(callLogPresentationLabelRes|recentsDirectionWordRes|recentsResultWordRes)\s*\(", code):
                out.append(f"{rel}:{n}: removed label-mapper function still called: {line.strip()[:120]}")

    # 10 app-only fully-qualified references in ui/src/main (comment-stripped):
    # an FQ token of an app-only package couples :ui to app-only code even
    # without an import; // and /* */ comments (KDoc links included) stay exempt.
    for p in kt_files(root):
        text = p.read_text(encoding="utf-8", errors="replace")
        rel = str(p.relative_to(root))
        stripped = _strip_block_comments(text)
        for n, line in enumerate(stripped.splitlines(), 1):
            code = _strip_line_comment(line)
            for m in APP_ONLY_FQ_RE.finditer(code):
                out.append(f"{rel}:{n}: app-only fully-qualified reference {m.group(0)!r}")

    # 11 seam anti-resurrection app-side: the seam interfaces (:ui hosts them
    # now) plus the pure decls moved with them must not come back anywhere in
    # app/src/main (java and kotlin roots, indented/nested included). funs
    # (customToneLabel, notificationTarget, SeamFsi.shouldShowFsiExplainer)
    # stay movable app-side; only class/interface/object names are pinned.
    seam_resurrect = []
    for seamroot in (root / "app/src/main/java", root / "app/src/main/kotlin"):
        if not seamroot.is_dir():
            continue
        for p in sorted(seamroot.rglob("*.kt")):
            text = p.read_text(encoding="utf-8", errors="replace")
            rel = str(p.relative_to(root))
            for m in DECL_RE.finditer(text):
                name = m.group(1)
                if name in SEAM_RESURRECT_NAMES and (rel, name) not in SEAM_RESURRECT_EXEMPT:
                    seam_resurrect.append(
                        f"{rel}: moved declaration {name!r} resurrected app-side")
    out += seam_resurrect[:20]

    # 13 screen-event-sink seam (#20 slice 4): the migrated screens emit only
    # through the injected EvenStevenEventSinkSeam; a direct EvenStevenEvents
    # reference (import, fully-qualified or simple name, comment-stripped so
    # KDoc stays exempt) resurrects the app-only diagnostics coupling that
    # blocks the :ui screen moves. App-side callers outside the ui screens
    # keep direct calls and are not scanned.
    events_refs = []
    events_token = re.compile(r"(?<!\w)EvenStevenEvents(?!\w)")
    for appui in (root / APP_UI_JAVA, root / APP_UI_KOTLIN):
        if not appui.is_dir():
            continue
        for p in sorted(appui.rglob("*.kt")):
            text = p.read_text(encoding="utf-8", errors="replace")
            rel = str(p.relative_to(root))
            stripped = _strip_block_comments(text)
            for n, line in enumerate(stripped.splitlines(), 1):
                code = _strip_line_comment(line)
                if events_token.search(code):
                    events_refs.append(
                        f"{rel}:{n}: direct EvenStevenEvents reference in migrated screen: {line.strip()[:120]}")
    out += events_refs[:20]

    # 14 EvenStevenApp provider seam (#20 slice 6): the settings-family screens
    # reach providers only through the injected seams; a direct EvenStevenApp
    # reference (import, fully-qualified or simple name, comment-stripped so
    # KDoc stays exempt) resurrects the app coupling this slice cuts. Hosts
    # keep EvenStevenApp.instance (composition root) and are exempt; the
    # out-of-scope MessagesTab blocker is exempt this slice.
    app_refs = []
    app_token = re.compile(r"(?<!\w)EvenStevenApp(?!\w)")
    # 14a impl-object hop: the appseam package carries the AppSeam* impl
    # objects; an import/fully-qualified hop to org.evensteven.phone.appseam
    # from a migrated screen routes through EvenStevenApp.instance inside the
    # impl exactly like a direct reference (ccpump r2 defect 5). Hosts keep
    # composition-root wiring and stay exempt with the token ban.
    appseam_token = re.compile(r"(?<!\w)org\.evensteven\.phone\.appseam(?!\w)")
    for appui in (root / APP_UI_JAVA, root / APP_UI_KOTLIN):
        if not appui.is_dir():
            continue
        for p in sorted(appui.rglob("*.kt")):
            rel = str(p.relative_to(root))
            if (any(rel.endswith(s) for s in ALLOWED_HOSTS)
                    or any(rel.endswith(s) for s in OUT_OF_SCOPE_SCREENS)):
                continue
            text = p.read_text(encoding="utf-8", errors="replace")
            stripped = _strip_block_comments(text)
            for n, line in enumerate(stripped.splitlines(), 1):
                code = _strip_line_comment(line)
                if app_token.search(code):
                    app_refs.append(
                        f"{rel}:{n}: direct EvenStevenApp reference in migrated screen: {line.strip()[:120]}")
                if appseam_token.search(code):
                    app_refs.append(
                        f"{rel}:{n}: appseam package reference in migrated screen: {line.strip()[:120]}")
    out += app_refs[:20]

    # 14b alias hop: a typealias of EvenStevenApp app-side (import hop or
    # same-file shortcut) resurrects the app coupling through the alias name
    # without the EvenStevenApp token at the use site; banned anywhere in
    # app/src/main (java and kotlin roots, comment-stripped) so screens cannot
    # import the alias from appseam either (ccpump r2 defect 5 case A).
    alias_refs = []
    alias_re = re.compile(r"typealias\s+[\w$]+\s*=\s*[^\n]*\bEvenStevenApp\b")
    for seamroot in (root / "app/src/main/java", root / "app/src/main/kotlin"):
        if not seamroot.is_dir():
            continue
        for p in sorted(seamroot.rglob("*.kt")):
            text = p.read_text(encoding="utf-8", errors="replace")
            rel = str(p.relative_to(root))
            stripped = _strip_block_comments(text)
            for n, line in enumerate(stripped.splitlines(), 1):
                code = _strip_line_comment(line)
                if alias_re.search(code):
                    alias_refs.append(
                        f"{rel}:{n}: EvenStevenApp typealias app-side: {line.strip()[:120]}")
    out += alias_refs[:20]
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="repository root")
    args = ap.parse_args(argv)
    found = problems(Path(args.root))
    for p in found:
        print("VIOLATION " + p)
    print(f"ui-module-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
