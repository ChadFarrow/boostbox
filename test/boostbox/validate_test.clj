(ns boostbox.validate-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.string :as str]
            [boostbox.validate :as v]))

(def now (.toEpochMilli (java.time.Instant/parse "2026-12-04T20:00:00Z")))
(def npub "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6")

(def stored
  "A record shaped like BoostMeBitch's, which every record on tardbox resembles."
  {"action" "boost" "split" 1.0 "value_msat" 21000 "value_msat_total" 2100000
   "timestamp" "2026-12-04T19:59:00Z" "message" "Great show\nthanks"
   "app_name" "BoostMeBitch" "sender_name" "Chad" "sender_npub" npub
   "feed_guid" "917393e3-1b1e-5cef-ace4-edaa54e1f810" "item_guid" "https://example.com/ep/1"
   "feed_title" "Podcasting 2.0" "item_title" "Episode 1" "group" "4f1c6e2a-8f0d-4b5e-9a3c-2d7e1b6f9a10"
   "boost_link" "https://example.com/feed.xml"})

(def announced
  "A bLIP-10 boostagram, as an app puts it in TLV 7629169."
  {"action" "boost" "uuid" "4f1c6e2a-8f0d-4b5e-9a3c-2d7e1b6f9a10" "value_msat_total" 100000
   "app_name" "StableKraft" "sender_name" "Satoshi" "message" "Great show"
   "guid" "72d5e069-f907-5ee7-b0d7-45404f4f0aa5" "episode_guid" "ep-1"
   "podcast" "A Show" "episode" "One" "ts" 754 "url" "https://example.com/feed.xml"})

(defn- rules [m route] (set (map :rule (v/check m route now))))

(deftest good-bodies-pass
  (is (= [] (v/check stored :store now)))
  (is (= [] (v/check announced :announce now)))
  (is (= [] (v/check (dissoc stored "message" "sender_npub" "feed_guid" "group") :store now))
      "the store route requires nothing the schema does not"))

(defn- are-rules [cases]
  (doseq [[rule m] cases]
    (is (contains? (rules m :store) rule) (str rule))
    (is (contains? (rules m :announce) rule) (str rule " on announce"))))

(deftest each-shape-rule
  (are-rules
   [[:too-many-keys (into stored (map (fn [i] [(str "k" i) "x"]) (range 30)))]
    [:not-flat (assoc stored "extra" {"a" 1})]
    [:not-flat (assoc stored "extra" [1 2])]
    [:control-character (assoc stored "message" "a\rb")]
    [:control-character (assoc stored "sender_name" "a\nb")]
    [:control-character (assoc stored "message" "tab\there")]
    [:too-long (assoc stored "message" (apply str (repeat 1001 "x")))]
    [:too-long (assoc stored "feed_title" (apply str (repeat 301 "x")))]
    [:too-long (assoc stored "sender_name" (apply str (repeat 101 "x")))]
    [:too-long (assoc stored "item_guid" (apply str (repeat 257 "x")))]
    [:value-over-total (assoc stored "value_msat" 3000000)]
    [:bad-timestamp (assoc stored "timestamp" "yesterday")]
    [:future-timestamp (assoc stored "timestamp" "2026-12-05T21:00:00Z")]
    [:bad-sender-npub (assoc stored "sender_npub" "npub1nope")]
    [:bad-url (assoc stored "boost_link" "javascript:alert(1)")]
    [:bad-feed-guid (assoc stored "feed_guid" "unknown:917393e3-1b1e-5cef-ace4-edaa54e1f810")]
    [:bad-position (assoc stored "position" 1764878400)]
    [:bad-position (assoc stored "ts" -1)]]))

(deftest what-passes-on-the-edge
  (testing "a newline in the message is ordinary"
    (is (= [] (v/check (assoc stored "message" "a\nb") :store now))))
  (testing "a timestamp up to a day ahead passes: apps send the listener's clock"
    (is (= [] (v/check (assoc stored "timestamp" "2026-12-05T19:00:00Z") :store now))))
  (testing "an old timestamp passes: the bots' backfills store the payment time"
    (is (= [] (v/check (assoc stored "timestamp" "2026-01-01T00:00:00Z") :store now))))
  (testing "an empty string is missing, not malformed"
    (is (= [] (v/check (assoc stored "feed_guid" "" "sender_npub" "" "boost_link" "") :store now))))
  (testing "a position as digits or with a fraction is a position"
    (is (= [] (v/check (assoc announced "ts" "754") :announce now)))
    (is (= [] (v/check (assoc announced "ts" 754.5) :announce now))))
  (testing "unknown flat keys are fine: apps send bLIP-10 names to /boost"
    (is (= [] (v/check (assoc stored "podcast" "x" "episode" "y") :store now)))))

