#!/bin/bash
# usage (inside es-phone run PHONE asrbench --): phone-leg.sh OUTDIR APK "engine:n[:extra am args]" ...
# Pushes each engine's model, runs it, pulls the results after every engine. Deletes nothing:
# clean the bench app's own data afterwards with a separate command.
set -u
B=$(cd "$(dirname "$0")" && pwd); P=org.evensteven.asrbench; out=$1; apk=$2; shift 2; mkdir -p "$out"
A="adb -s $ANDROID_SERIAL"
bat() { $A shell dumpsys battery | tr -d '\r' | awk '/^  level/{l=$2}/^  temperature/{t=$2}/powered: true/{c="charging"}END{printf "level=%s temp=%.1f %s\n",l,t/10,c}'; }
echo "start $(date -u +%T) $(bat)"
$A install -r "$apk" || exit 1
$A shell pm grant $P android.permission.RECORD_AUDIO
$A shell run-as $P mkdir -p files/models files/results
tar -C "$B/../run" -cf - wav | $A exec-in run-as $P tar -xf - -C files
for spec in "$@"; do
  IFS=: read -r e n extra <<<"$spec"
  s=$(bat); echo "== $e n=$n $(date -u +%T) $s"
  l=$(sed 's/.*level=\([0-9]*\).*/\1/' <<<"$s"); t=$(sed 's/.*temp=\([0-9]*\).*/\1/' <<<"$s")
  if [ "${l:-0}" -lt 30 ] || [ "${t:-99}" -ge 37 ]; then echo "STOP: heat or battery limit"; break; fi
  if [ -d "$B/models/$e" ]; then tar -C "$B/models" -chf - "$e" | $A exec-in run-as $P tar -xf - -C files/models; fi
  $A shell am force-stop $P
  $A logcat -v time -T 1 > "$out/$e.logcat" & lp=$!
  $A shell am start -W -n $P/.BenchActivity --es engine "$e" --ei n "$n" $extra | grep -i error
  for i in $(seq 450); do
    grep -q "ASRBENCH.*DONE" "$out/$e.logcat" && break
    sleep 2
    [ $((i % 5)) = 0 ] && [ -z "$($A shell pidof $P)" ] && { echo "app process gone"; break; }
  done
  $A shell dumpsys meminfo $P > "$out/$e.meminfo"
  kill $lp; grep ASRBENCH "$out/$e.logcat" | tail -1
  $A exec-out run-as $P tar -cf - -C files results | tar -xf - -C "$out"
  $A shell am force-stop $P
done
echo "end $(date -u +%T) $(bat)"
