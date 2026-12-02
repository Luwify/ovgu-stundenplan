#!/usr/bin/env bash
# Checks a deployed mailbox Worker with curl, openssl and coreutils only (no Node, no npm):
#   worker/scripts/smoke.sh https://<name>.<subdomain>.workers.dev [web app origin]
# Uses one fresh random mailbox (1 KV write, a few reads, 1 delete) and deletes it again.
set -euo pipefail

base=${1:-}
base=${base%/}
origin=${2:-https://luwify.github.io}
if [[ ! $base =~ ^https://[^/]+$ ]] && [[ ! ( ${SMOKE_ALLOW_HTTP:-} == 1 && $base =~ ^http://(127\.0\.0\.1|localhost):[0-9]+$ ) ]]; then
  echo "usage: $0 https://<worker host> [origin]" >&2
  exit 2
fi
for tool in curl openssl basenc; do
  command -v "$tool" >/dev/null || { echo "missing: $tool" >&2; exit 2; }
done

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
b64url() { basenc --base64url -w0 | tr -d '='; }

head -c 32 /dev/urandom > "$tmp/token"
token=$(b64url < "$tmp/token")
id=$(openssl dgst -sha256 -binary "$tmp/token" | b64url)
url="$base/v1/m/$id"
printf 'SPMB\001' > "$tmp/blob"
head -c 1060 /dev/urandom >> "$tmp/blob"

failed=0
check() { # name, condition result (0 = ok), detail
  if [[ $2 == 0 ]]; then echo "ok   $1${3:+ ($3)}"; else echo "FAIL $1${3:+ ($3)}"; failed=$((failed + 1)); fi
}
# request <curl args...>: status code; body in $tmp/out, headers in $tmp/hdr
request() { curl -sS -o "$tmp/out" -D "$tmp/hdr" -w '%{http_code}' "$@"; }
header() { grep -i "^$1:" "$tmp/hdr" | head -1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//'; }

s=$(request "$url"); check 'unknown mailbox: 404' "$([[ $s == 404 ]]; echo $?)" "$s"
if [[ $s == 500 ]]; then echo "     $(cat "$tmp/out")"; fi
s=$(request -X PUT --data-binary @"$tmp/blob" "$url"); check 'write without token: 401' "$([[ $s == 401 ]]; echo $?)" "$s"
s=$(request -X PUT -H "Authorization: Bearer $token" -H 'Content-Type: application/octet-stream' \
  --data-binary @"$tmp/blob" "$url")
check 'write: 204' "$([[ $s == 204 ]]; echo $?)" "$s"
etag=$(header etag | tr -d '"')
# KV may take up to a minute to show a new key everywhere; this request usually hits the same location.
s=$(request -H "Origin: $origin" "$url")
check 'read: 200, same bytes' "$([[ $s == 200 ]] && cmp -s "$tmp/out" "$tmp/blob"; echo $?)" "$s"
check 'read: CORS for the web app' "$([[ $(header access-control-allow-origin) == "$origin" ]]; echo $?)" "$(header access-control-allow-origin)"
check 'read: no-store' "$([[ $(header cache-control) == no-store ]]; echo $?)"
s=$(request "$url?etag=$etag"); check 'read with current ETag: 304' "$([[ $s == 304 ]]; echo $?)" "$s"
s=$(request -X OPTIONS -H "Origin: $origin" -H 'Access-Control-Request-Method: PUT' "$url")
check 'preflight: 204' "$([[ $s == 204 && $(header access-control-allow-methods) == 'GET, PUT, DELETE' ]]; echo $?)" "$s"
s=$(request -X OPTIONS -H 'Origin: https://example.org' "$url")
check 'preflight from another origin: refused' "$([[ $s == 403 ]]; echo $?)" "$s"
s=$(request -X DELETE -H "Authorization: Bearer $token" "$url"); check 'delete: 204' "$([[ $s == 204 ]]; echo $?)" "$s"

if [[ $failed == 0 ]]; then echo 'all checks passed'; else echo "$failed check(s) failed"; exit 1; fi
