(ns boostbox.announce-test
  (:require [clojure.test :refer [deftest testing is]]
            [boostbox.announce :as ann]
            [boostbox.boostbox :as bb]
            [boostbox.ulid :as ulid]))

(def guid "72d5e069-f907-5ee7-b0d7-45404f4f0aa5")

(defn entry [qid boost-id & {:as record}]
  {"id" qid "boost_id" boost-id "url" (str "https://tardbox.com/boost/" boost-id)
   "app" "test-app" "app_name" "Test App"
   "record" (merge {"id" boost-id "action" "boost" "group" "g-1" "value_msat" 100000
                    "value_msat_total" 100000 "split" 100.0 "app_name" "Their App"
                    "sender_name" "Tester" "sender_id" "listener-1" "message" "Great show"
                    "feed_guid" guid "item_guid" "ep-1" "feed_title" "A Show" "item_title" "One"
                    "url" "https://feeds.example/show.xml"}
                   record)})

(deftest floor-ulid-is-the-first-id-of-its-millisecond
  (let [ms 1796434244608
        f (ann/floor-ulid ms)]
    (is (ann/ulid? f))
    (is (bb/valid-ulid? f) "tardbox's queue refuses an after that is not a v7 id")
    (is (= ms (ulid/ulid->timestamp f)))
    (testing "every id minted in that millisecond or later sorts after it"
      (let [id (bb/gen-ulid)]
        (is (neg? (compare (ann/floor-ulid (dec (ulid/ulid->timestamp id))) id)))
        (is (not (pos? (compare (ann/floor-ulid (ulid/ulid->timestamp id)) id))))))
    (is (= (ann/floor-ulid (- ms ann/lookback-ms)) (ann/pull-after f)))))

(deftest an-entry-becomes-the-whole-boost
  (let [qid (bb/gen-ulid)
        bid (bb/gen-ulid)
        r (ann/entry->boost (entry qid bid "recipient_name" "Boostr"))]
    (is (= (str "api:" bid) (:payment-hash r)))
    (is (= :api (:source r)))
    (is (= "Test App" (get-in r [:boostagram :app-name])) "the key list's name")
    (is (= "Their App" (get-in r [:key-boostagram :app-name])) "the app's own, for the boost key")
    (is (nil? (get-in r [:boostagram :recipient-name])) "no split is announced")
    (is (= 100000 (:received-msat r)))
    (is (= (quot (ulid/ulid->timestamp qid) 1000) (:settled-at r)) "dated when tardbox queued it")
    (is (= (str "https://tardbox.com/boost/" bid) (:boost-url r)))
    (is (= bid (:boost-id r)))))

(deftest a-bad-entry-is-a-skip
  (let [qid (bb/gen-ulid) bid (bb/gen-ulid)]
    (is (= :bad-entry (:skip (ann/entry->boost (assoc (entry qid bid) "id" "nope")))))
    (is (= :bad-entry (:skip (ann/entry->boost (assoc (entry qid bid) "boost_id" nil)))))
    (is (= :no-record (:skip (ann/entry->boost (assoc (entry qid bid) "record" nil)))))
    (is (= :not-a-boost (:skip (ann/entry->boost (entry qid bid "action" "stream")))))
    (is (= :bad-amount (:skip (ann/entry->boost (entry qid bid "value_msat_total" 999)))))
    (is (= :no-app (:skip (ann/entry->boost (assoc (entry qid bid) "app_name" " ")))))
    (is (= (str "api:" bid) (:payment-hash (ann/entry->boost (entry qid bid "action" "stream"))))
        "a skip names its hash, so it is remembered and not read again")))

(deftest the-pace
  (let [now 10000000]
    (is (= 0 (ann/pace-wait [] now)))
    (is (= 2000 (ann/pace-wait [(- now 1000)] now)) "three seconds between notes")
    (is (= 0 (ann/pace-wait [(- now 5000)] now)))
    (is (nil? (ann/pace-wait (vec (repeat 200 (- now 60000))) now)) "200 in the hour: wait")
    (is (= 0 (ann/pace-wait (vec (repeat 200 (- now 3700000))) now)) "an hour later: go")
    (is (= 200 (count (ann/record-sent (vec (range 300)) now))))))

(deftest an-entry-the-payer-kept-off-nostr-is-a-skip
  (let [qid (bb/gen-ulid) bid (bb/gen-ulid)]
    (is (= {:skip :off-nostr :payment-hash (str "api:" bid)}
           (ann/entry->boost (entry qid bid "nostr" false))))
    (is (= :off-nostr (:skip (ann/entry->boost (entry qid bid "nostr" " False ")))))
    (is (nil? (:skip (ann/entry->boost (entry qid bid "nostr" true)))))
    (is (nil? (:skip (ann/entry->boost (entry qid bid "nostr" nil)))))))
