#!/usr/bin/env python3
"""Fail-closed pin proof for non-git input trees, plus gomobile version pinning.

Modes:
  verify-pin-manifest.py MANIFEST.json TREE_DIR
      Recompute SHA-256 for every file in the manifest's "files" map and
      compare with TREE_DIR. Missing files, hash mismatches, and extra files
      under any directory the manifest covers are failures: unknown bytes
      never pass. (.git/ and the tree root's other top-level entries outside
      the manifest scope are ignored, so build directories elsewhere in a
      checkout do not false-fail.)
  verify-pin-manifest.py gomobile-version --expect vX.Y.Z-HASH OUTPUT...
      Require the first x/mobile pseudo-version token in OUTPUT (typically
      `gomobile version` stdout) to equal --expect exactly. Anything else,
      including unparseable output, fails closed.

Exit: 0 proof ok, 1 proof failed, 2 usage / IO error.
"""

import hashlib
import json
import re
import stat
import sys
from pathlib import Path

PSEUDO_VERSION = re.compile(r"v\d+\.\d+\.\d+-[0-9]{14}-[0-9a-f]{12,40}")


def covered_prefixes(manifest_files):
    prefixes = set()
    for rel in manifest_files:
        parts = Path(rel).parts
        prefixes.add(parts[0])
    return prefixes


def verify_manifest(manifest_path: Path, tree: Path):
    manifest = json.loads(manifest_path.read_text())
    expected = manifest.get("files")
    if not isinstance(expected, dict) or not expected:
        return [f"manifest {manifest_path} has no files map"]
    errors = []
    actual = {}
    if tree.is_symlink():
        return ["symlink at source tree root"]
    for rel in expected:
        path = Path(rel)
        if not path.parts or path.is_absolute() or ".." in path.parts or str(path) != rel:
            return [f"invalid path in manifest: {rel}"]

    def visit(path):
        rel = str(path.relative_to(tree))
        mode = path.lstat().st_mode
        if stat.S_ISLNK(mode):
            errors.append(f"symlink in pinned source: {rel}")
        elif stat.S_ISREG(mode):
            actual[rel] = hashlib.sha256(path.read_bytes()).hexdigest()
        elif stat.S_ISDIR(mode):
            for child in sorted(path.iterdir()):
                visit(child)
        else:
            errors.append(f"unexpected file type: {rel}")

    for prefix in sorted(covered_prefixes(expected)):
        try:
            visit(tree / prefix)
        except FileNotFoundError:
            errors.append(f"missing source under: {prefix}")
    for rel, sha in sorted(expected.items()):
        if rel not in actual:
            errors.append(f"missing: {rel}")
        elif actual[rel] != sha:
            errors.append(f"hash mismatch: {rel} (manifest {sha[:16]}... != tree {actual[rel][:16]}...)")
    for rel in sorted(set(actual) - set(expected)):
        errors.append(f"unexpected file (not in manifest): {rel}")
    return errors


def check_gomobile_version(expect: str, output: str):
    match = PSEUDO_VERSION.search(output)
    if not match:
        return [f"no x/mobile pseudo-version found in gomobile version output: {output.strip()[:120]!r}"]
    if match.group(0) != expect:
        return [f"gomobile version {match.group(0)} != pinned {expect}"]
    return []


def main(argv):
    args = argv[1:]
    if args and args[0] == "gomobile-version":
        expect, output = None, []
        i = 1
        while i < len(args):
            if args[i] == "--expect" and i + 1 < len(args):
                expect = args[i + 1]
                i += 2
            else:
                output.append(args[i])
                i += 1
        if not expect:
            print("usage: verify-pin-manifest.py gomobile-version --expect v... <output...>", file=sys.stderr)
            return 2
        errors = check_gomobile_version(expect, " ".join(output))
        for e in errors:
            print(f"error: {e}", file=sys.stderr)
        return 1 if errors else 0
    if len(args) != 2:
        print("usage: verify-pin-manifest.py MANIFEST.json TREE_DIR | gomobile-version --expect v... OUTPUT...", file=sys.stderr)
        return 2
    try:
        errors = verify_manifest(Path(args[0]), Path(args[1]))
    except (OSError, json.JSONDecodeError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    for e in errors:
        print(f"error: {e}", file=sys.stderr)
    if errors:
        return 1
    print(f"pin manifest OK: {args[0]} against {args[1]}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
