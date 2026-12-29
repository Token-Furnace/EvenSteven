import hashlib
import copy
from pathlib import Path
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile
from unittest.mock import patch

import check_play_manifest as manifest_checker
from check_play_manifest import (
    ANDROID, PERMISSIONS, SMS_COMPONENTS, SMS_PERMISSIONS, check)


class Manifest(unittest.TestCase):
    def setUp(self):
        self.root = ET.Element("manifest", package="org.evensteven.phone")
        ET.SubElement(self.root, "uses-sdk").set(ANDROID + "targetSdkVersion", "36")
        app = ET.SubElement(self.root, "application")
        # Mirrors the shipped manifest: app-private history/transcripts are
        # never backed up (DESIGN-C 3.5, #834).
        app.set(ANDROID + "allowBackup", "false")
        self.service = ET.SubElement(app, "service")
        self.service.set(ANDROID + "name", "org.evensteven.phone.service.SipForegroundService")
        self.service.set(ANDROID + "exported", "false")
        self.service.set(ANDROID + "stopWithTask", "false")
        self.service.set(ANDROID + "foregroundServiceType", "phoneCall|specialUse|camera|microphone")
        self.dialer = ET.SubElement(app, "activity", {
            ANDROID + "name": "org.evensteven.phone.ui.MainActivity", ANDROID + "exported": "true"})
        for scheme in (None, "tel"):
            intent = ET.SubElement(self.dialer, "intent-filter")
            ET.SubElement(intent, "action").set(ANDROID + "name", "android.intent.action.DIAL")
            ET.SubElement(intent, "category").set(ANDROID + "name", "android.intent.category.DEFAULT")
            if scheme:
                ET.SubElement(intent, "data").set(ANDROID + "scheme", scheme)
        self.calls = ET.SubElement(app, "service", {
            ANDROID + "name": "org.evensteven.phone.telecom.EvenStevenInCallService",
            ANDROID + "exported": "true", ANDROID + "permission": "android.permission.BIND_INCALL_SERVICE"})
        ET.SubElement(self.calls, "meta-data", {
            ANDROID + "name": "android.telecom.IN_CALL_SERVICE_UI", ANDROID + "value": "true"})
        binding = ET.SubElement(self.calls, "intent-filter")
        ET.SubElement(binding, "action").set(ANDROID + "name", "android.telecom.InCallService")
        self.screening = ET.SubElement(app, "service", {
            ANDROID + "name": "org.evensteven.phone.telecom.ScreeningCallScreeningService",
            ANDROID + "exported": "true",
            ANDROID + "permission": "android.permission.BIND_SCREENING_SERVICE"})
        screening_binding = ET.SubElement(self.screening, "intent-filter")
        ET.SubElement(screening_binding, "action").set(
            ANDROID + "name", "android.telecom.CallScreeningService")
        for name in PERMISSIONS:
            ET.SubElement(self.root, "uses-permission").set(ANDROID + "name", name)

    def test_baseline(self):
        check(self.root)

    def add_sms(self):
        """The SMS bundle: the SMS permissions missing from the baseline and the four default-SMS entry points."""
        for name in SMS_PERMISSIONS:
            if name not in PERMISSIONS:
                ET.SubElement(self.root, "uses-permission").set(ANDROID + "name", name)
        app, nodes = self.root.find("application"), {}
        for tag, cls, guard, action, schemes, mime in SMS_COMPONENTS:
            node = nodes[cls] = ET.SubElement(app, tag, {
                ANDROID + "name": "org.evensteven.phone.sms.eligibility." + cls,
                ANDROID + "exported": "true"})
            if guard:
                node.set(ANDROID + "permission", "android.permission." + guard)
            intent = ET.SubElement(node, "intent-filter")
            ET.SubElement(intent, "action").set(ANDROID + "name", action)
            if action in ("android.intent.action.SENDTO", "android.intent.action.RESPOND_VIA_MESSAGE"):
                ET.SubElement(intent, "category").set(ANDROID + "name", "android.intent.category.DEFAULT")
            for scheme in sorted(schemes):
                ET.SubElement(intent, "data").set(ANDROID + "scheme", scheme)
            if mime:
                ET.SubElement(intent, "data").set(ANDROID + "mimeType", mime)
        return nodes

    def test_sms_bundle_only_in_sms_mode(self):
        self.add_sms()
        check(self.root, "sms")
        with self.assertRaises(ValueError):
            check(self.root)

    def test_sms_role_filter_requires_default_and_no_duplicates(self):
        nodes = self.add_sms()
        for cls, node in nodes.items():
            action = node.find("intent-filter/action")
            saved = action.get(ANDROID + "name")
            action.set(ANDROID + "name", "x.WRONG")
            with self.subTest(cls=cls, change="wrong action"), self.assertRaisesRegex(ValueError, "SMS components"):
                check(self.root, "sms")
            action.set(ANDROID + "name", saved)
        for cls in ("ComposeEligibilityActivity", "RespondEligibilityService"):
            intent = nodes[cls].find("intent-filter")
            category = intent.find("category")
            intent.remove(category)
            with self.subTest(cls=cls, change="missing DEFAULT"), self.assertRaisesRegex(ValueError, "DEFAULT"):
                check(self.root, "sms")
            intent.append(category)
        for cls, node in nodes.items():
            duplicate = copy.deepcopy(node.find("intent-filter"))
            node.append(duplicate)
            with self.subTest(cls=cls, change="duplicate role filter"), self.assertRaisesRegex(ValueError, "intent filters"):
                check(self.root, "sms")
            node.remove(duplicate)
        check(self.root, "sms")

    def test_sms_data_must_be_in_the_action_filter(self):
        nodes = self.add_sms()
        for cls in ("MmsDeliveryEligibilityReceiver", "ComposeEligibilityActivity", "RespondEligibilityService"):
            node = nodes[cls]
            intent = node.find("intent-filter")
            moved = intent.find("data")
            intent.remove(moved)
            other = ET.SubElement(node, "intent-filter")
            ET.SubElement(other, "action").set(ANDROID + "name", "x.UNRELATED")
            other.append(moved)
            with self.subTest(cls=cls), self.assertRaisesRegex(ValueError, "data"):
                check(self.root, "sms")
            node.remove(other)
            intent.append(moved)
        check(self.root, "sms")

    def test_sms_permission_must_remain_in_reviewed_baseline(self):
        self.add_sms()
        for permission in SMS_PERMISSIONS:
            with self.subTest(permission=permission), patch.object(
                manifest_checker, "PERMISSIONS", [p for p in PERMISSIONS if p != permission]
            ), self.assertRaisesRegex(ValueError, "play-permissions.txt"):
                check(self.root, "sms")

    def test_sms_mode_needs_the_sms_parts(self):
        with self.assertRaises(ValueError):
            check(self.root, "sms")

    def test_sms_component_drift(self):
        for cls, node in self.add_sms().items():
            for attr, bad in (("exported", "false"), ("enabled", "false"), ("permission", "x.WRONG")):
                old = node.get(ANDROID + attr)
                node.set(ANDROID + attr, bad)
                with self.subTest(cls=cls, attr=attr), self.assertRaisesRegex(ValueError, "SMS component"):
                    check(self.root, "sms")
                if old is None:
                    del node.attrib[ANDROID + attr]
                else:
                    node.set(ANDROID + attr, old)
            data = node.find("intent-filter/data")
            if data is not None:
                node.find("intent-filter").remove(data)
                with self.subTest(cls=cls), self.assertRaisesRegex(ValueError, "data"):
                    check(self.root, "sms")
                node.find("intent-filter").append(data)
        check(self.root, "sms")

    def test_sms_component_without_permission_is_caught(self):
        app = self.root.find("application")
        intent = ET.SubElement(ET.SubElement(app, "receiver", {ANDROID + "name": "x.Y"}), "intent-filter")
        ET.SubElement(intent, "action").set(ANDROID + "name", "android.provider.Telephony.SMS_RECEIVED")
        with self.assertRaisesRegex(ValueError, "SMS components"):
            check(self.root)

    def test_backup_must_be_disabled(self):
        # #834 (DESIGN-C 3.5): call history + transcripts are app-private.
        app = self.root.find("application")
        saved = app.attrib.copy()
        try:
            app.attrib.pop(ANDROID + "allowBackup")
            with self.assertRaisesRegex(ValueError, "allowBackup"):
                check(self.root)
            app.set(ANDROID + "allowBackup", "true")
            with self.assertRaisesRegex(ValueError, "allowBackup"):
                check(self.root)
            app.set(ANDROID + "allowBackup", "false")
            for attr in ("fullBackupContent", "dataExtractionRules"):
                app.set(ANDROID + attr, "@xml/backup_rules")
                with self.assertRaisesRegex(ValueError, attr):
                    check(self.root)
                app.attrib.pop(ANDROID + attr)
        finally:
            app.attrib = saved

    def test_bundle_and_merged_foreground_types(self):
        for types in ("0x400000c4", "specialUse|camera|phoneCall|microphone"):
            self.service.set(ANDROID + "foregroundServiceType", types)
            check(self.root)

    def test_phone_handler_drift_with_unchanged_permissions(self):
        for node, attr, value in (
            (self.root.find("application"), "enabled", "false"),
            (self.dialer, "exported", "false"),
            (self.dialer, "enabled", "false"),
            (self.dialer[0].find("action"), "name", "android.intent.action.VIEW"),
            (self.dialer[1].find("category"), "name", "android.intent.category.BROWSABLE"),
            (self.dialer[1].find("data"), "scheme", "sip"),
            (self.calls, "enabled", "false"),
            (self.calls, "exported", "false"),
            (self.calls, "permission", "android.permission.CALL_PHONE"),
            (self.calls.find("meta-data"), "value", "false"),
            (self.calls.find("intent-filter/action"), "name", "android.telecom.ConnectionService"),
        ):
            with self.subTest(node=node.tag, attr=attr, value=value):
                saved = node.attrib.copy()
                node.set(ANDROID + attr, value)
                try:
                    with self.assertRaisesRegex(ValueError, "dialer"):
                        check(self.root)
                finally:
                    node.attrib = saved

    def test_call_screening_service_drift(self):
        # Correct declaration passes (baseline in test_baseline); each drift
        # below must fail the merged-manifest check (issue #35).
        app = self.root.find("application")
        with self.subTest(drift="missing service"):
            app.remove(self.screening)
            try:
                with self.assertRaisesRegex(ValueError, "screening"):
                    check(self.root)
            finally:
                app.append(self.screening)
        for node, attr, value in (
            (self.screening, "permission", "android.permission.CALL_PHONE"),
            (self.screening, "exported", "false"),
            (self.screening, "enabled", "false"),
            (self.screening.find("intent-filter/action"), "name",
             "android.telecom.ConnectionService"),
        ):
            with self.subTest(attr=attr, value=value):
                saved = node.attrib.copy()
                node.set(ANDROID + attr, value)
                try:
                    with self.assertRaisesRegex(ValueError, "screening"):
                        check(self.root)
                finally:
                    node.attrib = saved
        with self.subTest(drift="duplicate service"):
            extra = ET.SubElement(app, "service", self.screening.attrib)
            extra_binding = ET.SubElement(extra, "intent-filter")
            ET.SubElement(extra_binding, "action").set(
                ANDROID + "name", "android.telecom.CallScreeningService")
            with self.assertRaisesRegex(ValueError, "screening"):
                check(self.root)
            app.remove(extra)
        check(self.root)

    def test_service_drift_without_permission_changes(self):
        for attr, value in (("foregroundServiceType", "phoneCall|camera"),
                            ("foregroundServiceType", "phoneCall|specialUse|camera"),
                            ("foregroundServiceType", "0x000000c5"),
                            ("foregroundServiceType", "phoneCall|specialUse|camera|camera"),
                            ("name", "org.evensteven.phone.OtherService"),
                            ("exported", "true"), ("stopWithTask", "true")):
            with self.subTest(attr=attr, value=value):
                saved = self.service.attrib.copy()
                self.service.set(ANDROID + attr, value)
                with self.assertRaises(ValueError):
                    check(self.root)
                self.service.attrib = saved

    def test_service_count_and_missing_types(self):
        app = self.root.find("application")
        extra = ET.SubElement(app, "service", self.service.attrib)
        with self.assertRaises(ValueError):
            check(self.root)
        app.remove(extra)
        del self.service.attrib[ANDROID + "foregroundServiceType"]
        with self.assertRaises(ValueError):
            check(self.root)

    def test_drift(self):
        for tag in ("uses-permission", "uses-permission-sdk-23"):
            node = ET.SubElement(self.root, tag)
            node.set(ANDROID + "name", "android.permission.READ_SMS")
            with self.assertRaises(ValueError):
                check(self.root)
            self.root.remove(node)
        self.root[-1].set(ANDROID + "maxSdkVersion", "30")
        with self.assertRaises(ValueError):
            check(self.root)
        self.root.remove(self.root[-1])
        with self.assertRaises(ValueError):
            check(self.root)

    def test_release_identity(self):
        for node, attr, value in ((self.root, "package", "wrong"),
                                  (self.root[0], ANDROID + "targetSdkVersion", "35"),
                                  (self.root[1], ANDROID + "debuggable", "true"),
                                  (self.root[1], ANDROID + "testOnly", "true")):
            old = node.attrib.copy()
            node.set(attr, value)
            with self.assertRaises(ValueError):
                check(self.root)
            node.attrib = old


