#!/usr/bin/env bash
# Check final APK contents independently of Gradle's input checks.
set -euo pipefail
apk=${1:?APK path required}
variant=${2:?standard or fdroid required}
args=(--abi arm64-v8a --require-lib libgojni.so --require-zipalign)
case "$variant" in
  standard) args+=(--require-lib libmsamr.so) ;;
  fdroid) ;;
  *) exit 2 ;;
esac
python3 - "$apk" "$variant" <<'PY'
from sys import argv
from zipfile import ZipFile

with ZipFile(argv[1]) as apk:
    names = apk.namelist()
for abi in ("arm64-v8a", "armeabi-v7a"):
    for lib in ("libgojni.so", "liblinphone.so"):
        if names.count(f"lib/{abi}/{lib}") != 1:
            raise SystemExit(f"Missing or duplicate {abi}/{lib}")
    if argv[2] == "standard" and names.count(f"lib/{abi}/libmsamr.so") != 1:
        raise SystemExit(f"Missing or duplicate AMR for {abi}")
if argv[2] == "fdroid" and any(n.split("/")[-1] == "libmsamr.so" for n in names):
    raise SystemExit("Unexpected AMR in F-Droid variant")
PY
export ZIPALIGN="$(find "$ANDROID_HOME/build-tools" -name zipalign -type f | sort -V | tail -1)"
test -x "$ZIPALIGN"
python3 scripts/verify-16k-apk.py "${args[@]}" "$apk"
