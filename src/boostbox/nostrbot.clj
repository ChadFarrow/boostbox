(ns boostbox.nostrbot
  "The boost bot: watch an Alby Hub sub-wallet over NWC, store each incoming
   boostagram in BoostBox, and announce it -- to Nostr with NIP-73 tags, and to
   Mastodon when one is configured.

   Runs as its own process from the same uberjar as the web app:

     java -cp boostbox.jar boostbox.nostrbot

   It is deliberately not a route on the web server. It holds a signing key and
   a wallet credential, it is a long-lived loop with at-least-once delivery, and
   the web app has neither of those concerns."
  (:gen-class)
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [jsonista.core :as json]
            [babashka.http-client :as http]
            [com.brunobonacci.mulog :as u]
            [boostbox.boostbox :as bb]
            [boostbox.boostagram :as bg]
            [boostbox.forward :as fwd]
            [boostbox.nostr :as nostr]
            [boostbox.nwc :as nwc]
            [boostbox.safefetch :as sf]
            [boostbox.podcastindex :as pi]
            [boostbox.feed :as feed]
            [boostbox.banner :as banner]
            [boostbox.mastodon :as mastodon]
            [boostbox.relay :as relay]
            [boostbox.shownpubs :as shownpubs]
            [boostbox.zaps :as zaps]
            [boostbox.version :as version]
            [boostbox.announce :as ann]
            [boostbox.ulid :as ulid]))

(def default-relays
  "The four default relays of all of Chad's apps (2026-12-19), plus
   Chad's own relay, so his bots never depend on public relays alone. It takes
   writes only from allow-listed pubkeys: a bot whose key is not listed there
   is refused by it, silently, since one acceptance counts as published."
  "wss://relay.fountain.fm,wss://relay.primal.net,wss://nos.lol,wss://relay.damus.io,wss://chadf.nostr1.com")

(def max-recent
  "How many payment hashes to remember for de-duplication."
  500)

;; ~~~~~~~~~~~~~~~~~~~ Config ~~~~~~~~~~~~~~~~~~~

