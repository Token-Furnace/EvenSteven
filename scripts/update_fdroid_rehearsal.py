#!/usr/bin/env python3
"""Copy the source recipe into the isolated fork rehearsal branch."""

import re
import sys
from pathlib import Path


def prepare(source: Path, destination: Path, commit: str, version: str, code: str) -> None:
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("source commit must be a full Git SHA")
    if not re.fullmatch(r"[0-9A-Za-z.+-]+", version):
        raise ValueError("invalid versionName")
    if not re.fullmatch(r"[1-9][0-9]*", code):
        raise ValueError("invalid versionCode")

    recipe = source.read_text()
    marker = "Builds:\n"
    if recipe.count(marker) != 1:
        raise ValueError("source recipe must contain exactly one Builds section")
    before, builds = recipe.split(marker, 1)
    end = re.search(r"(?m)^[A-Za-z][A-Za-z0-9]*:\s*$", builds)
    block = builds[:end.start()] if end else builds
    rest = builds[end.start():] if end else ""
    if len(re.findall(r"(?m)^  - versionName: ", block)) != 1:
        raise ValueError("source recipe must have exactly one build entry")
    for field, value, prefix in (
        ("versionName", version, "  - versionName: "),
        ("versionCode", code, "    versionCode: "),
        ("commit", commit, "    commit: "),
    ):
        block, count = re.subn(
            rf"(?m)^({re.escape(prefix)}).*$",
            lambda match: match.group(1) + value,
            block,
        )
        if count != 1:
            raise ValueError(f"source recipe must have exactly one {field} field")
    block, disabled = re.subn(r"(?m)^    disable:.*\n", "", block)
    if disabled != 1:
        raise ValueError("source recipe must have exactly one disable marker")
    destination.write_text(before + marker + block + rest)


if __name__ == "__main__":
    if len(sys.argv) != 6:
        raise SystemExit("usage: update_fdroid_rehearsal.py SOURCE DEST COMMIT VERSION CODE")
    try:
        prepare(Path(sys.argv[1]), Path(sys.argv[2]), *sys.argv[3:])
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
