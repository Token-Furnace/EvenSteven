"""Exercise the prefix script's real CMake arguments with a tiny C project."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class PrefixFlags(unittest.TestCase):
    @unittest.skipUnless(shutil.which("cmake") and shutil.which("cc"), "needs CMake and cc")
    def test_android_include_and_custom_cflags(self):
        source = (ROOT / "scripts/build-clean-linphone-prefix.sh").read_text()
        build = source[source.index("build() {"):source.index("build external/decaf")]
        target = source[source.index("build mediastreamer2 "):source.index("# Static AMR codecs")]
        with tempfile.TemporaryDirectory(prefix="prefix test ") as tmp:
            work = Path(tmp)
            (work / "logs").mkdir()
            project = work / "src/mediastreamer2"
            headers = project / "src/android"
            headers.mkdir(parents=True)
            (headers / "android_fixture.h").write_text("#define FROM_ANDROID 1\n")
            (project / "check.c").write_text(
                '#include <android_fixture.h>\n'
                '_Static_assert(FROM_ANDROID && FROM_CALLER, "missing flags");\n'
            )
            (project / "CMakeLists.txt").write_text(
                "cmake_minimum_required(VERSION 3.16)\nproject(Flags C)\n"
                "add_library(check OBJECT check.c)\n"
            )
            result = subprocess.run(
                ["bash", "-euc", "TC=()\n" + build + target],
                env=dict(os.environ, JOBS="1", WORK_DIR=tmp, CMAKE_C_FLAGS="-DFROM_CALLER=1"),
                capture_output=True, text=True,
            )
            self.assertEqual(result.returncode, 0, result.stderr)


class FdroidGo(unittest.TestCase):
    """Run the actual recipe commands against a fake source-only Go tree."""

    def bootstrap(self, version, produce=True):
        text = (ROOT / "fdroid/org.evensteven.phone.yml").read_text()
        commands = [line[8:] for line in text.splitlines() if line.startswith("      - ")]
        end = next(i for i, cmd in enumerate(commands) if cmd.startswith("go install "))
        self.assertIn("export GOTOOLCHAIN=local", commands[:end])
        start = commands.index("export GOTOOLCHAIN=local")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "src").mkdir()
            (root / "bin").mkdir()
            (root / "VERSION").write_text("go1.27.4\n")
            bootstrap = root / "bootstrap/bin"
            bootstrap.mkdir(parents=True)
            go = bootstrap / "go"
            go.write_text('#!/bin/sh\necho "$BOOT"\n')
            go.chmod(0o755)
            make = root / "src/make.bash"
            make.write_text("#!/bin/sh\n" + (
                f"printf '#!/bin/sh\necho {version}\n' > ../bin/go\nchmod +x ../bin/go\n" if produce else "exit 0\n"))
            make.chmod(0o755)
            script = "\n".join(commands[start:end]).replace("$$go$$", tmp).replace("$$NDK$$", tmp)
            return subprocess.run(["bash", "-euc", script], cwd=tmp, text=True, capture_output=True,
                                  env={"BOOT": str(bootstrap.parent), "HOME": tmp,
                                       "PATH": f"{bootstrap}:/usr/bin:/bin"})

    def test_bootstrap_from_source(self):
        result = self.bootstrap("go1.27.4")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_missing_compiler_stops_before_install(self):
        self.assertNotEqual(self.bootstrap("", produce=False).returncode, 0)

    def test_wrong_version_stops_before_install(self):
        self.assertNotEqual(self.bootstrap("go1.26.0").returncode, 0)


class LinphoneRepository(unittest.TestCase):
    def test_only_linphone_url_changes_and_missing_url_stops_build(self):
        recipe = (ROOT / "fdroid/org.evensteven.phone.yml").read_text()
        lines = recipe.splitlines()
        commands = [
            line[8:] + (" " + lines[index + 1].strip() if line.startswith("      - sed -i '/^        maven {$/") else "")
            for index, line in enumerate(lines)
            if line.startswith("      - ") and
            (line.endswith(" ../settings.gradle.kts") or line.startswith("      - sed -i '/^        maven {$/"))
        ]
        self.assertEqual(len(commands), 2)
        original = (ROOT / "settings.gradle.kts").read_text()
        with tempfile.TemporaryDirectory() as tmp:
            app = Path(tmp) / "app"
            app.mkdir()
            settings = app.parent / "settings.gradle.kts"
            original += '\n        maven {\n            url = uri("https://example.org/")\n        }\n'
            settings.write_text(original)
            def rewrite():
                return subprocess.run(["bash", "-ec", "\n".join(commands)],
                                      cwd=app, env={**os.environ, "HOME": tmp})
            self.assertEqual(rewrite().returncode, 0)
            self.assertEqual(settings.read_text(), original.replace(
                'maven {\n            url = uri("https://download.linphone.org/maven_repository/")',
                'mavenLocal {'))
            self.assertNotIn("file://", settings.read_text())
            self.assertNotEqual(rewrite().returncode, 0)


class BridgeFlags(unittest.TestCase):
    def test_bind_environment(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "scripts").mkdir()
            (root / "tailscale-bridge").mkdir()
            (root / "source.properties").write_text("Pkg.Revision = 27.2.12479018\n")
            script = root / "scripts/build-tailscale-bridge.sh"
            shutil.copy(ROOT / "scripts" / script.name, script)
            for tool, body in {
                "go": 'echo "mod golang.org/x/mobile v0.0.0-20261202152028-1141fba19917"',
                "gobind": "exit 1",
                "gomobile": 'test "$1" = bind || exit 1\necho "$CGO_LDFLAGS" > ../app/libs/tailscale-bridge.aar\ncp ../app/libs/tailscale-bridge.aar ../app/libs/tailscale-bridge-lab.aar',
            }.items():
                path = root / tool
                path.write_text("#!/bin/sh\n" + body + "\n")
                path.chmod(0o755)
            env = dict(os.environ, PATH=tmp + ":" + os.environ["PATH"],
                       ANDROID_NDK_HOME=tmp, CGO_LDFLAGS="-lm")
            subprocess.run(["bash", script], env=env, check=True, capture_output=True)
            self.assertEqual((root / "app/libs/tailscale-bridge.aar").read_text().split(),
                             ["-lm", "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384"])
