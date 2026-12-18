"""Issue #37: personal-label edits republish Recents immediately.

setLabel()/clearLabel() mutate caller_labels on ioScope; the Recents subtitle
only updates when the mutation ends with refreshAll() (the same pattern as
addSipCallRecord), which re-reads the labels and republishes on the main
dispatcher. A JVM unit test cannot construct UnifiedCallLogRepository (it is an
Android SQLiteOpenHelper owning its own ioScope), so this pins the source
shape instead -- with positive controls, so a moved or renamed repository
fails loudly instead of passing vacuously.

Threading: the UI callbacks invoke setLabel()/clearLabel() on the main thread,
but both only normalize the key and enqueue on ioScope (Dispatchers.IO);
refreshAll() itself launches its read on the same IO scope and publishes with
Dispatchers.Main.immediate, so no SQLite work runs on the main thread.
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = ROOT / "app/src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt"
CALL_HISTORY_JOIN = ROOT / "data/src/main/kotlin/org/evensteven/phone/data/CallHistoryJoin.kt"


def function_body(source: str, signature: str) -> str:
    """Text of one member function, comments stripped, to the next member.

    Comments are stripped so a commented-out refreshAll() cannot satisfy
    the pin (checker mutation finding); string literals in these bodies
    contain no comment markers.
    """
    start = source.index(signature)
    end = source.find("\n    fun ", start + len(signature))
    if end < 0:
        end = len(source)
    body = source[start:end]
    body = re.sub(r"/\*.*?\*/", "", body, flags=re.S)
    body = re.sub(r"//[^\n]*", "", body)
    return body


class CallerLabelRepublish(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = REPOSITORY.read_text(encoding="utf-8")

    def test_repository_is_at_its_known_home(self):
        self.assertTrue(REPOSITORY.is_file(), f"repository missing (path moved?): {REPOSITORY}")
        # applyPersonalLabel moved to :data CallHistoryJoin (#15 slice 2);
        # the repository calls it during publication (pinned below).
        self.assertTrue(CALL_HISTORY_JOIN.is_file(), f"label join missing: {CALL_HISTORY_JOIN}")
        self.assertIn("fun applyPersonalLabel", CALL_HISTORY_JOIN.read_text(encoding="utf-8"))
        self.assertIn("applyPersonalLabel(it, callerLabels)", self.source)

    def test_label_mutations_write_then_republish_on_io_scope(self):
        for signature in ("fun setLabel(", "fun clearLabel("):
            body = function_body(self.source, signature)
            self.assertIn(
                "ioScope.launch", body, f"{signature} must write off the main thread"
            )
            write = body.rfind("writableDatabase")
            self.assertGreaterEqual(write, 0, f"{signature} must write to SQLite")
            republish = body.rfind("refreshAll()")
            self.assertGreater(
                republish,
                write,
                f"{signature} must call refreshAll() after its SQLite write "
                "so Recents republishes immediately",
            )


if __name__ == "__main__":
    unittest.main()
