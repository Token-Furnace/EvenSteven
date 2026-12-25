import json
import unittest
from unittest import mock

import upstream_drift as drift


class UpstreamDriftTest(unittest.TestCase):
    def test_newest_skips_prereleases(self):
        self.assertEqual("5.5.52", drift.newest(["5.5.9", "5.5.52", "5.6.0-alpha.1"]))
        self.assertIsNone(drift.newest(["1.0.0-beta1"]))

    def test_gradle_plugin_pins_use_marker_coordinates(self):
        # Plugin markers really are published as <id>:<id>.gradle.plugin (the
        # plugin portal / Google Maven serve their maven-metadata.xml), so the
        # pins must keep that shape rather than the implementation artifact.
        pins = drift.maven_pins(drift.ROOT)
        self.assertIn(("com.android.application",
                       "com.android.application.gradle.plugin"), pins)
        self.assertIn(("org.jetbrains.kotlin.android",
                       "org.jetbrains.kotlin.android.gradle.plugin"), pins)
        self.assertIn(("com.google.devtools.ksp",
                       "com.google.devtools.ksp.gradle.plugin"), pins)

    def test_prerelease_pin_is_behind_its_stable_release(self):
        self.assertGreater(drift.version_key("1.0.0"), drift.version_key("1.0.0-beta1"))
        self.assertFalse(drift.version_key("1.0.0") > drift.version_key("1.0.0"))
        self.assertEqual(drift.version_key("1.0.0"), drift.version_key("1.0.0+build-1"))

        def offline(*args, **kwargs):
            raise OSError("offline")

        with mock.patch.object(drift, "maven_pins", lambda root: {
                ("com.google.mlkit", "genai-speech-recognition"): "1.0.0-beta1"}), \
                mock.patch.object(drift, "go_pins", lambda root: {}), \
                mock.patch.object(drift, "native_pins", lambda root: []), \
                mock.patch.object(drift, "maven_versions",
                                  lambda group, name: ["1.0.0-beta1", "1.0.0"]), \
                mock.patch.object(drift, "fetch", offline):
            rows, _ = drift.dependency_rows(drift.ROOT)
        self.assertIn(("com.google.mlkit:genai-speech-recognition",
                       "1.0.0-beta1", "1.0.0"), rows)

    def test_unparseable_native_tag_is_unchecked_not_a_crash(self):
        def offline(*args, **kwargs):
            raise OSError("offline")

        with mock.patch.object(drift, "maven_pins", lambda root: {}), \
                mock.patch.object(drift, "go_pins", lambda root: {}), \
                mock.patch.object(drift, "native_pins", lambda root: [
                    ("example/repo", "main"), ("example/other", "1.2.3-rc1")]), \
                mock.patch.object(drift, "fetch", offline):
            twin, unchecked = drift.dependency_rows(drift.ROOT)
        self.assertIn("example/repo (tag 'main')", unchecked)
        self.assertIn("example/other (tag '1.2.3-rc1')", unchecked)

    def test_compare_pages_and_marker_from_branch_head(self):
        def commit(i):
            return {"sha": "%09d%s" % (i, "0" * 31),
                    "commit": {"message": "upstream %d" % i}}

        commits = [commit(i) for i in range(1, 36)]
        head = commits[-1]["sha"]
        next_page = ('<https://api.github.com/repos/noizemind/NovaDialer/'
                     'compare/%s...%s?per_page=100&page=2>; rel="next"'
                     % ("b" * 40, head))

        def fetch_page(url, data=None, method=None):
            if "/branches" in url:
                return json.dumps(
                    [{"name": "main", "commit": {"sha": head}}]), ""
            if "page=2" in url:
                return json.dumps({"ahead_by": 35, "commits": commits[30:]}), ""
            return json.dumps({"ahead_by": 35, "commits": commits[:30]}), next_page

        with mock.patch.object(drift, "fetch_page", fetch_page):
            result = drift.upstream_commits("b" * 40)
            body = drift.render("b" * 40, result, [], [])
        ahead, listed, marker_head = result["main"]
        self.assertEqual(35, ahead)
        self.assertEqual(35, len(listed))
        self.assertEqual(head[:9], listed[-1][0])
        self.assertEqual(head[:9], marker_head)
        self.assertIn("<!-- upstream-heads: %s -->" % head[:9], body)

        # Even when the compare page is truncated, the marker is the branch
        # head, so later commits still change it and count as news.
        def truncated(url, data=None, method=None):
            if "/branches" in url:
                return json.dumps(
                    [{"name": "main", "commit": {"sha": head}}]), ""
            return json.dumps({"ahead_by": 35, "commits": commits[:30]}), ""

        with mock.patch.object(drift, "fetch_page", truncated):
            result = drift.upstream_commits("b" * 40)
        self.assertEqual(head[:9], result["main"][2])

    def test_render_marker_uses_head_even_if_listing_empty(self):
        body = drift.render("a" * 40, {"main": (3, [], "abc123456")}, [], [])
        self.assertIn("<!-- upstream-heads: abc123456 -->", body)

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
