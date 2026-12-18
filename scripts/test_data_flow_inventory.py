"""Guard tests for the issue #4 data-flow inventory and privacy notice draft.

Method (kept intentionally narrow, matching docs/DATA-FLOW.md):

* Permissions: every string matching ``android\\.permission\\.[A-Z_]+`` in
  ``app/src/main/AndroidManifest.xml`` must appear verbatim in
  ``docs/DATA-FLOW.md``. This covers both ``<uses-permission>`` entries and
  service-binding ``android:permission=`` strings.
* HTTP(S) hosts: case-insensitive regex
  ``https?://([A-Za-z0-9.\\-]+)(?::\\d+)?`` over text files under
  ``app/src/main`` plus ``scripts/*.sh``. Binary files (for example ``.so``
  libraries under ``jniLibs``) are excluded because they are not source
  text; ``docs/DATA-FLOW.md`` lists the binary-only ``android.googlesource.com``
  string found by a crude scan separately. Every host found by this
  method must appear in ``docs/DATA-FLOW.md``.
* Privacy notice: ``docs/PRIVACY-NOTICE-DRAFT.md`` must exist and mention
  the key categories below (the permission-group vocabulary chosen for
  the notice). This does not assert legal completeness.
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "app/src/main/AndroidManifest.xml"
DATA_FLOW = ROOT / "docs/DATA-FLOW.md"
PRIVACY_NOTICE = ROOT / "docs/PRIVACY-NOTICE-DRAFT.md"
SHIPPED_NOTICE = ROOT / "app/src/main/res/raw/privacy_notice.txt"
CITATION_RE = re.compile(
    r"([\w./*-]+\.(?:kt|xml|kts|md|go|py|txt|sh)):(\d+)(?:-(\d+))?"
)

PERMISSION_RE = re.compile(r"android\.permission\.[A-Z_]+")
URL_HOST_RE = re.compile(r"https?://([A-Za-z0-9.\-]+)(?::\d+)?", re.IGNORECASE)

# Text suffixes scanned under app/src/main. Binaries such as .so/.png/.webp
# under jniLibs/res are deliberately not scanned as source text.
TEXT_SUFFIXES = {
    ".kt",
    ".java",
    ".xml",
    ".kts",
    ".gradle",
    ".properties",
    ".json",
    ".txt",
    ".md",
    ".pro",
}

# Key categories chosen for the notice (docs/PRIVACY-NOTICE-DRAFT.md),
# corresponding to the group names in docs/DATA-FLOW.md section 1/2.
KEY_CATEGORY_WORDS = (
    "contacts",
    "call history",
    "microphone",
    "camera",
    "bluetooth",
    "notifications",
    "foreground",
    "phone",
    "sim",
    "sip",
    "push",
    "tailscale",
    "network",
    "sms",
    "screening",
)


def _urls_hosts():
    hosts = set()
    candidates = [
        p
        for p in (ROOT / "app/src/main").rglob("*")
        if p.is_file() and p.suffix.lower() in TEXT_SUFFIXES
    ]
    candidates += sorted((ROOT / "scripts").glob("*.sh"))
    for path in candidates:
        text = path.read_text(errors="ignore")
        for match in URL_HOST_RE.finditer(text):
            hosts.add(match.group(1).lower())
    return hosts


class DataFlowInventory(unittest.TestCase):
    def test_every_manifest_permission_appears_in_data_flow(self):
        manifest_text = MANIFEST.read_text()
        data_flow = DATA_FLOW.read_text()
        permissions = sorted(set(PERMISSION_RE.findall(manifest_text)))
        self.assertTrue(permissions, "no android.permission.* strings found")
        for permission in permissions:
            with self.subTest(permission=permission):
                self.assertIn(permission, data_flow)

    def test_every_http_host_appears_in_data_flow(self):
        data_flow = DATA_FLOW.read_text()
        hosts = _urls_hosts()
        self.assertTrue(hosts, "no http(s) hosts found by the documented method")
        for host in sorted(hosts):
            with self.subTest(host=host):
                self.assertIn(host, data_flow)

    def test_documented_host_count_matches_scan(self):
        # The Method section states "That finds **N** hosts"; a new
        # endpoint must update the doc (anchored phrasing, not a bare
        # count substring that could match elsewhere).
        hosts = _urls_hosts()
        self.assertIn(f"finds **{len(hosts)}** hosts", DATA_FLOW.read_text())

    def test_all_line_citations_in_range(self):
        # Every file:line / file:line-line citation in DATA-FLOW.md must
        # point inside an existing file (full paths must exist; bare
        # basenames must exist somewhere and be in range for at least
        # one candidate — semantic correctness is reviewed, range is
        # machine-checked so citations cannot silently rot past EOF).
        text = DATA_FLOW.read_text()
        checked = 0
        for path_text, first, last in CITATION_RE.findall(text):
            if "*" in path_text or path_text.startswith(("http", "//")):
                continue
            line = int(last or first)
            if (ROOT / path_text).is_file():
                candidates = [ROOT / path_text]
            else:
                # Bare basenames and package-relative shorthands
                # (e.g. "sip/LinphoneEngine.kt:416") resolve by suffix.
                suffix = "/" + path_text
                candidates = [
                    p for p in ROOT.rglob(Path(path_text).name)
                    if ".git" not in p.parts and p.is_file()
                    and p.as_posix().endswith(suffix)
                ]
                if not candidates and "/" not in path_text:
                    candidates = [
                        p for p in ROOT.rglob(path_text)
                        if ".git" not in p.parts and p.is_file()
                    ]
                self.assertTrue(
                    candidates, f"citation target not found: {path_text}:{first}")
            checked += 1
            in_range = any(
                p.is_file()
                and len(p.read_text(errors="ignore").splitlines()) >= line
                for p in candidates
            )
            with self.subTest(citation=f"{path_text}:{first}"):
                self.assertTrue(in_range, f"citation out of range: {path_text}:{line}")
        self.assertGreater(checked, 50, "citation scan matched implausibly few")

    def test_privacy_draft_matches_shipped_asset(self):
        # The in-app dialog displays the raw asset; the doc draft must
        # stay byte-identical to it (SettingsDialogs says "copied
        # verbatim") so the reviewed draft is what users see.
        self.assertTrue(SHIPPED_NOTICE.is_file(), "shipped privacy_notice.txt missing")
        self.assertEqual(PRIVACY_NOTICE.read_bytes(), SHIPPED_NOTICE.read_bytes())

    def test_privacy_notice_finalized_no_draft_markers(self):
        # Owner decision 2026-12-18: the public policy at
        # aitokenfurnace.com is the source of truth; neither the doc
        # draft nor the shipped asset may carry draft markers or the
        # placeholder contact, and both must carry the public URL and
        # the Contact Us form route.
        for path in (PRIVACY_NOTICE, SHIPPED_NOTICE):
            text = path.read_text()
            with self.subTest(path=path.name):
                self.assertNotIn("Draft only", text)
                self.assertNotIn("MAINTAINER TO INSERT", text)
                self.assertIn(
                    "aitokenfurnace.com/projects/evensteven/privacy", text)
                self.assertIn("aitokenfurnace.com/contact", text)

    def test_privacy_notice_exists_and_mentions_key_categories(self):
        self.assertTrue(
            PRIVACY_NOTICE.is_file(), "docs/PRIVACY-NOTICE-DRAFT.md is missing"
        )
        notice_lower = PRIVACY_NOTICE.read_text().lower()
        for word in KEY_CATEGORY_WORDS:
            with self.subTest(category=word):
                self.assertIn(word, notice_lower)


if __name__ == "__main__":
    unittest.main()
