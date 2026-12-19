#!/usr/bin/env python3
"""Boundary check for extracted #20 screens (#20 acceptance guard).

The reusable screens extracted from MainActivity (#308 Recents, #470
Favorites + editor dialog via #480, #476 Contacts, #508 contact loader)
must not creep back into MainActivity.kt, which keeps only the root
scaffold. Each declaration must live in its home file under ui/.

Checks:
  1. absence: no declaration of the extracted screens/helpers in
     app/src/main/java/org/evensteven/phone/ui/MainActivity.kt
  2. presence: each declaration exists in its home file
     (RecentsTab.kt / FavoritesTab.kt / ContactsTab.kt)

Usage: python3 scripts/check_ui_screens.py [--root ROOT]
Exit: 0 = PASS, 1 = VIOLATION(s).
"""

import argparse
import re
import sys
from pathlib import Path

UI = Path("app/src/main/java/org/evensteven/phone/ui")
MAIN = UI / "MainActivity.kt"

HOMES = {
    "RecentsTab.kt": ("RecentsTab", "RecentRowItem"),
    "FavoritesTab.kt": ("FavoritesTab", "FavoriteCard", "FavoriteEditorDialog"),
    "ContactsTab.kt": ("ContactsTab", "ContactRowItem", "loadDeviceContacts"),
}
DECL = r"(?m)^(?:private |internal |public )?(?:fun|data class|class|object|enum class) {name}\b"


def decl_re(name):
    return re.compile(DECL.format(name=re.escape(name)))


def problems(root):
    """Return a list of boundary violations for the tree at root."""
    root = Path(root)
    out = []
    main_path = root / MAIN
    if not main_path.is_file():
        return [f"missing {MAIN}"]
    main_text = main_path.read_text(encoding="utf-8", errors="replace")
    for names in HOMES.values():
        for name in names:
            if decl_re(name).search(main_text):
                out.append(f"{MAIN}: screen declaration {name!r} resurrected in MainActivity (home: ui)")
    for fname, names in HOMES.items():
        path = root / UI / fname
        if not path.is_file():
            out.append(f"missing home file {UI / fname}")
            continue
        text = path.read_text(encoding="utf-8", errors="replace")
        for name in names:
            if not decl_re(name).search(text):
                out.append(f"{UI / fname}: missing declaration {name!r}")
    return out


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--root", default=".", help="repository root")
    args = ap.parse_args(argv)
    found = problems(Path(args.root))
    for p in found:
        print("VIOLATION " + p)
    print(f"ui-screens-boundary: {len(found)} violation(s)")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
