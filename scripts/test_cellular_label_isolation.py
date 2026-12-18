"""Issue #37: personal caller labels stay out of screening entirely.

Labels are presentation-only local annotations. Changing a label must never
change a screening response, so the screening service and screening-core
must not reference the label store, the unified call-log repository, or any
personal-label type. Positive controls pin the label API's real home so a
moved/renamed file fails loudly instead of passing vacuously.
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP_SRC = ROOT / "app/src/main/java/org/evensteven/phone"
SCREENING_SERVICE = APP_SRC / "telecom/ScreeningCallScreeningService.kt"
SCREENING_CORE_MAIN = ROOT / "screening-core/src/main"
REPOSITORY = APP_SRC / "data/UnifiedCallLogRepository.kt"
CALL_HISTORY_JOIN = ROOT / "data/src/main/kotlin/org/evensteven/phone/data/CallHistoryJoin.kt"
RECENTS_PRESENTATION = APP_SRC / "ui/RecentRowPresentation.kt"

FORBIDDEN = (
    "personalLabel",
    "labelFor",
    "applyPersonalLabel",
    "caller_labels",
    "UnifiedCallLogRepository",
    "setLabel",
    "clearLabel",
)


class CellularLabelIsolation(unittest.TestCase):
    def test_screening_service_has_no_label_references(self):
        self.assertTrue(
            SCREENING_SERVICE.is_file(),
            f"screening service missing (path moved?): {SCREENING_SERVICE}",
        )
        text = SCREENING_SERVICE.read_text(encoding="utf-8")
        for token in FORBIDDEN:
            self.assertNotIn(
                token, text, f"{token} leaked into ScreeningCallScreeningService.kt"
            )

    def test_screening_core_has_no_label_references(self):
        self.assertTrue(
            SCREENING_CORE_MAIN.is_dir(),
            f"screening-core main missing (path moved?): {SCREENING_CORE_MAIN}",
        )
        sources = sorted(SCREENING_CORE_MAIN.rglob("*.kt"))
        self.assertTrue(sources, "screening-core has no Kotlin sources; check path")
        for path in sources:
            text = path.read_text(encoding="utf-8")
            for token in FORBIDDEN:
                self.assertNotIn(
                    token,
                    text,
                    f"{token} leaked into {path.relative_to(ROOT)}",
                )

    def test_label_api_positive_controls(self):
        # The forbidden tokens must really exist at their intended home,
        # otherwise the absence checks above would pass vacuously.
        self.assertTrue(REPOSITORY.is_file(), f"repository missing: {REPOSITORY}")
        repo = REPOSITORY.read_text(encoding="utf-8")
        self.assertIn("fun setLabel", repo)
        self.assertIn("fun clearLabel", repo)
        # applyPersonalLabel moved to :data CallHistoryJoin (#15 slice 2).
        self.assertTrue(CALL_HISTORY_JOIN.is_file(), f"label join missing: {CALL_HISTORY_JOIN}")
        self.assertIn("fun applyPersonalLabel", CALL_HISTORY_JOIN.read_text(encoding="utf-8"))

        self.assertTrue(
            RECENTS_PRESENTATION.is_file(),
            f"recents presentation missing: {RECENTS_PRESENTATION}",
        )
        presentation = RECENTS_PRESENTATION.read_text(encoding="utf-8")
        self.assertIn("fun personalLabelEligible", presentation)
        self.assertIn("fun recentPersonalLabel", presentation)


if __name__ == "__main__":
    unittest.main()
