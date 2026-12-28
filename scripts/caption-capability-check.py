#!/usr/bin/env python3
"""Can this phone transcribe? NPU check and CPU speed test (#1543), from the adb shell.

  caption-capability-check.py APK [--model DIR] [--route npu|cpu] [--runs N] [--json FILE]

Installs nothing, plays nothing and reads no app data. APK is a debug build with
live captions: its code and libraries are copied to one folder in /data/local/tmp,
together with the model in DIR (the unpacked archive of the matching pack in
NpuModelPack.kt), and removed again. Without --model only the NPU driver is
checked. The phone is the one adb selects (ANDROID_SERIAL).

"load" is processing time per time of speech with two people speaking; lower is
faster. Stops by itself when the phone is hot, low on battery, or out of time.
Exit: 0 finished (also when the phone is too slow), 1 error, 3 stopped by a guard.
"""
import argparse
import json
import pathlib
import re
import signal
import subprocess
import sys
import tempfile
import time
import zipfile

REMOTE = "/data/local/tmp/evensteven-caption-check"
CLIP = "assets/captions/speed-test-clip.wav"
MAIN = "org.evensteven.phone.lab.CaptionCheckMain"
CODE_FILES = ("code.jar", "clip.wav", "pid")
LIB_FILES = ("libsherpa-onnx-jni.so", "libQnnHtp.so", "libQnnSystem.so", "libQnnHtpV79Skel.so", "libQnnHtpV79Stub.so")
MODEL_FILES = ("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx",
               "encoder.bin", "decoder.bin", "joiner.bin", "tokens.txt")
# Everything this script ever puts on the phone, by full name: nothing else is removed.
CLEAN_UP = (
    "rm -f -- /data/local/tmp/evensteven-caption-check/code.jar"
    " /data/local/tmp/evensteven-caption-check/clip.wav"
    " /data/local/tmp/evensteven-caption-check/pid"
    " /data/local/tmp/evensteven-caption-check/libsherpa-onnx-jni.so"
    " /data/local/tmp/evensteven-caption-check/libQnnHtp.so"
    " /data/local/tmp/evensteven-caption-check/libQnnSystem.so"
    " /data/local/tmp/evensteven-caption-check/libQnnHtpV79Skel.so"
    " /data/local/tmp/evensteven-caption-check/libQnnHtpV79Stub.so"
    " /data/local/tmp/evensteven-caption-check/encoder.int8.onnx"
    " /data/local/tmp/evensteven-caption-check/decoder.int8.onnx"
    " /data/local/tmp/evensteven-caption-check/joiner.int8.onnx"
    " /data/local/tmp/evensteven-caption-check/encoder.bin"
    " /data/local/tmp/evensteven-caption-check/decoder.bin"
    " /data/local/tmp/evensteven-caption-check/joiner.bin"
    " /data/local/tmp/evensteven-caption-check/tokens.txt"
)
CLEAN_UP_FOLDER = "rmdir -- /data/local/tmp/evensteven-caption-check"


class Stopped(Exception):
    pass


def split_apk(apk, out):
    """Code, libraries and clip of the APK as separate files; returns their paths."""
    out = pathlib.Path(out)
    files = []
    with zipfile.ZipFile(apk) as source:
        names = source.namelist()
        if CLIP not in names or "lib/arm64-v8a/" + LIB_FILES[0] not in names:
            raise SystemExit(f"{apk}: not an arm64 debug build with the transcription check")
        code = out / "code.jar"
        with zipfile.ZipFile(code, "w", zipfile.ZIP_DEFLATED) as jar:
            for name in names:
                if re.fullmatch(r"classes\d*\.dex", name):
                    jar.writestr(name, source.read(name))
        files.append(code)
        wanted = {CLIP: "clip.wav", **{"lib/arm64-v8a/" + lib: lib for lib in LIB_FILES}}
        for name, target in wanted.items():
            if name in names:
                (out / target).write_bytes(source.read(name))
                files.append(out / target)
    return files


def parse_result(output):
    for line in output.splitlines():
        if line.startswith("CAPTION-CHECK "):
            return json.loads(line[len("CAPTION-CHECK "):])
    return None


def parse_battery(text):
    """(degrees C, percent) from `dumpsys battery`."""
    def number(key):
        return int(re.search(rf"^\s*{key}: (-?\d+)", text, re.M).group(1))
    return number("temperature") / 10, number("level")


def parse_thermal(text):
    """Android's heat step, 0 = none; None when the phone does not say."""
    found = re.search(r"Thermal Status: (\d+)", text)
    return int(found.group(1)) if found else None


