(ns boostbox.validate
  "One set of rules for the boost data apps send, for both routes.

   `POST /boost` stores what apps send, and on 2026-12-04 every one of the
   5,484 records on tardbox passed the shape rules here. They only warn on that
   route for now (`::validation-warn` names the key id, the app and the rules,
   never the content), so an app that breaks one is found in the logs before
   any rule can refuse it. `POST /v1/announce` enforces all of them, plus the
   rules that make a boost worth a note: a boost, an amount, a uuid, a feed.

   The input is the JSON body as sent: string keys, either spelling (bLIP-10's
   `guid`/`episode_guid`/`uuid`/`ts`, or BoostBox's `feed_guid`/`item_guid`/
   `group`/`position`). An empty string counts as missing: one app sends \"\"
   for fields it has no value for. Pure."
  (:require [clojure.string :as str]
            [boostbox.boostagram :as bg]
            [boostbox.nostr :as nostr])
  (:import (java.time Instant)))

(def max-keys 40)

(def ^:private length-limits
  "Characters, with a margin over the largest value stored on 2026-12-04
   (message 500, title 103, name 69, item guid 138, URL 172)."
  (merge (zipmap ["message"] (repeat 1000))
         (zipmap ["feed_title" "item_title" "podcast" "episode" "publisher_title"] (repeat 300))
         (zipmap ["sender_name" "recipient_name" "name" "app_name" "app_version"] (repeat 100))
         (zipmap ["item_guid" "episode_guid" "remote_item_guid" "sender_id" "group" "uuid"]
                 (repeat 256))
         ;; the Podcast Index ids: digits, as a number or a string
         (zipmap ["feedID" "itemID"] (repeat 32))
         (zipmap ["url" "boost_link"] (repeat 2048))))

