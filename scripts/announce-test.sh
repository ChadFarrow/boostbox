#!/usr/bin/env bash
# Send one test boost to POST /v1/announce, or read the bot's queue.
#
#   scripts/announce-test.sh send --feed-guid <uuid> [--feed-url <https url>] [--message <text>]
#                                 [--sats <n>] [--app <name>] [--base <url>]
#   scripts/announce-test.sh queue [--base <url>]
#
# The key (send) or the queue token (queue) is read with echo off and handed to
# curl on stdin, never on a command line, where ps would show it. A send posts
# a real note on Nostr once the bot reads the queue, unless the bot runs with
# BBN_DRY_RUN.
set -euo pipefail

mode=${1:-}
shift || true
base=https://tardbox.com
feed_guid="" feed_url="" message="BoostBox announce test" sats=21 app="Announce Test"
while [ $# -gt 0 ]; do
  case "$1" in
    --base) base=${2%/}; shift 2 ;;
    --feed-guid) feed_guid=$2; shift 2 ;;
    --feed-url) feed_url=$2; shift 2 ;;
    --message) message=$2; shift 2 ;;
    --sats) sats=$2; shift 2 ;;
    --app) app=$2; shift 2 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done

[ -t 0 ] || { echo "Run this in a terminal: it reads a secret with echo off." >&2; exit 2; }

case "$mode" in
  send)
    [ -n "$feed_guid" ] || { echo "--feed-guid is required" >&2; exit 2; }
    read -r -s -p "Announce key: " secret; echo
    body=$(mktemp)
    trap 'rm -f "$body"' EXIT
    python3 -I - "$body" "$feed_guid" "$feed_url" "$message" "$sats" "$app" <<'PY'
import json, sys, uuid
path, guid, url, message, sats, app = sys.argv[1:7]
b = {"action": "boost", "uuid": str(uuid.uuid4()), "value_msat_total": int(sats) * 1000,
     "app_name": app, "sender_name": "announce-test", "message": message, "guid": guid}
if url:
    b["url"] = url
json.dump(b, open(path, "w"))
PY
    printf 'Authorization: Bearer %s\n' "$secret" |
      curl -sS -H @- -H 'Content-Type: application/json' --data-binary @"$body" \
        -w '\nHTTP %{http_code}\n' "$base/v1/announce"
    ;;
  queue)
    read -r -s -p "Queue token: " secret; echo
    printf 'Authorization: Bearer %s\n' "$secret" |
      curl -sS -H @- -w '\nHTTP %{http_code}\n' "$base/v1/announce/queue?limit=50" |
      python3 -I -c 'import sys,json
raw=sys.stdin.read(); body,_,status=raw.rpartition("\nHTTP ")
try:
    for e in json.loads(body)["entries"]:
        r=e.get("record") or {}
        print(e["id"], e.get("boost_id"), e.get("app"), r.get("feed_title") or r.get("feed_guid"))
except Exception:
    print(body)
print("HTTP", status.strip())'
    ;;
  *)
    sed -n '2,10p' "$0"; exit 2 ;;
esac
