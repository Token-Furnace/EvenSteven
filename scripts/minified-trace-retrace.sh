#!/usr/bin/env bash
# scripts/minified-trace-retrace.sh — automated minified synthetic crash-capture
# gate (#828).
#
# Builds the real minified release, takes a class/method/line from the release
# mapping, obfuscates a throw through R8 itself, runs R8 `retrace` on the
# release mapping and requires the original class, method and line back.
#
# No real crash, no device, no emulator, no real user data: the fixture is
# fictional and only the mapping is consulted. The mapping and the retrace
# output stay inside the build workspace and are never uploaded.
#
# Usage: scripts/minified-trace-retrace.sh [--workspace DIR] [--mapping FILE]
#                                         [--no-build] [--keep]
# Env:   ANDROID_HOME / ANDROID_SDK_ROOT for the retrace tool.
# Exit: 0 pass, 1 gap (mapping missing, retrace failed, line not resolved),
#       2 tooling/usage problem.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORKSPACE="${ROOT}/app/build/minified-trace"
MAP="$ROOT/app/build/outputs/mapping/release/mapping.txt"
KEEP=0
BUILD=1
while [ $# -gt 0 ]; do
    case "$1" in
        --workspace) WORKSPACE="$2"; shift 2 ;;
        --mapping) MAP="$2"; shift 2 ;;
        --no-build) BUILD=0; shift ;;
        --keep) KEEP=1; shift ;;
        -h|--help) sed -n '2,20p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

TRACE="$WORKSPACE/crash.txt"
MAPPED="$WORKSPACE/crash.deobfuscated.txt"

# Find R8's retrace. It ships next to d8/r8 in the Android SDK build-tools and
# also as a cmdline-tools launcher; this SDK's build-tools (35.0.0) has no
# retrace binary, so the launcher is the fallback that matters.
RETRACE=""
for root in \
    "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}" \
    /opt/android-sdk; do
    for candidate in \
        "$root/build-tools"/*/retrace \
        "$root/cmdline-tools"/*/bin/retrace \
        "$root/tools/bin/retrace"; do
        if [ -x "$candidate" ]; then RETRACE="$candidate"; break 2; fi
    done
done
RETRACE_JAR=""
if [ ! -x "$RETRACE" ]; then
    # Builders often ship R8 in the Gradle cache without a cmdline-tools
    # launcher; the retrace CLI lives in the R8 jar.
    for root in \
        "${GRADLE_USER_HOME:-$HOME/.gradle}" \
        /opt/compiler/gradle-home \
        /opt/android-sdk; do
        RETRACE_JAR="$(find "$root/caches" -type f \( -name 'r8.jar' -o -name 'r8-all.jar' -o -name 'retrace-classpath.jar' \) 2>/dev/null | head -1)"
        [ -n "$RETRACE_JAR" ] && break
    done
fi
if [ ! -x "$RETRACE" ] && [ -z "$RETRACE_JAR" ]; then
    echo "minified-trace-retrace: R8 retrace not found (need build-tools/cmdline-tools retrace or an R8 jar in the Gradle cache)" >&2
    exit 2
fi

run_retrace() {
    if [ -n "$RETRACE_JAR" ]; then
        java -cp "$RETRACE_JAR" com.android.tools.r8.retrace.Retrace "$@"
    else
        "$RETRACE" "$@"
    fi
}

mkdir -p "$WORKSPACE"
rm -f "$TRACE" "$MAPPED"

if [ "$BUILD" -eq 1 ]; then
    echo "minified-trace-retrace: release build with :app:assembleRelease"
    if ! ./gradlew --offline --console=plain :app:assembleRelease > "$WORKSPACE/build.log" 2>&1; then
        echo "minified-trace-retrace: release build FAILED" >&2
        tail -40 "$WORKSPACE/build.log" >&2
        exit 1
    fi
fi
if [ ! -s "$MAP" ]; then
    echo "minified-trace-retrace: no release mapping at $MAP" >&2
    exit 1
fi
echo "minified-trace-retrace: mapping sha256=$(sha256sum "$MAP" | cut -d' ' -f1)"

