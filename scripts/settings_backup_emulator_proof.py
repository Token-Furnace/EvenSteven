#!/usr/bin/env python3
"""Emulator proof for issue #22: export with passphrase -> uninstall -> fresh install -> import -> compare.
Usage: proof.py VM PORT APK PASSES   (FAKE credentials only; adb runs on the emulator's VM via the standard seatssh helper)"""
import os, re, shlex, subprocess, sys, time
HELPER = "/home/worf/development/tmp/claude-shared-e3441408576828f6d98b9d9e/merge-helper"
ES = "/home/worf/development/android-worker-lab/es-ship"
sys.path.insert(0, ES)
import es_ship_emu as E
vm, port, apk, passes = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])
PKG = "org.evensteven.phone"
RCV = f"{PKG}/{PKG}.devfixture.DebugSettingsBackupReceiver"
ADB = f"/opt/android-sdk/platform-tools/adb -s emulator-{port}"
FAKE_SIP, FAKE_TS, PHRASE = "FAKE-sip-pass-7431", "tskey-auth-FAKEFAKE-proof0001", "proof-passphrase-2026-horse-staple"
REMOTE_APK = "~/proof-settings/app.apk"

def sh(cmd, t=300):
    p = subprocess.run([HELPER + "/seatssh", vm, f"{HELPER}/kh/{vm}", cmd], env=dict(os.environ, T=str(t)),
                       stdin=subprocess.DEVNULL, capture_output=True, text=True)
    return p.returncode, (p.stdout + p.stderr)

def bc(action, **extras):
    ex = " ".join(f"--es {k} {shlex.quote(v)}" for k, v in extras.items())
    rc, out = sh(f"{ADB} shell am broadcast -n {RCV} -a org.evensteven.phone.debug.{action} {ex}", 120)
    m = re.search(r'data="([^"]*)"', out)
    return m.group(1) if m else "NO-RESULT " + out.strip()[-160:]

def install():
    rc, out = sh(f"{ADB} install -r {REMOTE_APK}", 300)
    assert "Success" in out, out
def uninstall():
    sh(f"{ADB} shell am force-stop {PKG}; {ADB} uninstall {PKG}", 120)

E.ssh(vm, "mkdir -p ~/proof-settings")
E.copy(vm, [apk], "proof-settings/app.apk")
results = []
for n in range(1, passes + 1):
    t0 = time.time(); log = []
    def step(name, val): log.append((name, val)); print(f"  pass {n} [{time.time()-t0:5.1f}s] {name}: {val}", flush=True)
    uninstall(); install(); step("fresh install", "ok")
    step("empty state", s0 := bc("SETTINGS_STATE"))
    assert "lines=none" in s0 and "tsKey=-" in s0, s0
    step("seed", bc("SETTINGS_SEED", sipPassword=FAKE_SIP, tsKey=FAKE_TS))
    time.sleep(8)  # let SIP registration attempt happen
    before = bc("SETTINGS_STATE"); step("state before", before)
    assert "proof-line" in before and "reg=proof-line:" in before, before
    step("export", ex := bc("SETTINGS_EXPORT", file="backup.json", passphrase=PHRASE)); assert ex.startswith("OK"), ex
    rc, out = sh(f"{ADB} exec-out run-as {PKG} cat files/backup.json > ~/proof-settings/backup.json; wc -c < ~/proof-settings/backup.json; "
                 f"grep -c -e {FAKE_SIP} -e {FAKE_TS} -e proof-node ~/proof-settings/backup.json; head -c 220 ~/proof-settings/backup.json | tr -d '\\n'")
    step("file on host (size, plaintext-secret matches, head)", out.strip().replace("\n", " | "))
    uninstall(); install(); step("uninstalled + fresh install", "ok")
    after_wipe = bc("SETTINGS_STATE"); step("state after reinstall", after_wipe)
    assert "lines=none" in after_wipe and "tsKey=-" in after_wipe, after_wipe
    rc, out = sh(f"{ADB} shell run-as {PKG} sh -c 'cat > files/backup.json' < ~/proof-settings/backup.json 2>&1 || "
                 f"({ADB} exec-in run-as {PKG} sh -c 'cat > files/backup.json' < ~/proof-settings/backup.json)")
    wrong = bc("SETTINGS_IMPORT", file="backup.json", passphrase="wrong-passphrase-entirely"); step("import wrong passphrase", wrong)
    assert wrong == "FAIL WRONG_PASSPHRASE", wrong
    unchanged = bc("SETTINGS_STATE"); step("state after refused import", unchanged); assert unchanged == after_wipe
    step("import", imp := bc("SETTINGS_IMPORT", file="backup.json", passphrase=PHRASE)); assert imp.startswith("OK"), imp
    time.sleep(8)
    restored = bc("SETTINGS_STATE"); step("state after import", restored)
    strip = lambda s: re.sub(r" reg=.*", "", s)
    assert strip(restored) == strip(before), (before, restored)
    assert "reg=proof-line:" in restored, restored   # registration started for the restored line
    dt = time.time() - t0
    print(f"PASS {n}: {dt:.1f}s  (state identical, wrong passphrase refused, registration started)", flush=True)
    results.append(dt)
uninstall()
print("ALL PASSES:", " ".join(f"{x:.1f}s" for x in results))
