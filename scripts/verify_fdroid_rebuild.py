"""Verify a separately rebuilt full APK against a pinned, signed GitHub APK."""
import argparse
import filecmp
import hashlib
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

from fdroidserver.apksigcopier import do_copy, extract_v2_sig, is_meta


def output(*args):
    return subprocess.check_output(args, text=True)


def verify(reference, rebuild, certificate):
    if not re.fullmatch("[0-9a-f]{64}", certificate):
        raise ValueError("Expected lowercase SHA-256 signing certificate fingerprint")
    identity = output("apksigner", "verify", "--print-certs", reference)
    signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\w+)$", identity, re.M)
    if signers != [certificate]:
        raise ValueError("Unexpected release signer")
    with zipfile.ZipFile(rebuild) as apk:
        entries = apk.namelist()
        if len(entries) != len(set(entries)) or any(map(is_meta, entries)):
            raise ValueError("Duplicate entry or signature metadata in rebuild")
    if extract_v2_sig(str(rebuild), expected=False) is not None:
        raise ValueError("Unexpected signing block in rebuild")
    badging = output("aapt", "dump", "badging", reference)
    if not badging.startswith("package: name='org.evensteven.phone' "):
        raise ValueError("Unexpected application ID")
    with zipfile.ZipFile(reference) as apk:
        names = apk.namelist()
        if len(names) != len(set(names)) or any(n.endswith("/libmsamr.so") for n in names):
            raise ValueError("Duplicate entry or bundled AMR plugin")
        for abi in ("arm64-v8a", "armeabi-v7a"):
            for lib in ("liblinphone.so", "libgojni.so"):
                if f"lib/{abi}/{lib}" not in names:
                    raise ValueError(f"Missing full-app library {abi}/{lib}")
    with tempfile.TemporaryDirectory() as folder:
        copied = Path(folder) / "reconstructed.apk"
        do_copy(str(reference), str(rebuild), str(copied))
        output("apksigner", "verify", copied)
        if not filecmp.cmp(reference, copied, shallow=False):
            raise ValueError("Reconstructed APK differs from signed reference")
    subprocess.run([sys.executable, Path(__file__).with_name("verify-16k-apk.py"),
                    "--abi", "arm64-v8a", "--require-zipalign", reference], check=True)
    with reference.open("rb") as stream:
        print("Reproduced signed APK", hashlib.file_digest(stream, "sha256").hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("signed", type=Path)
    parser.add_argument("unsigned", type=Path)
    parser.add_argument("certificate")
    args = parser.parse_args()
    verify(args.signed, args.unsigned, args.certificate)
