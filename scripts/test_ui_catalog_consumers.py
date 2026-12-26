"""The UI catalog is generated, not committed: a consumer must never pass without it."""

import importlib.machinery
import importlib.util
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent


def _load_runner():
    loader = importlib.machinery.SourceFileLoader(
        "es_remote_conformance_catalog", str(SCRIPTS / "es-remote-conformance"))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    sys.modules[loader.name] = module
    loader.exec_module(module)
    return module


class MissingCatalogTest(unittest.TestCase):
    def test_parity_tests_fail_when_catalog_is_missing(self):
        with tempfile.TemporaryDirectory() as tmp:
            env = dict(os.environ, ES_UI_CATALOG=str(Path(tmp) / "absent.json"))
            proc = subprocess.run(
                [sys.executable, "-m", "unittest", "test_catalog_parity"],
                cwd=SCRIPTS / "conformance", env=env, capture_output=True, text=True)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("is missing", proc.stderr)

    def test_runner_rejects_missing_catalog_and_missing_checkout(self):
        runner = _load_runner()
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(RuntimeError):
                runner.resolve_catalog(str(Path(tmp) / "absent.json"))
            with self.assertRaises(RuntimeError):
                runner.resolve_catalog(None, Path(tmp))


if __name__ == "__main__":
    unittest.main()
