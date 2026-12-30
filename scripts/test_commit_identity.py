import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("check_commit_identity.py").resolve()
BOT = "373314608+tokenfurnacebot[bot]@users.noreply.github.com"


class IdentityTest(unittest.TestCase):
    def test_ranges_and_both_roles(self):
        with tempfile.TemporaryDirectory() as work:
            def git(*args, **env):
                return subprocess.check_output(["git", *args], cwd=work, text=True,
                    env=dict(os.environ, **env)).strip()

            git("init", "-q")
            tree = git("write-tree")

            def commit(author, committer, *parents):
                links = [arg for parent in parents for arg in ("-p", parent)]
                return git("commit-tree", tree, *links, "-m", "fixture",
                           GIT_AUTHOR_NAME="fixture", GIT_AUTHOR_EMAIL=author,
                           GIT_COMMITTER_NAME="fixture", GIT_COMMITTER_EMAIL=committer)

            def run(base, head):
                return subprocess.run([sys.executable, SCRIPT, base, head], cwd=work,
                                      capture_output=True, text=True)

            old = commit("m@m", "m@m")
            good = commit(BOT, "noreply@github.com", old)
            self.assertEqual(run(old, good).returncode, 0)
            self.assertNotEqual(run("0" * 40, good).returncode, 0)
            for fake in ("m@m", "build@localhost", "test@evensteven.local",
                         "repair@users.noreply.github.com", "123+madeup@users.noreply.github.com",
                         "fake@example.org", "noreply@github.com.invalid"):
                for role in ("author", "committer"):
                    bad = commit(fake if role == "author" else BOT,
                                 fake if role == "committer" else BOT, old)
                    merge = commit(BOT, BOT, good, bad)
                    result = run(good, merge)
                    self.assertEqual(result.returncode, 1)
                    self.assertIn(f"{bad} {role}", result.stdout)
                    self.assertNotIn(fake, result.stdout)
