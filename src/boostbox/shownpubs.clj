(ns boostbox.shownpubs
  "Chad's list of the people to tag for a show whose feed names no npub.

   A note tags the npubs a feed declares (boostbox.feed/feed-npubs). Most
   shows that pay Boostr declare none, so their notes tag nobody, and a host
   who wants to hear about a boost has no way in short of editing the feed.
   This list fills that gap: `resources/boostbox/show-npubs.edn`, one entry
   per show, keyed by the show's `<podcast:guid>`, changed by pull request.

   Keyed by guid, never by name. The show name on a boostagram is whatever
   the paying app wrote -- the v4vmusic Show arrives as both \"v4vmusic\" and
   \"v4vmusic Show\" -- and a name match is a guess. The guid is the feed's.

   A payer still chooses which guid a boost names, so one sat can make the bot
   tag the people listed for any show. That is the same exposure as the feed's
   own npubs, and it is why an entry names only people who asked for the tag,
   checked against their own profile. Pure, apart from reading the resource."
  (:require [boostbox.boostagram :as bg]
            [boostbox.feed :as feed]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def resource-path "boostbox/show-npubs.edn")

(defn- guid-key [g] (some-> g str str/trim not-empty str/lower-case))

(defn- entry-error
  "Why one entry is unusable, or nil."
  [guid {:keys [show npubs] :as entry}]
  (cond
    (not (string? guid)) "the key is not a string"
    (not (bg/valid-feed-guid? guid)) "the key is not a podcast guid"
    (not (map? entry)) "the value is not a map"
    (not (and (string? show) (not (str/blank? show)))) ":show is missing"
    (not (and (vector? npubs) (seq npubs))) ":npubs is not a non-empty vector"
    (> (count npubs) feed/max-feed-npubs) (str "more than " feed/max-feed-npubs " npubs")
    (some #(nil? (feed/decode-npub %)) npubs) "an npub does not decode (bech32 npub1… only)"))

(defn parse
  "The list, from its EDN text: {guid [{:npub :pubkey}]}, guid lower-cased.

   Throws on any bad entry rather than skipping it. The file is reviewed and
   tested before it ships, so a bad entry is a mistake to fix, and a skipped
   one would be a person silently never tagged."
  [s]
  (let [m (edn/read-string s)]
    (when-not (map? m)
      (throw (ex-info "show-npubs: the file is not a map" {})))
    (reduce-kv (fn [acc guid entry]
                 (when-let [why (entry-error guid entry)]
                   (throw (ex-info (str "show-npubs: " why) {:guid guid})))
                 (let [k (guid-key guid)]
                   (when (contains? acc k)
                     (throw (ex-info "show-npubs: a guid is listed twice" {:guid guid})))
                   (assoc acc k (->> (:npubs entry)
                                     (map feed/decode-npub)
                                     (reduce (fn [v n] (if (some #(= (:pubkey %) (:pubkey n)) v) v (conj v n)))
                                             [])))))
               {} m)))

(defn load-table
  "The list shipped in the jar."
  []
  (parse (slurp (io/resource resource-path))))

(defn listed
  "The people the list names for a show's guid, or []."
  [table feed-guid]
  (get table (guid-key feed-guid) []))
