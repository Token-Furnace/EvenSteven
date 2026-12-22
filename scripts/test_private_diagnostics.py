"""Guard previously observed disclosures at the SIP diagnostic call sites."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1] / "app/src/main/java/org/evensteven/phone"
ENGINE_ROOT = Path(__file__).resolve().parents[1] / "engine-linphone/src/main/kotlin/org/evensteven/phone"


class PrivateDiagnostics(unittest.TestCase):
    def test_sensitive_values_stay_out_of_sip_logs(self):
        files = {
            ENGINE_ROOT / "sip/LinphoneEngine.kt": "log",
            ROOT / "service/UnifiedCallCoordinator.kt": "onSipLog",
        }
        sensitive = re.compile(
            r"\b(accountId|effectiveLabel|trackedId|peerUri|fromAddr|serverUri|domain|"
            r"uri|key|sas|number|message|reason|target|label|cid|msg|err|phrase)\b"
        )
        for path, sink in files.items():
            lines = (ROOT / path).read_text().splitlines()
            calls = []
            i = 0
            while i < len(lines):
                if lines[i].strip().startswith(sink + "("):
                    call = lines[i].strip()
                    depth = call.count("(") - call.count(")")
                    while depth > 0 and i + 1 < len(lines):
                        i += 1
                        call += " " + lines[i].strip()
                        depth += lines[i].count("(") - lines[i].count(")")
                    calls.append(call)
                i += 1
            self.assertTrue(calls, path)
            for call in calls:
                with self.subTest(path=path, call=call):
                    self.assertTrue(call.endswith(")"), "Review multiline diagnostics")
                    for expr in re.findall(r'\$(?:\{([^}]*)\}|(\w+))', call):
                        value = "".join(expr)
                        if value != "err.javaClass.simpleName":
                            self.assertNotRegex(value, sensitive)
