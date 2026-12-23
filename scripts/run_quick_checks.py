#!/usr/bin/env python3
"""Run EvenSteven's quick CI script checks as one pre-push list.

The commands below are the single source of truth for Packet D. CI's
`unit` job should call this script instead of repeating the steps; the
exact replacement lines for Packet B are in the pull-request body and in
`scripts/test_quick_checks.py` (the pinned list test).

Stdlib only. No Gradle, Go, network, or venv setup. Independent checks run
in parallel (bounded), then are reported in canonical order with PASS/FAIL
plus the exact command to repeat each failure. The 18 pinned commands are
exactly the CI commands. Check #1 is additionally sharded by unittest module
across subprocess workers (same discovered corpus, no test skipped or
weakened) because its sequential runtime alone exceeded the Packet D budget.
All checks run even after a failure so one invocation reports every broken
check. A missing/empty list is a loud nonzero exit, never green.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import os
import shlex
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class QuickCheck:
    name: str
    command: tuple[str, ...]
    cwd: str = "."  # relative to the repository root
    setup: bool = False  # runs alone before the parallel checks


CHECKS: tuple[QuickCheck, ...] = (
    QuickCheck(
        "Test release and native alignment checks",
        (sys.executable, "-m", "unittest", "discover", "-s", "scripts", "-p", "test_*.py"),
    ),
    QuickCheck(
        "Generate UI catalog and check coverage (#489 slice A)",
        (sys.executable, "scripts/build_ui_catalog.py", "--root", "."),
        setup=True,
    ),
    QuickCheck(
        "Network-free conformance tests (#489 tests 2/3)",
        (sys.executable, "-m", "unittest", "-v"),
        cwd="scripts/conformance",
    ),
    QuickCheck(
        "Check cellular base dependency guard",
        (sys.executable, "scripts/check_dep_guard.py", "."),
    ),
    QuickCheck(
        "Check locale parity and RTL rules",
        (sys.executable, "scripts/check_locale_parity.py", "--root", ".", "--strict"),
    ),
    QuickCheck(
        "Check accessibility rules",
        (sys.executable, "scripts/check_a11y.py", "--root", "."),
    ),
    QuickCheck(
        "Check routing boundary",
        (sys.executable, "scripts/check_routing_boundary.py", "--root", "."),
    ),
    QuickCheck(
        "Check sip-api boundary",
        (sys.executable, "scripts/check_sip_api.py", "--root", "."),
    ),
    QuickCheck(
        "Check extracted #20 screens stay out of MainActivity",
        (sys.executable, "scripts/check_ui_screens.py", "--root", "."),
    ),
    QuickCheck(
        "Check :ui module boundary (#20)",
        (sys.executable, "scripts/check_ui_module.py", "--root", "."),
    ),
    QuickCheck(
        "Check engine-free build boundary (#25)",
        (sys.executable, "scripts/check_engine_free.py", "--root", "."),
    ),
    QuickCheck(
        "Check engine-linphone module boundary (#22)",
        (sys.executable, "scripts/check_engine_linphone.py", "--root", "."),
    ),
    QuickCheck(
        "Check testTags on interactive elements (#489 slice A)",
        (sys.executable, "scripts/check_testtags.py", "--root", "."),
    ),
    QuickCheck(
        "Check foreground service types",
        (sys.executable, "scripts/check_foreground_service_types.py", "--root", "."),
    ),
    QuickCheck(
        "Check push Android boundary (#19)",
        (sys.executable, "scripts/check_push_android.py", "."),
    ),
    QuickCheck(
        "Check SMS release gate",
        (sys.executable, "scripts/check_sms_release_gate.py", "--root", "."),
    ),
    QuickCheck(
        "Check event stream gate (#624 HOLD: runtime switch only)",
        (sys.executable, "scripts/check_event_stream_gate.py", "--root", "."),
    ),
    QuickCheck(
        "Check SIP TLS root bundle freshness (offline)",
        (sys.executable, "-I", "scripts/check_ca_bundle.py"),
    ),
)


def _display_command(check: QuickCheck) -> str:
    command = shlex.join(check.command)
    if check.cwd != ".":
        return f"cd {shlex.quote(check.cwd)} && {command}"
    return command


SCRIPT_TEST_SHARDS = 32
SCRIPT_TEST_WORKERS = 8


def _script_test_modules(root: Path) -> list[str]:
    """Module names for `unittest discover -s scripts` without importing tests here.

    The scripts tree has no ``__init__.py``; CI discovery treats the files as
    top-level modules. Sharding by filename therefore preserves the exact
    corpus while avoiding an import-time side effect in the coordinator
    process (some script tests import this runner).
    """
    scripts = root / "scripts"
    return [f"scripts.{path.stem}" for path in sorted(scripts.glob("test_*.py")) if path.is_file()]


def _run_one(root: Path, check: QuickCheck) -> tuple[int, float, str]:
    started = time.monotonic()
    try:
        # Packet D measured 758s for this one check sequentially. Shard the
        # exact discovered module set across subprocesses; loadings honour the
        # same top-level import context. Nothing is skipped: every module is
        # assigned exactly once and any shard failure fails the whole check.
        if check is CHECKS[0]:
            modules = _script_test_modules(root)
            if not modules:
                return 2, time.monotonic() - started, "quick-checks: FAIL no script test modules discovered\n"
            shard_count = min(SCRIPT_TEST_SHARDS, len(modules))
            shards: list[list[str]] = [[] for _ in range(shard_count)]
            shard_weights = [0] * shard_count
            # Balance by source size (a cheap proxy for runtime) instead of a
            # fixed round-robin: the largest script-test modules otherwise
            # recreate one long sequential shard (measured 405s).
            sized_modules = [
                ((root / "scripts" / f"{module.removeprefix('scripts.')}.py").stat().st_size, module)
                for module in modules
            ]
            for weight, module in sorted(sized_modules, reverse=True):
                target = min(range(shard_count), key=lambda i: shard_weights[i])
                shards[target].append(module)
                shard_weights[target] += weight
            outputs: list[str] = []
            failed = False
            # CI discover puts scripts/ on sys.path, so sibling imports such as
            # `from check_base_modules import check` resolve. Reproduce that
            # import context in every shard; naming modules as scripts.test_*
            # alone would break those imports.
            shard_env = dict(os.environ)
            shard_env["PYTHONPATH"] = str(root / "scripts") + (
                os.pathsep + shard_env["PYTHONPATH"] if shard_env.get("PYTHONPATH") else ""
            )
            with concurrent.futures.ThreadPoolExecutor(
                max_workers=min(SCRIPT_TEST_WORKERS, len(shards))
            ) as executor:
                futures = [
                    executor.submit(
                        subprocess.run,
                        [sys.executable, "-m", "unittest", *shard],
                        cwd=root,
                        env=shard_env,
                        check=False,
                        stdout=subprocess.PIPE,
                        stderr=subprocess.STDOUT,
                        text=True,
                    )
                    for shard in shards
                ]
                for shard_index, future in enumerate(futures, start=1):
                    result = future.result()
                    outputs.append(f"[script-test shard {shard_index}/{len(shards)}] rc={result.returncode}\n{result.stdout or ''}")
                    failed = failed or result.returncode != 0
            return (1 if failed else 0), time.monotonic() - started, "".join(outputs)
        result = subprocess.run(
            check.command,
            cwd=root / check.cwd,
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        return result.returncode, time.monotonic() - started, result.stdout or ""
    except FileNotFoundError as exc:
        return 127, time.monotonic() - started, f"could not start: {exc}\n"


def run_checks(root: Path, checks: tuple[QuickCheck, ...] = CHECKS, jobs: int = 8) -> int:
    """Run independent checks in parallel; report in canonical order.

    The exact CI commands are unchanged. Running them concurrently is the
    Packet D speedup: sequential execution measured 844.6s on a builder,
    dominated by the script-test discovery check. Output is captured per
    check and printed in list order so reports remain stable and readable.
    Unlike GitHub's stop-at-first-failure steps, all checks run so one local
    invocation reports every broken family; exit remains nonzero on any
    failure.
    """
    if not checks:
        print("quick-checks: FAIL no checks configured (empty CHECKS list)", file=sys.stderr)
        print(
            "quick-checks: this is a broken runner, not a pass; "
            "restore CHECKS in scripts/run_quick_checks.py",
            file=sys.stderr,
        )
        return 2

    root = root.resolve()
    started = time.monotonic()
    workers = max(1, min(jobs, len(checks)))
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as executor:
        # Setup checks write files that other checks read: finish them first.
        setup = {i: _run_one(root, c) for i, c in enumerate(checks) if c.setup}
        futures = {
            i: executor.submit(_run_one, root, c)
            for i, c in enumerate(checks) if not c.setup
        }
        results = [setup[i] if c.setup else futures[i].result() for i, c in enumerate(checks)]

    failures: list[str] = []
    for index, (check, (rc, elapsed, output)) in enumerate(zip(checks, results), start=1):
        label = f"[{index}/{len(checks)}] {check.name}"
        if output:
            print(output, end="" if output.endswith("\n") else "\n", flush=True)
        if rc == 0:
            print(f"{label}: PASS ({elapsed:.1f}s)", flush=True)
        else:
            failures.append(check.name)
            display = _display_command(check)
            print(f"{label}: FAIL rc={rc} ({elapsed:.1f}s)", flush=True)
            print(f"  repeat: {display}", flush=True)
            print(f"  repeat from repo root: (cd {shlex.quote(str(root))} && {display})", flush=True)

    passed = len(checks) - len(failures)
    total = time.monotonic() - started
    if failures:
        print(
            f"quick-checks: FAIL {passed}/{len(checks)} passed in {total:.1f}s; failed: {', '.join(failures)}",
            flush=True,
        )
        return 1
    print(f"quick-checks: PASS {passed}/{len(checks)} in {total:.1f}s", flush=True)
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=".", help="Repository root (default: .)")
    args = parser.parse_args(argv)
    root = Path(args.root)
    if not root.is_dir():
        print(f"quick-checks: FAIL root is not a directory: {root}", file=sys.stderr)
        return 2
    if not (root / "scripts" / "run_quick_checks.py").is_file():
        print(
            "quick-checks: FAIL scripts/run_quick_checks.py not found under root; "
            "this folder does not carry the quick-check list (not green)",
            file=sys.stderr,
        )
        return 2
    return run_checks(root)


if __name__ == "__main__":
    raise SystemExit(main())
