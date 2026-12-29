#!/usr/bin/env bash
set -euo pipefail

# Build script for EvenSteven's embedded userspace Tailscale (tsnet) bridge.
# Telemetry (logtail) and unused Tailscale services are stripped at compile time.
#
# Required environment variables:
#   ANDROID_HOME / ANDROID_SDK_ROOT
#   ANDROID_NDK_HOME (NDK r27 or newer required; see 16K note below)
#   JAVA_HOME (JDK 17)
#   go + gomobile/gobind on PATH, pinned to golang.org/x/mobile
#   python3 (stdlib only; pin-manifest + version checks)
#     v0.0.0-20261202152028-1141fba19917 (the version in tailscale-bridge/go.mod):
#       go install golang.org/x/mobile/cmd/gomobile@v0.0.0-20261202152028-1141fba19917
#       go install golang.org/x/mobile/cmd/gobind@v0.0.0-20261202152028-1141fba19917
#
# 16K page-size note (EVENSTEVEN-ALIGN): gomobile's generated libgojni.so must be
# linked with a 16384-byte max page size or Android 16 KiB devices reject it.
# Both max and common page sizes are passed explicitly below; NDK r27+ is required so every target
# uses the same external linker behaviour.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_AAR="${ROOT_DIR}/app/libs/tailscale-bridge.aar"
LAB_AAR="${ROOT_DIR}/app/libs/tailscale-bridge-lab.aar"

# --- 16K alignment gate ---------------------------------------------------
NDK_REVISION="$(awk -F'= *' '/^Pkg.Revision/{print $2}' "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}/source.properties")"
NDK_MAJOR="${NDK_REVISION%%.*}"
if [ -z "${NDK_MAJOR}" ] || [ "${NDK_MAJOR}" -lt 27 ]; then
  echo "error: ANDROID_NDK_HOME must be NDK r27+ (found '${NDK_REVISION:-unknown}')" >&2
  exit 1
fi
# Android bind in x/mobile 1141fba19917 uses the installed Android NDK.
# buildEnvInit sets gomobilepath for a nonempty GOPATH before os.Stat.
# Do not run gomobile init here: it installs gobind@latest (init.go).
# CI exercises this script with an empty GOPATH/pkg/gomobile cache.
GOMOBILE_PIN="v0.0.0-20261202152028-1141fba19917"
for tool in gomobile gobind; do
  tool_path="$(command -v "$tool")" || {
    echo "error: $tool is missing (see pinned install commands above)" >&2
    exit 1
  }
  if ! go version -m "$tool_path" | awk -v wanted="$GOMOBILE_PIN" '
    $1 == "mod" && $2 == "golang.org/x/mobile" && $3 == wanted { pinned = 1 }
    END { exit !pinned }
  '; then
    echo "error: $tool must be built from golang.org/x/mobile $GOMOBILE_PIN" >&2
    exit 1
  fi
done
export CGO_LDFLAGS="${CGO_LDFLAGS:-} -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
# ---------------------------------------------------------------------------

mkdir -p "${ROOT_DIR}/app/libs"
cd "${ROOT_DIR}/tailscale-bridge"

# Everyday APKs have a separate mandatory Android CI run for the same source.
if [[ "${1:-}" != "--ci-tested" ]]; then
  go test -v ./...
fi

# bind OUT [EXTRA_TAGS]
bind() {
  gomobile bind \
    -target="android/arm64,android/arm" \
    -androidapi 26 \
    -javapkg="org.evensteven" \
    -trimpath \
    -tags="ts_omit_logtail,ts_omit_ssh,ts_omit_taildrop,ts_omit_webclient,ts_omit_serve,ts_omit_drive,ts_omit_capture,ts_omit_bird,ts_omit_kube,ts_omit_aws,ts_omit_completion,ts_omit_tap${2:-}" \
    -ldflags="-s -w -buildid=" \
    -o "$1" \
    .
}

# Standard bridge: the only one release builds use. It has no remote control.
bind "${OUT_AAR}"
# Lab bridge: adds the remote-control tailnet listener. Only debug builds use
# it (docs/REMOTE-CONTROL.md).
bind "${LAB_AAR}" ",remotecontrol"

rm -f "${ROOT_DIR}/app/libs/tailscale-bridge-sources.jar" "${ROOT_DIR}/app/libs/tailscale-bridge-lab-sources.jar"
echo "Built ${OUT_AAR} and ${LAB_AAR}"
sha256sum "${OUT_AAR}" "${LAB_AAR}"
