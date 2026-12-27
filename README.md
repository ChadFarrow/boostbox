<div align="center">
  <img src="./images/v4vbox.png" alt="3D box with 'V4V' on one side." width="128">
</div>

# BoostBox

A simple, lightweight, and self-hostable API for storing and retrieving [Podcasting 2.0](https://podcasting2.org/) payment metadata.

Demo: [boostbox.cloud](https://boostbox.cloud)

Demo Boost: [01KB19TNRVE1RVQCXVFWY68PYG](https://boostbox.cloud/boost/01KB19TNRVE1RVQCXVFWY68PYG)

![Demo GIF (Jeff)](images/demo.gif)

---

## What is BoostBox?

BoostBox provides a simple API that implements a developing standard for [transmitting payment metadata via HTTP headers](https://github.com/Podcastindex-org/podcast-namespace/pull/734). It allows an application to:

1. Store the full JSON metadata payload with a single `POST` request.
1. Receive a short, stable URL in return.
1. Place this URL into the Lightning invoice description.

This ensures the link to the original boost metadata is preserved with the payment, enabling the full [Value4Value](https://podcasting2.org/docs/podcast-namespace/tags/value) experience.

## How It Works

The process is designed to be as simple as possible for podcast app developers.

### Step 1: POST Metadata to BoostBox

Your app gathers all the boostagram metadata and sends it as a JSON object to the `/boost` endpoint.

```sh
curl -X POST https://boostbox.cloud/boost \
  -H "Content-Type: application/json" \
  -H "X-Api-Key: v4v4me" \
  -d '{
    "action": "boost",
    "split": 1,
    "value_msat": 639000,
    "value_msat_total": 639000,
    "timestamp": "2025-11-02T16:30:00Z",
    "app_name": "My Awesome Player",
    "sender_name": "Satoshi",
    "message": "Best episode ever!",
    "feed_guid": "72d5e069-f907-5ee7-b0d7-45404f4f0aa5",
    "feed_title": "LINUX Unplugged",
    "item_guid": "4c0a537d-10c6-40ca-b44c-9a43891313c6",
    "item_title": "639: The Mess Machine"
  }'
```

### Step 2: Get the Response

BoostBox stores the metadata and returns a URL and a pre-formatted BOLT11 description.

```json
{
  "id": "01K9R9E2JNE1CR0ME6CFM45T8E",
  "url": "https://boostbox.cloud/boost/01K9R9E2JNE1CR0ME6CFM45T8E",
  "desc": "rss::payment::boost https://boostbox.cloud/boost/01K9R9E2JNE1CR0ME6CFM45T8E Best episode ever!"
}
```

### Step 3: Pay the Invoice

Your app uses the `desc` field from the response as the description when paying the podcaster's Lightning Address invoice.

### Step 4: Metadata is Preserved

When the podcaster's receiving service (like Helipad, Alby, etc.) gets the payment, it can fetch the URL from the description. BoostBox will respond with the full, original metadata in the `x-rss-payment` HTTP header.

```sh
curl -v "http://boostbox.cloud/boost/01K9R9E2JNE1CR0ME6CFM45T8E"

> GET /boost/01K9R9E2JNE1CR0ME6CFM45T8E HTTP/1
> Host: boostbox.cloud
...

< HTTP/1 200
< content-type: text/html; charset=UTF-8
< x-rss-payment: %7B%22message%22%3A%22Best%20episode%...
...

<!-- The page body will show a human-readable view of the metadata -->
```

## Getting Started

### Option 1: Run Directly with Nix (No Cloning)

If you have [Nix](https://nixos.org/download.html) installed with flakes support, you can run BoostBox directly without cloning the repository:

```sh
nix run github:noblepayne/boostbox
```

This will start the server on `http://localhost:8080` with default settings.

### Option 2: Docker

**1. Quick Start (Pre-built Image)**

You can run the latest version directly from the container registry without building it yourself.

First, set up your configuration by copying one of the provided templates to a `.env` file:

- **Filesystem Storage (Simplest):** `cp env.fs.template .env`
- **S3 Storage:** `cp env.s3.template .env` (edit to add your credentials)

Then run the container:

```sh
docker run -p 8080:8080 --env-file .env --name boostbox ghcr.io/noblepayne/boostbox:latest
```

**2. Using Docker Compose**

If you prefer Compose, ensure your `.env` file is created (as above), then update the `image` in `docker-compose.yml` to `ghcr.io/noblepayne/boostbox:latest` and run:

```sh
docker-compose up
```

**3. Build from Source (Nix)**

If you prefer to build the container locally using Nix:

```sh
git clone https://github.com/noblepayne/boostbox && cd boostbox
nix build .#container && docker load < ./result
```

Then run using the local tag:

```sh
docker run -p 8080:8080 --env-file .env --name boostbox boostbox
```

### Option 3: Build and Run Locally with Nix

1. Clone the repository: `git clone https://github.com/noblepayne/boostbox`
1. Change into the directory: `cd boostbox`
1. Build: `nix build`
1. Run: `./result/bin/boostbox`

Configure via environment variables (see Configuration section below).

### Option 4: Develop with Nix

For REPL-oriented development with Calva (VSCode):

1. Clone the repository: `git clone https://github.com/noblepayne/boostbox`
1. Change into the directory: `cd boostbox`
1. Enter the development environment: `./dev.sh`
1. VSCode will launch automatically with Calva pre-configured
1. Configure via environment variables (see Configuration section below)
1. Use Calva to connect to the NREPL and start developing

## Configuration

Configuration is handled via environment variables.

### Core Configuration

| Variable          | Required | Default                 | Description                                                                                                        |
| ----------------- | :------: | ----------------------- | ------------------------------------------------------------------------------------------------------------------ |
| `ENV`             |    No    | `DEV`                   | The runtime environment: `DEV`, `STAGING`, or `PROD`.                                                              |
| `BB_PORT`         |    No    | `8080`                  | The port the webserver will listen on.                                                                             |
| `BB_BASE_URL`     |    No    | `http://localhost:8080` | The public base URL of the service (e.g., `https://my-boostbox.com`). Used to construct response URLs.             |
| `BB_ALLOWED_KEYS` |    No    | `v4v4me`                | Comma-separated list of shared API keys for `POST /boost` and `GET /boosts`, sent in the `X-Api-Key` header. Blank entries are ignored, so a blank value means no shared key. These keys never open any other route. Prefer `BB_APP_KEYS`. |
| `BB_APP_KEYS`     |    No    | (empty)                 | One key per app, as a JSON list of `{"id","name","key_sha256","scopes"}`. Only the SHA-256 of each key is configured. See [App keys](#app-keys). |
| `BB_ANNOUNCE_QUEUE_TOKEN` | No | (empty)               | The token the boost bot sends to `GET /v1/announce/queue`. Unset, that route answers 404. |
| `BB_MAX_BODY`     |    No    | `102400`                | Maximum allowed size for request bodies in bytes (approximately 100KB by default).                                 |
| `BB_BANNER_WORDMARK` |  No   | `Boostr_Bot`                | What the boost banner (`/og/boost.png`) signs itself with. The banner only ever appears on the bot's notes, so it carries the bot's name, not this host's. Set it to empty to fall back to the host in `BB_BASE_URL`. A banner URL carrying `by=` names its own account instead: a bot with a `BBN_CLIENT_NAME` of its own adds it. |
| `BB_STORAGE`      |    No    | `FS`                    | The backend for storing metadata: `FS` (filesystem) or `S3`.                                                       |

### App keys

`BB_APP_KEYS` gives each app its own key, so one app can be revoked without
touching the others, and the logs say which app stored each boost:

```json
[{"id":"my-app","name":"My App","key_sha256":"<64 hex>","scopes":["store"]}]
```

- `id`: lower-case letters, digits and `-`, at most 32 characters. `legacy` is
  reserved: it is how the logs name a key from `BB_ALLOWED_KEYS`.
- `key_sha256`: the lower-case hex SHA-256 of the key. The key itself is never
  configured, so the variable gives nobody a usable key.
- `scopes`: `store` opens `POST /boost` and `GET /boosts`; `announce` opens
  `POST /v1/announce`. A key from `BB_ALLOWED_KEYS` never opens `announce`.
- `per_min`, `per_day` (optional): the app's announce limits, 30 and 1,000 by
  default.

An app sends its key as `X-Api-Key: <key>` or `Authorization: Bearer <key>`.
`./scripts/app-key.sh <id> <scopes>` makes a key and prints its entry. To revoke
a key, remove its entry. A bad entry never stops the server: it is dropped, and
`app-keys-invalid` logs its position and the reason, never its content.

Each stored boost logs `boost-stored` with the key's `id` and the `app_name`
the app sent, so the apps that still use a shared key show up as `legacy`.

### Filesystem Storage Configuration

| Variable          | Required | Default  | Description                                                                 |
| ----------------- | :------: | -------- | --------------------------------------------------------------------------- |
| `BB_FS_ROOT_PATH` |    No    | `boosts` | If `BB_STORAGE=FS`, the root directory where metadata files will be stored. |

### S3 Storage Configuration

To use S3 storage (AWS S3, MinIO, or compatible), set `BB_STORAGE=S3` and configure the following:

| Variable           | Required | Default | Description                                                                                                         |
| ------------------ | :------: | ------- | ------------------------------------------------------------------------------------------------------------------- |
| `BB_S3_ENDPOINT`   |   Yes    | N/A     | The S3 endpoint URL (e.g., `https://s3.amazonaws.com` or `http://localhost:9000` for MinIO). Must include protocol. |
| `BB_S3_REGION`     |   Yes    | N/A     | AWS region (e.g., `us-east-1`).                                                                                     |
| `BB_S3_ACCESS_KEY` |   Yes    | N/A     | S3 access key ID.                                                                                                   |
| `BB_S3_SECRET_KEY` |   Yes    | N/A     | S3 secret access key.                                                                                               |
| `BB_S3_BUCKET`     |   Yes    | N/A     | S3 bucket name.                                                                                                     |

### S3 Setup Examples

**Using AWS S3:**

```sh
export BB_STORAGE=S3
export BB_S3_REGION=us-east-1
export BB_S3_ACCESS_KEY=your-aws-access-key
export BB_S3_SECRET_KEY=your-aws-secret-key
export BB_S3_BUCKET=my-boostbox-bucket
./result/bin/boostbox
```

**Using MinIO locally:**

```sh
export BB_STORAGE=S3
export BB_S3_ENDPOINT=http://localhost:9000
export BB_S3_REGION=us-east-1
export BB_S3_ACCESS_KEY=minioadmin
export BB_S3_SECRET_KEY=minioadmin
export BB_S3_BUCKET=boostbox
./result/bin/boostbox
```

The included `flake.nix` dev environment provides MinIO. Run `devenv up` to start it for manual testing. This is done automatically for `./tests.sh`.

## Boost Bot

BoostBox ships a second, optional process: a bot that watches a Lightning
wallet over [NWC](https://nwc.dev) (Nostr Wallet Connect), stores every
incoming boostagram in BoostBox, and announces it publicly.

The intended setup is to add the bot's Lightning address as a small (say 1%)
recipient in a podcast's `<podcast:value>` block. Podcast apps send the
boostagram TLV to *every* recipient in a split, so a 1% share is enough to
receive the full metadata for the whole boost.

What that 1% buys a podcaster is the announcement. Where it lands is the bot's
problem, not theirs, so there are two destinations and adding one changes
nothing about the arrangement:

- **Nostr** (always): a `kind:1` note tagged with
  [NIP-73](https://github.com/nostr-protocol/nips/blob/master/73.md) external
  content ids, fanned out to `BBN_RELAYS`.
- **Mastodon** (when configured): a status with the boost banner attached, from
  one account the bot owns. Off entirely without `BBN_MASTODON_URL` and
  `BBN_MASTODON_TOKEN`.

Each destination stands alone. A relay rejection holds the cursor and retries;
a Mastodon failure is logged and the boost moves on, because holding the queue
for one network would stop every later boost being announced on any of them.

It runs from the same uberjar as the web app, as its own process:

```sh
java -cp boostbox.jar boostbox.nostrbot
```

It is deliberately not part of the web server: it holds a Nostr signing key and
a wallet credential, and it is a long-lived loop with at-least-once delivery.
Deploy it as a separate service (on Railway, a service from this same repo with
the start command above and no healthcheck).

Cap its memory: Railway bills memory by the minute, and an uncapped JVM keeps
whatever heap it grows into. On Railway, set the service variable
`JAVA_TOOL_OPTIONS` to `-Xms32m -Xmx192m -XX:+UseSerialGC
-XX:+ExitOnOutOfMemoryError`; the JVM reads it directly, so the start command
stays as above. Set the restart policy to Always. The web app's own caps are in
the Dockerfile `CMD`; set `JAVA_OPTS` on that service to replace them.

### Bot Configuration

All bot variables are `BBN_`-prefixed. Storage (`BB_STORAGE` and its
filesystem or S3 settings) is shared with the web app and used for the bot's
cursor and de-duplication state.

**The bot needs durable storage.** The cursor is its only memory of what it has
already seen; if it is lost, the bot restarts from a `now` watermark and every
boost that arrived while it was down is silently dropped, unpublished. A second
Railway service gets a fresh filesystem on every deploy, so `BB_STORAGE=FS` is
refused outside `ENV=DEV` unless you set `BBN_ALLOW_EPHEMERAL_STATE=1` to say
the filesystem really is a mounted volume. Use `BB_STORAGE=S3`, or attach a
volume to the bot's service, point `BB_FS_ROOT_PATH` at it and set
`BBN_ALLOW_EPHEMERAL_STATE=1`.

| Variable                | Required | Default                                                    | Description                                                                                     |
| ----------------------- | :------: | ---------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| `BBN_NWC_URI`           |   Yes    | N/A                                                        | `nostr+walletconnect://...` connection string for the wallet (e.g. an Alby Hub sub-wallet).       |
| `BBN_NOSTR_SECKEY`      |   Yes    | N/A                                                        | The bot's Nostr signing key, as 64-char hex or `nsec1...`.                                        |
| `BBN_BOOSTBOX_API_KEY`  |   Yes    | N/A                                                        | API key for `POST /boost`; must be one of the server's `BB_ALLOWED_KEYS`.                         |
| `BBN_BOOSTBOX_URL`      |    No    | `https://tardbox.com`                                      | BoostBox instance to store boosts in.                                                             |
| `BBN_RELAYS`            |    No    | `wss://relay.fountain.fm,wss://relay.primal.net,wss://nos.lol,wss://relay.damus.io,wss://chadf.nostr1.com` | Comma-separated relays to publish to. One acceptance counts as success. The last default is the operator's own relay, which accepts only allow-listed pubkeys. |
| `BBN_POLL_INTERVAL_SEC` |    No    | `60`                                                       | How often to poll the wallet. Notifications short-circuit the wait; polling guarantees delivery.  |
| `BBN_MIN_SATS`          |    No    | `0`                                                        | Skip boosts below this many sats. `0` publishes every boost.                                      |
| `BBN_ACTIONS` | No | `boost` | Comma-separated blip-10 actions to publish. `boost,auto` adds v4vmusic's automatic per-song boosts. Streams are never worth a note. |
| `BBN_RECIPIENT_NAMES` | No | *(empty)* | Only publish splits addressed to these recipient names (comma-separated, case-insensitive). Empty publishes every boost. For a wallet shared with other splits, e.g. `MSP 2.0`. |
| `BBN_PUBLISH_FEED_GUIDS` | No | *(empty)* | Only publish boosts whose feed or remote feed is one of these `<podcast:guid>`s, or whose feed names one of them as its `<podcast:publisher>` -- for music, the artist (comma-separated). Empty publishes every album. Publishing only: an unlisted boost is still forwarded. An entry that is not a guid stops the bot. |
| `BBN_PUBLISH_GENERATORS` | No | *(empty)* | Only publish boosts whose feed or remote feed was written by one of these `<generator>`s (comma-separated, whole name, case-insensitive) -- `MSP 2.0 - Music Side Project Studio` for albums built with MSP. ANDed with `BBN_PUBLISH_FEED_GUIDS`; empty publishes every feed. A feed that cannot be read matches nothing. Needs `BBN_FEED_LOOKUP`, or the bot refuses to start. Publishing only: an unlisted boost is still forwarded. |
| `BBN_FORWARD_URL` | No | *(unset)* | MSP-2.0's `/api/boosts/ingest`. With a token and `BBN_RECIPIENT_NAMES`, every matching split payment is forwarded to MSP's chart. |
| `BBN_FORWARD_TOKEN` | No | *(unset)* | Bearer token for that ingest; equals MSP-2.0's `MSP_BOT_INGEST_TOKEN`. |
| `BBN_FORWARD_ACTIONS` | No | `boost,auto,stream` | Which blip-10 actions are forwarded. Streams are forwarded but never published. |
| `BBN_CLIENT_NAME`       |    No    | `Boostr_Bot`                                                   | NIP-89 `client` tag: the app that signed the note, which is this bot. Clients render it as "via ...". Never the paying app -- that gets its own `app` tag. Any name but the default also goes on the banner as `by`, so the picture and the tag agree. |
| `BBN_FEED_LOOKUP`       |    No    | `true`                                                     | Read the show's RSS feed to find its npubs and cover art. Off is supported: the note still publishes, with no picture and no `p` tags -- except with `BBN_PUBLISH_GENERATORS` set, which reads the feed, so the bot refuses to start. |
| `BBN_APP_ZAP_LOOKUP` | No | `true` | For a Fountain boost that names its sender, read the zap receipt Fountain published for it and put what the listener spent in the note (123 sats where `value_msat_total` says 101: Fountain keeps the difference). Only receipts signed by Fountain's key count; none found leaves `value_msat_total`. The BoostBox record is unchanged. |
| `BBN_FEED_TIMEOUT_MS`   |    No    | `8000`                                                     | How long to wait on that feed read before giving up on it.                                        |
| `BBN_PI_KEY`            |    No    | —                                                          | Podcast Index API key. With it, a boost that names a feed guid but no feed address resolves on its first boost instead of waiting for some other app to send the address. |
| `BBN_PI_SECRET`         |    No    | —                                                          | Podcast Index API secret. Both must be set or neither does anything. Never logged — only the SHA-1 digest is sent. |
| `BBN_PI_TIMEOUT_MS`     |    No    | `8000`                                                     | How long to wait on that lookup. A failure is silent: the note publishes with no picture.        |
| `BBN_BACKFILL_SEC`      |    No    | `0`                                                        | On the *first* run only, how far back to reach. `0` starts from now instead of replaying history. |
| `BBN_DRY_RUN`           |    No    | `false`                                                    | Build and log events without publishing. Use this for the first run.                              |
| `BBN_ANNOUNCE_QUEUE` | No | `false` | Pull tardbox's announce queue (`POST /v1/announce`) and publish it. Boostr_Bot only: refused beside `BBN_RECIPIENT_NAMES`, without `BBN_ANNOUNCE_TOKEN`, or with `BBN_FEED_LOOKUP` off. See [docs/announce-api.md](docs/announce-api.md). |
| `BBN_ANNOUNCE_TOKEN` | With the queue | *(unset)* | tardbox's `BB_ANNOUNCE_QUEUE_TOKEN`. |
| `BBN_STATE_KEY`         |    No    | `nostrbot/state.json`                                      | Storage key for the cursor and de-duplication state.                                              |
| `BBN_MASTODON_URL`      |    No    | —                                                          | Mastodon instance to post to, e.g. `https://podcastindex.social`. Absent, nothing is posted.      |
| `BBN_MASTODON_TOKEN`    |    No    | —                                                          | Access token for the bot's account, scoped `write:statuses` and `write:media`. Both this and the URL must be set or neither does anything. Never logged. |
| `BBN_MASTODON_VISIBILITY` | No     | `public`                                                   | Status visibility: `public`, `unlisted`, `private` or `direct`.                                   |
| `BBN_MASTODON_MAX_CHARS` | No      | `500`                                                      | The instance's status limit. Raise it to match yours — `scripts/mastodon-check.sh` reports the real one. The payer's message is what gets truncated to fit. |
| `BBN_MASTODON_TIMEOUT_MS` | No     | `15000`                                                    | How long to wait on the API. A failure is not retried: the boost is already on the relays.        |
| `BBN_ALLOW_EPHEMERAL_STATE` | No   | `false`                                                    | Permit `BB_STORAGE=FS` outside `ENV=DEV`. Only set this if the filesystem is a persistent volume.  |
| `BBN_BOOST_LINK_ORIGINS` | No      | (any public https host)                                    | Lock boost-link fetching to these origins, comma separated. See "Where the metadata comes from". |
| `BBN_PUBLISH_PROFILE`   |    No    | `false`                                                    | One-shot: publish the bot's `kind:0` profile and NIP-65 `kind:10002` relay list on startup.        |
| `BBN_PROFILE_NAME`      |    No    | N/A                                                        | Profile name / display name.                                                                      |
| `BBN_PROFILE_ABOUT`     |    No    | N/A                                                        | Profile description.                                                                              |
| `BBN_PROFILE_PICTURE`   |    No    | N/A                                                        | Profile picture URL.                                                                              |
| `BBN_PROFILE_NIP05`     |    No    | N/A                                                        | NIP-05 identifier. Only set this if you actually serve `/.well-known/nostr.json`.                 |
| `BBN_PROFILE_LUD16`     |    No    | the NWC URI's `lud16`                                      | Lightning address for the profile, so the bot itself can be boosted back.                         |

The bot logs its own `npub` on startup, so you can find and follow it, and the
Mastodon instance it is posting to when one is configured.

Set `BBN_PUBLISH_PROFILE=true` once and restart, then unset it -- every restart
would otherwise republish. That publishes two events: the `kind:0` profile, so
clients show a name instead of a bare hex pubkey, and a NIP-65 `kind:10002`
relay list naming `BBN_RELAYS`. The relay list is the part that makes the npub
followable: without it a client has no idea where the bot's notes live and can
only guess from its own relay set. The wallet's relay is deliberately absent --
it is reachable only with the NWC credential and has no place in a public list.

### Posting to Mastodon

Unlike the Nostr identity — a keypair `scripts/bot-setup.sh` mints locally,
against interchangeable relays — a Mastodon identity is *hosted*. The account
lives on someone else's server, its admin can suspend it, and migrating later
carries your followers but **not your posts**. Choose the instance once.

[podcastindex.social](https://podcastindex.social) is the natural home: it is
the Podcasting 2.0 community's own instance, so boost announcements land in
front of people who care about them.

1. **Ask the admins first.** An account posting on every boost is high-volume
   and it is their server. Asking costs nothing; being suspended after a few
   thousand posts costs all of them.
2. **Tick "This is an automated account"** in Preferences → Profile. An
   unflagged automated account is what admins act on.
3. **Create a token** at Preferences → Development → New Application, scoped
   `write:statuses` and `write:media` and nothing else.
4. **Check it before deploying:**

   ```sh
   ./scripts/mastodon-check.sh https://podcastindex.social
   ```

   That prompts for the token with echo off, posts nothing, and reports the
   account, whether the instance considers it a bot, the real character limit,
   and whether the banner renders in this process.

5. Set `BBN_MASTODON_URL` and `BBN_MASTODON_TOKEN` on the bot service, keeping
   `BBN_DRY_RUN=1` for the first run.

One account serves every show. Podcasters never hand over credentials.

Turning it on affects **boosts from that point on**. A boost the bot has
already published to Nostr is finished as far as it is concerned, so nothing is
backfilled — and by the same rule, a post that fails is not retried later.

**What a post says**, and how it differs from the note:

- The boost banner is a real media attachment with alt text, not a link.
- No `npub` appears: a Mastodon client cannot resolve one.
- If the show's RSS declares a fediverse account — `<podcast:txt
  purpose="fediverse">`, or `<podcast:socialInteract protocol="activitypub">` —
  it is credited as a **plain link, never an `@mention`**. A mention would let
  whoever paid decide whose notifications the bot's posts land in, which is the
  same reason a payer's npub never becomes a `p` tag on a note.
- Everything the payer wrote is neutralised first: an `@handle` or a `#tag` in
  a boost message reads exactly as written but cannot address anyone or file
  the post under a hashtag.
- The payer's message is truncated to fit the instance's limit; the
  attribution, the app link and the credited account never are.

### Only boosts are republished

Per-minute `stream` payments are skipped. Only `action: boost` is published,
with or without a message. A payment that carries no boostagram at all is
ignored.

### Working out why a boost was not published

Every transaction the poll sees either publishes or says why it did not. The
per-poll `boostbox.nostrbot/poll` line carries a `:skipped` breakdown, and a
skip worth looking up also gets its own `boostbox.nostrbot/transaction-skipped`
line with the payment hash the wallet shows, so a single boost can be searched
for by id. That line is written once per payment per process, however many polls
re-read it:

| `:reason`                | Meaning                                                                                                                              |
| ------------------------ | ------------------------------------------------------------------------------------------------------------------------------------ |
| `:no-boostagram`         | An ordinary payment: no TLV and no boost link. Only counted.                                                                         |
| `:not-a-boost`           | A boostagram we read, for something we do not republish. The `:action` says which. A `stream` is only counted; anything else is logged. |
| `:tlv-unreadable`        | TLV `7629169` was present and neither hex nor base64 yielded a JSON object.                                                          |
| `:boost-link-unreadable` | The description named a boost link and it did not answer with a boost. The `:url` says which. For 10 minutes after the payment settled the bot reads it again at each poll (`:retrying true`), so a boost paid while tardbox redeploys is still published. |

The last two are defects worth reporting. `scripts/nwc-inspect.sh` dumps what
the wallet actually reports for recent payments, including each one's reason.

One boost can pay the bot twice, through two splits: v4vmusic.com pays it a
split of its own on every boost, and the episode's feed may list it as well.
The second payment logs `boostbox.nostrbot/boost-paid-twice` with the payment
already announced (`:duplicate-of`) and publishes nothing. Two payments are one
boost when the app, the sender id, the episode, the position, the total and the
message all agree, and they settled within two minutes of each other.

**No line at all for a boost you can see in the wallet** means either that it
reached the bot carrying neither a TLV nor a boost link, so it counted as
`:no-boostagram`, or that the poll never covered it, which is a cursor problem
rather than a metadata one. For the second, look for
`boostbox.nostrbot/no-cursor-window-dropped`: it is logged whenever the bot
starts with no cursor and no `BBN_BACKFILL_SEC`, and it means every boost
received before that moment was dropped unpublished. On a brand new bot that is
correct. After a restart it means the state was not durable -- see
`BBN_ALLOW_EPHEMERAL_STATE` under Bot Configuration above, and the
`boostbox.nostrbot/ephemeral-state-permitted` line logged at startup when the
bot is running on a filesystem someone has asserted is a mounted volume. Do not
reach back over the gap with `BBN_BACKFILL_SEC`: the de-duplication set was lost
with the cursor, so every boost in that window that was already announced would
be announced again.

### Where the metadata comes from

A keysend can carry the boostagram in TLV record `7629169`, but an LNURL
payment has nowhere to put one -- so Podcasting 2.0 apps POST the metadata to a
BoostBox first and put the resulting permalink in the BOLT11 description
instead. Most apps take this route for lightning addresses, so for a bot paid
at one it is the common case rather than the fallback.

The bot reads, in order:

1. the raw TLV record `7629169`,
2. the wallet's own pre-parsed `boostagram` object,
3. a boost link in the payment description, fetched back through its
   `x-rss-payment` header.

Apps POST to whichever BoostBox *they* run, so a podcaster adding this bot as a
split cannot know in advance which instances their listeners' apps will name.
By default (3) therefore accepts any `https` link.

A payment description is written by whoever paid you, so what makes that safe
is not a list of names but a check on the address behind them. Before fetching,
the bot resolves the host and refuses anything that is not public -- loopback,
link-local (including `169.254.169.254`), RFC1918, CGNAT, IPv6 ULA. It sends a
`HEAD`, never follows a redirect, and reads only the `x-rss-payment` header,
never a body. Plaintext `http` is refused outright.

Set `BBN_BOOST_LINK_ORIGINS` to lock this down to named origins instead.

The host is resolved once and the connection is made to that exact address, so
there is no second lookup for DNS to answer differently. Pinning the address
does not weaken TLS: SNI is set explicitly and the certificate is still
validated against the hostname.

When the metadata arrives this way the record already exists, so the bot
republishes that permalink rather than storing a second copy.

Text a payer writes -- the message, the show and episode titles, sender and
recipient names -- is stripped of control characters and length-capped before
anything is signed.

### A note on metadata

The boostagram lives in Lightning TLV record `7629169`. The bot reads that raw
record in preference to any pre-parsed copy the wallet offers, because Alby
Hub's parsed `boostagram` object keeps only the numeric `feedID`/`itemID` and
drops every GUID -- and without the feed GUID a note cannot carry NIP-73 tags.
When no valid GUID is available the note is still published, just untagged.

The two GUIDs are validated differently, on purpose. A `<podcast:guid>` is
defined as a UUID, so anything else is dropped rather than emitted as a
malformed NIP-73 `podcast:guid`. An episode guid is the RSS `<item><guid>`,
which the RSS spec leaves as an arbitrary string -- usually a URL -- so it is
passed through verbatim, case intact.

## API Quick Reference

### `POST /boost`

Stores boostagram metadata.

- **Authentication:** Requires an API key with the `store` scope, in the `X-Api-Key` header or as `Authorization: Bearer <key>` (see [App keys](#app-keys); the upstream default shared key is `v4v4me`).

- **Request Body:** A JSON object with the following **required** fields:
  - `action` (enum: `boost` or `stream`)
  - `split` (number, min 0.0)
  - `value_msat` (integer, min 1)
  - `value_msat_total` (integer, min 1)
  - `timestamp` (ISO-8601 string)

  Optional fields include: `group`, `message`, `app_name`, `app_version`, `sender_id`, `sender_name`, `recipient_name`, `recipient_address`, `value_usd`, `position`, `feed_guid`, `feed_title`, `item_guid`, `item_title`, `publisher_guid`, `publisher_title`, `remote_feed_guid`, `remote_item_guid`, `remote_publisher_guid`, `nostr` (experimental: `false` means no Nostr event for this payment, [discussion 809](https://github.com/Podcastindex-org/podcast-namespace/discussions/809)).

- **Success Response (`201 Created`):**

  ```json
  {
    "id": "01K9R9E2JNE1CR0ME6CFM45T8E",
    "url": "https://boostbox.cloud/boost/01K9R9E2JNE1CR0ME6CFM45T8E",
    "desc": "rss::payment::boost https://boostbox.cloud/boost/01K9R9E2JNE1CR0ME6CFM45T8E Your message here"
  }
  ```

- **Error Responses:**
  - `400 Bad Request` - Invalid or missing required fields
  - `401 Unauthorized` - Missing or invalid key, or a key without the `store` scope
  - `413 Payload Too Large` - Request body exceeds `BB_MAX_BODY` limit

### `POST /v1/announce`

- **Purpose:** post a paid boost to Nostr as the boost bot, with no split in
  the feed. The server stores the record (as `POST /boost` does) and queues it;
  the bot pulls the queue and publishes the same note a split payment gets.
- **Authentication:** `Authorization: Bearer <key>`, a key with the `announce`
  scope. Server to server only: the route sends no CORS headers.
- **Request body** (`Content-Type: application/json`, at most 8 KB), one of:
  - the boostagram itself, as in TLV `7629169`, in bLIP-10 or BoostBox names.
    Required: `action` `boost`, `uuid`, `value_msat_total` (at least 1,000), and
    the feed's `podcast:guid` (`guid`, or `remote_feed_guid`). A feed `url`
    must be https.
  - `{"boost_id": "<id>"}` for a record your app stored with `POST /boost` in
    the last 60 minutes (an LNURL boost), so one boost has one record. Its
    `app_name` must be the key's app name.
- **Responses:** `202` queued; `200` the same `uuid` again (the first answer);
  `400` malformed, `422` well formed but not a boost to post (each names its
  rules, never your values); `401`; `403` another app's record; `404`; `413`;
  `429` a limit (`Retry-After`). Limits: per app (30 a minute, 1,000 a day),
  5 a minute and 100 a day per sender, 60 an hour per show, and 20 wrong keys a
  minute per caller (a right key is never refused by that last one).
- Send only boosts that settled. The developer doc, with every rule: [docs/announce-api.md](docs/announce-api.md). `scripts/announce-test.sh send --feed-guid <uuid> --feed-url <url>` sends one test boost; `scripts/announce-test.sh queue` lists the queue. Both read the secret with echo off.

### `GET /boost/{id}`

Retrieves boostagram metadata.

- **Response:** Returns an HTML page for human-readable display. The full metadata JSON is also available in the `x-rss-payment` HTTP header (URL-encoded).
- **Status Codes:**
  - `200 OK` - Metadata found
  - `404 Not Found` - Unknown boost ID

### `GET /health`

A simple healthcheck endpoint for monitoring.

- **Response:** `{"status": "ok"}`

### Full API Documentation

A complete OpenAPI/Swagger specification can be viewed at the `/docs` endpoint of a running instance. The raw OpenAPI JSON is available at `/openapi.json`.

---

Built with Nix and Clojure. Licensed under the MIT License.