(defn- truthy? [s]
  (contains? #{"1" "true" "yes" "on"} (str/lower-case (str/trim (str s)))))

(defn- csv [s]
  (->> (str/split (str s) #",") (map str/trim) (remove str/blank?) vec))

(defn- folded-set
  "A csv env var as a set of trimmed, lower-cased entries."
  [s]
  (into #{} (map str/lower-case) (csv s)))

(defn feed-guid-set
  "BBN_PUBLISH_FEED_GUIDS as a set of lower-cased `<podcast:guid>`s. Throws on
   an entry that is not one: the list names the albums and artists who agreed
   to be announced, and a typo would otherwise match nothing and say nothing."
  [s]
  (let [guids (folded-set s)]
    (when-let [bad (seq (remove bg/valid-feed-guid? guids))]
      (throw (ex-info (str "BBN_PUBLISH_FEED_GUIDS: not a podcast:guid: "
                           (str/join ", " bad))
                      {:invalid (vec bad)})))
    guids))

(defn generator-set
  "BBN_PUBLISH_GENERATORS as a set of trimmed, lower-cased names. Only a comma
   separates two, so `MSP 2.0 - Music Side Project Studio` stays one entry.
   Public so the re-post tool reads the variable exactly as the bot does."
  [s]
  (folded-set s))

(defn config
  "BBN_-prefixed so nothing here can collide with the web app's BB_ vars.
   Storage config is shared with the web app and read via bb/config."
  []
  (let [bb-cfg (bb/config)
        nwc-uri (bb/get-env "BBN_NWC_URI")
        nwc (nwc/parse-uri nwc-uri)
        seckey (nostr/decode-key (bb/get-env "BBN_NOSTR_SECKEY") "nsec")]
    ;; BBN_FORWARD_* -- see boostbox.forward; only msp-bot sets them
    (merge
     {:bb-cfg bb-cfg
      :nwc nwc
      :seckey seckey
      :pubkey (nostr/bytes->hex (nostr/x-only-pubkey seckey))
      :npub (nostr/->npub (nostr/x-only-pubkey seckey))
      :relays (csv (bb/get-env "BBN_RELAYS" default-relays))
      :boostbox-url (str/replace (bb/get-env "BBN_BOOSTBOX_URL" "https://tardbox.com")
                                 #"/+$" "")
      :boostbox-api-key (bb/get-env "BBN_BOOSTBOX_API_KEY")
     ;; Origins the bot will fetch a boost link from. Empty means "any https
     ;; origin, subject to the address check at fetch time" -- the default,
     ;; because apps POST to whichever BoostBox they run and a podcaster cannot
     ;; enumerate those in advance. Naming origins here locks the bot down to
     ;; those plus our own.
      :boost-link-origins (let [named (csv (bb/get-env "BBN_BOOST_LINK_ORIGINS" ""))]
                            (when (seq named)
                              (into [(str/replace (bb/get-env "BBN_BOOSTBOX_URL" "https://tardbox.com")
                                                  #"/+$" "")]
                                    named)))
     ;; NIP-89's `client` tag: the app that created and signed the note, which
     ;; is this bot. Never the app that paid -- that goes in the `app` tag, and
     ;; a client renders `client` as "via ..." under the note.
      :client-name (bb/get-env "BBN_CLIENT_NAME" bg/default-client-name)
     ;; Reading the show's feed is what gives a note its picture and its p
     ;; tags. Off is a supported way to run: the note still publishes, without
     ;; either.
      :feed-lookup? (truthy? (bb/get-env "BBN_FEED_LOOKUP" "true"))
     ;; Chad's list of people to tag for a show whose feed names none
     ;; (resources/boostbox/show-npubs.edn). Read once at start: a bad entry
     ;; stops the bot here, not on the first boost. Used by Boostr only -- see
     ;; listed-npubs. See boostbox.shownpubs.
      :show-npubs (shownpubs/load-table)
     ;; For an app that charges on top of the splits (Fountain), the note says
     ;; what the listener spent, read from the app's own zap receipt. See
     ;; boostbox.zaps.
      :app-zap-lookup? (truthy? (bb/get-env "BBN_APP_ZAP_LOOKUP" "true"))
     ;; Optional. Without them the feed address memo is the only way a boost
     ;; that carries no address finds its feed, which needs another app to have
     ;; sent one for that show first.
      :pi-key (bb/get-env "BBN_PI_KEY" nil)
      :pi-secret (bb/get-env "BBN_PI_SECRET" nil)
      :pi-timeout-ms (Long/parseLong (bb/get-env "BBN_PI_TIMEOUT_MS" "8000"))
      :feed-timeout-ms (Long/parseLong (bb/get-env "BBN_FEED_TIMEOUT_MS" "8000"))
      :poll-interval-ms (* 1000 (Long/parseLong (bb/get-env "BBN_POLL_INTERVAL_SEC" "60")))
      :min-sats (Long/parseLong (bb/get-env "BBN_MIN_SATS" "0"))
     ;; Which blip-10 actions to republish. v4vmusic sends "auto" for its
     ;; per-song automatic boosts; streams are never worth a note.
      :actions (let [named (folded-set (bb/get-env "BBN_ACTIONS" "boost"))]
                 (if (seq named) named #{"boost"}))
     ;; Only splits addressed to these recipient names; empty means every
     ;; boost the wallet sees. For a bot on a wallet shared with other shows,
     ;; which is how the MSP 2.0 support split arrives -- see
     ;; bg/recipient-match?.
      :recipient-names (folded-set (bb/get-env "BBN_RECIPIENT_NAMES" ""))
     ;; Only boosts on these albums, or by these artists (their publisher
     ;; feed's guid), are published; empty means every album. Publishing
     ;; only: an unlisted boost is still forwarded. See bg/feed-listed?.
      :publish-feed-guids (feed-guid-set (bb/get-env "BBN_PUBLISH_FEED_GUIDS" ""))
     ;; Only boosts whose feed or remote feed was written by one of these
     ;; `<generator>`s are published; empty means any. ANDed with the list
     ;; above, and publishing only, like it. See bg/generator-listed?.
      :publish-generators (generator-set (bb/get-env "BBN_PUBLISH_GENERATORS" ""))
     ;; how far back to reach on the very first run; 0 means "start from now"
      :backfill-sec (Long/parseLong (bb/get-env "BBN_BACKFILL_SEC" "0"))
     ;; a one-shot move of an existing cursor back to this unix time; see
     ;; rewind-cursor
      :rewind-to (some-> (bb/get-env "BBN_REWIND_TO" nil) str/trim not-empty Long/parseLong)
      :dry-run? (truthy? (bb/get-env "BBN_DRY_RUN" "false"))
      ;; Pull tardbox's announce queue (POST /v1/announce) and publish it.
      ;; Boostr only: check-announce! refuses it beside a recipient filter.
      :announce-queue? (truthy? (bb/get-env "BBN_ANNOUNCE_QUEUE" "false"))
      :announce-token (some-> (bb/get-env "BBN_ANNOUNCE_TOKEN" nil) str/trim not-empty)
      :state-key (bb/get-env "BBN_STATE_KEY" "nostrbot/state.json")
      ;; Mastodon: the second destination, and off entirely without both an
      ;; instance and a token. See boostbox.mastodon.
      :mastodon-url (some-> (bb/get-env "BBN_MASTODON_URL" nil)
                            (str/replace #"/+$" ""))
      :mastodon-token (bb/get-env "BBN_MASTODON_TOKEN" nil)
      :mastodon-visibility (bb/get-env "BBN_MASTODON_VISIBILITY" "public")
      :mastodon-max-chars (Long/parseLong
                           (bb/get-env "BBN_MASTODON_MAX_CHARS"
                                       (str bg/default-mastodon-max-chars)))
      :mastodon-timeout-ms (Long/parseLong (bb/get-env "BBN_MASTODON_TIMEOUT_MS" "15000"))
      :publish-profile? (truthy? (bb/get-env "BBN_PUBLISH_PROFILE" "false"))
      :profile {:name (bb/get-env "BBN_PROFILE_NAME" nil)
                :display_name (bb/get-env "BBN_PROFILE_NAME" nil)
                :about (bb/get-env "BBN_PROFILE_ABOUT" nil)
                :picture (bb/get-env "BBN_PROFILE_PICTURE" nil)
                :nip05 (bb/get-env "BBN_PROFILE_NIP05" nil)
               ;; default the lightning address to the sub-wallet the NWC
               ;; connection already points at, so the bot is boostable back
                :lud16 (or (bb/get-env "BBN_PROFILE_LUD16" nil) (:lud16 nwc))}}
     (fwd/env-config bb/get-env))))

;; ~~~~~~~~~~~~~~~~~~~ State ~~~~~~~~~~~~~~~~~~~
;;
;; The bot needs a cursor and a de-duplication set at an arbitrary key.
;; IStorage cannot hold that -- its keys are derived from a ULID -- so this
;; uses the same underlying FS/S3 config directly and leaves the web app's
;; storage path untouched.

(defn check-state-durability!
  "The cursor and de-duplication set are the bot's only memory. On FS storage
   they live on the container's own filesystem, and the deployment the README
   describes -- a second Railway service -- gets a fresh one on every restart.
   Losing them is silent and lossy: poll-once! takes its first-run branch, sets
   the watermark to `now`, and every boost that arrived while the bot was down
   is dropped, unpublished, with nothing in the logs to say so.

   Set BBN_ALLOW_EPHEMERAL_STATE=1 if the filesystem really is a mounted
   volume."
  [{:keys [bb-cfg]}]
  (when (and (= "FS" (:storage bb-cfg))
             (not= "DEV" (:env bb-cfg))
             (not (truthy? (bb/get-env "BBN_ALLOW_EPHEMERAL_STATE" "false"))))
    (throw (ex-info (str "BB_STORAGE=FS gives the bot no durable cursor: on a restart the "
                         "watermark resets to now and every boost received while the bot "
                         "was down is dropped. Set BB_STORAGE=S3, or set "
                         "BBN_ALLOW_EPHEMERAL_STATE=1 if this really is a persistent volume.")
                    {:storage "FS" :root-path (:root-path bb-cfg)}))))

(defn check-publish-generators!
  "A generator is read out of the feed, so with BBN_FEED_LOOKUP off no boost
   could ever match BBN_PUBLISH_GENERATORS, and the bot would forward every
   payment while publishing nothing, with no line saying why."
  [{:keys [publish-generators feed-lookup?]}]
  (when (and (seq publish-generators) (not feed-lookup?))
    (throw (ex-info (str "BBN_PUBLISH_GENERATORS is read from each boost's feed, and "
                         "BBN_FEED_LOOKUP is off, so nothing would ever be published. "
                         "Turn BBN_FEED_LOOKUP on, or clear BBN_PUBLISH_GENERATORS.")
                    {:publish-generators (vec (sort publish-generators))}))))

(defn check-announce!
  "The announce queue holds boosts for Boostr_Bot to sign. A bot with a
   recipient filter (the msp-bot) signs as someone else and must never take
   it; without a token there is nothing to pull; and rules 16 and 17 read the
   feed, so they need BBN_FEED_LOOKUP."
  [{:keys [announce-queue? announce-token recipient-names feed-lookup?]}]
  (when announce-queue?
    (when (seq recipient-names)
      (throw (ex-info (str "BBN_ANNOUNCE_QUEUE is for Boostr_Bot alone, and this bot has "
                           "BBN_RECIPIENT_NAMES: it signs for one recipient. Unset one.")
                      {:recipient-names (vec (sort recipient-names))})))
    (when-not announce-token
      (throw (ex-info "BBN_ANNOUNCE_QUEUE needs BBN_ANNOUNCE_TOKEN (tardbox's BB_ANNOUNCE_QUEUE_TOKEN)." {})))
    (when-not feed-lookup?
      (throw (ex-info (str "BBN_ANNOUNCE_QUEUE checks that each announced feed is real by "
                           "reading it, and BBN_FEED_LOOKUP is off.") {})))))

(defn- state-io [{:keys [bb-cfg state-key]}]
  (case (:storage bb-cfg)
    "FS" (let [f (io/file (:root-path bb-cfg) state-key)]
           {:read #(when (.exists f) (json/read-value f))
            :write #(do (-> f .getParentFile .mkdirs)
                        (json/write-value f %))})
    "S3" (let [{:keys [access-key secret-key region endpoint bucket]} bb-cfg
               client (bb/s3-client access-key secret-key region endpoint)]
           {:read #(let [resp (bb/s3-get client bucket state-key)]
                     (when-not (contains? resp :cognitect.anomalies/category)
                       (json/read-value (:Body resp))))
            :write #(bb/s3-put client bucket state-key "application/json"
                               (json/write-value-as-string %))})))

(defn- load-state [{:keys [read]}]
  (or (try (read) (catch Exception e
                    (u/log ::state-load-failed :error (ex-message e))
                    nil))
      {"cursor" nil "recent" []}))

(defn- save-state! [{:keys [write]} state]
  (write state))

(defn- feed-guid-key
  "A feed guid as every map in here keys it: trimmed and lower-cased, nil if
   blank."
  [guid]
  (some-> guid str str/trim not-empty str/lower-case))

(def ^:private miss-ttl-ms
  "How long a lookup that found nothing is believed. A found value is kept
   until its cache fills; a miss only this long, because the reason for one
   is often passing -- a Podcast Index timeout, a feed host briefly down --
   and a Fountain boost whose feed reads as missing is skipped, not retried."
  (* 10 60 1000))

(defn- memoized!
  "The value `compute!` gives for `k`, remembered in `cache` (an atom), a miss
   included for `miss-ttl-ms`. Cleared rather than evicted when `size` is
   reached: these are burst absorbers, and a clear costs one lookup each."
  [cache size k compute!]
  (let [now (System/currentTimeMillis)
        {:keys [v at] :as hit} (get @cache k)]
    (if (and hit (or (some? v) (< (- now at) miss-ttl-ms)))
      v
      (let [v (compute!)]
        (swap! cache (fn [m] (assoc (if (>= (count m) size) {} m) k {:v v :at now})))
        v))))

(def max-feeds
  "How many feed addresses the memo below keeps. The whole state file is
   rewritten on every boost, so this is a bound on write size, not on memory."
  500)

(defn- remember-feed
  "Memoize feed guid -> feed address whenever a boost carries both.

   Apps disagree about what they send: BoostMeBitch sends the feed address,
   Castamatic sends only the guid. So one app's boost supplies the address that
   lets a *different* app's boost find cover art and the feed's npubs -- which
   is the only way a show boosted solely from an app that sends no address ever
   gets either, short of a directory lookup.

   Cleared rather than evicted when full, exactly as feed-cache is: this is an
   optimization, and rebuilding it costs one boost per feed."
  [state b]
  (let [guid (feed-guid-key (:feed-guid b))
        ;; escaped as read-feed-at escapes it, or an address with a space in
        ;; it -- the Podcast Index returns MSP's headstarts.uk ones that way --
        ;; is never remembered
        url (some-> (:url b) str str/trim not-empty sf/escape-url)]
    (if (and guid url (sf/fetchable-url? url))
      (let [feeds (get state "feeds" {})]
        (assoc state "feeds"
               (assoc (if (>= (count feeds) max-feeds) {} feeds) guid url)))
      state)))

(defn- with-known-feed
  "Fill in a feed address this boost did not carry from what an earlier one
   taught us. A boost that brought its own address is left alone."
  [state b]
  (let [guid (feed-guid-key (:feed-guid b))]
    (if (or (some-> (:url b) str str/trim not-empty) (nil? guid))
      b
      (if-let [url (get (get state "feeds" {}) guid)]
        (do (u/log ::feed-address-recalled :feed-guid guid) (assoc b :url url))
        b))))

(defn resolve-feed
  "Everything we can work out about where this boost's feed lives.

   Three sources, cheapest first: the address the app sent, the address an
   earlier boost taught us, and the Podcast Index. The memo alone leaves a show
   that is only ever boosted from an app sending no address permanently without
   cover art or `p` tags, because nothing else maps a guid to an address; the
   API closes that on the very first boost. An address the API returns is
   memoized like any other, so a show is looked up once rather than per boost.

   Returns {:state :boostagram :artwork :pi-asked?}. `:artwork` is the API's
   own cover, used only if the feed read finds none -- the feed is the better
   source, since it can carry the episode's art rather than the show's.
   `:pi-asked?` says the API has already answered for this boost, so
   `build-note` does not ask it a second time (see `pi-cover`)."
  [ctx state b]
  (let [b' (with-known-feed state b)]
    (if (or (some-> (:url b') str str/trim not-empty)
            (not (pi/configured? ctx))
            (nil? (:feed-guid b)))
      {:state state :boostagram b' :artwork nil :pi-asked? false}
      (if-let [{:keys [url artwork]} (pi/feed-by-guid ctx (:feed-guid b))]
        (let [b'' (cond-> b' url (assoc :url url))]
          (u/log ::feed-address-resolved :feed-guid (:feed-guid b) :found-url (some? url))
          {:state (remember-feed state b'') :boostagram b'' :artwork artwork :pi-asked? true})
        {:state state :boostagram b' :artwork nil :pi-asked? true}))))

(defn- pi-cover
  "The Podcast Index's cover for a show whose feed read gave us none.

   `resolve-feed` only asks the API when a boost arrives with no feed address,
   so a boost that carried one -- from an app sending an address that turned
   out unreadable, or a feed with no image at all -- would otherwise publish
   a banner with no picture while the API knew the show's cover all along.
   Nil with no credentials or no feed guid, as everything here is."
  [ctx b]
  (when (and (pi/configured? ctx) (:feed-guid b))
    (let [art (:artwork (pi/feed-by-guid ctx (:feed-guid b)))]
      (u/log ::cover-from-podcast-index :feed-guid (:feed-guid b) :found (some? art))
      art)))

(def duplicate-window-sec
  "How far apart two payments with one bg/boost-key may settle and still be one
   boost. v4vmusic.com's two passes settled 18 s and 31 s apart, so two minutes
   is four times the longest seen. A listener sending the very same boost again
   from the same place in the episode inside this window gets one note for the
   two; kept short so that an auto-boost replayed on the same track at the same
   position (the MSP bot posts those) is almost never merged."
  120)

(defn- seen-index [state]
  (into {} (map (juxt #(get % "payment_hash") identity))
        (concat (get state "recent" []) (get state "api_recent" []))))

(defn- announced-as
  "The remembered payment that already stands for the same boost as this one,
   or nil. Only a payment that was stored carries a boost key, so a boost that
   was skipped -- below the threshold, not listed -- never hides another."
  [state payment-hash k settled-at]
  (when (and k settled-at)
    (some #(when (and (= k (get % "boost_key"))
                      (not= payment-hash (get % "payment_hash"))
                      (number? (get % "settled_at"))
                      (<= (Math/abs (- (long settled-at) (long (get % "settled_at"))))
                          duplicate-window-sec))
             %)
          (get state "recent" []))))

(defn- group-key [g] (some-> g str str/trim not-empty str/lower-case))

(defn- announced-across
  "The remembered entry that already stands for this boost when one of the two
   came through the announce queue, within `ann/group-window-sec`: the same
   `group` (bLIP-10 `uuid`); or, for one split payment and one API entry, the
   same bg/boost-key. One boost can reach the bot twice -- the app announces
   it and a split pays this wallet -- and one app can announce a uuid twice
   across a tardbox redeploy. Two API entries are one boost only by their
   uuid: the boost key leaves the uuid out, and a listener's two equal boosts
   are two notes. Split to split is announced-as's, with its own two minutes."
  [state payment-hash api? group k settled-at]
  (when settled-at
    (some #(let [other-api? (= "api" (get % "source"))]
             (when (and (not= payment-hash (get % "payment_hash"))
                        (or api? other-api?)
                        (number? (get % "settled_at"))
                        (<= (Math/abs (- (long settled-at) (long (get % "settled_at"))))
                            ann/group-window-sec)
                        (or (and group (= group (get % "group")))
                            (and k (not= api? other-api?) (= k (get % "boost_key")))))
               %))
          (concat (get state "recent" []) (get state "api_recent" [])))))

(defn- remember
  "Add `entry` to the de-duplication index. Announced boosts (`api:` hashes)
   have a list of their own: a poll reads the wallet's newest transaction
   again every time, and only its entry here stops a second note, so API
   entries must never push wallet entries out."
  [state entry]
  (let [h (get entry "payment_hash")
        k (if (ann/api-hash? h) "api_recent" "recent")
        recent (vec (remove #(= h (get % "payment_hash")) (get state k [])))]
    (assoc state k (vec (take-last max-recent (conj recent entry))))))

;; ~~~~~~~~~~~~~~~~~~~ BoostBox ~~~~~~~~~~~~~~~~~~~

(defn store-boost!
  "POST the boost to BoostBox and return {:id :url :desc}."
  [{:keys [boostbox-url boostbox-api-key]} payload]
  (let [resp (http/post (str boostbox-url "/boost")
                        {:headers {"x-api-key" boostbox-api-key
                                   "content-type" "application/json"
                                   "user-agent" version/user-agent}
                         :body (json/write-value-as-string payload)
                         :throw false})]
    (if (= 201 (:status resp))
      (let [body (json/read-value (:body resp))]
        {:id (get body "id") :url (get body "url") :desc (get body "desc")})
      (throw (ex-info "BoostBox rejected the boost"
                      {:status (:status resp) :body (:body resp)})))))

;; ~~~~~~~~~~~~~~~~~~~ Boost links ~~~~~~~~~~~~~~~~~~~

(def boost-link-timeout-ms 10000)

(def fetchable-url?
  "Whether a boost link is safe to request. See boostbox.safefetch -- the
   address check, not the shape check, is the half that matters."
  sf/fetchable-url?)

(defn fetch-boost-metadata!
  "Read a boost back out of a BoostBox permalink's x-rss-payment header.

   This is how an LNURL payment carries its boostagram: there is no TLV to put
   one in, so the app POSTs the metadata to BoostBox first and puts the
   resulting permalink in the BOLT11 description. Returns the decoded map, or
   nil if the URL does not answer like a BoostBox.

   HEAD, not GET: the header is the whole payload, so there is no reason to
   pull a body of unknown size from a server we do not control. Redirects are
   refused outright rather than followed and re-checked -- a public host that
   answers 302 with a private address is the standard way around an address
   check, and nothing legitimate needs one here. Anything that is not a 200 is
   simply not a boost.

   The host is resolved once and the connection made to that address, so there
   is no second lookup for DNS to answer differently."
  [url]
  (try
    (let [uri (java.net.URI. (str url))
          host (.getHost uri)]
      (when (and host (= "https" (str/lower-case (str (.getScheme uri)))))
        (when-let [addrs (sf/public-addresses host)]
          (let [{:keys [status headers]} (sf/head-pinned! url (first addrs) boost-link-timeout-ms)
                hdr (get headers "x-rss-payment")]
            (when (and (= 200 status) (not (str/blank? hdr)))
              (json/read-value (java.net.URLDecoder/decode ^String hdr "UTF-8")))))))
    (catch Exception e
      (u/log ::boost-link-fetch-failed :url (str url) :error (ex-message e))
      nil)))

(declare read-feed-at)

(def ^:private link-feed-urls-size
  "Feed guids whose address with-feed-recipient has looked up."
  256)

(defonce ^:private link-feed-urls (atom {}))

(defn- link-feed-url
  "The feed address for `b`, found the way publish-boost! finds one -- what it
   carries, then the memo, then the Podcast Index -- and remembered per guid.
   On a shared wallet a Fountain listener's streams arrive every few minutes,
   and most of them are never published, so the state file's memo never
   learns their address; without this each one would cost a Podcast Index
   request."
  [ctx b]
  (or (some-> (:url b) str str/trim not-empty)
      (when-let [guid (feed-guid-key (:feed-guid b))]
        (memoized! link-feed-urls link-feed-urls-size guid
                   #(some-> (resolve-feed ctx {"feeds" (:feeds ctx)} b)
                            :boostagram :url str str/trim not-empty)))))

(defn- with-feed-recipient
  "Name the recipient of a boost link that gives only an address, from the
   splits the boosted item's own feed lists.

   Fountain pays a lightning-address split by LNURL and puts a link to its own
   copy of the metadata in the payment. That metadata carries
   `recipient_address` and no name, so on a bot filtering by name every such
   payment read as another recipient's and was counted and never mentioned --
   the MSP 2.0 split of every Fountain boost on an MSP album, since that split
   is a lightning address.

   Only when there is a filter to satisfy, since a bot with none never reads
   the name. The name is the podcaster's, from their RSS; the payer chose only
   the address, and could have paid that address anyway. The feed's address
   is set on the boostagram when found, so publish-boost! reads the same feed
   and memoizes it. Answers `b` unchanged when no name can be had."
  [ctx b]
  (if (or (empty? (:recipient-names ctx))
          (:recipient-name b)
          (str/blank? (str (:recipient-address b))))
    b
    (let [url (link-feed-url ctx b)
          name (some-> (read-feed-at ctx url (:item-guid b))
                       :recipients
                       (feed/recipient-name (:recipient-address b)))]
      (if name
        (do (u/log ::recipient-named-from-feed :feed-guid (:feed-guid b)
                   :recipient-address (:recipient-address b) :recipient-name name)
            (assoc b :recipient-name name :url url))
        b))))

(defn tx->boost!
  "A transaction turned into something publishable, from whichever source
   actually carries the metadata -- or a `{:skip <reason>}` map naming why it
   is not publishable.

   The TLV comes first because it is authoritative and free. Only if there is
   none do we look for a boost link, which most Podcasting 2.0 apps use for
   LNURL payments -- the paths are mutually exclusive in practice, and a TLV
   never needs a network round trip to read.

   Always returns a map, and a skip carries the payment hash so a transaction
   the poll saw and did not publish can be found in the logs under the same id
   the wallet shows. Callers test for `:boostagram`.

   A boost link that yields nothing is `:boost-link-unreadable`, not the
   `:no-boostagram` the TLV path reported. Folding it into that reason would
   hide it -- `:no-boostagram` is counted and never narrated -- and for a bot
   paid at a lightning address this is the path most boosts take, so it is
   exactly where one going missing needs to say so."
  [ctx tx]
  (let [;; nil only where a caller has stubbed transaction->boost
        result (or (nwc/transaction->boost tx (select-keys ctx [:actions :recipient-names]))
                   {:skip :no-boostagram})
        actions (:actions ctx #{"boost"})
        skip (fn [m] (assoc m :payment-hash (get tx "payment_hash")))]
    (if (:boostagram result)
      result
      (if-let [url (bg/boost-link (get tx "description") (:boost-link-origins ctx))]
        (let [linked (fetch-boost-metadata! url)
              b (some->> linked bg/normalize (with-feed-recipient ctx))
              ;; a TLV that was no boost can still say no for its payment
              b (cond-> b (and b (bg/off-nostr? result)) (assoc :nostr false))
              ;; MSP reads the name as a keysend carries it, so a name the
              ;; feed supplied goes with the payer's metadata, never over it
              linked (if (and b (:recipient-name b)
                              (not-any? #(contains? linked %) ["name" "recipient_name"]))
                       (assoc linked "recipient_name" (:recipient-name b))
                       linked)]
          (cond
            ;; a filter to satisfy and no name to satisfy it with: said, not
            ;; counted, or the next app that sends only an address goes
            ;; missing exactly as Fountain's did
            (and b (seq (:recipient-names ctx)) (nil? (:recipient-name b)))
            (skip {:skip :recipient-unnamed :url url
                   :recipient-address (:recipient-address b)})

            ;; same order as the TLV path: another recipient's split is that,
            ;; whatever its action
            (and b (not (bg/recipient-match? b (:recipient-names ctx))))
            (skip {:skip :other-recipient :url url})

            (bg/boost? b actions)
            (do (u/log ::boost-from-link :url url)
                {:payment-hash (get tx "payment_hash")
                 :boostagram b
                 :received-msat (let [a (get tx "amount")] (when (number? a) (long a)))
                 :settled-at (let [t (get tx "settled_at")] (when (number? t) (long t)))
                 ;; the record already exists at this URL -- publish-boost! must
                 ;; reuse it rather than POST a second copy of the same boost
                 :boost-url url
                 :boost-id (bg/boost-id-from-url url)
                 ;; the link's own map, before normalizing, for boostbox.forward
                 :link-metadata linked})

            ;; a TLV that was there and was not a boost says more than the link
            (not= :no-boostagram (:skip result)) (skip result)

            b (skip {:skip :not-a-boost :action (:action b) :url url})

            ;; the settle time decides whether poll-once! reads it again
            :else (skip {:skip :boost-link-unreadable :url url
                         :settled-at (let [t (get tx "settled_at")] (when (number? t) (long t)))})))
        (skip result)))))

(def skip-reasons
  "Every reason on the poll line for publishing nothing: whatever the
   transaction's own metadata says, plus the two only a boost link can, plus
   the payer's own no, which poll-once! adds to a boost it still stores."
  (conj nwc/skip-reasons :boost-link-unreadable :recipient-unnamed :off-nostr))

;; ~~~~~~~~~~~~~~~~~~~ Publishing ~~~~~~~~~~~~~~~~~~~

(def max-feed-bytes
  "How much of a feed we will read. Big enough for the long-running shows,
   small enough that a hostile URL cannot hand the poll loop a heap."
  (* 2 1024 1024))

(def ^:private feed-cache-size
  "One show's boosts arrive in bursts and publish-boost! sits inside the retry
   loop, so the same feed would otherwise be fetched several times a minute.
   Small on purpose: this is a burst absorber, not a store."
  32)

(defonce ^:private feed-cache (atom {}))

(defn- cached-feed-read
  "Read one feed, remembering the answer -- a nil one too, for a while, so an
   unreadable feed is not re-fetched for every boost it sends."
  [k read!]
  (memoized! feed-cache feed-cache-size k read!))

(defn read-feed-at
  "boostbox.feed/read-feed of the document at `url`, fetched through safefetch
   and cached; nil for any failure. See feed-context."
  [{:keys [feed-lookup? feed-timeout-ms]} url item-guid]
  (when feed-lookup?
    ;; `:url` is one of the few fields normalize passes through without
    ;; bounding, because nothing used to read it. Longer than this is not a
    ;; feed address, and it is also the cache key below.
    (let [url (some-> url str str/trim not-empty sf/escape-url)
          url (when (and url (<= (count url) 2048)) url)]
      (when (and url (sf/fetchable-url? url))
        ;; keyed on the item too: its art and its splits are the item's own,
        ;; and a feed cached for one episode would answer for every other
        (cached-feed-read
         [url (some-> item-guid str str/trim)]
         (fn []
           (try
             (when-let [{:keys [body]} (sf/fetch-pinned!
                                        url {:max-bytes max-feed-bytes
                                             :timeout-ms (or feed-timeout-ms 8000)})]
               (feed/read-feed (String. ^bytes body "UTF-8") item-guid))
             (catch Exception e
               (u/log ::feed-read-failed :error (ex-message e))
               nil))))))))

(defn feed-context
  "The show's npubs, fediverse account and cover art, read from the feed the
   boostagram names.

   Two things about this are deliberate.

   The feed URL is written by whoever paid us, so it is fetched only through
   boostbox.safefetch, which resolves it and refuses a private address. It is
   read and never rendered: printing a payer's URL in a note this bot's key
   signs would put an attacker's link under the bot's identity, and the note
   already carries the BoostBox permalink.

   Any failure at all answers nil. A feed being slow, moved or malformed must
   not stop a boost being announced -- the note simply goes out with no picture
   and no p tags, which is what every note looked like before this existed.
   The one exception is a bot that publishes by the feed itself
   (BBN_PUBLISH_GENERATORS, or an artist on BBN_PUBLISH_FEED_GUIDS): there a
   feed that cannot be read names nobody, and the boost is not announced."
  [ctx boostagram]
  (read-feed-at ctx (:url boostagram) (:item-guid boostagram)))

(defn remote-feed-context
  "The feed of the remote item a music show's boost was sent for -- the song's
   album -- when it is not the feed the boost names. Returns {:state :ctxt}.

   It is read for one thing: the `<podcast:publisher>` naming the artist. The
   show's own feed names the show's publisher, so without this read a boost
   from a music show is nobody's, however well known the song. blip-10 carries
   no address for a remote feed, so it is found the way a guid-only boost's
   feed is: the memo, then the Podcast Index."
  [ctx state b]
  (let [guid (feed-guid-key (:remote-feed-guid b))]
    (if (or (not (:feed-lookup? ctx))
            (not (bg/valid-feed-guid? guid))
            (= guid (feed-guid-key (:feed-guid b))))
      {:state state :ctxt nil}
      (let [{state :state {url :url} :boostagram} (resolve-feed ctx state {:feed-guid guid})]
        {:state state :ctxt (read-feed-at ctx url (:remote-item-guid b))}))))

(defn- show-guid
  "The guid of the show a boost was paid on, for Chad's list, or nil.

   The app's `guid` first. BoostMeBitch and BoostMeBuddy never send one: they
   send the show's feed address as `url`, and `remote_feed_guid` names the
   show on an episode boost but the album inside a song window. So next the
   `<podcast:guid>` of the feed at `url` (`host-ctx`, read anyway), and last
   `remote_feed_guid`, only when `remote_item_guid` is the boosted episode
   itself -- then the remote item is the episode, not a song in it."
  [b host-ctx]
  (or (feed-guid-key (:feed-guid b))
      (feed-guid-key (:guid host-ctx))
      (let [item (some-> (:item-guid b) str str/trim not-empty)]
        (when (and item (= item (some-> (:remote-item-guid b) str str/trim)))
          (feed-guid-key (:remote-feed-guid b))))))

(defn- listed-npubs
  "The people Chad's list names for the boost's show (`show-guid`), on Boostr
   only.

   A bot with BBN_RECIPIENT_NAMES (the msp-bot, signing as MSP 2.0) announces
   one split of shows that also pay Boostr: v4vmusic Show and Homegrown Hits
   play MSP albums. The list is for Boostr's notes, so applying it there would
   tag the same hosts twice, from two accounts, for one boost."
  [ctx boostagram host-ctx]
  (if (seq (:recipient-names ctx))
    []
    (shownpubs/listed (:show-npubs ctx) (show-guid boostagram host-ctx))))

(defn- note-npubs
  "The people a note tags: the album's first, then the show's, then the people
   Chad's list names for the show (`listed`), each once and no more than one
   feed may name. On a music show's boost the album's are the artist's, and
   the cap truncates, so the order is what keeps them. The list comes last
   because a feed's own npubs are the podcaster's word; the list is ours."
  [remote-ctx host-ctx listed]
  (->> (concat (:npubs remote-ctx) (:npubs host-ctx) listed)
       (reduce (fn [acc n] (if (some #(= (:pubkey %) (:pubkey n)) acc) acc (conj acc n))) [])
       (take feed/max-feed-npubs)
       vec))

(defn- note-art
  "The cover a boost is announced with: the album that was boosted before the
   show it was played in, then the show, then the Podcast Index's cover the
   caller already has (`fallback-art`), and only then a Podcast Index lookup,
   when the caller has not asked it yet (`pi-asked?`)."
  [ctx boostagram {:keys [feed-ctx remote-ctx fallback-art pi-asked?]}]
  (or (:art remote-ctx)
      (:art feed-ctx)
      fallback-art
      (when-not pi-asked? (pi-cover ctx boostagram))))

(defn note-song
  "The song a music show's boost was sent for, as bg/note-song gives it, or
   nil.

   Read from `remote-ctx`, the song's own feed, which publish-boost! already
   reads for the artist's publisher guid -- so naming the song costs no fetch
   of its own, and a feed that is slow or missing costs the note only this
   line. blip-10 carries no song title, so there is nothing to read from the
   payment first. Only a feed whose `<podcast:medium>` is music names a song:
   a remote item can be a podcast episode too, and \"🎵\" over an episode
   would be wrong."
  [b remote-ctx]
  (when (= "music" (:medium remote-ctx))
    (bg/note-song b {:title (:item-title remote-ctx) :artist (:artist remote-ctx)})))

(defn build-note
  "The signed kind:1 event for a boost.

   `received-msat` is passed through because plenty of boostagrams omit
   value_msat_total; without it the note headline reads \"0 sats\".

   `fallback-art` is the Podcast Index's cover for the show, used only when the
   feed read finds none. The feed is preferred because it can carry the art of
   the episode that was actually boosted; the API only knows the show. When
   the feed finds none and the API has not been asked yet (`pi-asked?`), it is
   asked here: a feed address the app sent is no guarantee of a cover.

   The note is dated when the boost was paid (`settled-at`), not when it was
   published. For a live boost those are a minute apart; for a backfill they
   are months apart, and stamping months of boosts \"now\" lands all of them in
   followers' feeds in one burst. Never later than now: a wallet clock running
   ahead would otherwise date a note in the future, which relays refuse.

   `feed-ctx` is feed-context's answer, read once by the caller and shared with
   the Mastodon post, so one boost costs one feed read however many places it
   is announced. `art`, when given, is note-art's answer, worked out once by the
   caller for the same reason and so the post's picture is the note's."
  [{:keys [seckey client-name] :as ctx} boostagram
   {:keys [boost-url received-msat fallback-art settled-at feed-ctx remote-ctx publisher-guids pi-asked? art]
    :as opts}]
  (let [now (quot (System/currentTimeMillis) 1000)
        ctxt (or feed-ctx (feed-context ctx boostagram))
        publisher-guids (or publisher-guids (keep :publisher-guid [ctxt remote-ctx]))
        total (bg/note-total-msat boostagram received-msat)
        art (if (contains? opts :art)
              art
              (note-art ctx boostagram {:feed-ctx ctxt :remote-ctx remote-ctx
                                        :fallback-art fallback-art
                                        :pi-asked? pi-asked?}))
        song (note-song boostagram remote-ctx)
        ;; One vector for the p tags and the body's people line, so the two
        ;; always name the same people: the same order, dedupe and cap.
        npubs (note-npubs remote-ctx ctxt (listed-npubs ctx boostagram ctxt))
        banner (bg/banner-url (:boostbox-url ctx) boostagram art total client-name song)]
    (nostr/sign-event seckey
                      {:kind 1
                       :created-at (if settled-at (min (long settled-at) now) now)
                       :content (bg/->note-content boostagram
                                                   {:boost-url boost-url
                                                    :received-msat received-msat
                                                    :banner-url banner
                                                    :song song
                                                    :npubs npubs})
                       :tags (bg/->nip73-tags boostagram
                                              {:boost-url boost-url
                                               :npubs npubs
                                               :banner-url banner
                                               :client-name client-name
                                               :total-msat total
                                               :publisher-guids publisher-guids})})))

(defn publish-profile!
  "Publish the bot's own kind:0 metadata, so clients render a name instead of a
   bare hex pubkey. One-shot and opt-in: republishing on every restart would
   spam the relays for no benefit."
  [{:keys [seckey relays profile dry-run?] :as ctx}]
  (let [content (nostr/json-object profile)
        event (nostr/sign-event seckey {:kind 0 :content content :tags []})]
    (if dry-run?
      (u/log ::dry-run-profile :event (nostr/event->json event))
      (let [{:keys [ok? results]} (relay/publish-to-relays! relays event)]
        (u/log ::profile-published :accepted ok? :results results)))
    event))

(defn publish-relay-list!
  "Publish the bot's NIP-65 relay list (kind:10002).

   Without one, a client that finds the bot's npub has no idea where its notes
   live and can only guess from its own relay set -- so a boost published to
   damus and nos.lol is invisible to anyone whose client looks elsewhere. A
   kind:0 alone does not fix that; the relay list is the part that makes an
   npub followable.

   Every relay is marked `write`, which is the honest answer: the bot publishes
   to these and reads nothing from them. Its only inbound channel is the
   wallet's own relay, which is a wallet credential and has no business in a
   public list."
  [{:keys [seckey relays dry-run?]}]
  (let [event (nostr/sign-event seckey
                                {:kind 10002
                                 :content ""
                                 :tags (mapv (fn [r] ["r" r "write"]) relays)})]
    (if dry-run?
      (u/log ::dry-run-relay-list :event (nostr/event->json event))
      (let [{:keys [ok? results]} (relay/publish-to-relays! relays event)]
        (u/log ::relay-list-published :accepted ok? :results results)))
    event))

(defn publish-mastodon!
  "Announce the boost on Mastodon. Answers the status id, or nil.

   Never throws, and the caller does not treat a nil as a reason to retry. That
   is the deliberate asymmetry between the two destinations: a relay rejection
   holds the cursor, because Nostr is the announcement of record and a second
   attempt is free. Mastodon cannot work that way -- holding the cursor to
   retry a post would stop every later boost being announced anywhere, so a
   failed post is logged and the boost moves on. At-most-once here, at-least-
   once there.

   Nothing is retried, but a retry would still be safe: post-status! sends the
   payment hash as an Idempotency-Key, so a crash between posting and recording
   the id cannot put the same boost in the timeline twice.

   The banner is drawn in this process rather than fetched from the web app's
   /og/boost.png. It is the same uberjar and the same function that serves that
   route, from the same parameters the note's URL is built from, so the picture
   on the post and the picture the note points at cannot disagree -- and the
   post keeps its picture even when the web app is unreachable. `art` and
   `fediverse` are worked out once by publish-boost!, for the note and the post
   alike."
  [{:keys [dry-run?] :as ctx} boostagram
   {:keys [payment-hash received-msat fediverse art song]}]
  (when (mastodon/configured? ctx)
    (try
      (let [total (bg/note-total-msat boostagram received-msat)
            text (bg/->mastodon-content boostagram
                                        {:received-msat received-msat
                                         :fediverse fediverse
                                         :max-chars (:mastodon-max-chars ctx)
                                         :song song})]
        (if dry-run?
          (do (u/log ::dry-run-mastodon :payment-hash payment-hash :status text)
              nil)
          (let [png (try
                      (banner/banner-png (bg/banner-params boostagram art total
                                                           (:client-name ctx) song)
                                         (or (not-empty (str (:banner-wordmark (:bb-cfg ctx))))
                                             bg/default-client-name))
                      (catch Exception e
                        ;; a picture is worth having, not worth losing the post
                        (u/log ::banner-render-failed :error (ex-message e))
                        nil))
                media (when png
                        (mastodon/upload-media!
                         ctx png (bg/banner-alt-text boostagram total song)))
                {:keys [ok? id error]} (mastodon/post-status!
                                        ctx
                                        {:text text
                                         :media-ids (when media [media])
                                         :idempotency-key payment-hash})]
            (if ok?
              (do (u/log ::mastodon-posted :payment-hash payment-hash
                         :status-id id :media (boolean media))
                  id)
              (do (u/log ::mastodon-failed :payment-hash payment-hash :error error)
                  nil)))))
      (catch Exception e
        (u/log ::mastodon-error :payment-hash payment-hash :error (ex-message e))
        nil))))

(declare first-sighting!)

(defn with-spent-total
  "`b` with value_msat_total raised to what the listener spent, when the app
   that sent it publishes a zap receipt saying so (boostbox.zaps). For the
   note only: the BoostBox record keeps what the payer wrote.

   A receipt for less than the splits were paid cannot be this boost's, and
   is ignored. Any failure leaves `b` as it was, so a relay being down only
   costs the note the app's fee."
  [ctx b {:keys [received-msat settled-at payment-hash]}]
  (if-not (and (:app-zap-lookup? ctx) (zaps/app-for b))
    b
    (let [paid (bg/note-total-msat b received-msat)
          spent (try (zaps/find-spent! b (bg/sender-npub b) settled-at)
                     (catch Exception e
                       (u/log ::zap-lookup-failed :payment-hash payment-hash
                              :error (ex-message e))
                       nil))]
      (u/log ::zap-lookup :payment-hash payment-hash :app (:app-name b)
             :value-msat-total paid :spent-msat (:msat spent) :receipt (:id spent))
      (if (and spent paid (>= (long (:msat spent)) (long paid)))
        (assoc b :value-msat-total (:msat spent))
        b))))

(defn- stored-boost!
  "The boost's BoostBox record, {:id :url}: the one it already has, else a new
   one. `seen` is what the state remembers of this payment."
  [ctx seen {:keys [boostagram received-msat settled-at boost-url boost-id]}]
  (cond
    ;; already stored on an earlier attempt
    (get seen "url")
    {:id (get seen "boost_id") :url (get seen "url")}

    ;; the boostagram came from a boost link, so the record it
    ;; points at is the boost -- POSTing would mint a second
    ;; copy of something BoostBox already holds
    boost-url
    {:id boost-id :url boost-url}

    :else
    (store-boost! ctx (bg/->boost-payload boostagram {:received-msat received-msat
                                                      :settled-at settled-at}))))

(defn publish-boost!
  "Store, then publish, then record. Returns the updated state.

   A boost the payer kept off Nostr (bg/off-nostr?) is stored like any other
   and then done with: no note, no zap receipt looked up on a relay, and no
   Mastodon post, because bridges carry public Mastodon posts to Nostr.
   Remembered as `off-nostr`, so it is never read as unfinished.

   Ordering matters for idempotency: the BoostBox id is written to state before
   the note is published, so a publish failure retries without minting a second
   BoostBox record for the same payment.

   One boost can pay the wallet twice, through two splits: such a payment is
   remembered as a `duplicate` of the one already stored (bg/boost-key) and
   neither stored nor announced. It is still a payment, so it is forwarded."
  [{:keys [relays dry-run? min-sats] :as ctx} state
   {:keys [payment-hash boostagram received-msat settled-at source key-boostagram] :as boost}]
  (let [;; an announced boost (boostbox.announce): its feed address is the
        ;; app's word, checked by vet-api-feed, and it never teaches the memo
        api? (= :api source)
        ;; one app's boost teaches the next one where this feed lives, and the
        ;; Podcast Index answers for a show no app has told us about
        state (if api? state (remember-feed state boostagram))
        {state :state boostagram :boostagram pi-artwork :artwork pi-asked? :pi-asked?}
        (resolve-feed ctx state boostagram)
        seen (get (seen-index state) payment-hash)
        ;; the app's own app_name: an announced boost's note carries the key
        ;; list's name, and the split payment of the same boost does not
        k (bg/boost-key (or key-boostagram boostagram))
        group (group-key (:group boostagram))
        ;; what this payment's entry carries once stored, so the boost's next
        ;; payment can find it
        keyed (fn [entry] (cond-> entry
                            (and k settled-at) (assoc "boost_key" k "settled_at" settled-at)
                            (and group settled-at) (assoc "group" group "settled_at" settled-at)
                            api? (assoc "source" "api")))
        ;; split to split by the boost key; an API entry only by
        ;; announced-across, which keeps two equal API boosts apart
        announced (or (when-not api? (announced-as state payment-hash k settled-at))
                      (announced-across state payment-hash api? group k settled-at))
        ;; value_msat_total is frequently absent -- Alby's parsed struct drops
        ;; it, and single-recipient splits never set it. Falling back to what
        ;; actually arrived is what ->boost-payload already does; without the
        ;; same fallback here a missing field reads as 0 sats and any non-zero
        ;; BBN_MIN_SATS drops the boost permanently.
        sats (quot (or (:value-msat-total boostagram) received-msat
                       (:value-msat boostagram) 0)
                   1000)]
    (cond
      (get seen "event_id")
      (do (u/log ::boost-already-published :payment-hash payment-hash) state)

      (= "off-nostr" (get seen "skipped"))
      state

      (< sats min-sats)
      (do (u/log ::boost-below-threshold :payment-hash payment-hash :sats sats)
          (remember state {"payment_hash" payment-hash "skipped" "below-threshold"}))

      announced
      (do (when (first-sighting! payment-hash)
            (u/log ::boost-paid-twice :payment-hash payment-hash
                   :duplicate-of (get announced "payment_hash")
                   :recipient-name (:recipient-name boostagram)
                   :group (:group boostagram)))
          (remember state {"payment_hash" payment-hash "skipped" "duplicate"
                           "duplicate_of" (get announced "payment_hash")}))

      :else
      (let [;; the artist and the program that built the album are named in
            ;; the album's own feed, not in the boost, so the lists can only be
            ;; checked once the feeds are read -- and must be checked before
            ;; the store, because tardbox's homepage is public too
            host (feed-context ctx boostagram)
            {state :state remote :ctxt} (remote-feed-context ctx state boostagram)
            publishers (vec (distinct (keep :publisher-guid [host remote])))
            generators (vec (distinct (keep :generator [host remote])))]
        (cond
          (not (and (bg/feed-listed? boostagram (:publish-feed-guids ctx) publishers)
                    (bg/generator-listed? (:publish-generators ctx) generators)))
          ;; not remembered: list the artist, or fix the feed, and a re-read
          ;; of this payment publishes it. Logged once, with what each feed
          ;; named.
          (do (when (first-sighting! payment-hash)
                (u/log ::boost-not-listed :payment-hash payment-hash
                       :podcast (:podcast boostagram)
                       :feed-guid (:feed-guid boostagram)
                       :remote-feed-guid (:remote-feed-guid boostagram)
                       :publisher-guids publishers
                       :generators generators))
              state)

          ;; Before anything below that asks a relay or builds an event. Keyed
          ;; like a published boost: another payment of the same boost, from an
          ;; app that marked only one of them, is then its duplicate.
          (bg/off-nostr? boostagram)
          (let [stored (stored-boost! ctx seen (assoc boost :boostagram boostagram))
                state (remember state (keyed {"payment_hash" payment-hash
                                              "boost_id" (:id stored)
                                              "url" (:url stored)
                                              "skipped" "off-nostr"}))]
            (save-state! (:state-io ctx) state)
            state)

          :else
          (let [stored (stored-boost! ctx seen (assoc boost :boostagram boostagram))
                state (remember state (keyed {"payment_hash" payment-hash
                                              "boost_id" (:id stored)
                                              "url" (:url stored)}))
                _ (save-state! (:state-io ctx) state)
                ;; worked out once and shared by the note and the Mastodon
                ;; post, so the two describe the same boost with the same
                ;; amount and the same picture
                ;; an announced boost's amount is what the app said it paid
                announced-b (if api?
                              boostagram
                              (with-spent-total ctx boostagram
                                {:received-msat received-msat
                                 :settled-at settled-at
                                 :payment-hash payment-hash}))
                art (note-art ctx boostagram {:feed-ctx host :remote-ctx remote
                                              :fallback-art pi-artwork
                                              :pi-asked? pi-asked?})
                mastodon-opts {:payment-hash payment-hash
                               :received-msat received-msat
                               :art art
                               ;; build-note works out the same from `remote`
                               :song (note-song announced-b remote)
                               ;; the album's account before the show's, as
                               ;; with the npubs and the art
                               :fediverse (or (:fediverse remote) (:fediverse host))}
                event (build-note ctx announced-b
                                  {:boost-url (:url stored)
                                   :received-msat received-msat
                                   :settled-at settled-at
                                   :art art
                                   :feed-ctx host
                                   :remote-ctx remote
                                   :publisher-guids publishers})]
            (if dry-run?
              (do (u/log ::dry-run-note :boost-url (:url stored) :source source
                         :event (nostr/event->json event))
                  ;; never for an announced boost: Chad's decision, 2026-12-04
                  (when-not api? (publish-mastodon! ctx announced-b mastodon-opts))
                  state)
              (let [{:keys [ok? results]} (relay/publish-to-relays! relays event)]
                (when-not ok?
                  (throw (ex-info "no relay accepted the note"
                                  {:payment-hash payment-hash :results results
                                   :relays-refused? true})))
                (u/log ::boost-published :payment-hash payment-hash
                       :boost-url (:url stored) :event-id (:id event) :source source)
                ;; Persist the event_id right here rather than leaving it to the
                ;; caller's end-of-loop save. If a *later* boost in the same window
                ;; fails before its own save-state!, poll-once! reloads from disk to
                ;; recover -- and an unpersisted event_id would make this boost look
                ;; stored-but-unpublished, so the next poll would mint a second note
                ;; for it on the relays.
                (let [entry (keyed {"payment_hash" payment-hash
                                    "boost_id" (:id stored)
                                    "url" (:url stored)
                                    "event_id" (:id event)})
                      state (remember state entry)
                      _ (save-state! (:state-io ctx) state)
                      ;; Only after the event_id is saved: a slow or failing
                      ;; Mastodon post must not widen the window in which a
                      ;; crash would mint a second note. Never throws.
                      status-id (when-not api? (publish-mastodon! ctx announced-b mastodon-opts))]
                  (if (or api? (not (mastodon/configured? ctx)))
                    state
                    (let [state (remember state
                                          (if status-id
                                            (assoc entry "status_id" status-id)
                                            ;; recorded so a Mastodon outage is
                                            ;; visible in the state file, not
                                            ;; only in the logs
                                            (assoc entry "mastodon" "failed")))]
                      (save-state! (:state-io ctx) state)
                      state)))))))))))

;; ~~~~~~~~~~~~~~~~~~~ Poll ~~~~~~~~~~~~~~~~~~~

(def transactions-page-size
  "Small because the whole page has to fit in one encrypted NWC reply event, and
   the relay silently drops one that is too big -- the request then just times
   out, on every poll, forever. A wallet in many shows' splits carries a
   boostagram on nearly every payment, about 2 KB each: relay.getalby.com passed
   a page of 20 (39 KB) and dropped a page of 50. A keysend's TLV is bounded by
   the onion, so ten of even the largest stay well clear."
  10)

(def max-transactions-per-poll
  "A runaway guard, not a limit. Pages come back newest-first, so *truncating*
   the walk would keep the newest transactions and drop the oldest -- exactly
   the data loss the paging exists to prevent. Blowing up instead is loud,
   leaves the cursor untouched, and points at the only realistic cause: a
   wallet that ignores `offset` and keeps returning the same page."
  10000)

(defn- tx-settled-at [tx]
  (let [v (get tx "settled_at")]
    (when (number? v) (long v))))

(def page-interval-ms
  "The gap between pages on a walk longer than one. relay.getalby.com stops
   answering after about sixty requests a minute -- measured: a walk at ~2.5
   pages a second went silent on its 61st request, and single reads of the very
   same transactions went through once the minute had passed. Forty a minute
   stays clear. An ordinary poll reads one page and never waits."
  1500)

(def timeout-retry-ms
  "How long to wait out a page that timed out before asking for it again: long
   enough for the relay's rate window to pass, which a few seconds is not."
  60000)

(def page-attempts
  "Tries per page before the walk fails and the poll leaves its cursor alone."
  3)

(defn- pause! [ms] (Thread/sleep (long ms)))

(defn- read-page!
  "One page, waiting out a timeout and asking again. Only a timeout: a wallet
   error is a refusal, and it will not change by asking again."
  [session params]
  (loop [attempt 1]
    (let [result (try
                   (nwc/list-transactions! session params)
                   (catch clojure.lang.ExceptionInfo e
                     (if (and (:timeout? (ex-data e)) (< attempt page-attempts))
                       (do (u/log ::transactions-page-timed-out
                                  :offset (:offset params) :attempt attempt
                                  :retry-in-ms timeout-retry-ms)
                           ::retry)
                       (throw e))))]
      (if (= ::retry result)
        (do (pause! timeout-retry-ms) (recur (inc attempt)))
        result))))

(defn fetch-transactions!
  "Every incoming transaction since the cursor, paged to exhaustion.

   list_transactions caps a response at `limit` and returns newest first, so a
   single call after an outage -- or on any BBN_BACKFILL_SEC backfill -- hands
   back only the newest page. Advancing the cursor past that page would strand
   everything older permanently, unread. Once the cursor is current a poll
   interval rarely holds even one full page; the long walk only happens on a
   deliberate backfill, and it is a one-time cost.

   That long walk is paced (`page-interval-ms`) and rides out a timed-out page
   (`read-page!`). Without both, a backfill runs into the relay's rate limit,
   fails the poll, and the next poll restarts the same walk from the same
   cursor and hits the same limit -- a bot that never publishes anything."
  [session from]
  (loop [offset 0
         acc []]
    (when (pos? offset) (pause! page-interval-ms))
    (let [page (read-page! session {:from from
                                    :limit transactions-page-size
                                    :offset offset})
          acc (into acc page)]
      (when (> (count acc) max-transactions-per-poll)
        (throw (ex-info "list_transactions paging did not terminate; is the wallet ignoring offset?"
                        {:from from :fetched (count acc)})))
      (if (< (count page) transactions-page-size)
        acc
        (recur (+ offset transactions-page-size) acc)))))

(defn- narrate-skip?
  "Whether a skipped transaction earns a log line of its own, rather than only
   a place in the poll line's `:skipped` count.

   The ones that do are the ones someone looking for a missing boost needs to
   find by payment hash: a TLV we could not read, a boost link that yielded
   nothing, and an action we did not expect. An ordinary payment and a stream
   are both constant, expected traffic on a wallet in a podcast's splits, so
   narrating them would bury exactly those lines. So is a split to another
   recipient, on a bot reading a wallet shared with other shows."
  [{:keys [skip action]}]
  (and (some? skip)
       (not= :no-boostagram skip)
       (not= :other-recipient skip)
       (not (and (= :not-a-boost skip) (= "stream" action)))))

(def ^:private narrated-size
  "Enough to cover any window a poll re-reads. Cleared rather than evicted when
   full, exactly as feed-cache is: the worst a clear costs is one repeated line."
  4096)

(defonce ^:private narrated (atom #{}))

(defn- first-sighting!
  "True the first time this process is asked about a payment hash.

   A poll re-reads transactions it has already seen -- the newest one when the
   wallet treats `from` as inclusive, and everything behind a failed publish
   while the cursor is held -- so without this one unreadable TLV is a fresh
   log line every poll interval, indefinitely. A missing hash is always new:
   there is nothing to de-duplicate it on."
  [payment-hash]
  (or (nil? payment-hash)
      (let [[before _] (swap-vals! narrated
                                   (fn [s] (conj (if (>= (count s) narrated-size) #{} s)
                                                 payment-hash)))]
        (not (contains? before payment-hash)))))

(defn- forward-poll!
  "Send the queue to MSP. poll-once! has already queued every forwardable payment
   it read, in the same saved state that moved the cursor past it, so this only
   drains: a crash or a SIGTERM mid-send leaves those payments queued for the next
   poll instead of behind the cursor. `dropped` is the records the poll's queueing
   pushed out past `fwd/max-pending`."
  [ctx state dropped]
  (let [{:keys [state sent queued]} (fwd/forward! ctx state [])]
    (when (seq dropped)
      ;; the payment times say where a backfill must reach back to
      (let [times (keep #(get % "time") dropped)]
        (u/log ::forward-pending-dropped
               :dropped (count dropped)
               :oldest-dropped-time (when (seq times) (reduce min times))
               :newest-dropped-time (when (seq times) (reduce max times))
               :limit fwd/max-pending)))
    (when (or (pos? sent) (pos? queued))
      (u/log ::forwarded :sent sent :queued queued)
      (save-state! (:state-io ctx) state))
    state))

(def link-retry-sec
  "How long a payment whose boost link would not read is read again.

   A boost link points at tardbox, and every tardbox deploy is about two
   minutes of 502s: the service has a volume, so Railway stops the old
   container before it starts the new one. An LNURL boost paid in that window
   was skipped for good as :boost-link-unreadable. So for this long after the
   payment settled, poll-once! holds the cursor before it and the next poll
   reads it again; past it, the payment is skipped as before, and
   BBN_REWIND_TO is the way back. Ten minutes covers a deploy several times
   over and costs one HEAD a poll for a link that is really gone."
  600)

(defn- retry-link?
  "Whether this skipped transaction is a boost link worth reading again."
  [r now-sec]
  (and (= :boost-link-unreadable (:skip r))
       (number? (:settled-at r))
       (< (- now-sec (long (:settled-at r))) link-retry-sec)))

(defn poll-once!
  "Fetch transactions since the cursor and publish any new boosts.

   Processes oldest first and advances the cursor only past boosts that were
   fully published. On the first failure it stops and leaves the cursor where
   it is, so the next pass retries from exactly that point rather than skipping
   the boost. Already-published payments are caught by the de-duplication index
   on the way back through.

   Once the whole window is published the cursor jumps to the newest
   *transaction* seen, not the newest boost: a wallet taking ordinary payments
   would otherwise pin the cursor forever while the paging walk got longer on
   every poll.

   With forwarding on (never in a dry run), every payment MSP wants is queued in
   `forward-pending` in the same state that moves the cursor past it -- a stream
   before the loop, a boost once its publish did not fail -- and only then does
   forward-poll! send, from the queue alone."
  [ctx session]
  (let [state0 (load-state (:state-io ctx))
        ;; First run: start from now rather than from the beginning of the
        ;; wallet's history. Without this the bot's very first poll would
        ;; republish every boost the wallet has ever received, all at once.
        ;; Set BBN_BACKFILL_SEC to deliberately reach back.
        [state cursor]
        (if-let [c (get state0 "cursor")]
          [state0 c]
          (let [backfill (long (:backfill-sec ctx 0))
                c (- (quot (System/currentTimeMillis) 1000) backfill)
                s (assoc state0 "cursor" c)]
            (u/log ::first-run-watermark :cursor c :backfill-sec backfill)
            ;; The single most expensive silent failure this bot has. On a
            ;; genuinely new bot starting from now is right. On a restart it
            ;; means the state was not durable, and every boost received while
            ;; the bot was down has just been dropped unpublished -- which used
            ;; to leave no trace at all beyond the line above, whose meaning is
            ;; only obvious if you already know it.
            (when (zero? backfill)
              (u/log ::no-cursor-window-dropped
                     :cursor c
                     ;; Not "set BBN_BACKFILL_SEC to reach back": the
                     ;; de-duplication set was in the same lost file, so a
                     ;; backfill now republishes every boost in the window
                     ;; that was already announced, as notes nobody can edit.
                     :note (str "No cursor was found, so the watermark starts at now and "
                                "every boost received before it will never be published. "
                                "That is correct for a new bot. After a restart it means "
                                "the state was lost: use BB_STORAGE=S3 for durable state. "
                                "Do not backfill over the gap unless nothing in it was "
                                "already published -- the de-duplication set was lost "
                                "with the cursor, so those boosts would be announced twice.")))
            (save-state! (:state-io ctx) s)
            [s c]))
        ;; A dry run never records a note's event_id, so a publishable boost would
        ;; never be sent while every stream was -- and the sends are real.
        forwarding? (and (fwd/enabled? ctx) (not (:dry-run? ctx)))
        ;; a stream MSP wants must be read as a boostagram, not skipped as
        ;; :not-a-boost; what is *published* is still decided by :actions alone
        read-ctx (cond-> (assoc ctx :feeds (get state "feeds"))
                   forwarding? (update :actions (fnil into #{"boost"}) (:forward-actions ctx)))
        txs (fetch-transactions! session cursor)
        publishable? #(and (:boostagram %) (bg/boost? (:boostagram %) (:actions ctx #{"boost"})))
        ;; A boost the payer kept off Nostr still goes through publish-boost!,
        ;; which stores it and announces nothing; the reason is for the logs.
        off? #(and (publishable? %) (bg/off-nostr? (:boostagram %)))
        results (mapv #(let [r (tx->boost! read-ctx %)]
                         (cond-> r (off? r) (assoc :skip :off-nostr)))
                      txs)
        boosts (->> results (filter publishable?) (sort-by #(or (:settled-at %) 0)))
        forward-only (count (remove publishable? (filter :boostagram results)))
        skipped (frequencies (keep :skip results))
        ;; A recent boost link that would not read holds the cursor just before
        ;; it, so the next poll reads it again (link-retry-sec). Everything
        ;; after it is still published now; the de-duplication index catches
        ;; those on the way back through.
        now-sec (quot (System/currentTimeMillis) 1000)
        hold-at (some->> results (filter #(retry-link? % now-sec)) (map :settled-at) seq
                         (reduce min))
        cap-cursor (fn [c] (if hold-at (min (long c) (dec (long hold-at))) c))
        high-water (reduce max 0 (keep tx-settled-at txs))
        forwardable? #(and (:boostagram %) (bg/boost? (:boostagram %) (:forward-actions ctx)))
        ;; Every forwardable payment is queued in the state that moves the cursor
        ;; past it, and saved with it; forward-poll! then sends from the queue.
        dropped (volatile! [])
        enqueue (fn [state bs]
                  (if-not forwarding?
                    state
                    (let [{:keys [state] ds :dropped} (fwd/enqueue state (filter forwardable? bs))]
                      (vswap! dropped into ds)
                      state)))]
    (doseq [r results
            :when (and (narrate-skip? r) (first-sighting! (:payment-hash r)))]
      (u/log ::transaction-skipped
             :payment-hash (:payment-hash r)
             :reason (:skip r)
             :retrying (retry-link? r now-sec)
             :action (:action r)
             :url (:url r)
             :recipient-address (:recipient-address r)))
    (u/log ::poll :transactions (count txs) :boosts (count (remove off? boosts))
           :forward-only forward-only :skipped skipped :cursor cursor
           :held-at hold-at)
    ;; A payment that is forwarded but never published (a stream, with the default
    ;; actions) goes into the state the loop starts from, so its first save --
    ;; inside publish-boost!, or at the end -- persists it with the cursor.
    (let [state (loop [state (enqueue state (->> results
                                                 (remove publishable?)
                                                 (sort-by #(or (:settled-at %) 0))))
                       [b & more] boosts]
                  (if-not b
                    (let [c (cap-cursor high-water)
                          state (cond-> state
                                  (> c (or (get state "cursor") 0))
                                  (assoc "cursor" c))]
                      (save-state! (:state-io ctx) state)
                      state)
                    (let [next-state (try
                                       (publish-boost! ctx state b)
                                       (catch Exception e
                                         (u/log ::boost-publish-failed
                                                :payment-hash (:payment-hash b)
                                                :error (ex-message e))
                                         ::failed))]
                      (if (= ::failed next-state)
                        ;; Stop here. Do NOT re-save `state`: publish-boost! has already
                        ;; persisted the BoostBox record for this payment, and writing the
                        ;; pre-publish state back over it would lose that and mint a
                        ;; duplicate record on the retry. The cursor still points before
                        ;; this boost, so the next pass picks it up again.
                        (load-state (:state-io ctx))
                        ;; Its publish did not fail -- published, already published,
                        ;; or skipped below the threshold -- so it is queued for MSP
                        ;; now. A boost whose note failed never gets here, so the
                        ;; chart never holds a boost the bot may still fail on.
                        (recur (cond-> (enqueue next-state [b])
                                 (:settled-at b) (assoc "cursor" (cap-cursor (:settled-at b))))
                               more)))))]
      (if forwarding?
        (forward-poll! ctx state @dropped)
        state))))

;; ~~~~~~~~~~~~~~~~~~~ The announce queue ~~~~~~~~~~~~~~~~~~~
;;
;; POST /v1/announce on tardbox: an app that paid a boost asks for Boostr_Bot's
;; note without a Boostr split. tardbox validated and stored it; this pulls the
;; queue and publishes through publish-boost!, as a payment would be.

(defn fetch-announce-queue!
  "One page of tardbox's announce queue after the ULID `after`."
  [{:keys [boostbox-url announce-token]} after]
  (let [resp (http/get (str boostbox-url "/v1/announce/queue")
                       {:query-params {"after" after "limit" (str ann/page-limit)}
                        :headers {"authorization" (str "Bearer " announce-token)
                                  "user-agent" version/user-agent}
                        :timeout 15000
                        :throw false})]
    (if (= 200 (:status resp))
      (vec (get (json/read-value (:body resp)) "entries"))
      ;; never the body or the token
      (throw (ex-info "the announce queue did not answer" {:status (:status resp)})))))

(defn- read-announce-queue!
  "Every entry from the cursor's lookback on, oldest first, up to
   `ann/max-pages` pages."
  [ctx cursor]
  (loop [after (ann/pull-after cursor) pages 0 acc []]
    (let [page (fetch-announce-queue! ctx after)
          acc (into acc page)]
      (if (and (= ann/page-limit (count page)) (< (inc pages) ann/max-pages))
        (recur (get (peek page) "id") (inc pages) acc)
        acc))))

(def ^:private api-pi-urls-size
  "Feed guids whose address vet-api-feed has asked the Podcast Index for."
  256)

(defonce ^:private api-pi-urls (atom {}))

(defn vet-api-feed
  "Rules 16 and 17 for an announced boost: its feed is real, and it is the one
   the guid names -- read from an address, the feed's own `<podcast:guid>`
   equals the boost's. Addresses are tried cheapest first: the app's, the
   memo's, the Podcast Index's. The app's address is used only if it passes;
   a boost that names only a remote feed (the song's album) keeps no address,
   since the app's would be the show's and nothing can check it.

   Returns {:state :boostagram}, the boostagram with the checked address;
   {:skip :feed-not-verified} when every source answered and none is the feed
   named; else {:retry <reason>}, because a source that did not answer -- a
   feed read that failed, a Podcast Index that gave no address (it answers nil
   for a timeout and for a miss alike) -- may answer later. The reason is the
   one the entry is given up with: :feed-not-verified when some feed was read,
   :feed-unreadable when none was. The Podcast Index answer is cached per guid
   (a miss for miss-ttl-ms), so a waiting entry does not ask it every pull.
   Writes nothing to the memo."
  [ctx state b]
  (let [host? (bg/valid-feed-guid? (:feed-guid b))
        guid (feed-guid-key (if host? (:feed-guid b) (:remote-feed-guid b)))
        item (if host? (:item-guid b) (:remote-item-guid b))
        sources [#(when host? (some-> (:url b) str str/trim not-empty))
                 #(get (get state "feeds" {}) guid)
                 #(when (pi/configured? ctx)
                    (or (memoized! api-pi-urls api-pi-urls-size guid
                                   (fn [] (some-> (pi/feed-by-guid ctx guid) :url str str/trim not-empty)))
                        ::no-answer))]]
    (if-not (bg/valid-feed-guid? guid)
      {:skip :feed-not-verified}
      (loop [[source & more] sources read-any? false unknown? false]
        (if-not source
          (cond
            unknown? {:retry (if read-any? :feed-not-verified :feed-unreadable)}
            :else {:skip :feed-not-verified})
          (let [url (source)]
            (cond
              (nil? url) (recur more read-any? unknown?)
              (= ::no-answer url) (recur more read-any? true)
              :else
              (let [ctxt (read-feed-at ctx url item)]
                (cond
                  (and ctxt (= guid (:guid ctxt))) {:state state :boostagram (assoc b :url (when host? url))}
                  ctxt (recur more true unknown?)
                  :else (recur more read-any? true))))))))))

(defn- handled?
  "Published, or decided against: either way not to be read again."
  [state h]
  (let [e (get (seen-index state) h)]
    (boolean (or (get e "event_id") (get e "skipped")))))

(defn announce-poll!
  "Pull the announce queue and publish what it holds, oldest first, paced
   (ann/pace-wait). Returns the state.

   Three outcomes besides a note. A definite no (a skip) is remembered and
   never read again. A no that can pass -- a feed that could not be read, a
   publish that threw for a reason of its own -- puts the entry in
   `announce_retry` until it is `ann/retry-ms` old, and the cursor moves on,
   so one bad entry never stalls the apps behind it. No relay accepting the
   note is not the entry's fault: as in poll-once!, the pull stops with the
   cursor before it. Each outcome is saved at once, so that stop loses none."
  [ctx]
  (let [io (:state-io ctx)
        state0 (load-state io)
        now (System/currentTimeMillis)
        cursor (get state0 "announce_cursor")
        [state cursor] (if (ann/ulid? cursor)
                         [state0 cursor]
                         ;; the first pull starts now, less the lookback:
                         ;; nothing queued earlier is posted
                         (let [c (ann/floor-ulid now)]
                           (u/log ::announce-first-pull :cursor c)
                           [(assoc state0 "announce_cursor" c) c]))
        fresh (read-announce-queue! ctx cursor)
        ;; waiting entries first; an entry in both is read once
        entries (->> (concat (vals (get state "announce_retry" {})) fresh)
                     (filter #(ann/ulid? (get % "id")))
                     (reduce (fn [m e] (assoc m (get e "id") e)) (sorted-map))
                     vals)
        counts (volatile! {})
        tally! #(vswap! counts update % (fnil inc 0))
        advance (fn [s qid] (assoc s "announce_cursor" (ann/later-ulid qid (get s "announce_cursor"))))
        done (fn [s qid] (-> s (update "announce_retry" #(not-empty (dissoc % qid))) (advance qid)
                             (#(if (get % "announce_retry") % (dissoc % "announce_retry")))))
        decided (fn [s qid h reason]
                  (when (first-sighting! (str "announce:" (or h qid)))
                    (u/log ::announce-skipped :queue-id qid :payment-hash h :reason reason))
                  (tally! reason)
                  (cond-> (done s qid)
                    h (remember {"payment_hash" h "skipped" (name reason) "source" "api"})))
        later (fn [s e h reason]
                (let [qid (get e "id")
                      age (- now (long (ulid/ulid->timestamp qid)))
                      waiting (get s "announce_retry" {})]
                  (if (and (< age ann/retry-ms)
                           (or (contains? waiting qid) (< (count waiting) ann/max-retries)))
                    (do (when (first-sighting! (str "announce-retry:" qid))
                          (u/log ::announce-retrying :queue-id qid :payment-hash h :reason reason))
                        (tally! :retrying)
                        (-> s (assoc-in ["announce_retry" qid] e) (advance qid)))
                    (decided s qid h (if (< age ann/retry-ms) :retry-list-full reason)))))
        saved (fn [s] (save-state! io s) s)
        state
        (loop [state state [e & more] entries]
          (if-not e
            (saved state)
            (let [qid (get e "id")
                  r (ann/entry->boost e)
                  h (:payment-hash r)]
              (cond
                (and h (handled? state h))
                (recur (done state qid) more)

                (:skip r)
                (recur (saved (decided state qid h (:skip r))) more)

                :else
                (let [wait (ann/pace-wait (get state "announce_sent" []) (System/currentTimeMillis))]
                  (if (nil? wait)
                    (do (u/log ::announce-paced :held-at qid :per-hour ann/max-per-hour)
                        (saved state))
                    (let [vet (try (vet-api-feed ctx state (:boostagram r))
                                   (catch Exception ex
                                     (u/log ::announce-vet-failed :queue-id qid :error (ex-message ex))
                                     {:retry :vet-failed}))]
                      (cond
                        (:skip vet) (recur (saved (decided state qid h (:skip vet))) more)
                        (:retry vet) (recur (saved (later state e h (:retry vet))) more)
                        :else
                        (do
                          (when (and (pos? wait) (not (:dry-run? ctx))) (pause! wait))
                          (let [outcome (try
                                          ;; saved first: a throw reloads from disk
                                          (publish-boost! ctx (saved (:state vet)) (assoc r :boostagram (:boostagram vet)))
                                          (catch Exception ex
                                            (u/log ::announce-publish-failed :queue-id qid
                                                   :payment-hash h :error (ex-message ex))
                                            (if (:relays-refused? (ex-data ex)) ::hold ::failed)))]
                            (case outcome
                              ;; what publish-boost! saved is the truth, and
                              ;; the cursor is still before this entry
                              ::hold (load-state io)
                              ::failed (recur (saved (later (load-state io) e h :publish-failed)) more)
                              (let [published? (get (get (seen-index outcome) h) "event_id")]
                                (tally! (if published? :published :not-published))
                                (recur (saved
                                        (cond-> (done outcome qid)
                                          published? (update "announce_sent" ann/record-sent (System/currentTimeMillis))
                                          ;; a dry run records no event_id; without
                                          ;; this the lookback would log it again
                                          (:dry-run? ctx) (remember {"payment_hash" h "skipped" "dry-run" "source" "api"})))
                                       more)))))))))))))]
    (u/log ::announce-poll :entries (count entries) :counts @counts
           :waiting (count (get state "announce_retry")) :cursor (get state "announce_cursor"))
    state))

;; ~~~~~~~~~~~~~~~~~~~ Rewind ~~~~~~~~~~~~~~~~~~~

(def max-rewind-sec
  "How far back BBN_REWIND_TO may reach. The de-duplication set holds the last
   `max-recent` payments the bot acted on; a rewind past them would re-read a
   boost already announced as one never seen, and announce it twice."
  (* 7 24 3600))

(defn rewind-cursor
  "The state with its cursor moved back to `to`, once, so the next poll re-reads
   payments the bot passed over -- a real boost it skipped because of a defect
   since fixed. Returns {:state :rewound?}, or throws on a `to` it refuses.

   This is not a backfill. It needs the state file intact: the de-duplication
   set is what keeps a re-read boost that was already announced from being
   announced again, and the forwarded set does the same for MSP. With no cursor
   there is nothing to rewind and the state is left alone. Applied once per
   value: `rewound_to` records it, so a restart with the variable still set
   does not pull the cursor back over boosts published since. Never forward."
  [state to now]
  (let [cursor (get state "cursor")]
    (cond
      (nil? to) {:state state :rewound? false}

      (> to now)
      (throw (ex-info "BBN_REWIND_TO is in the future" {:rewind-to to :now now}))

      (< to (- now max-rewind-sec))
      (throw (ex-info (str "BBN_REWIND_TO reaches back more than " (quot max-rewind-sec 86400)
                           " days; past that the de-duplication set may not cover the window")
                      {:rewind-to to :now now}))

      (or (nil? cursor) (= to (get state "rewound_to")) (<= cursor to))
      {:state state :rewound? false}

      :else {:state (assoc state "cursor" to "rewound_to" to) :rewound? true})))

(defn- apply-rewind!
  "BBN_REWIND_TO at startup: rewind-cursor against the saved state, saved and
   logged. Throws on a value rewind-cursor refuses, which stops the bot rather
   than run it on a cursor nobody asked for."
  [{:keys [rewind-to state-io]}]
  (when rewind-to
    (let [before (load-state state-io)
          {:keys [state rewound?]} (rewind-cursor before rewind-to
                                                  (quot (System/currentTimeMillis) 1000))]
      (if rewound?
        (do (save-state! state-io state)
            (u/log ::cursor-rewound :from (get before "cursor") :to rewind-to
                   :note "Remove BBN_REWIND_TO once the next poll has run."))
        (u/log ::cursor-not-rewound :cursor (get before "cursor") :rewind-to rewind-to
               :already-applied (= rewind-to (get before "rewound_to")))))))

;; ~~~~~~~~~~~~~~~~~~~ Main ~~~~~~~~~~~~~~~~~~~

(defn -main [& _]
  ;; Before anything can load an AWT class. The bot draws the boost banner with
  ;; Java2D for its Mastodon attachment, and on a server with no display an
  ;; un-headless JVM throws HeadlessException on the first draw. The web app
  ;; gets this from its own -main and from the Dockerfile CMD; the bot's start
  ;; command (set in the Railway dashboard) runs `java -cp`, so it has neither.
  (System/setProperty "java.awt.headless" "true")
  (let [cfg (config)
        _ (check-state-durability! cfg)
        _ (check-publish-generators! cfg)
        _ (check-announce! cfg)
        logger (u/start-publisher! {:type :console
                                    :pretty? (= "DEV" (:env (:bb-cfg cfg)))})
        ctx (assoc cfg :state-io (state-io cfg))]
    (u/log ::bot-starting
           :npub (:npub cfg)
           :pubkey (:pubkey cfg)
           :relays (:relays cfg)
           :boostbox (:boostbox-url cfg)
           :wallet-relay (first (:relays (:nwc cfg)))
           :mastodon (when (mastodon/configured? cfg) (:mastodon-url cfg))
           :publish-feed-guids (count (:publish-feed-guids cfg))
           ;; the values, not a count: a value pasted with its quotes
           ;; matches nothing, and only the text shows it
           :publish-generators (vec (sort (:publish-generators cfg)))
           ;; a music show's album carries no address, so without the index
           ;; only the memo can find it -- and with it its generator
           :podcast-index (pi/configured? cfg)
           :announce-queue (:announce-queue? cfg)
           :dry-run (:dry-run? cfg))
    ;; check-state-durability! let this through, so someone asserted the
    ;; filesystem is a mounted volume. Say so once at startup: if it is not,
    ;; this line and ::no-cursor-window-dropped are the pair that explain every
    ;; boost that goes missing across a restart.
    (when (and (= "FS" (:storage (:bb-cfg cfg)))
               (not= "DEV" (:env (:bb-cfg cfg))))
      (u/log ::ephemeral-state-permitted
             :root-path (:root-path (:bb-cfg cfg))
             :state-key (:state-key cfg)
             :note (str "BB_STORAGE=FS with BBN_ALLOW_EPHEMERAL_STATE set. The cursor "
                        "and de-duplication set live here and must survive a restart; "
                        "if this path is not a mounted volume, every boost received "
                        "while the bot is down will be dropped unpublished.")))
    ;; a URL without a recipient filter would forward every split on the node
    (when (and (:forward-url cfg) (not (fwd/enabled? cfg)))
      (u/log ::forwarding-needs-recipient-names
             :note "BBN_FORWARD_URL is set but forwarding is off: it also needs BBN_FORWARD_TOKEN and BBN_RECIPIENT_NAMES."))
    (println "boost bot identity:" (:npub cfg))
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. (fn []
                                 (u/log ::bot-shutting-down)
                                 (Thread/sleep 250)
                                 (logger))))
    (apply-rewind! ctx)
    (when (:publish-profile? cfg)
      (publish-profile! ctx)
      ;; the relay list goes with the profile: a name without one leaves
      ;; clients unable to find anything the bot has published
      (publish-relay-list! ctx))
    (loop [backoff 1000]
      (let [started (System/currentTimeMillis)
            failed?
            (try
              (let [session (nwc/open! (:nwc ctx))]
                (try
                  (u/log ::nwc-connected :info (nwc/get-info! session))
                  (nwc/subscribe-notifications! session)
                  (loop []
                    (poll-once! ctx session)
                    ;; its own try: a queue that cannot be read must never
                    ;; cost the wallet's session
                    (when (:announce-queue? ctx)
                      (try (announce-poll! ctx)
                           (catch Exception e
                             (u/log ::announce-poll-failed :error (ex-message e)
                                    :status (:status (ex-data e))))))
                    ;; returns as soon as a payment lands, else after the interval
                    (nwc/next-payment-received session (:poll-interval-ms ctx))
                    (recur))
                  (finally (nwc/close! session))))
              (catch Exception e
                (u/log ::session-failed :error (ex-message e) :retry-in-ms backoff)
                true))]
        (when failed? (Thread/sleep backoff))
        ;; a session that stayed up for a while was healthy; don't carry its
        ;; predecessor's backoff forward into the next transient failure
        (recur (if (> (- (System/currentTimeMillis) started) 60000)
                 1000
                 (min 60000 (* 2 backoff))))))))
