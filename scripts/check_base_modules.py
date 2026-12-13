"""Stop new native dependencies from silently entering the cellular base."""
import sys
from pathlib import Path
from zipfile import ZipFile

# Current migration ceiling, not a list of required libraries. The alignment
# verifier independently enforces required inputs for each distribution.
ABIS = {"arm64-v8a", "armeabi-v7a"}
BASE = {"libandroidx.graphics.path.so", "libc++_shared.so"}
EMBEDDED = {"libgojni.so"}
SIP = set("""libZXing.so libbctoolbox.so libjpeg.so libjsoncpp.so liblinphone.so
libmediastreamer2.so libmsaaudio.so libmsamr.so libmsandroidcamera2.so
libmswebrtc.so libortp.so libsrtp2.so libturbojpeg.so""".split())


def check(path):
    prefix = "base/" if path.suffix == ".aab" else ""
    seen = set()
    with ZipFile(path) as package:
        for entry in package.infolist():
            name = entry.filename
            if not name.startswith(prefix) or not name.lower().endswith(".so"):
                continue
            parts = name[len(prefix):].split("/")
            if (len(parts) != 3 or parts[0] != "lib" or parts[1] not in ABIS
                    or parts[2] not in BASE | EMBEDDED | SIP):
                raise ValueError(f"Unexpected base library {name}. Isolate optional code in a feature.")
            if name in seen:
                raise ValueError(f"Duplicate base library {name}")
            seen.add(name)
    if not seen:
        raise ValueError("No base native inventory found")
    return len(seen)


if __name__ == "__main__":
    for artifact in sys.argv[1:]:
        print(artifact, check(Path(artifact)), "base libraries")
