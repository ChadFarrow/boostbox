(ns boostbox.announce
  "The bot's side of POST /v1/announce: what a queue entry becomes, where the
   pull starts, and the pace. Pure; nostrbot/announce-poll! reads the queue
   and publishes.

   tardbox validated the boost and stored its record; the queue entry names
   the record (`boost_id`) and the app from Chad's key list (`app`,
   `app_name`). The note is the one a split payment gets, with three
   differences: the `app` tag is the key list's name, there is no `recipient`
   tag (no split is announced: the note stands for the whole boost), and it is
   dated when tardbox queued it."
  (:require [clojure.string :as str]
            [boostbox.boostagram :as bg]
            [boostbox.ulid :as ulid]))

(def lookback-ms
  "Each pull starts this far before the cursor. Two requests can finish their
   writes out of id order, so an entry can appear behind one already read;
   the de-duplication index makes the re-read free."
  120000)

(def page-limit 50)
(def max-pages 10)

(def min-gap-ms
  "Between two API notes. damus counts notes per npub, and once rate-limited,
   then banned, Boostr_Bot's key (the 2026-09-27 backfill); the split path
   stays unpaced."
  3000)

(def max-per-hour 200)

(def group-window-sec
  "How far apart a split payment and an API entry with one `group` (bLIP-10
   `uuid`) may be and still be one boost: the homepage's leg window."
  3600)

(def min-msat 1000)

(def retry-ms
  "How long an entry whose feed could not be read (a timeout, a host down),
   or whose publish threw for a reason of its own, is tried again. Longer than
   nostrbot's miss-ttl-ms, so a cached miss is read again at least twice."
  (* 30 60 1000))

(def max-retries
  "Entries waiting in `announce_retry`, each kept whole in the state file."
  100)

(defn api-hash? [h] (and (string? h) (str/starts-with? h "api:")))

(def ^:private ulid-re #"[0-9A-HJKMNP-TV-Z]{26}")

(defn ulid? [s] (boolean (and (string? s) (re-matches ulid-re s))))

(defn floor-ulid
  "The smallest ULID of millisecond `ms`. BoostBox's ULID is a UUIDv7 in
   Crockford base 32: the time in the top 48 bits, then the version (7) and,
   at bit 62, the variant (binary 10). Both are set here, because tardbox's
   valid-ulid? refuses an id that is not a v7 UUID, and every real id of that
   millisecond carries them too, so none sorts before this."
  [ms]
  (ulid/encode (-> (biginteger (max 0 (long ms)))
                   (.shiftLeft 80)
                   (.or (.shiftLeft (biginteger 7) 76))
                   (.or (.shiftLeft (biginteger 2) 62)))
               26))

(defn later-ulid [a b] (if (and a (or (nil? b) (pos? (compare a b)))) a b))

(defn pull-after
  "The `after` of the first page: the cursor's time less `lookback-ms`."
  [cursor]
  (floor-ulid (- (long (ulid/ulid->timestamp cursor)) lookback-ms)))

(defn payment-hash [boost-id] (str "api:" boost-id))

(defn entry->boost
  "A queue entry as poll-once! holds a payment: {:payment-hash :boostagram
   :received-msat :settled-at :boost-url :boost-id :source :api ...}, or
   {:skip reason :payment-hash}. `:key-boostagram` is the boost as the app
   sent it, for bg/boost-key, which must match the split payment's."
  [{:strs [id boost_id url app app_name record]}]
  (let [h (when (ulid? boost_id) (payment-hash boost_id))
        b (when (map? record) (bg/normalize record))
        total (:value-msat-total b)
        app-name (:app-name (bg/normalize {"app_name" app_name}))]
    (cond
      (not (ulid? id)) {:skip :bad-entry}
      (nil? h) {:skip :bad-entry}
      (nil? b) {:skip :no-record :payment-hash h}
      ;; the payer's choice, before anything about the boost
      (bg/off-nostr? b) {:skip :off-nostr :payment-hash h}
      (not (bg/boost? b)) {:skip :not-a-boost :payment-hash h}
      (not (and total (<= min-msat total))) {:skip :bad-amount :payment-hash h}
      (or (str/blank? app-name) (str/blank? (str app))) {:skip :no-app :payment-hash h}
      :else {:payment-hash h
             :boostagram (-> b
                             (assoc :app-name app-name)
                             (dissoc :recipient-name :recipient-address))
             :key-boostagram b
             :received-msat total
             :settled-at (quot (long (ulid/ulid->timestamp id)) 1000)
             :boost-url url
             :boost-id boost_id
             :source :api
             :app (str app)
             :queue-id id})))

(defn pace-wait
  "Milliseconds to wait before the next API note, or nil when the last hour
   already holds `max-per-hour`. `sent` is the publish times (ms)."
  [sent now]
  (let [hour (filter #(< (- now (long %)) 3600000) sent)]
    (when (< (count hour) max-per-hour)
      (max 0 (- (+ (long (reduce max 0 hour)) min-gap-ms) now)))))

(defn record-sent
  "`sent` with `now` added, keeping only what pace-wait can still count."
  [sent now]
  (vec (take-last max-per-hour (conj (vec sent) now))))
