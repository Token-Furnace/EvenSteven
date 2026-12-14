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
    if types != "0x00000045" and sorted(types.split("|")) != ["camera", "dataSync", "phoneCall"]:
        raise ValueError(f"Review SIP foreground service types {types!r}")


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
    print(f"Verified release package, SDK floor, debug flags and {len(PERMISSIONS)} permissions")
