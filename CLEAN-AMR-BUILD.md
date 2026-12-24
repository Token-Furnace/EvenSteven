# Clean offline rebuild of libmsamr.so (16 KiB)

Note: the app now ships Linphone SDK 5.5.52. This recipe and the checked-in
`libmsamr.so` are still from 5.4.129; 5.5 keeps the modules below inside the SDK
repository, so the per-module pin checks need rework before a 5.5 rebuild.

Rebuilds the arm64 `libmsamr.so` plugin with its pinned Linphone 5.4.129
dependency prefix from pinned local sources. Use separate, empty prefix and work directories.
Keep the prefix in place while building the plugin.

## Prerequisites

- Linux host with `bash`, `git`, `tar`, `python3`, CMake >= 3.22, `readelf` (binutils)
- Android NDK r27+ (r30.0.16248370 proven) passed via `--ndk-dir`
- A Linphone SDK 5.4.129 superproject checkout with submodules initialized at
  the pins enforced by `scripts/build-clean-linphone-prefix.sh`
  (bctoolbox, ortp, mediastreamer2, msamr, external/{opencore-amr, vo-amrwbenc,
  decaf, mbedtls (+framework submodule), srtp})
- This EvenSteven clone (for `scripts/build-libmsamr-arm64.sh`, the pin
  manifest, and the 16K verifier)

## Commands

```sh
# 1. Build the clean prefix (fails closed on wrong pin / dirty module /
#    missing input; --allow-dirty builds from pinned objects anyway and says so)
scripts/build-clean-linphone-prefix.sh \
  --linphone-dir /path/to/linphone-sdk-5.4.129 \
  --ndk-dir      /path/to/android-ndk-r30 \
  --prefix       /path/to/clean-prefix \
  --work-dir     /path/to/scratch-build \
  --jobs 4

# 2. Build + grade the plugin against that prefix (candidate only, no install)
export ANDROID_NDK_HOME=/path/to/android-ndk-r30
export MSAMR_SRC=/path/to/scratch-build/src/msamr
export LINPHONE_ARM64_PREFIX=/path/to/clean-prefix
scripts/build-libmsamr-arm64.sh

# 3. Only after reviewing the graded candidate:
scripts/build-libmsamr-arm64.sh --install   # with the same environment
```

The plugin must have 16 KiB PT_LOAD/RELRO compatibility, identical DT_NEEDED and
DT_SONAME, and every baseline AMR/plugin-init export preserved. Byte equality
with a previously shipped binary is not expected across NDK versions.
See `ALIGN16K.md` for the gate design and `scripts/build-libmsamr-arm64.sh`
header for the full pin list.
