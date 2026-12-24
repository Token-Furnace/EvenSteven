import unittest
from unittest import mock

import upstream_drift as drift


class UpstreamDriftTest(unittest.TestCase):
    def test_newest_skips_prereleases(self):
        self.assertEqual("5.5.52", drift.newest(["5.5.9", "5.5.52", "5.6.0-alpha.1"]))
        self.assertIsNone(drift.newest(["1.0.0-beta1"]))

    def test_pins_are_read_from_the_repository(self):
        self.assertIn(("org.linphone", "linphone-sdk-android"), drift.maven_pins(drift.ROOT))
        self.assertIn(("ai.moonshine", "moonshine-voice"), drift.maven_pins(drift.ROOT))
        self.assertIn("tailscale.com", drift.go_pins(drift.ROOT))
        self.assertIn("openssl/openssl", dict(drift.native_pins(drift.ROOT)))

    def test_upstream_text_cannot_mention_or_link(self):
        body = drift.render("a" * 40, {"main": (1, [("abc123456", "`@x` fixes #1")])}, [], [])
        self.assertIn("`'@x' fixes #1`", body)

    def test_issue_is_updated_not_duplicated(self):
        body = drift.render("a" * 40, {}, [("x", "1", "2")], [])
        calls = []

        def api(path, data=None, method=None):
            calls.append((method, path))
            return [{"number": 7, "body": body}] if method is None else {}

        with mock.patch.object(drift, "api", api):
            drift.update_issue(body, True)
        self.assertEqual(["PATCH"], [m for m, _ in calls if m])


if __name__ == "__main__":
    unittest.main()
