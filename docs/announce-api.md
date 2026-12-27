# Announce a boost on Nostr with BoostBox

BoostBox can post your listeners' boosts to Nostr as **Boostr_Bot**, with no Boostr split in the feed. The note is the same one a split payment to `boostr@getalby.com` gets: the `⚡ Boost ⚡` body, the show and episode, a link back into your app, the banner picture, and NIP-73 `i`/`k` tags for the feed and the episode.

## 1. Get a key

Ask Chad for a key with the `announce` scope. You get it once. Keep it on your server: never put it in a web page, a browser extension or an app bundle, where anyone can read it. The route sends no CORS headers, so a browser cannot call it.

## 2. Send the boost after it settled

```
POST https://tardbox.com/v1/announce
Authorization: Bearer <your key>
Content-Type: application/json
```

The body is one of two forms, at most 8 KB.

**The boostagram** — the same JSON you put in TLV `7629169`, in bLIP-10 names (`guid`, `episode_guid`, `uuid`, `ts`, `podcast`, `episode`, `name`) or BoostBox names (`feed_guid`, `item_guid`, `group`, `position`, `feed_title`, `item_title`, `recipient_name`):

```json
{
  "action": "boost",
  "uuid": "4f1c6e2a-8f0d-4b5e-9a3c-2d7e1b6f9a10",
  "value_msat_total": 100000,
  "app_name": "My App",
  "app_version": "2.1.0",
  "sender_name": "Satoshi",
  "sender_npub": "npub1...",
  "message": "Great show",
  "guid": "72d5e069-f907-5ee7-b0d7-45404f4f0aa5",
  "episode_guid": "https://example.com/ep/1",
  "podcast": "A Show",
  "episode": "Episode 1",
  "ts": 754,
  "url": "https://example.com/feed.xml"
}
```

Required: `action` `boost`, a `uuid`, `value_msat_total` of at least 1,000 (the whole boost, not one split), and the feed's `<podcast:guid>` in `guid` (or, for a song in a music show, the album's in `remote_feed_guid`). There is no upper limit on the amount.

**A record you already stored** — if your app stored the boost with `POST /boost` before it paid by LNURL, send `{"boost_id": "<id>"}` within 60 minutes, so the boost has one record. Its `app_name` must be your app's name.

## 3. Read the answer

| Status | Meaning |
|---|---|
| `202` | Queued. `url` is the boost's BoostBox page; the note carries it as its `r` tag. The note goes out within about a minute. |
| `200` | The same `uuid` again (or a record already queued): the first answer, nothing new. |
| `400` | Malformed. `rules` names each rule the body broke, with the field, never your values. |
| `401` | No key, or a key without the `announce` scope. |
| `403` | `boost_id` names another app's record. |
| `413` | Over 8 KB. |
| `422` | Well formed, but not a boost to post: not `boost`, no amount, no `uuid`, no feed guid. |
| `429` | A limit. Wait `Retry-After` seconds. |

Retry on `5xx` and `429` with the same body: the `uuid` makes a retry safe.

## 4. What is checked

On tardbox, before the boost is queued: no control characters (a newline is allowed in `message`); lengths (`message` 1,000, titles 300, names 100, ids 256, URLs 2,048); a flat JSON object of at most 40 keys; text fields are strings; `value_msat` not above `value_msat_total`; `timestamp`, if sent, at most 24 hours ahead; a valid `sender_npub`; https URLs; feed guids that are UUIDs; `ts`/`position` from 0 to 1,000,000 seconds.

In the bot, before the note: the feed must be real and the one its guid names. The bot reads your `url` (else the address it already knows, else the Podcast Index's) and checks that the feed's own `<podcast:guid>` equals the boost's. A boost whose feed does not match is not posted. A feed that cannot be read, or a Podcast Index that does not answer, is tried again for 30 minutes before the boost is dropped.

## 5. Rules for your app

- Send only boosts your app sent and saw settle. A key that announces unpaid boosts is withdrawn.
- Ask the listener first, and never send a boost whose listener chose not to post it.
- `"nostr": false` in the boostagram (experimental, [podcast-namespace discussion 809](https://github.com/Podcastindex-org/podcast-namespace/discussions/809)) means the listener chose "Don't post": no Nostr event of any kind is made for that payment. Put it in TLV `7629169` and in the `POST /boost` body too. A boost sent here with it is stored and never posted. `true`, `null` or no field: as before.
- Do not send a boost whose value block (or the remote item's) already pays `boostr@getalby.com`: that split already posts it.
- Do not send a boost your app posts to Nostr itself: the boost would have two notes from two npubs.
- No streams.

## 6. Limits

Per app: 30 a minute and 1,000 a day (Chad can set others for your key). Per sender (`sender_npub`, else `sender_id`) in your app: 5 a minute and 100 a day; boosts with neither share 10 a minute. Per show: 60 an hour. The bot posts at most one note every 3 seconds and 200 an hour; more waits in the queue.

## 7. The note

Signed by Boostr_Bot. It differs from a split payment's note in three things: the `app` tag names your app as Chad's key list names it; there is no `recipient` tag (the note stands for the whole boost, not one split); and it is dated when BoostBox queued it. Your message goes out as sent (control characters removed, cut at 500 characters). `p` tags come only from the feed's own npubs and from the BoostBox operator's list of hosts for a show, never from your body; the booster is named in a `sender` tag.
