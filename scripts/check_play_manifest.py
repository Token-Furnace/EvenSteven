"""Review the merged release, including permissions introduced by libraries."""
import argparse
from pathlib import Path
import xml.etree.ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"
PERMISSIONS = Path(__file__).with_name("play-permissions.txt").read_text().splitlines()


def check_foreground_services(app):
    name = "org.evensteven.phone.service.SipForegroundService"
    services = [service for service in app.findall("service")
                if service.get(ANDROID + "name") == name or ANDROID + "foregroundServiceType" in service.attrib]
    if len(services) != 1 or services[0].get(ANDROID + "name") != name:
        raise ValueError("Review foreground service inventory")
    service = services[0]
    for flag in ("exported", "stopWithTask"):
        if service.get(ANDROID + flag) != "false":
            raise ValueError(f"Review SIP service {flag}")
    types = service.get(ANDROID + "foregroundServiceType", "")
    # Gradle emits symbolic names. Bundletool dumps the compiled bitmask.
    if types != "0x400000c4" and sorted(types.split("|")) != ["camera", "microphone", "phoneCall", "specialUse"]:
        raise ValueError(f"Review SIP foreground service types {types!r}")


def check_default_dialer(app):
    """Keep the release consistent with the Default Phone handler declaration."""
    def component(tag, name):
        matches = [node for node in app.findall(tag) if node.get(ANDROID + "name") == name]
        if (len(matches) != 1 or matches[0].get(ANDROID + "enabled", "true") != "true"
                or matches[0].get(ANDROID + "exported") != "true"):
            raise ValueError(f"Review default dialer component {name}")
        return matches[0]

    def named(node, path, name):
        return any(child.get(ANDROID + "name") == name for child in node.findall(path))

    if app.get(ANDROID + "enabled", "true") != "true":
        raise ValueError("Default dialer application disabled")
    activity = component("activity", "org.evensteven.phone.ui.MainActivity")
    schemes = set()
    for intent in activity.findall("intent-filter"):
        if (named(intent, "action", "android.intent.action.DIAL")
                and named(intent, "category", "android.intent.category.DEFAULT")):
            data = intent.findall("data")
            if not data:
                schemes.add(None)
            elif all(set(item.attrib) == {ANDROID + "scheme"} for item in data):
                schemes.update(item.get(ANDROID + "scheme") for item in data)
    if not {None, "tel"} <= schemes:
        raise ValueError("Default dialer needs plain and tel DIAL intents")

    service = component("service", "org.evensteven.phone.telecom.EvenStevenInCallService")
    ui = [meta.get(ANDROID + "value") for meta in service.findall("meta-data")
          if meta.get(ANDROID + "name") == "android.telecom.IN_CALL_SERVICE_UI"]
    if (service.get(ANDROID + "permission") != "android.permission.BIND_INCALL_SERVICE"
            or not named(service, "intent-filter/action", "android.telecom.InCallService")
            or ui != ["true"]):
        raise ValueError("Review default dialer InCallService binding and UI")


def check_call_screening(app):
    """Exactly one screening service, bindable only by Telecom (issue #35)."""
    candidates = []
    for service in app.findall("service"):
        actions = [action.get(ANDROID + "name")
                   for action in service.findall("intent-filter/action")]
        if "android.telecom.CallScreeningService" in actions:
            candidates.append(service)
    if len(candidates) != 1:
        raise ValueError("Review call screening service inventory")
    service = candidates[0]
    if (service.get(ANDROID + "permission") != "android.permission.BIND_SCREENING_SERVICE"
            or service.get(ANDROID + "exported") != "true"
            or service.get(ANDROID + "enabled") == "false"):
        raise ValueError("Review call screening service binding")


def check_backup(app):
    """#834 (DESIGN-C 3.5): call history and transcripts are app-private and
    must never leave the device through backup or device transfer."""
    if app.get(ANDROID + "allowBackup", "true") != "false":
        raise ValueError("Review android:allowBackup (must be false)")
    for attr in ("fullBackupContent", "dataExtractionRules", "backupAgent", "restoreAnyVersion"):
        if app.get(ANDROID + attr) is not None:
            raise ValueError(f"Review backup configuration android:{attr}")


SMS_PERMISSIONS = [f"android.permission.{n}" for n in (
    "READ_SMS", "RECEIVE_MMS", "RECEIVE_SMS", "RECEIVE_WAP_PUSH", "SEND_SMS")]