class Upload(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.directory = Path(temp.name)
        src = Path(__file__).resolve().with_name("VerifyPlayUpload.java")
        subprocess.run(["javac", "--release", "17", "-d", cls.directory, src], check=True)
        store = ["-keystore", "fixture.p12", "-storepass", "disposable"]
        cls.pins = []
        for alias in ("upload", "other", "Android Debug"):
            key = ["keytool", *store, "-alias", alias]
            subprocess.run([*key, "-genkeypair", "-keyalg", "EC", "-dname", "CN=" + alias],
                           cwd=cls.directory, check=True, capture_output=True)
            cert = subprocess.check_output([*key, "-exportcert"], cwd=cls.directory)
            cls.pins.append(hashlib.sha256(cert).hexdigest())
        cls.sign = ["jarsigner", *store]

    def bundle(self, alias="upload", member="base/manifest/AndroidManifest.xml"):
        with zipfile.ZipFile(self.directory / "test.aab", "w") as archive:
            archive.writestr(member, b"fixture")
        if alias:
            subprocess.run([*self.sign, "test.aab", alias], cwd=self.directory, check=True, capture_output=True)

    def verify(self, upload=0, app=1):
        return subprocess.run(["java", "VerifyPlayUpload", "test.aab", self.pins[upload], self.pins[app]],
                              cwd=self.directory, capture_output=True, text=True)

    def test_certificate_roles(self):
        self.bundle()
        result = self.verify()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Unexpected upload", self.verify(1, 0).stderr)
        self.assertIn("separate upload", self.verify(0, 0).stderr)

    def test_debug_and_missing_base(self):
        self.bundle("Android Debug")
        self.assertIn("Debug signer", self.verify(2).stderr)
        self.bundle(member="other")
        self.assertIn("Missing base", self.verify().stderr)

    def test_unsigned_or_partial(self):
        self.bundle(None)
        self.assertIn("one verified signer", self.verify().stderr)
        self.bundle()
        with zipfile.ZipFile(self.directory / "test.aab", "a") as archive:
            archive.writestr("META-INF/extra", b"unsigned")
        self.assertIn("one verified signer", self.verify().stderr)

    def test_modified_signed_payload(self):
        self.bundle()
        path = self.directory / "test.aab"
        with zipfile.ZipFile(path) as archive:
            members = {name: archive.read(name) for name in archive.namelist()}
        members["base/manifest/AndroidManifest.xml"] = b"changed"
        with zipfile.ZipFile(path, "w") as archive:
            for name, data in members.items():
                archive.writestr(name, data)
        self.assertIn("SecurityException", self.verify().stderr)
