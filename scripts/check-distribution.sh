#!/usr/bin/env bash
# Check final APK contents independently of Gradle's input checks.
set -euo pipefail
apk=${1:?APK path required}
variant=${2:?standard or fdroid required}
args=(--abi arm64-v8a --require-lib libevensteven_codecs.so --require-zipalign)
case "$variant" in
  standard) args+=(--require-lib libmsamr.so) ;;
  fdroid) ;;
  *) exit 2 ;;
esac
# The Tailscale bridge library is always built, so libgojni.so is always
# required (no AAR-less variant exists anymore).
args+=(--require-lib libgojni.so)
python3 - "$apk" "$variant" <<'PY'
from sys import argv
from zipfile import ZipFile

def _is_dex(name):
    base = name.rsplit("/", 1)[-1]
    return base == "classes.dex" or (
        base.startswith("classes") and base.endswith(".dex") and base[7:-4].isdigit()
    )


with ZipFile(argv[1]) as apk:
    names = apk.namelist()
    dex = b"".join(apk.read(name) for name in names if _is_dex(name))
for abi in ("arm64-v8a", "armeabi-v7a"):
    required_libs = ("libgojni.so", "liblinphone.so")
    for lib in required_libs:
        if names.count(f"lib/{abi}/{lib}") != 1:
            raise SystemExit(f"Missing or duplicate {abi}/{lib}")
    if argv[2] == "standard" and names.count(f"lib/{abi}/libmsamr.so") != 1:
        raise SystemExit(f"Missing or duplicate AMR for {abi}")
    if argv[2] == "standard" and names.count(f"lib/{abi}/libmsbcg729.so") != 1:
        raise SystemExit(f"Missing or duplicate G.729 for {abi}")
if argv[2] == "fdroid" and any(n.split("/")[-1] == "libmsamr.so" for n in names):
    raise SystemExit("Unexpected AMR in F-Droid variant")
# F-Droid builds G.729 into the SDK (-DENABLE_G729=ON), never from the prebuilt plugin.
if argv[2] == "fdroid" and any(n.split("/")[-1] == "libmsbcg729.so" for n in names):
    raise SystemExit("Unexpected prebuilt G.729 plugin in F-Droid variant")
# Both variants ship the embedded Tailscale bridge; fail closed if no dex
# is collected (an empty dex cannot contain the tsbridge prefix).
# Intentionally no GMS/Firebase substring floor here: the prebuilt
# Linphone AAR dex legitimately contains Lcom/google/android/gms/ and
# Lcom/google/firebase/ refs, so a dex-substring rejection would fail
# the F-Droid smoke that reuses that prebuilt-AAR dex. Mitigation is the
# recipe source-strip (pinned by fdroid_checks recipe_firebase_stripped)
# plus Gradle excludes, not dex scanning.
if not dex:
    raise SystemExit("No dex bytes collected from APK (refusing vacuous pass)")
if b"Lorg/evensteven/tsbridge/" not in dex:
    raise SystemExit("Missing embedded Tailscale bridge (org.evensteven.tsbridge) classes")
# Video never runs on the CPU: the emulator allowance is debug source only.
if b"debug.evensteven.video.allow_sw" in dex:
    raise SystemExit("Release APK contains the software video override")
PY
export ZIPALIGN="$(find "$ANDROID_HOME/build-tools" -name zipalign -type f | sort -V | tail -1)"
test -x "$ZIPALIGN"
python3 scripts/verify-16k-apk.py "${args[@]}" "$apk"
# Release artifacts carry no remote-control class or string (switch-on
# only, docs/REMOTE-CONTROL.md); the guard must fail on a switch-on APK (-PremoteControl=true).
python3 scripts/check_no_remote_control.py "$apk"
