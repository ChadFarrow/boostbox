(ns boostbox.appkeys
  "The keys apps use to reach BoostBox: one per app, in BB_APP_KEYS.

   The variable holds only a SHA-256 of each key, so a leaked variable gives no
   usable key. Each key carries scopes: `store` opens POST /boost and
   GET /boosts, `announce` opens POST /v1/announce. Chad revokes an app by
   removing its entry.

   The old shared list, BB_ALLOWED_KEYS, keeps working for `store` only, under
   the id `legacy`. That key has been public, so it must never open a route
   that publishes: `authenticate` grants it `store` and nothing else, whatever
   the caller asks for. Pure."
  (:require [clojure.string :as str]
            [jsonista.core :as json])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util HexFormat)))

(def legacy-id "legacy")

(def legacy-entry
  {:id legacy-id :name legacy-id :scopes #{:store}})

(def scope-names {"store" :store "announce" :announce})

(defn sha256-hex
  "Lower-case hex SHA-256 of the UTF-8 bytes of `s`."
  ^String [^String s]
  (.formatHex (HexFormat/of)
              (.digest (MessageDigest/getInstance "SHA-256")
                       (.getBytes s StandardCharsets/UTF_8))))

(def ^:private id-re #"[a-z0-9][a-z0-9-]{0,31}")
(def ^:private hash-re #"[0-9a-f]{64}")
(def ^:private name-max 64)

(defn- limit? [v]
  (or (nil? v) (and (integer? v) (pos? v))))

(defn- entry-error
  "Why `m` is not a usable entry, or nil."
  [m]
  (let [{:strs [id name key_sha256 scopes per_min per_day]} m]
    (cond
      (not (map? m)) :not-an-object
      (not (and (string? id) (re-matches id-re id))) :bad-id
      (= legacy-id id) :reserved-id
      (not (or (nil? name) (and (string? name) (<= 1 (count name) name-max)))) :bad-name
      (not (and (string? key_sha256) (re-matches hash-re key_sha256))) :bad-key-sha256
      (not (and (sequential? scopes) (seq scopes) (every? scope-names scopes))) :bad-scopes
      (not (and (limit? per_min) (limit? per_day))) :bad-limit)))

(defn- ->entry [{:strs [id name key_sha256 scopes per_min per_day]}]
  (cond-> {:id id
           :name (or name id)
           :key-sha256 key_sha256
           :scopes (into #{} (map scope-names) scopes)}
    per_min (assoc :per-min per_min)
    per_day (assoc :per-day per_day)))

(defn parse
  "BB_APP_KEYS, a JSON list, to {:entries [...] :errors [{:index :reason}]}.

   Never throws: tardbox has a volume, so Railway stops the old container
   before the new one starts, and a boot that refused a bad value would take
   the whole site down. A bad entry is dropped and named by its position and a
   reason -- never by its content, which may hold a key pasted in the wrong
   field. A repeated id or key keeps the first and drops the rest."
  [s]
  (if (str/blank? s)
    {:entries [] :errors []}
    (let [v (try (json/read-value s) (catch Exception _ ::not-json))]
      (cond
        (= ::not-json v) {:entries [] :errors [{:index nil :reason :not-json}]}
        (not (sequential? v)) {:entries [] :errors [{:index nil :reason :not-a-list}]}
        :else
        (reduce (fn [{:keys [entries] :as acc} [i m]]
                  (let [reason (or (entry-error m)
                                   (when (some #(= (get m "id") (:id %)) entries) :duplicate-id)
                                   (when (some #(= (get m "key_sha256") (:key-sha256 %)) entries)
                                     :duplicate-key))]
                    (if reason
                      (update acc :errors conj {:index i :reason reason})
                      (update acc :entries conj (->entry m)))))
                {:entries [] :errors []}
                (map-indexed vector v))))))

(defn legacy-keys
  "BB_ALLOWED_KEYS to a set of keys. A blank entry is dropped: `BB_ALLOWED_KEYS=\"\"`
   means no shared key, not the empty string as one."
  [s]
  (into #{} (comp (map str/trim) (remove str/blank?)) (str/split (str s) #",")))

(defn- same-hash? [^String a ^String b]
  (MessageDigest/isEqual (.getBytes a StandardCharsets/UTF_8)
                         (.getBytes b StandardCharsets/UTF_8)))

(defn same-secret?
  "Whether `presented` is `expected`, compared by hash so the time taken says
   nothing about either. Blank never matches."
  [expected presented]
  (boolean (and (string? expected) (string? presented)
                (not (str/blank? expected)) (not (str/blank? presented))
                (same-hash? (sha256-hex expected) (sha256-hex presented)))))

(defn authenticate
  "The entry `presented` is the key of, if that entry holds `scope`; else nil.
   A key of BB_ALLOWED_KEYS answers `legacy-entry`, and only for `:store`."
  [entries legacy presented scope]
  (when (and (string? presented) (not (str/blank? presented)))
    (let [h (sha256-hex presented)]
      (or (some #(when (and (contains? (:scopes %) scope)
                            (same-hash? h (:key-sha256 %)))
                   %)
                entries)
          (when (and (= :store scope)
                     (some #(same-hash? h (sha256-hex %)) legacy))
            legacy-entry)))))
