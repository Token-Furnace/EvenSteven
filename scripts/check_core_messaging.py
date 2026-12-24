#!/usr/bin/env python3
"""Boundary check for :core-messaging (#18 slice).

SIP conversation policy (transport adapter contract, record mapping,
thread-key policy, store contract and record factory) lives in a plain JVM
module: it must never see Android, the app's R class, a SIP engine or
app-layer packages. The SQLite store (`VoipMessageRepository`) stays in
`:app` as the adapter behind the store contract and delegates policy here;
its DB name/version are pinned so populated databases keep opening.

Checks:
  1. source purity: no forbidden imports (android.*, androidx.*,
     org.linphone.*, org.json.*, app-layer sip/telecom/service/data/ui/
     push/network/routing) in core-messaging/src/main/kotlin/**/*.kt
  2. build shape: java-library + kotlin.jvm, no com.android/compose/
     linphone/.aar; the only project dependency allowed is :core-model
  3. wiring: settings.gradle.kts includes :core-messaging;
     app/build.gradle.kts depends on it
  4. anti-resurrection: the moved gateway/mapper files are gone from app's
     messaging package and their declarations exist in :core-messaging
  5. storage pin: VoipMessageRepository still delegates threading to
     VoipMessageThreading and implements the :core-messaging VoipMessageStore
     contract, but persists through the encrypted Room/SQLCipher foundation in
     :eventlog (#851 Store B): the plaintext SQLiteOpenHelper/ContentValues
     adapter must stay gone, and the voip_messages schema (table name, thread
     index) plus merged_conv_seq live in the eventlog entity/DAO files.
     Pin checks match comment-stripped Kotlin (strip_kotlin_comments) so //
     and /* */ comments cannot satisfy them; the import scan and every other
     check stay on raw text as before.

Usage: python3 scripts/check_core_messaging.py [ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

CORE = Path("core-messaging")
SRC = CORE / "src/main/kotlin"
BUILD = CORE / "build.gradle.kts"
APP_MESSAGING = Path("app/src/main/java/org/evensteven/phone/messaging")
REPOSITORY = APP_MESSAGING / "VoipMessageRepository.kt"
MOVED_FILES = ("VoipMessageGateway.kt", "VoipMessageRecordMapper.kt")
MOVED_DECLS = (
    "interface VoipMessageTransportAdapter",
    "object VoipMessageRecordMapper",
    "object VoipMessageThreading",
    "interface VoipMessageStore",
    "object VoipMessageFactory",
)
FORBIDDEN_IMPORT_PREFIXES = (
    "android.",
    "androidx.",
    "org.linphone.",
    "org.json.",
    "org.evensteven.phone.sip.",
    "org.evensteven.phone.telecom.",
    "org.evensteven.phone.service.",
    "org.evensteven.phone.data.",
    "org.evensteven.phone.ui.",
    "org.evensteven.phone.push.",
    "org.evensteven.phone.network.",
    "org.evensteven.phone.routing.",
)
IMPORT = re.compile(r"^\s*import\s+([\w.]+(?:\.\*)?)\s*(?:as\s+\w+)?\s*(?://.*)?$")


def strip_kotlin_comments(text):
    """Blank // line and /* */ block comments out of Kotlin text.

    Pins-only helper: comments are removed (newlines kept, comment characters
    blanked so neighbouring tokens never merge) while double-quoted strings
    honour backslash escapes and triple-quoted \"\"\"...\"\"\" raw strings are
    copied verbatim, so comment markers inside them never open a comment.
    Block comments may nest; char literals ('x') are copied like strings.
    """
    out = []
    i, n = 0, len(text)
    while i < n:
        if text.startswith('"""', i):
            j = text.find('"""', i + 3)
            end = n if j == -1 else j + 3
            out.append(text[i:end])
            i = end
            continue
        c = text[i]
        if c == '"' or c == "'":
            q = c
            j = i + 1
            while j < n:
                if text[j] == "\\" and j + 1 < n:
                    j += 2
                    continue
                if text[j] == q:
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        if text.startswith("//", i):
            while i < n and text[i] != "\n":
                out.append(" ")
                i += 1
            continue
        if text.startswith("/*", i):
            depth = 1
            j = i + 2
            while j < n and depth:
                if text.startswith("/*", j):
                    depth += 1
                    j += 2
                elif text.startswith("*/", j):
                    depth -= 1
                    j += 2
                else:
                    j += 1
            out.append("".join(ch if ch == "\n" else " " for ch in text[i:j]))
            i = j
            continue
        out.append(c)
        i += 1
    return "".join(out)


def source_files(root):
    return sorted((Path(root) / SRC).rglob("*.kt"))