(deftest the-announce-route-asks-for-more
  (testing "http is fine for a stored record, not for an announced feed"
    (is (= [] (v/check (assoc stored "boost_link" "http://example.com/f.xml") :store now)))
    (is (contains? (rules (assoc announced "url" "http://example.com/f.xml") :announce) :bad-url)))
  (is (contains? (rules (assoc announced "action" "stream") :announce) :not-a-boost))
  (is (contains? (rules (dissoc announced "action") :announce) :not-a-boost))
  (is (= [] (v/check (assoc announced "action" "BOOST") :announce now)))
  (is (contains? (rules (assoc announced "value_msat_total" 999) :announce) :bad-amount))
  (is (contains? (rules (dissoc announced "value_msat_total") :announce) :bad-amount))
  (is (contains? (rules (assoc announced "value_msat_total" "100000") :announce) :bad-amount))
  (testing "no upper limit on the amount (Chad, 2026-12-04)"
    (is (= [] (v/check (assoc announced "value_msat_total" 1000000000000) :announce now))))
  (is (contains? (rules (dissoc announced "uuid") :announce) :no-uuid))
  (is (= [] (v/check (-> announced (dissoc "uuid") (assoc "group" "g")) :announce now)))
  (is (contains? (rules (dissoc announced "guid") :announce) :no-feed-guid))
  (is (= [] (v/check (-> announced (dissoc "guid")
                         (assoc "remote_feed_guid" "72d5e069-f907-5ee7-b0d7-45404f4f0aa5"))
                     :announce now))
      "a remote item's feed is a feed")
  (testing "none of the announce rules apply to the store route"
    (is (= [] (v/check (-> stored (dissoc "group" "feed_guid") (assoc "action" "stream"))
                       :store now)))))

(deftest a-failure-names-a-rule-and-a-field-never-a-value
  (let [secret "the-content-itself"
        failures (v/check (assoc stored "message" (str secret "\u0007")) :store now)]
    (is (= [{"rule" "control-character" "field" "message"}] (v/rule-names failures)))
    (is (not (str/includes? (pr-str (v/rule-names failures)) secret))))
  (testing "an unknown key is cut short in the names"
    (let [k (apply str (repeat 100 "k"))]
      (is (= 40 (count (get (first (v/rule-names (v/check {k {"a" 1}} :store now))) "field")))))))

(deftest not-an-object
  (is (= [{:rule :not-an-object :field nil}] (v/check [1 2] :announce now)))
  (is (= [{:rule :not-an-object :field nil}] (v/check "x" :store now))))

(deftest check-is-total
  (let [fields ["action" "uuid" "group" "value_msat" "value_msat_total" "ts" "position" "timestamp"
                "guid" "feed_guid" "remote_feed_guid" "episode_guid" "item_guid" "message" "podcast"
                "episode" "app_name" "app_version" "sender_name" "sender_npub" "sender_id" "url"
                "boost_link" "name" "feedID" "itemID"]
        values [nil true false 0 -1 1.5 1e30 -1e30 (bigint 1e30) (biginteger 1e30)
                Double/MAX_VALUE "" " " "x" "1e30" "99999999999999999999" {} []]]
    (doseq [f fields value values route [:store :announce]]
      (is (vector? (v/check {f value} route 0)) (str f " " (pr-str value))))))

(deftest text-fields-must-be-text
  (is (= [{:rule :not-text :field "app_version"}]
         (v/check {"app_version" 1.5} :store 0)))
  (is (= [] (v/check {"app_version" "1.5"} :store 0))))

(deftest pod-index-ids-are-a-number-or-text
  (is (= [] (v/check {"feedID" 920666 "itemID" "1"} :store 0)))
  (is (= [{:rule :not-text :field "feedID"}] (v/check {"feedID" 1.5} :store 0)))
  (is (= [{:rule :too-long :field "itemID"}] (v/check {"itemID" (apply str (repeat 33 "1"))} :store 0))))
