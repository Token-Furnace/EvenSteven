"""Keep platform adapters independent of concrete SMS and screening modules."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
API = ROOT / "feature-api"


class FeatureContracts(unittest.TestCase):
    def test_platform_contracts_are_available_from_feature_api_alone(self):
        sources = "\n".join(path.read_text() for path in (API / "src/main").rglob("*.kt"))
        for name in ("SmsProviderGateway", "ProviderInsert", "SmsRoleGate", "AckJournal",
                     "ContactLookup", "ContactResult", "StoredMessage", "SmsStore", "SqlDatabase",
                     "RoleGateway", "RoleSnapshot", "RoleSnapshotSource"):
            with self.subTest(contract=name):
                self.assertRegex(sources, rf"(?m)^(?:\w+ )?(?:interface|class) {name}\b")
        self.assertNotRegex(sources, r"(?m)^import (?:android\.|androidx\.|java\.sql\.)")
        self.assertNotRegex((API / "build.gradle.kts").read_text(), r"\bproject\s*\(")

    def test_consumers_expose_contracts_without_exporting_sqlite(self):
        for module in ("screening-core", "sms-provider", "sms-persistence", "sms-inbound"):
            with self.subTest(module=module):
                build = (ROOT / module / "build.gradle.kts").read_text()
                self.assertIn('api(project(":feature-api"))', build)
                self.assertNotIn('api(project(":sms-persistence"))', build)
                if module == "sms-provider":
                    self.assertNotIn('project(":sms-persistence")', build)
