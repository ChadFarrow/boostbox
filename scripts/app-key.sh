#!/usr/bin/env bash
# Make one BoostBox app key, and the BB_APP_KEYS entry that names it by hash.
#
#   ./scripts/app-key.sh <app-id> <scopes> [--name "App Name"] [--keychain <service>]
#
#   <app-id>   lower-case letters, digits and "-", at most 32; not "legacy"
#   <scopes>   store, announce, or store,announce
#
# The entry goes into tardbox's BB_APP_KEYS (a JSON list). It holds the key's
# SHA-256, never the key, so the variable gives nobody a usable key.
#
# Without --keychain the key is printed once, here: give it to the app's
# developer and keep no copy. With --keychain (macOS) it goes into the login
# Keychain as that service, account "shared", through `security -i` on stdin,
# so it is never in argv, and it is not printed. Copy it from there with a pipe:
#   security find-generic-password -a shared -s <service> -w | tr -d '\n' | <command>
#
# To revoke a key, remove its entry from BB_APP_KEYS.

set -euo pipefail

usage() {
	echo "usage: $0 <app-id> <store|announce|store,announce> [--name \"App Name\"] [--keychain <service>]" >&2
	exit 2
}

ID="${1:-}"
SCOPES="${2:-}"
[ -n "$ID" ] && [ -n "$SCOPES" ] || usage
shift 2

NAME="$ID"
KEYCHAIN=""
while [ $# -gt 0 ]; do
	case "$1" in
	--name) NAME="${2:-}"; shift 2 ;;
	--keychain) KEYCHAIN="${2:-}"; [ -n "$KEYCHAIN" ] || usage; shift 2 ;;
	*) usage ;;
	esac
done

if ! [[ "$ID" =~ ^[a-z0-9][a-z0-9-]{0,31}$ ]] || [ "$ID" = "legacy" ]; then
	echo "app-id: lower-case letters, digits and \"-\", at most 32, not \"legacy\"" >&2
	exit 2
fi
# The name goes into JSON as typed, so it may hold no quote or backslash.
if ! [[ "$NAME" =~ ^[A-Za-z0-9][A-Za-z0-9\ ._-]{0,63}$ ]]; then
	echo "name: letters, digits, space, \".\", \"_\" and \"-\", at most 64" >&2
	exit 2
fi

SCOPES_JSON=""
IFS=',' read -ra PARTS <<<"$SCOPES"
for s in "${PARTS[@]}"; do
	case "$s" in
	store | announce) SCOPES_JSON="${SCOPES_JSON:+$SCOPES_JSON,}\"$s\"" ;;
	*) echo "scope: store or announce, not \"$s\"" >&2; exit 2 ;;
	esac
done

sha256() {
	if command -v shasum >/dev/null 2>&1; then shasum -a 256; else sha256sum; fi | cut -c1-64
}

KEY="$(openssl rand -hex 32)"
HASH="$(printf '%s' "$KEY" | sha256)"

if [ -n "$KEYCHAIN" ]; then
	HEX="$(printf '%s' "$KEY" | xxd -p | tr -d '\n')"
	printf 'add-generic-password -U -a shared -s "%s" -l "%s" -X %s\n' "$KEYCHAIN" "$KEYCHAIN" "$HEX" |
		/usr/bin/security -i >/dev/null
	unset HEX
	BACK="$(/usr/bin/security find-generic-password -a shared -s "$KEYCHAIN" -w | tr -d '\n' | sha256)"
	if [ "$BACK" != "$HASH" ]; then
		echo "The Keychain item $KEYCHAIN does not hold the new key. Nothing else changed." >&2
		exit 1
	fi
	echo "The key is in the Keychain item $KEYCHAIN (account shared). It was not printed." >&2
else
	echo "The key, shown once. Give it to the app's developer and keep no copy:" >&2
	echo "$KEY"
fi
unset KEY

echo "" >&2
echo "The BB_APP_KEYS entry (add it to the list on tardbox):" >&2
printf '{"id":"%s","name":"%s","key_sha256":"%s","scopes":[%s]}\n' "$ID" "$NAME" "$HASH" "$SCOPES_JSON"