class Phone:
    def __init__(self, args):
        self.args = args
        self.deadline = time.monotonic() + args.max_minutes * 60

    def shell(self, command, check=True):
        done = subprocess.run(["adb", "shell", command], capture_output=True, text=True,
                              stdin=subprocess.DEVNULL, timeout=60)
        if check and done.returncode:
            raise RuntimeError(f"adb shell failed: {command}: {(done.stderr or done.stdout).strip()}")
        return done.stdout

    def guard(self, start=False):
        heat, level = parse_battery(self.shell("dumpsys battery"))
        limit = self.args.start_c if start else self.args.stop_c
        if heat > limit:
            raise Stopped(f"battery {heat} C, limit {limit} C")
        if level < self.args.min_battery:
            raise Stopped(f"battery {level} %, minimum {self.args.min_battery} %")
        if time.monotonic() > self.deadline:
            raise Stopped(f"time limit {self.args.max_minutes} min")
        return heat, level

    def watch(self, command):
        """Runs a long command, looking at the guards every few seconds."""
        with tempfile.TemporaryFile("w+") as log:
            job = subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
            try:
                while True:
                    try:
                        job.wait(5)
                        break
                    except subprocess.TimeoutExpired:
                        self.guard()
            except BaseException:
                if job.poll() is None:
                    job.kill()
                    job.wait()
                # Ending adb leaves the program on the phone running; it left its number.
                self.shell(f"[ ! -f {REMOTE}/pid ] || kill $(cat {REMOTE}/pid)", check=False)
                raise
            log.seek(0)
            return job.returncode, log.read()


def check(args):
    phone = Phone(args)
    heat, level = phone.guard(start=True)
    print(f"start: battery {heat} C, {level} %", flush=True)
    results = []
    with tempfile.TemporaryDirectory() as local:
        files = split_apk(args.apk, local)
        if args.model:
            files += [f for f in (pathlib.Path(args.model) / name for name in MODEL_FILES) if f.is_file()]
        size = sum(f.stat().st_size for f in files)
        free = int(phone.shell("df -k /data/local/tmp").splitlines()[-1].split()[3]) * 1024
        if free < size + 1_000_000_000:
            raise Stopped(f"only {free // 1_000_000} MB free, the check needs {size // 1_000_000} MB and 1 GB to spare")
        if phone.shell(f"ls -d {REMOTE} 2>/dev/null", check=False).strip():
            raise SystemExit(f"{REMOTE} exists already: another check runs, or one was cut off. Look first.")
        phone.shell(f"mkdir {REMOTE}")
        try:
            started = time.monotonic()
            for file in files:
                code, text = phone.watch(["adb", "push", str(file), f"{REMOTE}/{file.name}"])
                if code:
                    raise RuntimeError(f"push of {file.name} failed: {text.strip()[-300:]}")
            print(f"copied {size // 1_000_000} MB in {time.monotonic() - started:.0f} s", flush=True)
            # The dash keeps the route in its place.
            model = REMOTE if args.model else "-"
            for _ in range(args.runs):
                before = phone.guard()[0]
                code, text = phone.watch([
                    "adb", "shell",
                    f"cd {REMOTE} && echo $$ > pid && LD_LIBRARY_PATH={REMOTE} CLASSPATH={REMOTE}/code.jar "
                    f"exec app_process {REMOTE} {MAIN} {REMOTE} {REMOTE}/clip.wav {model} {args.route}",
                ])
                result = parse_result(text)
                if result is None:
                    raise RuntimeError(f"no result, exit {code}: {text.strip()[-1500:]}")
                result["battery_c"] = [before, phone.guard()[0]]
                result["thermal_status"] = parse_thermal(phone.shell("dumpsys thermalservice", check=False))
                results.append(result)
                print(json.dumps(result), flush=True)
                if result["result"] == "ERROR":
                    raise RuntimeError(result.get("error"))
        finally:
            phone.shell(CLEAN_UP, check=False)
            phone.shell(CLEAN_UP_FOLDER, check=False)
            left = phone.shell(f"ls -d {REMOTE} 2>/dev/null", check=False).strip()
            print(f"clean-up: NOT EMPTY, look at {left}" if left else "clean-up: all files removed", flush=True)
    return results


def interrupted(number, _frame):
    raise Stopped(f"signal {signal.Signals(number).name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("apk")
    parser.add_argument("--model")
    parser.add_argument("--route", choices=("npu", "cpu"), default="")
    parser.add_argument("--runs", type=int, default=1)
    parser.add_argument("--json")
    parser.add_argument("--start-c", type=float, default=32.0, help="do not start above this battery temperature")
    parser.add_argument("--stop-c", type=float, default=37.0)
    parser.add_argument("--min-battery", type=int, default=30)
    parser.add_argument("--max-minutes", type=float, default=14)
    args = parser.parse_args()
    # Being ended from outside must not leave the model on the phone.
    for number in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
        signal.signal(number, interrupted)
    try:
        results = check(args)
    except Stopped as reason:
        print(f"STOPPED: {reason}")
        return 3
    except RuntimeError as error:
        print(f"ERROR: {error}")
        return 1
    if args.json:
        pathlib.Path(args.json).write_text(json.dumps(results, indent=1) + "\n")
    first = results[0]
    print(f"{first['phone']}, Android {first['android']}, chip {first['chip']}, route {first['route']}, "
          f"result {first['result']}")
    timed = sorted(r["load"] for r in results if "load" in r)
    if timed:
        print(f"load: best {timed[0]:.3f}, worst {timed[-1]:.3f} over {len(timed)} runs, limit {first['limit']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
