# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

BoostBox is a Clojure API for storing and retrieving Podcasting 2.0 payment metadata (boostagrams). Podcast apps POST boost metadata to `/boost`, receive a short URL, and that URL can later be fetched to retrieve the full metadata via an `x-rss-payment` HTTP header for Lightning invoice descriptions.

## Read before you edit

The docs in `docs/` hold the reasons behind the code: what broke once, what a change must keep, and which values a payer writes. **Read the doc for an area before you edit a file in it.** Write a new architecture note in the area doc, not in this file, and add a row here when a file has no doc.

| Doc | Read before touching |
|---|---|
| [`docs/web-app.md`](docs/web-app.md) | `src/boostbox/boostbox.clj` (storage, routes, middleware, the homepage and boost pages, `page-cache`, one card per `group`), `compress.clj` (the gzip of every text response), `images.clj`, `ulid.clj`, `resources/v4vbox.jpg`, `resources/favicon.png`, `bg/->boost-payload` (it must carry `uuid` as `group`), and any file added to the storage root (`boost-key?`) |
| [`docs/keys-and-announce.md`](docs/keys-and-announce.md) | `appkeys.clj`, `validate.clj`, `ratelimit.clj`, `announce.clj`, the `/boost` and `/v1/*` routes in `boostbox.clj`, `announce-poll!`, `vet-api-feed` and `announced-across` in `nostrbot.clj`, `announce-record`, `bg/boost-key`, `feed/feed-guid`, `scripts/app-key.sh`, `scripts/announce-test.sh`, `BB_APP_KEYS`, `BB_ALLOWED_KEYS`, `BB_ANNOUNCE_QUEUE_TOKEN`, `BBN_ANNOUNCE_*`. The shared key never opens a route that publishes. The doc for app developers is `docs/announce-api.md` |
| [`docs/bot.md`](docs/bot.md) | `nostrbot.clj`: the poll loop (`poll-once!`), `tx->boost!` and the skip reasons, the boost-link retry, the recipient filter (`BBN_RECIPIENT_NAMES`, `bg/recipient-match?`, `with-feed-recipient`, `feed/recipient-name`), `boost-key` and `announced-as`, the payer's `"nostr": false` (`bg/off-nostr?`), `build-note`, the state file and `BBN_REWIND_TO`; `nwc.clj` (`transaction->boost`, the page size and pacing of `fetch-transactions!`). Also a "boost X never arrived" report, and any recovery after a lost state file (never a backfill) |
| [`docs/boostagram.md`](docs/boostagram.md) | `boostagram.clj` (`normalize`, `clean`, `->note-content`, the NIP-73 tags, `sender-npub`), `shownpubs.clj` and `resources/boostbox/show-npubs.edn` (Chad's list of people to tag; read it before you add a line), `boostrshows.clj`, `note-npubs` and `show-guid` in `nostrbot.clj`, `applinks.clj`, `zaps.clj`, `with-spent-total`, `note-song` and `remote-feed-context` in `nostrbot.clj`, `nwc/extract-boostagram` (read the raw TLV), `feed/publisher-guid`, `feed/decode-xml-text`, and any new boostagram field (it needs both the blip-10 and the BoostBox name) |
| [`docs/nostr.md`](docs/nostr.md) | `nostr.clj` (BIP-340 signing and NIP-01 serialization; `test/resources/bip340-vectors.csv` must stay green), `relay.clj`, `BBN_RELAYS`, `nostrbot/default-relays`, a new bot key (Chad's relay accepts only listed keys), and any backfill or large publish |
| [`docs/mastodon.md`](docs/mastodon.md) | `mastodon.clj`, `publish-mastodon!` in `nostrbot.clj`, `boostagram/defang`, `->mastodon-content`, `feed/fediverse-profile`, `banner/banner-png`, `nostrbot/-main` (it must set `java.awt.headless`), `BBN_MASTODON_*` |
| [`docs/feeds.md`](docs/feeds.md) | `feed.clj` (the scan must stay linear), `podcastindex.clj`, `remember-feed`, `resolve-feed` and `pi-cover` in `nostrbot.clj`, `BBN_PI_*`, and anything that could print a payer's feed URL |
| [`docs/outbound-http.md`](docs/outbound-http.md) | `safefetch.clj` (a security boundary: never a plain `http/get` on a URL a payer chose), `version.clj`, `resources/boostbox/VERSION`, `bg/boost-link`, and any new outbound HTTP request |
| [`docs/banner.md`](docs/banner.md) | `banner.clj`, `resources/fonts/`, the `/og/boost.png` route, `bg/banner-url`, `bg/banner-params`, `banner-dimensions`, `default-client-name`. Signed notes carry the URL forever: never rename the path or a parameter |
| [`docs/msp-bot.md`](docs/msp-bot.md) | `forward.clj`, `forwardbackfill.clj`, `mspnotes.clj`, any setting of the `msp-bot` service, `BBN_PUBLISH_GENERATORS` (`bg/generator-listed?`), `BBN_PUBLISH_FEED_GUIDS`, `BBN_FORWARD_*`, and adding an artist to a bot's list. Never set `BBN_PUBLISH_PROFILE` on `msp-bot` |
| [`docs/deploy.md`](docs/deploy.md) | `Dockerfile`, `build.clj`, `module.nix`, `flake.nix`, the Railway dashboard settings, variables, watch paths and logs of both services, `JAVA_OPTS`, `JAVA_TOOL_OPTIONS`, `banner/max-art-pixels` (the web heap is sized for it), and a merge that did not deploy. Never add a `railway.toml`; never run `railway variables` |
| [`docs/operator-scripts.md`](docs/operator-scripts.md) | `scripts/app-key.sh`, `boostr-shows.sh`, `bot-setup.sh`, `nwc-inspect.sh`, `bot-local.sh`, `pi-check.sh`, `msp-forward-backfill.sh`, `msp-notes.sh` (delete on one relay at a time), `mastodon-check.sh` |

## Build & Development Commands

This project uses Nix flakes for all build/dev/test tooling.

### Enter dev environment
```sh
./dev.sh
```

### Available scripts (inside dev shell)
Run `scripts` to list all available commands. Key ones:
- `scripts repl` — Start NREPL on 0.0.0.0:9998
- `scripts tests` — Run full test suite (starts MinIO for S3 tests)
- `scripts watch` — Run tests in watch mode
- `scripts format` — Format all code (Clojure, Nix, Markdown via treefmt)
- `scripts build` — Build with Nix
- `scripts outdated` — Check for outdated dependencies
- `scripts lock` — Update lock files

### Run tests outside dev shell
```sh
./test.sh                    # Full suite with MinIO via Nix testenv
clojure -M:test              # Direct Clojure test runner (no S3 tests)
clojure -M:test --focus boostbox.nwc-test   # One namespace; repeat --focus for more
```

**Without nix, JDK 21 must come first on the PATH.** The project targets Java 21 (virtual threads), and a machine's default `java` may be older — Chad's Mac mini defaults to 17. With the Homebrew Clojure CLI (`brew install clojure/tools/clojure`), run every command with:

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"
# read the "N tests, M assertions, F failures." line; the tail alone may show only test names
clojure -M:test
# cljfmt without nix
clojure -Sdeps '{:deps {dev.weavejester/cljfmt {:mvn/version "0.13.0"}}}' -M -m cljfmt.main check <files>
# target/boostbox.jar
clojure -T:build uber
```

**Keep comments off command lines in anything Chad will paste.** His zsh does not treat `#` as a comment on an interactive line (`interactivecomments` is off), so `clojure -T:build uber   # …` hands `#` to Clojure, which answers `Unreadable arg: "#"` and builds nothing.

The same applies to the operator scripts that run the jar (`scripts/bot-local.sh`, `scripts/msp-forward-backfill.sh`, `scripts/msp-notes.sh`): they call `java` from the PATH.

### Build and run
```sh
nix build                    # Compile via clj-nix
./result/bin/boostbox        # Run compiled binary

clojure -T:build uber        # Build uberjar (no Nix required)
java -jar target/boostbox.jar # Run uberjar
```

### Format check (CI)
```sh
nix flake check              # Runs treefmt formatting check
```

## Architecture

### Source Layout

- `src/boostbox/boostbox.clj` — Main application: config, storage, routes, middleware, HTML rendering, server startup (single-file monolith with `(:gen-class)`)
- `src/boostbox/ulid.clj` — Custom ULID encoding/decoding using Crockford Base32
- `src/boostbox/appkeys.clj` — The app keys: `BB_APP_KEYS` parsing, scopes, and the `legacy` shared keys. Pure
- `src/boostbox/version.clj` — The version (from `resources/boostbox/VERSION`) and the one User-Agent
- `src/boostbox/validate.clj` — The boost data rules for both routes (warn on `POST /boost`, enforce on `/v1/announce`). Pure
- `src/boostbox/ratelimit.clj` — Fixed-window counters for the announce route
- `src/boostbox/announce.clj` — The bot's side of the announce queue: a queue entry as a payment, the pull's start, the pace. Pure
- `docs/announce-api.md` — The developer doc for `POST /v1/announce`
- `src/boostbox/compress.clj` — Gzip middleware for the text responses (Railway bills the bytes before its edge compresses them), and the homepage's gzip kept in its cache
- `src/boostbox/images.clj` — Loads the page artwork (favicon, background) from `resources/` and names each by a content-hashed `/assets/…` path
- `src/boostbox/safefetch.clj` — The one door for outbound HTTP to a URL we did not choose. Shared by the bot (boost links, feeds) and the web app (banner art). Also `escape-url`, which percent-encodes what publishers leave in feed addresses (spaces, non-ASCII) so the checks can parse them
- `src/boostbox/banner.clj` — Draws the 1200×300 PNG a boost note carries, served at `GET /og/boost.png`
- `resources/fonts/` — The bundled display face for that banner, plus its OFL licence
- `resources/v4vbox.jpg` — Background image for the homepage and boost pages
- `resources/favicon.png` — 64×64 favicon
- `test/boostbox/boostbox_test.clj` — All tests (unit + integration, both storage backends)

Boost bot (separate process, same uberjar — see "Boost Bot" below):

- `src/boostbox/nostr.clj` — BIP-340 schnorr, NIP-01 canonical events, NIP-04, NIP-19 bech32. Zero third-party deps beyond BouncyCastle
- `src/boostbox/relay.clj` — Nostr relay websocket client over aleph
- `src/boostbox/nwc.clj` — Nostr Wallet Connect (NIP-47) client and boostagram extraction
- `src/boostbox/boostagram.clj` — blip-10 → BoostMetadata mapping, note tags, note text, banner URL (all pure)
- `src/boostbox/feed.clj` — Reads seven things out of an RSS document: the npubs the feed declares, a fediverse account, a cover image, the publisher feed it names (for music, the artist), the splits the boosted item pays (`value-recipients`, which names a recipient a boost link gives only by address), the `<generator>` that wrote it, and the boosted item's title, artist and the feed's `<podcast:medium>` (the song a music show's boost names). Pure
- `src/boostbox/applinks.clj` — Deep links back into the app a boost was sent from, built from the foreign keys a boostagram already carries. Pure
- `src/boostbox/podcastindex.clj` — Resolves a `<podcast:guid>` to a feed through the Podcast Index API. Optional: no credentials, no behaviour
- `src/boostbox/zaps.clj` — What a listener spent on a boost, read from the paying app's own NIP-57 zap receipt (Fountain)
- `src/boostbox/mastodon.clj` — The second destination a boost is announced on. Bearer token, two POSTs, and nothing that throws
- `src/boostbox/nostrbot.clj` — `(:gen-class)` entry point: config, cursor/dedupe state, poll loop
- `src/boostbox/forward.clj` — MSP chart forwarding: Helipad-shaped ingest records, the `forward-pending` retry queue, the forwarded-hash set. Pure except `send!`
- `src/boostbox/forwardbackfill.clj` — `(:gen-class)` one-off: sends MSP's split payments since a date, publishing nothing
- `src/boostbox/shownpubs.clj` — Chad's list (`resources/boostbox/show-npubs.edn`): the people a note tags for a show whose feed names none, keyed by `<podcast:guid>`. Pure, apart from reading the resource
- `src/boostbox/boostrshows.clj` — `(:gen-class)` read-only: the shows the bot posted for and which tag nobody (`scripts/boostr-shows.sh`)
- `src/boostbox/mspnotes.clj` — `(:gen-class)` one-off: exports Boostr_Bot's MSP 2.0 notes, re-posts the ones the bot would publish today (built with MSP, or listed) under MSP 2.0's key, and asks the relays to delete the originals
- `test/resources/bip340-vectors.csv` — unmodified official BIP-340 vectors from bitcoin/bips

### Configuration and keys

**Configuration:** All via environment variables (see README for full table). Key vars: `ENV`, `BB_PORT`, `BB_BASE_URL`, `BB_STORAGE`, `BB_ALLOWED_KEYS`, `BB_APP_KEYS`.

**`v4v4me` is not Chad's key.** It is the default `BB_ALLOWED_KEYS` of the upstream `noblepayne/boostbox` this repo forks, and the key in the README's examples (upstream text). tardbox runs Chad's own key: on 2026-12-04 its `BB_ALLOWED_KEYS` held exactly one key, and its hash matched Chad's key and not `v4v4me`. So a request with `v4v4me` gets `401` from tardbox. The apps that store boosts on tardbox (BoostMeBitch, StableKraft, the two bots and others) carry Chad's key in their own `BOOSTBOX_API_KEY` or `BBN_BOOSTBOX_API_KEY`. BoostMeBitch's and StableKraft's proxy routes fall back to `v4v4me` only when that variable is unset, which against tardbox means a `401` and an LNURL payment with no descriptor. Never write `v4v4me` down as tardbox's key, and never print the real one: compare by hash.

### Testing

Tests use Kaocha with cloverage for code coverage. The `run-with-storage` helper runs integration tests against both FS and S3 backends. **In CI the S3 run is a real MinIO bucket shared by every test, while locally each test server gets a fresh mock:** a test that expects an empty store or queue passes locally and fails in CI (PR #59). Read only the records and queue entries the test made (`queued` pages the announce queue). S3 tests require MinIO (started automatically by `./test.sh` or `scripts tests`). Set `BB_REAL_S3_IN_TEST=1` to enable real S3 tests.

Private functions are tested through their var (`#'bot/first-sighting!`), as `nostrbot_test` does throughout. mulog's `u/log` is a macro and cannot be stubbed with `with-redefs`, so a decision about *what to log* belongs in a plain predicate that a test can call — `narrate-skip?` is the pattern — rather than inline around the log call.

`the-scan-is-linear` asserts wall-clock time under cloverage's instrumentation, which is many times slower than the real code; it prints the time only when it fails. A failure there after a change to `boostbox.feed` is a real regression until measured otherwise — compare against the base commit with the threshold set to 0, as on 2026-09-28, where it was a `take` over an uncapped scan.

In a Linux container with no nix (a Claude Code cloud session), the Clojure CLI installs with `curl -sSLO https://github.com/clojure/brew-install/releases/latest/download/linux-install.sh && chmod +x linux-install.sh && ./linux-install.sh`; the image's JDK 21 is already on the PATH.

### Dependencies (deps.edn)

HTTP: aleph (server + relay websocket client), babashka.http-client (test client, and the bot's BoostBox client). Routing: reitit + swagger. Validation: malli. JSON: jsonista. HTML: chassis. AWS: cognitect.aws. Logging: mulog. IDs: clj-uuid. Crypto: bouncycastle (`bcprov-jdk18on`, secp256k1 for BIP-340 and NIP-04 ECDH — pure Java, so no native libs and it works unchanged on the alpine runtime image).

**Adding a dependency requires regenerating `deps-lock.json`** (`scripts lock`, i.e. `nix flake lock && nix run .#deps-lock`). `nix build` pins every artifact by sha256 and will fail against a stale lock.

Aliases: `:repl` (NREPL + CIDER), `:test` (kaocha), `:test/watch`, `:build` (tools.build uberjar), `:outdated` (antq).
