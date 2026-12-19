"""Pin the committed #481 evidence table to the live matrix spec.

RESULTS.md is the sanitized-evidence acceptance artifact for issue #481:
one row per build_matrix() cell with an honest latest-run status. These
tests fail if the spec gains/loses cells without the evidence table being
updated, if a status leaves the controlled vocabulary, or if the pinned
latest-run verdicts drift silently. Update the pins deliberately, with a
new dated run, when cells are re-executed.
"""

import re
import unittest
from pathlib import Path

from scripts.net_matrix.matrix import build_matrix

RESULTS_PATH = Path(__file__).parent / "net_matrix" / "RESULTS.md"

ALLOWED_STATUSES = {"PASS", "FAIL", "BLOCKED", "NOT-RUN"}

# Latest live-run verdicts (VM138 runs 3-4, issue #481 comments
# 7852281177 / 7853404766). Baseline-call for baresip was re-confirmed
# BLOCKED in every run; the other baresip cells have never started because
# libbaresip.so is not bundled, so they are BLOCKED by the same root cause.
LATEST_EVIDENCE = {
    "linphone__socks-turn-only__tcp443-only": "FAIL",
    "linphone__socks-turn-only__wifi-lte-handoff": "BLOCKED",
    "linphone__socks-turn-only__loopback-peer-refused": "PASS",
    "linphone__socks-turn-only__turn-refused": "FAIL",
    "linphone__socks-turn-only__socks-down-mid-call": "PASS",
    "linphone__socks-turn-only__wrong-socks-creds": "PASS",
    "linphone__socks-turn-only__captive-portal": "FAIL",
    "baresip__socks-turn-only__baseline-call": "BLOCKED",
}

_ROW_RE = re.compile(
    r"^\|\s*`(?P<cell>[^`]+)`\s*\|(?P<engine>[^|]*)\|(?P<binding>[^|]*)\|"
    r"(?P<scenario>[^|]*)\|\s*\*\*(?P<status>[A-Z-]+)\*\*\s*\|\s*(?P<rxtx>[^|]*)\|"
    r"\s*(?P<leaks>[^|]*)\|\s*(?P<reason>[^|]*)\|\s*$"
)


def _rows() -> list[dict[str, str]]:
    rows: list[dict[str, str]] = []
    for line in RESULTS_PATH.read_text(encoding="utf-8").splitlines():
        m = _ROW_RE.match(line)
        if m:
            rows.append({k: v.strip() for k, v in m.groupdict().items()})
    return rows


class ResultsEvidenceTest(unittest.TestCase):
    def test_table_covers_exactly_the_matrix_cells(self) -> None:
        rows = _rows()
        spec_ids = [c.cell_id for c in build_matrix()]
        row_ids = [r["cell"] for r in rows]
        self.assertEqual(len(row_ids), len(set(row_ids)), "duplicate evidence rows")
        self.assertEqual(sorted(row_ids), sorted(spec_ids))

    def test_status_vocabulary_and_reasons(self) -> None:
        for row in _rows():
            self.assertIn(row["status"], ALLOWED_STATUSES, row["cell"])
            self.assertTrue(row["reason"], f"{row['cell']} has no reason/evidence")

    def test_latest_live_verdicts_pinned(self) -> None:
        by_cell = {r["cell"]: r["status"] for r in _rows()}
        for cell, expected in LATEST_EVIDENCE.items():
            self.assertEqual(by_cell.get(cell), expected, cell)

    def test_no_baresip_pass_while_library_unbundled(self) -> None:
        for row in _rows():
            if row["engine"] == "baresip":
                self.assertNotEqual(
                    row["status"], "PASS", f"{row['cell']} marked PASS but libbaresip.so is not bundled"
                )


if __name__ == "__main__":
    unittest.main()
