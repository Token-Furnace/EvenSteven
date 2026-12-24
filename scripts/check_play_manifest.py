"""Review the merged release, including permissions introduced by libraries."""
import sys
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


def check(root):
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
    names = []
    for node in root:
        if node.tag.startswith("uses-permission"):
            if node.tag != "uses-permission" or set(node.attrib) != {ANDROID + "name"}:
                raise ValueError(f"Review permission scope {node.tag} {node.attrib}")
            names.append(node.attrib[ANDROID + "name"])
    if sorted(names) != PERMISSIONS:
        raise ValueError(f"Review permission changes. Added {sorted(set(names) - set(PERMISSIONS))}, "
                         f"removed {sorted(set(PERMISSIONS) - set(names))}. Check duplicates and order in baseline.")


if __name__ == "__main__":
    check(ET.parse(sys.argv[1]).getroot())
    print(f"Verified release package, SDK floor, debug flags, call screening "
          f"service and {len(PERMISSIONS)} permissions")
