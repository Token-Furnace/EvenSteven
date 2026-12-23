# Android 16 KiB native library checks

An APK can pass ZIP alignment while a shared library inside it still has
4 KiB ELF segments. The previous ARM64 AMR plugin and Go bridge had this
problem. Android can fail to load them even if the first screen opens.

## Check a build

Run the following commands from the project root with Gradle 8.14.9 and Python 3 on the PATH.
The final check also needs Android SDK Build Tools with `zipalign -P 16`.

```sh
scripts/build-tailscale-bridge.sh
gradle :app:verifyRelease16kNativeInputs :app:assembleRelease
python3 scripts/verify-16k-apk.py --abi arm64-v8a \
  --require-lib libgojni.so --require-lib libmsamr.so --require-lib liblinphone.so \
  --require-zipalign app/build/outputs/apk/release/app-release-unsigned.apk
python3 -m unittest discover -s scripts -p 'test_*.py'
```

The Gradle check runs automatically in each variant's `preBuild`. It scans
the resolved runtime AARs and the variant's JNI directories before app
compilation. The ABI filters, APK splits and checker all use `shippedAbis`.
This project ships ARM64 and ARMv7. Only ARM64 is a 64-bit target.
Standard ARM64 builds require the Go bridge, the AMR plugin and liblinphone.
The draft F-Droid recipe removes the prebuilt AMR plugin and sets
`fdroidWithoutAmr=true` in the build checkout. Only the pre-build AMR
presence check is skipped. The Go bridge is still required, and every
present 64-bit library is still graded. The standard release APK check
always requires the Go bridge, the AMR plugin and liblinphone (the AMR
requirement drops out only for the F-Droid no-AMR recipe above). Use NDK r27 or newer and install both
pinned Go tools without running `gomobile init`, which installs
`gobind@latest`.

The F-Droid recipe pins commit `c266ecae7431416f1d52123d28fe2e7364b8737b`
(an immutable 40-hex SHA; `scripts/fdroid_checks.py` enforces the format). For a pre-merge rehearsal use a checkout
that contains that commit. Before submission, update the version and
revision together to a release containing the changes. The recipe builds
Linphone SDK from source and redirects only its Maven repository to the
local build. The Go source library needs a bootstrap compiler from
trixie-backports. Check the resulting compiler version before installing
either mobile tool.

The final CI job checks the actual release APK downloaded from the build
job. It catches omissions and substitutions that occur during packaging,
including changes after the early check.

The bundle-splits CI step instead generates the device-selected APK set
from that same job's release AAB with pinned bundletool (version and jar
SHA-256 verified before execution) and one device spec,
`scripts/device-spec-arm64.json`. One spec is complete for this gate:
ARM64 is the only shipped 64-bit ABI (`shippedAbis` in
`app/build.gradle.kts`); x86/x86_64 libraries are excluded from
packaging, so an x86_64 spec would grade a product nobody receives;
and armeabi-v7a is 32-bit, where 16 KiB alignment grading does not
apply (the verifier reports ELF32 libraries ungraded and refuses a
set with no graded APK rather than passing vacuously). If 32-bit split
*presence* ever needs asserting, add it as a presence-only check, not a
second grading spec. The step records the AAB, `.apks`, device-spec and
bundletool jar SHA-256 values plus the verifier output into the
uploaded `dist/` evidence (`bundle-inputs.sha256`, `bundle-splits.txt`,
both listed in `SHA256SUMS`) and the evidence manifest names the gate
`verify-arm64-bundle-splits=pass`, joining the graded AAB digest to the
split set that was checked. For a separate x86-64 build,
use `--abi x86_64` and specify the library names shipped by that build.
Repeat `--require-lib` for each required name. A value like
`arm64-v8a/libmsamr.so` scopes a requirement to one selected ABI.

The checks validate ELF class and architecture against the ABI directory.
Every LOAD segment must have a power-of-two alignment of at least 16 KiB
and congruent file and virtual offsets. Rounding the GNU RELRO end up to
16 KiB must leave writable data outside the protected range. The APK check
also rejects duplicate native entries and checks the data offsets of
uncompressed libraries. Compressed libraries still undergo ELF checks.
Use `--json` for per-library hashes and segment details.

## Rebuild the affected libraries

* **Go bridge.** `scripts/build-tailscale-bridge.sh` runs the Go tests,
  checks the versions embedded in the installed gomobile and gobind
  executables, and links with a 16 KiB maximum page size. It builds
  `android/arm64,android/arm` and writes the ignored
  `app/libs/tailscale-bridge.aar`. Follow the installation instructions
  at the top of that script. Use Android NDK r27 or newer.
* **AMR plugin.** Follow [the offline ARM64 rebuild](CLEAN-AMR-BUILD.md).
  The Android plugin is a CMake `MODULE`. Its own link command sets the
  page sizes and SONAME. The build checks all 33 pinned msamr source files,
  required AMR-NB and AMR-WB exports, dynamic dependencies and ELF layout
  before the optional install step. The checked-in ARM64 plugin has SHA-256
  `759c1e61e3351ba242702f611426a5244ba9d7cb747fb5d314c85dc434efdc78`.
  The original compiler invocation for those bytes was not retained.
  The documented recipe reproduces the interface and alignment.
  Different toolchains and build paths can produce different bytes.
  The ARMv7 plugin is unchanged.

## Runtime verification

Record the commit, APK SHA-256, signer and complete native inventory.
Measure the device with `adb shell getconf PAGE_SIZE`. On both 4096 and
16384 byte devices, cold-start the app and check for a compatibility
warning. Exercise the Go bridge through JNI and load the AMR plugin in
the app process. Check both narrowband and wideband encode/decode paths.
If instrumentation uses an isolated package, compare each native library
with the CI artifact and report the two APK identities separately.
These checks cover native compatibility. Call behavior and network
connectivity need separate tests.

See [Android's 16 KB page size guide](https://developer.android.com/guide/practices/page-sizes).
