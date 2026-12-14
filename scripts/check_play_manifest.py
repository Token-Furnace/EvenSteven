"""Review the merged release, including permissions introduced by libraries."""
import sys
from pathlib import Path
import xml.etree.ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"
PERMISSIONS = Path(__file__).with_name("play-permissions.txt").read_text().splitlines()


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
