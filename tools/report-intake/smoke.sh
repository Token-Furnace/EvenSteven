#!/usr/bin/env bash
# Sends one made-up report to a deployed intake and prints the receipt.
#   smoke.sh https://reports.aitokenfurnace.com CLIENT-CERT.pem CLIENT-KEY.pem
# The certificate arguments may be left out for a local test server.
# Its throwaway install key stays in memory; nothing is written to disk.
set -euo pipefail
url=$1
tls=()
if [ $# -ge 3 ]; then tls=(--cert "$2" --key "$3"); fi
call() { curl --silent --show-error --max-time 20 "${tls[@]}" --request POST "$@"; }

install_key=$(openssl ecparam -name prime256v1 -genkey -noout)
public_key=$(openssl ec -pubout -outform DER 2>/dev/null <<< "$install_key" | base64 -w0)
body=$(printf '{"submissionId":"%s","text":"Smoke test, please delete. Number +1 902 555 0147"}' \
  "$(cat /proc/sys/kernel/random/uuid)")
body_hash=$(printf '%s' "$body" | sha256sum | cut -d' ' -f1)

send() {
  challenge=$(call --data '' "$url/v1/challenge" | sed -n 's/.*"challenge":"\([^"]*\)".*/\1/p')
  [ -n "$challenge" ] || { echo "FAIL: no challenge" >&2; exit 1; }
  signature=$(printf 'evensteven-report-v1\n%s\n%s' "$challenge" "$body_hash" |
    openssl dgst -sha256 -sign <(printf '%s\n' "$install_key") | base64 -w0)
  call --write-out ' %{http_code}\n' --data-binary "$body" \
    -H 'Content-Type: application/json' -H "X-ES-Key: $public_key" \
    -H "X-ES-Challenge: $challenge" -H "X-ES-Signature: $signature" "$url/v1/reports"
}
first=$(send)
again=$(send)
receipt=$(sed -n 's/.*"receipt":"\([^"]*\)".*/\1/p' <<< "$first")
if [[ $first == *' 201' && $again == *' 200' && -n $receipt && $again == *"$receipt"* ]]; then
  echo "PASS $receipt"
else
  printf 'FAIL\nfirst: %s\nagain: %s\n' "$first" "$again" >&2
  exit 1
fi
