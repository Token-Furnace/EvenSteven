"""Manifest gate for the smsRoleProof flavor (#38/#39 activation slice).

The proof flavor manifest must declare the full SMS/MMS permission set
and RoleManager-eligible components (exported, permission-guarded,
intent-filtered), while the RELEASE manifest must declare none of the
SMS permissions or carrier components — proof activation must never
leak into the shipped build.
"""

import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
NS = {"android": "http://schemas.android.com/apk/res/android"}


def components(manifest):
    out = {}
    for tag in ("receiver", "activity", "service"):
        for el in manifest.iter(tag):
            name = el.get(f"{{{NS['android']}}}name")
            actions = [a.get(f"{{{NS['android']}}}name") for a in el.iter("action")]
            schemes = [d.get(f"{{{NS['android']}}}scheme") for d in el.iter("data")]
            out[name] = {
                "enabled": el.get(f"{{{NS['android']}}}enabled"),
                "exported": el.get(f"{{{NS['android']}}}exported"),
                "permission": el.get(f"{{{NS['android']}}}permission"),
                "actions": actions,
                "schemes": schemes,
                "mime": [d.get(f"{{{NS['android']}}}mimeType") for d in el.iter("data")],
            }
    return out


def permissions(manifest):
    return {
        el.get(f"{{{NS['android']}}}name")
        for el in manifest.iter("uses-permission")
    }


class SmsRoleProofManifest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.proof = ET.parse(ROOT / "app/src/smsRoleProof/AndroidManifest.xml").getroot()
        cls.release = ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()

    def test_proof_declares_sms_permission_set(self):
        perms = permissions(self.proof)
        for perm in (
            "android.permission.RECEIVE_SMS",
            "android.permission.READ_SMS",
            "android.permission.SEND_SMS",
            "android.permission.RECEIVE_MMS",
            "android.permission.RECEIVE_WAP_PUSH",
            "android.permission.WRITE_SMS",
        ):
            self.assertIn(perm, perms)

    def test_proof_components_are_role_eligible_shape(self):
        comps = components(self.proof)
        sms = comps["org.evensteven.phone.sms.eligibility.SmsDeliveryEligibilityReceiver"]
        self.assertEqual(sms["enabled"], "true")
        self.assertEqual(sms["exported"], "true")
        self.assertEqual(sms["permission"], "android.permission.BROADCAST_SMS")
        self.assertIn("android.provider.Telephony.SMS_DELIVER", sms["actions"])

        mms = comps["org.evensteven.phone.sms.eligibility.MmsDeliveryEligibilityReceiver"]
        self.assertEqual(mms["permission"], "android.permission.BROADCAST_WAP_PUSH")
        self.assertIn("android.provider.Telephony.WAP_PUSH_DELIVER", mms["actions"])
        self.assertIn("application/vnd.wap.mms-message", mms["mime"])

        compose = comps["org.evensteven.phone.sms.eligibility.ComposeEligibilityActivity"]
        self.assertEqual(compose["exported"], "true")
        self.assertIn("android.intent.action.SENDTO", compose["actions"])
        self.assertIn("android.intent.action.VIEW", compose["actions"])
        for scheme in ("sms", "smsto", "mms", "mmsto"):
            self.assertIn(scheme, compose["schemes"])
        # #1152: the share entry declares the supported picture types; video waits
        # for the #1151 video send pipeline, so it must not be claimed here.
        self.assertIn("android.intent.action.SEND", compose["actions"])
        for mime in ("image/jpeg", "image/gif"):
            self.assertIn(mime, compose["mime"])
        self.assertNotIn("video/mp4", compose["mime"])

        respond = comps["org.evensteven.phone.sms.eligibility.RespondEligibilityService"]
        self.assertEqual(respond["permission"], "android.permission.SEND_RESPOND_VIA_MESSAGE")
        self.assertIn("android.intent.action.RESPOND_VIA_MESSAGE", respond["actions"])

        role_lost = comps["org.evensteven.phone.sms.eligibility.SmsRoleLostReceiver"]
        self.assertEqual(role_lost["enabled"], "true")
        self.assertEqual(role_lost["exported"], "true")
        self.assertIn("android.provider.action.DEFAULT_SMS_PACKAGE_CHANGED", role_lost["actions"])

        rejected = comps["org.evensteven.phone.sms.eligibility.SmsRejectedReceiver"]
        self.assertEqual(rejected["enabled"], "true")
        self.assertEqual(rejected["exported"], "true")
        self.assertIn("android.provider.Telephony.SMS_REJECTED", rejected["actions"])
        self.assertIn("android.provider.Telephony.SIM_FULL", rejected["actions"])

    def test_proof_share_filter_has_default_category_and_picture_types(self):
        proof = ET.parse(ROOT / "app/src/smsRoleProof/AndroidManifest.xml").getroot()
        activity = None
        for el in proof.iter("activity"):
            if el.get(f"{{{NS['android']}}}name") == "org.evensteven.phone.sms.eligibility.ComposeEligibilityActivity":
                activity = el
        self.assertIsNotNone(activity)
        send_filters = []
        sendto_filters = []
        for f in activity.iter("intent-filter"):
            actions = [a.get(f"{{{NS['android']}}}name") for a in f.iter("action")]
            if "android.intent.action.SEND" in actions:
                send_filters.append(f)
            if "android.intent.action.SENDTO" in actions:
                sendto_filters.append(f)
        self.assertEqual(len(send_filters), 1)
        send = send_filters[0]
        categories = [c.get(f"{{{NS['android']}}}name") for c in send.iter("category")]
        self.assertIn("android.intent.category.DEFAULT", categories)
        mimes = [d.get(f"{{{NS['android']}}}mimeType") for d in send.iter("data")]
        self.assertIn("image/jpeg", mimes)
        self.assertIn("image/gif", mimes)
        self.assertNotIn("video/mp4", mimes)
        self.assertNotIn("android.intent.category.BROWSABLE", categories)
        # SENDTO/VIEW filter unchanged: its schemes and actions stay in its own filter.
        self.assertEqual(len(sendto_filters), 1)
        sendto = sendto_filters[0]
        schemes = [d.get(f"{{{NS['android']}}}scheme") for d in sendto.iter("data")]
        for scheme in ("sms", "smsto", "mms", "mmsto"):
            self.assertIn(scheme, schemes)
        view_actions = [a.get(f"{{{NS['android']}}}name") for a in sendto.iter("action")]
        self.assertIn("android.intent.action.VIEW", view_actions)

    def test_release_manifest_has_no_sms_activation_surface(self):
        perms = permissions(self.release)
        for perm in (
            "android.permission.RECEIVE_SMS",
            "android.permission.READ_SMS",
            "android.permission.SEND_SMS",
            "android.permission.RECEIVE_MMS",
            "android.permission.RECEIVE_WAP_PUSH",
            "android.permission.WRITE_SMS",
        ):
            self.assertNotIn(perm, perms)
        comps = components(self.release)
        for name in comps:
            self.assertNotIn("sms.eligibility", name or "")
            self.assertNotIn("SmsDelivery", name or "")


if __name__ == "__main__":
    unittest.main()
