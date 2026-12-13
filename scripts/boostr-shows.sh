#!/usr/bin/env bash
# Read-only: the shows Boostr_Bot has posted for, and which ones tag nobody.
#
#   clojure -T:build uber
#   scripts/boostr-shows.sh
#   scripts/boostr-shows.sh npub1…
#
# One line per show (by its podcast guid): notes, notes with a p tag, whether
# resources/boostbox/show-npubs.edn names it, the last note, the names the
# apps sent. BBN_RELAYS overrides the relays. Needs no key; sends only REQs.
set -euo pipefail
cd "$(dirname "$0")/.."

JAR="${JAR:-target/boostbox.jar}"

[ -f "$JAR" ] || {
	echo "missing $JAR -- run:  clojure -T:build uber" >&2
	exit 1
}

exec java -cp "$JAR" boostbox.boostrshows "$@"