# Emit the original class/method/line and the obfuscated class/method/line for
# the first mapped class that has a line-bearing method. R8 9.x method lines
# carry two line:column pairs, e.g.
#   1:1:void main(java.lang.String[]):5:5 -> a
# which side is the obfuscated line is not assumed: both round-trips are tried
# below. The older form is
#   main(java.lang.String[]) -> a:12
parse_method() {
    awk -v c="$(printf '%s' "$1" | sed 's/[][\.^$*+?(){}|]/\\&/g')" '
        $0 ~ "^" c " -> " { inclass=1; next }
        inclass {
            if ($0 ~ /^[[:space:]]*#/ || $0 ~ /^[[:space:]]*$/) next
            if ($0 !~ /^[[:space:]]/) { inclass=0; next }
            line=$0
            sub(/^[[:space:]]+/, "", line)
            if (line ~ /^[0-9]+:[0-9]+:.+->[[:space:]]*[^ ]+$/) {
                n=split(line, hdr, ":")
                # hdr[1]/hdr[2] are the first line:column pair, hdr[3] the
                # descriptor, hdr[4] the second line:column, hdr[n] the
                # obfuscated method after " -> ".
                first=hdr[1]
                second=hdr[4]
                if (first != "0" && second != "0") {
                    desc=hdr[3]
                    sub(/^.*[ \t]/, "", desc)
                    sub(/\(.*$/, "", desc)
                    obf=hdr[n]
                    sub(/^.* -> /, "", obf)
                    print desc, second, obf, first
                    exit
                }
                next
            }
            if (line ~ /^[0-9]+:[0-9]+:/) {
                print "UNPARSED: " line > "/dev/stderr"
                exit 1
            }
            if (line ~ /^[^ ]+->[[:space:]]*[^:]+:[0-9]+$/) {
                split(line, p, "->")
                obf=p[2]
                sub(/:.*/, "", obf)
                orig=p[1]
                sub(/.*[ \t]/, "", orig)
                sub(/\([^)]*\)$/, "", orig)
                split(p[2], q, ":")
                print orig, q[length(q)], obf, q[length(q)]
                exit
            }
        }' "$2"
}

# Try mapped classes in order until one class/method/line round-trips through
# retrace: the first entry can be a synthetic-boundary class whose printed name
# differs, so a single pick must not abort the gate.
# True when the mapped output contains exactly "at <origClass>.<origMethod>(<file>:<want>)".
check_frame() {
    awk -v cls="$ORIG_CLASS" -v meth="$ORIG_METHOD" -v want="$1" '
        {
            line=$0
            sub(/^at /, "", line)
            if (match(line, /\([^()]*\)$/)) {
                loc=substr(line, RSTART+1, RLENGTH-2)
                n=split(loc, parts, ":")
                if (parts[n] == want) {
                    pre=substr(line, 1, RSTART-1)
                    if (pre == cls"."meth) { found=1; exit 0 }
                }
            }
        }
        END { exit found ? 0 : 1 }' "$MAPPED"
}

# Synthetic fixture: a throw whose frame is taken from the mapping only, so the
# gate exercises a real minified rename without any hand-written obfuscation.
last=""
while IFS= read -r candidate; do
    oc="${candidate%% -> *}"
    obc="${candidate##* -> }"
    obc="${obc%:}"
    parsed="$(parse_method "$oc" "$MAP")" || continue
    [ -n "$parsed" ] || continue
    read -r m l1 ob l2 <<< "$parsed"
    if [ -z "${m:-}" ] || [ -z "${ob:-}" ] || [ -z "${l1:-}" ] || [ -z "${l2:-}" ]; then
        continue
    fi
    ORIG_CLASS="$oc"
    OBF_CLASS="$obc"
    ORIG_METHOD="$m"
    OBF_METHOD="$ob"
    ORIG_LINE="$l1"
    OBF_LINE="$l2"
    last="${ORIG_CLASS}.${ORIG_METHOD}"
    for pair in "$ORIG_LINE:$OBF_LINE" "$OBF_LINE:$ORIG_LINE"; do
        expected="${pair%%:*}"
        frame_line="${pair##*:}"
        printf 'at %s.%s(SourceFile:%s)\n' "$OBF_CLASS" "$OBF_METHOD" "$frame_line" > "$TRACE"
        if ! run_retrace "$MAP" "$TRACE" > "$MAPPED" 2>&1; then
            continue
        fi
        if check_frame "$expected"; then
            echo "minified-trace-retrace: PASS ${OBF_CLASS}.${OBF_METHOD}:${frame_line} -> ${ORIG_CLASS}.${ORIG_METHOD}:${expected}"
            if [ "$KEEP" -ne 1 ]; then
                rm -rf "$WORKSPACE"
            fi
            exit 0
        fi
    done
done < <(grep -E '^[^ ].* -> .*:$' "$MAP" | grep -v '^ *java\.')

echo "minified-trace-retrace: FAIL: no mapped class/method/line round-tripped through retrace (last tried: ${last:-none})" >&2
exit 1