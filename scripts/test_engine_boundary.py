"""Guard the build boundary while the second native stack is being integrated."""
from pathlib import Path
import unittest

SRC = Path(__file__).resolve().parents[1] / "app/src/main/java/org/evensteven/phone"


class EngineBoundary(unittest.TestCase):
    def test_coordinator_has_no_stack_dependency(self):
        for path in [SRC / "service/UnifiedCallCoordinator.kt", SRC / "sip/SipEngine.kt"]:
            with self.subTest(file=path.name):
                source = path.read_text()
                for token in ("org.linphone.", "LinphoneEngine", "BaresipEngine", "com.tutpro."):
                    self.assertNotIn(token, source, f"{path.name} depends on {token}")

    def test_application_selects_engine(self):
        constructors = [p.relative_to(SRC).as_posix() for p in SRC.rglob("*.kt")
                        if "LinphoneEngine(" in p.read_text()]
        self.assertEqual(sorted(constructors), ["EvenStevenApp.kt", "sip/LinphoneEngine.kt"])
        coordinator = (SRC / "service/UnifiedCallCoordinator.kt").read_text()
        # #46D: the factory receives a binding-wrapped listener, not `this` bare.
        self.assertIn("EngineBinding(this)", coordinator)
        self.assertIn("createSipEngine(binding)", coordinator)
        self.assertNotIn("createSipEngine(this)", coordinator)

    def test_engine_attribution_from_single_constant(self):
        selection = (SRC / "sip/EngineSelection.kt").read_text()
        coordinator = (SRC / "service/UnifiedCallCoordinator.kt").read_text()
        # Today's kind has one home; the log token is derived from the kind.
        self.assertEqual(
            selection.count("val currentKind: SipEngineKind = SipEngineKind.LINPHONE"), 1)
        self.assertIn("fun logToken(kind: SipEngineKind): String = kind.name.lowercase", selection)
        # #46D caches the derived token on the coordinator for disposal logs;
        # it must still be derived exactly once, from selectedKind.
        self.assertEqual(coordinator.count("EngineSelection.logToken(selectedKind)"), 1)
        self.assertIn("engineLogToken = EngineSelection.logToken(selectedKind)", coordinator)
        self.assertIn('onSipLog("engine=${engineLogToken}")', coordinator)
        # Unavailable logs carry only the sanitized reason category, never raw.
        self.assertIn("val unavailableCategory = selection.reason.name", coordinator)
        self.assertIn('onSipLog("Engine unavailable: $unavailableCategory")', coordinator)