(def ^:private url-fields ["url" "boost_link"])
(def ^:private pod-index-ids #{"feedID" "itemID"})
(def ^:private feed-guid-fields ["feed_guid" "guid" "remote_feed_guid"])

(def max-future-ms
  "How far ahead a timestamp may be. Not one hour: apps send the listener's
   clock, and one stored record is already 55 minutes ahead."
  (* 24 60 60 1000))

(def max-position-sec
  "An hour count in seconds for the longest episodes, far below a unix time --
   which is what one app sends as `ts` (it means seconds into the episode)."
  1000000)

(def min-announce-msat 1000)

(defn present
  "The value of `k`, or nil when it is absent, null or a blank string."
  [m k]
  (let [v (get m k)]
    (when-not (or (nil? v) (and (string? v) (str/blank? v))) v)))

(defn- first-present [m ks] (some #(present m %) ks))

(defn- integer-value
  "A long, or nil. Total: JSON can carry a 40-digit integer, and `long` throws."
  [v]
  (when (and (integer? v) (<= Long/MIN_VALUE v Long/MAX_VALUE)) (long v)))

(defn- position-value
  "bLIP-10's `ts` is a number of seconds, and some apps send it as a string of
   digits or with a fraction; all of those are a position."
  [v]
  (cond
    (instance? Boolean v) nil
    (integer? v) (integer-value v)
    (number? v) (let [d (double v)] (when (< (Math/abs d) 9.0E18) (long d)))
    (and (string? v) (re-matches #"\s*\d{1,12}\s*" v)) (Long/parseLong (str/trim v))))

(defn- valid-npub? [s]
  (try (boolean (nostr/decode-key s "npub")) (catch Exception _ false)))

(defn- http-url? [s https-only?]
  (try
    (let [u (java.net.URI. s)
          scheme (some-> (.getScheme u) str/lower-case)]
      (and (some? (.getHost u))
           (if https-only? (= "https" scheme) (contains? #{"http" "https"} scheme))))
    (catch Exception _ false)))

(defn- timestamp-ms [s]
  (try (.toEpochMilli (Instant/parse s)) (catch Exception _ nil)))

(defn- control-char? [k s]
  (boolean (re-find (if (= "message" k) #"[\p{Cntrl}&&[^\n]]" #"\p{Cntrl}") s)))

(defn- fail [rule field] {:rule rule :field field})

(defn- shape-failures
  "The rules for both routes. `https-only?` for the announce route."
  [m now-ms https-only?]
  (let [total (integer-value (get m "value_msat_total"))
        value (integer-value (get m "value_msat"))
        ts (present m "timestamp")
        pos (first-present m ["position" "ts"])]
    (concat
     (when (< max-keys (count m)) [(fail :too-many-keys nil)])
     (for [[k v] m :when (or (map? v) (sequential? v))] (fail :not-flat k))
     (for [[k v] m :when (and (string? v) (control-char? k v))] (fail :control-character k))
     (for [k (keys length-limits)
           :let [v (present m k)]
           :when (and (some? v) (not (string? v)) (not (map? v)) (not (sequential? v))
                      (not (and (pod-index-ids k) (integer? v))))]
       (fail :not-text k))
     (for [[k limit] length-limits
           :let [v (present m k)]
           :when (and (string? v) (< limit (count v)))]
       (fail :too-long k))
     (when (and value total (< total value)) [(fail :value-over-total "value_msat")])
     (when ts
       (let [t (when (string? ts) (timestamp-ms ts))]
         (cond
           (nil? t) [(fail :bad-timestamp "timestamp")]
           (< (+ now-ms max-future-ms) t) [(fail :future-timestamp "timestamp")])))
     (when-let [s (present m "sender_npub")]
       (when-not (and (string? s) (valid-npub? (str/trim s)))
         [(fail :bad-sender-npub "sender_npub")]))
     (for [k url-fields
           :let [v (present m k)]
           :when (and v (not (and (string? v) (http-url? (str/trim v) https-only?))))]
       (fail :bad-url k))
     (for [k feed-guid-fields
           :let [v (present m k)]
           :when (and v (not (bg/valid-feed-guid? v)))]
       (fail :bad-feed-guid k))
     (when pos
       (let [p (position-value pos)]
         (when-not (and p (<= 0 p max-position-sec))
           [(fail :bad-position (if (present m "position") "position" "ts"))]))))))

(defn- announce-failures [m]
  (let [total (integer-value (get m "value_msat_total"))]
    (concat
     (when-not (= "boost" (some-> (present m "action") str str/trim str/lower-case))
       [(fail :not-a-boost "action")])
     (when-not (and total (<= min-announce-msat total))
       [(fail :bad-amount "value_msat_total")])
     (when-not (first-present m ["uuid" "group"])
       [(fail :no-uuid "uuid")])
     (when-not (some #(bg/valid-feed-guid? (present m %)) feed-guid-fields)
       [(fail :no-feed-guid "guid")]))))

(defn check
  "The rules `m` breaks, as [{:rule :field}], sorted; empty when it passes.
   `route` is :store (POST /boost) or :announce (POST /v1/announce)."
  ([m route] (check m route (System/currentTimeMillis)))
  ([m route now-ms]
   (if-not (map? m)
     [(fail :not-an-object nil)]
     (->> (concat (shape-failures m now-ms (= :announce route))
                  (when (= :announce route) (announce-failures m)))
          distinct
          (sort-by (juxt (comp name :rule) (comp str :field)))
          vec))))

(def announce-only-rules
  "The rules that say a boost is not worth a note, rather than malformed:
   the announce route answers 422 for these and 400 for the rest."
  #{:not-a-boost :bad-amount :no-uuid :no-feed-guid})

(defn rule-names
  "For a log line or a response: the rule and field names only, the field cut
   short, because an unknown key is chosen by the caller."
  [failures]
  (mapv (fn [{:keys [rule field]}]
          (cond-> {"rule" (name rule)}
            field (assoc "field" (let [f (str field)] (subs f 0 (min 40 (count f)))))))
        failures))