def problems(root):
    """Return a list of boundary violations for the tree at root."""
    root = Path(root)
    out = []

    files = source_files(root)
    if not files:
        out.append(f"missing sources under {SRC}")
    texts = {}
    for path in files:
        rel = path.relative_to(root)
        text = path.read_text(encoding="utf-8", errors="replace")
        texts[rel] = text
        for n, line in enumerate(text.splitlines(), 1):
            m = IMPORT.match(line)
            if m:
                name = m.group(1)
                for prefix in FORBIDDEN_IMPORT_PREFIXES:
                    if name == prefix.rstrip(".") or name.startswith(prefix):
                        out.append(
                            f"{rel}:{n}: forbidden import {name!r} "
                            f"({prefix}* is outside the :core-messaging boundary)"
                        )
                        break
            if "@StringRes" in line or "org.evensteven.phone.R" in line:
                out.append(f"{rel}:{n}: app R/@StringRes reference outside the :core-messaging boundary")

    build_path = root / BUILD
    if not build_path.is_file():
        out.append(f"missing build file {BUILD}")
    else:
        build = build_path.read_text(encoding="utf-8", errors="replace")
        if "`java-library`" not in build or "kotlin.jvm" not in build:
            out.append(f"{BUILD}: build shape must be java-library + kotlin.jvm")
        for token in ("com.android", "compose", "linphone", ".aar"):
            if token in build:
                out.append(f"{BUILD}: forbidden build token {token!r}")
        for dep in re.findall(r'project\("([^"]+)"\)', build):
            if dep != ":core-model":
                out.append(f"{BUILD}: forbidden project({dep!r}); only :core-model is allowed")

    settings = root / "settings.gradle.kts"
    if not settings.is_file() or ":core-messaging" not in settings.read_text(encoding="utf-8", errors="replace"):
        out.append("settings.gradle.kts: missing :core-messaging include")
    app_build = root / "app/build.gradle.kts"
    if not app_build.is_file() or 'implementation(project(":core-messaging"))' not in app_build.read_text(encoding="utf-8", errors="replace"):
        out.append('app/build.gradle.kts: missing implementation(project(":core-messaging")) app dependency')

    for name in MOVED_FILES:
        if (root / APP_MESSAGING / name).is_file():
            out.append(f"{APP_MESSAGING}/{name}: moved file still in app")
    joined = "\n".join(strip_kotlin_comments(t) for t in texts.values())
    for decl in MOVED_DECLS:
        if decl not in joined:
            out.append(f"{SRC}: missing declaration {decl!r}")

    repo_path = root / REPOSITORY
    if not repo_path.is_file():
        out.append(f"missing {REPOSITORY}")
    else:
        repo = repo_path.read_text(encoding="utf-8", errors="replace")
        repo_code = strip_kotlin_comments(repo)
        if "VoipMessageThreading." not in repo_code:
            out.append(f"{REPOSITORY}: threading policy no longer delegates to VoipMessageThreading (storage pin)")
        if ": VoipMessageStore" not in repo_code:
            out.append(f"{REPOSITORY}: adapter must implement VoipMessageStore (storage contract pin)")
        # #851 Store B: persistence moved onto the encrypted foundation in
        # :eventlog. The legacy plaintext adapter must not come back.
        if "VoipMessagesDatabase" not in repo_code or "VoipMessagesKeyManager" not in repo_code:
            out.append(f"{REPOSITORY}: must persist through the encrypted :eventlog foundation (VoipMessagesDatabase/KeyManager)")
        for legacy in ("SQLiteOpenHelper", "ContentValues", "writableDatabase"):
            if legacy in repo_code:
                out.append(f"{REPOSITORY}: legacy plaintext storage token {legacy!r} must stay deleted (#851 no back-compat)")
        entity = root / "eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/VoipMessageRow.kt"
        dao = root / "eventlog/src/main/kotlin/org/evensteven/phone/eventlog/messages/VoipMessageDao.kt"
        entity_code = strip_kotlin_comments(entity.read_text(encoding="utf-8", errors="replace")) if entity.is_file() else ""
        dao_code = strip_kotlin_comments(dao.read_text(encoding="utf-8", errors="replace")) if dao.is_file() else ""
        if 'tableName = "voip_messages"' not in entity_code or "idx_voip_msg_thread_ts" not in entity_code:
            out.append("eventlog messages entity: schema pin changed (voip_messages table / idx_voip_msg_thread_ts index must stay)")
        if "merged_conv_seq" not in dao_code:
            out.append("eventlog messages DAO: missing merged_conv_seq access (#609 merged ordering)")

    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("root", nargs="?", default=".", metavar="ROOT")
    args = ap.parse_args(argv)
    found = problems(args.root)
    for line in found:
        print(line)
    print(f"core-messaging-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