SMS_SCHEMES = {"sms", "smsto", "mms", "mmsto"}
# The four entry points Android and Play require of a default SMS app:
# (tag, class, guard permission, action, schemes, MIME type).
SMS_COMPONENTS = (
    ("receiver", "SmsDeliveryEligibilityReceiver", "BROADCAST_SMS",
     "android.provider.Telephony.SMS_DELIVER", set(), None),
    ("receiver", "MmsDeliveryEligibilityReceiver", "BROADCAST_WAP_PUSH",
     "android.provider.Telephony.WAP_PUSH_DELIVER", set(), "application/vnd.wap.mms-message"),
    ("activity", "ComposeEligibilityActivity", None,
     "android.intent.action.SENDTO", SMS_SCHEMES, None),
    ("service", "RespondEligibilityService", "SEND_RESPOND_VIA_MESSAGE",
     "android.intent.action.RESPOND_VIA_MESSAGE", SMS_SCHEMES, None),
)
SMS_ACTIONS = {row[3] for row in SMS_COMPONENTS} | {
    "android.provider.Telephony.SMS_RECEIVED", "android.provider.Telephony.WAP_PUSH_RECEIVED"}


def permissions_for(mode):
    """Exact permission list: the Play bundle ("sms", docs/PLAY-BUNDLE.md) or any other release."""
    if mode == "sms" and not set(SMS_PERMISSIONS) <= set(PERMISSIONS):
        raise ValueError("Review the SMS permissions in play-permissions.txt")
    return PERMISSIONS


def check_sms_components(app, mode):
    """SMS entry points: exactly the default-SMS-app set in the SMS bundle, none elsewhere."""
    found = {(node.tag, node.get(ANDROID + "name"), action.get(ANDROID + "name"))
             for node in app for action in node.findall("intent-filter/action")
             if action.get(ANDROID + "name") in SMS_ACTIONS}
    package = "org.evensteven.phone.sms.eligibility."
    expected = {(tag, package + cls, action) for tag, cls, _, action, _, _ in SMS_COMPONENTS}
    if found != (expected if mode == "sms" else set()):
        raise ValueError(f"Review SMS components {sorted(found)}")
    if mode != "sms":
        return
    for tag, cls, guard, action, schemes, mime in SMS_COMPONENTS:
        nodes = [n for n in app.findall(tag) if n.get(ANDROID + "name") == package + cls]
        if (len(nodes) != 1 or nodes[0].get(ANDROID + "exported") != "true"
                or nodes[0].get(ANDROID + "enabled", "true") != "true"
                or nodes[0].get(ANDROID + "permission") != (guard and "android.permission." + guard)):
            raise ValueError(f"Review SMS component {cls}")
        filters = [f for f in nodes[0].findall("intent-filter")
                   if any(a.get(ANDROID + "name") == action for a in f.findall("action"))]
        if len(filters) != 1:
            raise ValueError(f"Review SMS component {cls} intent filters")
        intent = filters[0]
        categories = [c.get(ANDROID + "name") for c in intent.findall("category")]
        needs_default = action in ("android.intent.action.SENDTO",
                                   "android.intent.action.RESPOND_VIA_MESSAGE")
        if needs_default and categories.count("android.intent.category.DEFAULT") != 1:
            raise ValueError(f"Review SMS component {cls} DEFAULT category")
        data = intent.findall("data")
        if ({d.get(ANDROID + "scheme") for d in data} - {None} != schemes
                or {d.get(ANDROID + "mimeType") for d in data} - {None} != ({mime} if mime else set())):
            raise ValueError(f"Review SMS component {cls} data")


def check(root, mode="standard"):
    if root.tag != "manifest" or root.get("package") != "org.evensteven.phone":
        raise ValueError("Unexpected package")
    if len(root.findall("uses-sdk")) != 1 or int(root.find("uses-sdk").get(ANDROID + "targetSdkVersion", "0")) < 36:
        raise ValueError("Review target SDK")
    if len(root.findall("application")) != 1:
        raise ValueError("Expected one application")
    for flag in ("debuggable", "testOnly"):
        if root.find("application").get(ANDROID + flag, "false") != "false":
            raise ValueError(f"Release must disable {flag}")
    check_backup(root.find("application"))
    check_default_dialer(root.find("application"))
    check_call_screening(root.find("application"))
    check_foreground_services(root.find("application"))
    check_sms_components(root.find("application"), mode)
    expected = permissions_for(mode)
    names = []
    for node in root:
        if node.tag.startswith("uses-permission"):
            if node.tag != "uses-permission" or set(node.attrib) != {ANDROID + "name"}:
                raise ValueError(f"Review permission scope {node.tag} {node.attrib}")
            names.append(node.attrib[ANDROID + "name"])
    if sorted(names) != expected:
        raise ValueError(f"Review permission changes. Added {sorted(set(names) - set(expected))}, "
                         f"removed {sorted(set(expected) - set(names))}. Check duplicates and order in baseline.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest")
    parser.add_argument("--mode", choices=("standard", "sms"), default="standard",
                        help="sms: the Play bundle with SMS (docs/PLAY-BUNDLE.md). standard: no SMS")
    args = parser.parse_args()
    check(ET.parse(args.manifest).getroot(), args.mode)
    print(f"Verified {args.mode} release package, SDK floor, debug flags, call screening "
          f"service, SMS entry points and {len(permissions_for(args.mode))} permissions")
