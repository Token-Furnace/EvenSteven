#!/usr/bin/env bash
# Exercise the exact signing and reconstruction toolchain with disposable material.
set -euo pipefail
umask 077
if [[ $# != 2 ]]; then
    echo "Usage: $0 first-unsigned.apk independent-unsigned.apk" >&2
    exit 2
fi
[[ ! "$1" -ef "$2" ]]
cmp "$1" "$2"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
export TESTPASS=$(openssl rand -hex 24)
keytool -genkeypair -storetype PKCS12 -keystore "$work/test.p12" -storepass:env TESTPASS \
    -alias disposable -keyalg RSA -keysize 3072 -validity 2 -dname 'CN=Reproduction test only'
apksigner sign --alignment-preserved true --ks "$work/test.p12" --ks-pass env:TESTPASS \
    --v4-signing-enabled false --out "$work/reference.apk" "$1"
rm "$work/test.p12"
unset TESTPASS
cert=$(apksigner verify --print-certs "$work/reference.apk" | awk '/certificate SHA-256 digest:/ {print $NF}')
verifier="$(dirname "$0")/verify_fdroid_rebuild.py"
python3 "$verifier" "$work/reference.apk" "$2" "$cert"
reject() {
    local expected=$1
    shift
    if python3 "$verifier" "$@" >"$work/refusal.log" 2>&1; then
        echo "Unexpected acceptance" >&2
        exit 1
    fi
    grep -Fq "$expected" "$work/refusal.log" || { cat "$work/refusal.log" >&2; exit 1; }
}
reject 'Unexpected release signer' "$work/reference.apk" "$2" "$(printf '%064d' 0)"
reject 'in rebuild' "$work/reference.apk" "$work/reference.apk" "$cert"
python3 - "$2" "$work/changed.apk" <<'PY'
import shutil
import sys
import zipfile

path = shutil.copyfile(sys.argv[1], sys.argv[2])
with zipfile.ZipFile(path) as archive:
    offset = archive.getinfo("classes.dex").header_offset + 128
with open(path, "r+b") as apk:
    apk.seek(offset)
    value = apk.read(1)[0]
    apk.seek(offset)
    apk.write(bytes([value ^ 1]))
PY
reject 'DOES NOT VERIFY' "$work/reference.apk" "$work/changed.apk" "$cert"
echo 'Rejected wrong certificate, signed rebuild and changed DEX'
