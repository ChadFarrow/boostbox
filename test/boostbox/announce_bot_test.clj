(ns boostbox.announce-bot-test
  "The bot's announce queue pull, end to end with stubs: no relay, no tardbox,
   no feed host."
  (:require [clojure.test :refer [deftest testing is]]
            [boostbox.announce :as ann]
            [boostbox.announce-test :refer [entry guid]]
            [boostbox.boostagram :as bg]
            [boostbox.boostbox :as bb]
            [boostbox.nostr :as nostr]
            [boostbox.nostrbot :as bot]
            [boostbox.podcastindex :as pi]
            [boostbox.relay :as relay]
            [boostbox.ulid :as ulid]))

(def seckey (nostr/hex->bytes (apply str (repeat 64 "9"))))
(def show-url "https://feeds.example/show.xml")

(defn- ctx [a & {:as overrides}]
  (merge {:state-io {:read #(deref a) :write #(reset! a %)}
          :seckey seckey
          :relays ["wss://relay.example"]
          :dry-run? false
          :min-sats 0
          :feed-lookup? true
          :boostbox-url "https://tardbox.com"
          :announce-queue? true
          :announce-token "queue-token"
          ;; set, to prove an announced boost never posts there
          :mastodon-url "https://mastodon.example"
          :mastodon-token "t"}
         overrides))

(defn- run!
  "announce-poll! over `entries`, with each feed address answering `feeds`
   (url -> its <podcast:guid>). Returns {:events :reads :mastodon}."
  [c entries feeds & {:keys [publish pi]}]
  (let [events (atom []) reads (atom []) masto (atom 0) waits (atom [])]
    ;; each run is a later pull: the Podcast Index cache has expired
    (reset! @#'bot/api-pi-urls {})
    (with-redefs-fn {#'bot/fetch-announce-queue! (fn [_ after] (filterv #(pos? (compare (get % "id") after)) entries))
                     #'bot/read-feed-at (fn [_ url _] (swap! reads conj url)
                                          (when-let [g (get feeds url)] {:guid g}))
                     #'relay/publish-to-relays! (or publish (fn [_ e] (swap! events conj e) {:ok? true :results []}))
                     #'bot/publish-mastodon! (fn [& _] (swap! masto inc) "status")
                     #'pi/feed-by-guid (fn [_ g] (when pi (pi g)))
                     #'bot/pause! (fn [ms] (swap! waits conj ms))}
      #(bot/announce-poll! c))
    {:events @events :reads @reads :mastodon @masto :waits @waits}))

(defn- fresh
  "A state whose announce cursor is a minute back, before the test's entries."
  []
  (atom {"recent" [] "announce_cursor" (ann/floor-ulid (- (System/currentTimeMillis) 60000))}))

(defn- tag [event k] (some #(when (= k (first %)) %) (:tags event)))

(deftest an-announced-boost-is-the-split-note-without-a-recipient
  (let [a (fresh)
        qid (bb/gen-ulid) bid (bb/gen-ulid)
        {[e :as events] :events m :mastodon} (run! (ctx a) [(entry qid bid "recipient_name" "Boostr")]
                                                   {show-url guid})]
    (is (= 1 (count events)))
    (is (nil? (tag e "recipient")) "no split is announced")
    (is (= "Test App" (second (tag e "app"))) "the key list's name, not the body's")
    (is (= (quot (ulid/ulid->timestamp qid) 1000) (:created-at e)))
    (is (re-find #"Great show" (:content e)))
    (is (= ["r" (str "https://tardbox.com/boost/" bid)] (tag e "r")))
    (is (zero? m) "never Mastodon")
    (is (nil? (get @a "feeds")) "never the feed memo")
    (is (= qid (get @a "announce_cursor")))
    (is (= 1 (count (get @a "announce_sent"))))
    (is (= "api" (get (some #(when (= (str "api:" bid) (get % "payment_hash")) %) (get @a "api_recent")) "source")))
    (testing "the next pull reads it again and passes it"
      (is (empty? (:events (run! (ctx a) [(entry qid bid)] {show-url guid})))))))

(deftest the-feed-must-be-the-one-its-guid-names
  (let [qid (bb/gen-ulid) bid (bb/gen-ulid)]
    (testing "the app's address names another feed: nothing posts"
      (let [a (fresh)
            {:keys [events]} (run! (ctx a) [(entry qid bid)] {show-url "0e2d5c79-0c1d-4ba1-9d3b-6e86a7f5e9a1"})]
        (is (empty? events))
        (is (= "feed-not-verified" (get (first (get @a "api_recent")) "skipped")))
        (is (= qid (get @a "announce_cursor")) "a skip moves the cursor")))
    (testing "the Podcast Index's address is used when the app's is wrong"
      (let [a (fresh)
            pi-url "https://pi.example/feed.xml"
            {:keys [events reads]} (run! (ctx a :pi-key "k" :pi-secret "s") [(entry qid bid)]
                                         {show-url "0e2d5c79-0c1d-4ba1-9d3b-6e86a7f5e9a1" pi-url guid}
                                         :pi (fn [g] (when (= guid g) {:url pi-url})))]
        (is (= 1 (count events)))
        (is (= pi-url (last reads)) "the note's feed read is the checked address")
        (is (nil? (get @a "feeds")) "the address is not remembered")))
    (testing "a boost that names only the album keeps no address"
      (let [a (fresh)
            album "https://album.example/feed.xml"
            album-guid "1f0e3c56-9a3b-4f0e-8b9c-2f3e4d5c6b7a"
            e (entry qid bid "feed_guid" nil "remote_feed_guid" album-guid)
            {:keys [events reads]} (run! (ctx a :pi-key "k" :pi-secret "s") [e]
                                         {album album-guid}
                                         :pi (fn [g] (when (= album-guid g) {:url album})))]
        (is (= 1 (count events)))
        (is (not-any? #{show-url} reads) "the app's address is never read")))))

(deftest one-boost-by-split-and-by-api-is-one-note
  (testing "the split payment first: the announced boost is a duplicate"
    (let [a (fresh)
          published (atom 0)
          b (bg/normalize {"action" "boost" "uuid" "G-1" "value_msat_total" 100000 "app_name" "Their App"
                           "guid" guid "message" "Great show" "podcast" "A Show"})]
      (with-redefs-fn {#'relay/publish-to-relays! (fn [_ _] (swap! published inc) {:ok? true :results []})
                       #'bot/read-feed-at (fn [& _] nil)
                       #'bot/store-boost! (fn [_ _] {:id (bb/gen-ulid) :url "https://tardbox.com/boost/x"})}
        #(reset! a (bot/publish-boost! (ctx a :mastodon-url nil) @a
                                       {:payment-hash "split-1" :boostagram b :received-msat 1000
                                        :settled-at (quot (System/currentTimeMillis) 1000)})))
      (is (= 1 @published))
      (let [{:keys [events]} (run! (ctx a) [(entry (bb/gen-ulid) (bb/gen-ulid) "group" " g-1")] {show-url guid})]
        (is (empty? events))
        (is (some #(= "duplicate" (get % "skipped")) (get @a "api_recent"))))))
  (testing "the announced boost first: the split payment is the duplicate"
    (let [a (fresh)]
      (is (= 1 (count (:events (run! (ctx a) [(entry (bb/gen-ulid) (bb/gen-ulid))] {show-url guid})))))
      (let [published (atom 0)
            b (bg/normalize {"action" "boost" "uuid" "g-1" "value_msat_total" 100000 "app_name" "Their App"
                             "guid" guid "message" "Great show" "name" "Boostr"})]
        (with-redefs-fn {#'relay/publish-to-relays! (fn [_ _] (swap! published inc) {:ok? true :results []})
                         #'bot/read-feed-at (fn [& _] nil)
                         #'bot/store-boost! (fn [_ _] {:id (bb/gen-ulid) :url "https://tardbox.com/boost/y"})}
          #(bot/publish-boost! (ctx a :mastodon-url nil) @a
                               {:payment-hash "split-2" :boostagram b :received-msat 1000
                                :settled-at (quot (System/currentTimeMillis) 1000)}))
        (is (zero? @published)))))
  (testing "the same uuid announced twice (across a tardbox redeploy) is one note"
    (let [a (fresh)
          {:keys [events]} (run! (ctx a) [(entry (bb/gen-ulid) (bb/gen-ulid)) (entry (bb/gen-ulid) (bb/gen-ulid))]
                                 {show-url guid})]
      (is (= 1 (count events))))))

(deftest a-failed-publish-holds-the-announce-cursor
  (let [a (fresh)
        q1 (bb/gen-ulid) b1 (bb/gen-ulid)
        q2 (bb/gen-ulid) b2 (bb/gen-ulid)
        entries [(entry q1 b1 "group" "g-a") (entry q2 b2 "group" "g-b")]]
    (run! (ctx a) entries {show-url guid}
          :publish (fn [_ _] {:ok? false :results []}))
    (is (neg? (compare (get @a "announce_cursor") q1)) "still before the first entry")
    (is (empty? (get @a "announce_sent")))
    (let [{:keys [events]} (run! (ctx a) entries {show-url guid})]
      (is (= 2 (count events)) "both go out on the next pull")
      (is (= q2 (get @a "announce_cursor"))))))

(deftest announced-notes-are-paced
  (let [now (System/currentTimeMillis)]
    (testing "three seconds after the last"
      (let [a (doto (fresh) (swap! assoc "announce_sent" [(- now 1000)]))
            {:keys [events waits]} (run! (ctx a) [(entry (bb/gen-ulid) (bb/gen-ulid))] {show-url guid})]
        (is (= 1 (count events)))
        (is (< 1500 (first waits) 2001))))
    (testing "200 in the hour: the entry waits in the queue"
      (let [a (doto (fresh) (swap! assoc "announce_sent" (vec (repeat 200 (- now 60000)))))
            start (get @a "announce_cursor")
            qid (bb/gen-ulid)
            {:keys [events]} (run! (ctx a) [(entry qid (bb/gen-ulid))] {show-url guid})]
        (is (empty? events))
        (is (= start (get @a "announce_cursor")) "the cursor stays before it")))))

(deftest a-dry-run-posts-nothing-and-reads-each-entry-once
  (let [a (fresh)
        bid (bb/gen-ulid)
        e (entry (bb/gen-ulid) bid)
        first-run (run! (ctx a :dry-run? true) [e] {show-url guid})]
    (is (empty? (:events first-run)))
    (is (zero? (:mastodon first-run)))
    (is (= "dry-run" (get (some #(when (= (str "api:" bid) (get % "payment_hash")) %) (get @a "api_recent")) "skipped")))
    (is (empty? (:reads (run! (ctx a :dry-run? true) [e] {show-url guid}))) "not read again")))

(deftest the-queue-is-boostr-bots-alone
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Boostr_Bot alone"
                        (bot/check-announce! {:announce-queue? true :announce-token "t" :feed-lookup? true
                                              :recipient-names #{"msp 2.0"}})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"BBN_ANNOUNCE_TOKEN"
                        (bot/check-announce! {:announce-queue? true :feed-lookup? true})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"BBN_FEED_LOOKUP"
                        (bot/check-announce! {:announce-queue? true :announce-token "t" :feed-lookup? false})))
  (is (nil? (bot/check-announce! {:announce-queue? false :recipient-names #{"msp 2.0"}}))))

(deftest the-first-pull-starts-now
  (let [a (atom {"recent" []})
        old (ann/floor-ulid (- (System/currentTimeMillis) (* 10 60 1000)))
        old-entry (assoc (entry (bb/gen-ulid) (bb/gen-ulid)) "id" (str (subs old 0 25) "1"))
        {:keys [events]} (run! (ctx a) [old-entry] {show-url guid})]
    (is (empty? events) "nothing queued ten minutes before the bot took the queue")
    (is (ann/ulid? (get @a "announce_cursor")))))

(deftest an-unreadable-feed-is-tried-again
  (let [a (fresh)
        q1 (bb/gen-ulid) b1 (bb/gen-ulid)
        q2 (bb/gen-ulid) b2 (bb/gen-ulid)
        entries [(entry q1 b1 "group" "g-a") (entry q2 b2 "group" "g-b" "feed_guid" "1f0e3c56-9a3b-4f0e-8b9c-2f3e4d5c6b7a"
                                                    "url" "https://other.example/feed.xml")]
        first-run (run! (ctx a) entries {"https://other.example/feed.xml" "1f0e3c56-9a3b-4f0e-8b9c-2f3e4d5c6b7a"})]
    (is (= 1 (count (:events first-run))) "the entry behind it is not held up")
    (is (= q2 (get @a "announce_cursor")) "the cursor moves on")
    (is (contains? (get @a "announce_retry") q1) "it waits in the retry list")
    (is (nil? (get (get (#'bot/seen-index @a) (str "api:" b1)) "skipped")) "and is not decided")
    (testing "the feed answers on a later pull, after the queue stopped listing it"
      (let [{:keys [events]} (run! (ctx a) [] {show-url guid})]
        (is (= 1 (count events)))
        (is (nil? (get @a "announce_retry")))))))

(deftest an-unreadable-feed-is-given-up-after-half-an-hour
  (let [a (fresh)
        old (ann/floor-ulid (- (System/currentTimeMillis) ann/retry-ms 1000))
        bid (bb/gen-ulid)
        e (entry old bid)]
    (swap! a assoc "announce_retry" {old e})
    (let [{:keys [events]} (run! (ctx a) [] {})]
      (is (empty? events))
      (is (nil? (get @a "announce_retry")))
      (is (= "feed-unreadable" (get (get (#'bot/seen-index @a) (str "api:" bid)) "skipped"))))))

(deftest a-publish-that-throws-is-tried-again
  (let [a (fresh)
        q1 (bb/gen-ulid) b1 (bb/gen-ulid)
        q2 (bb/gen-ulid) b2 (bb/gen-ulid)
        entries [(entry q1 b1 "group" "g-a") (entry q2 b2 "group" "g-b")]
        calls (atom 0)
        events (atom [])
        publish (fn [_ e]
                  (when (= 1 (swap! calls inc)) (throw (RuntimeException. "boom")))
                  (swap! events conj e)
                  {:ok? true :results []})]
    (run! (ctx a) entries {show-url guid} :publish publish)
    (is (= 1 (count @events)) "the next entry still goes out")
    (is (= q2 (get @a "announce_cursor")))
    (is (contains? (get @a "announce_retry") q1))
    (run! (ctx a) [] {show-url guid} :publish publish)
    (is (= 2 (count @events)) "the failed one goes out on the next pull")
    (is (nil? (get @a "announce_retry")))))

(deftest a-podcast-index-that-gives-no-address-is-asked-again
  ;; it answers nil for a timeout as for a miss, so the app's wrong address
  ;; is not yet a definite no
  (let [a (fresh)
        qid (bb/gen-ulid) bid (bb/gen-ulid)
        pi-url "https://pi.example/feed.xml"
        feeds {show-url "0e2d5c79-0c1d-4ba1-9d3b-6e86a7f5e9a1" pi-url guid}
        c (ctx a :pi-key "k" :pi-secret "s")]
    (is (empty? (:events (run! c [(entry qid bid)] feeds :pi (constantly nil)))))
    (is (contains? (get @a "announce_retry") qid))
    (is (= 1 (count (:events (run! c [] feeds :pi (fn [g] (when (= guid g) {:url pi-url})))))))
    (is (nil? (get @a "announce_retry")))
    (testing "given up as not verified, since a feed was read"
      (let [a (fresh)
            old (ann/floor-ulid (- (System/currentTimeMillis) ann/retry-ms 1000))
            bid (bb/gen-ulid)]
        (swap! a assoc "announce_retry" {old (entry old bid)})
        (run! (ctx a :pi-key "k" :pi-secret "s") [] feeds :pi (constantly nil))
        (is (= "feed-not-verified" (get (get (#'bot/seen-index @a) (str "api:" bid)) "skipped")))))))

(deftest nothing-to-ask-is-a-definite-no
  (let [a (fresh)
        qid (bb/gen-ulid) bid (bb/gen-ulid)]
    (run! (ctx a) [(entry qid bid "url" nil)] {})
    (is (nil? (get @a "announce_retry")) "no address, no memo, no Podcast Index: nothing can answer later")
    (is (= "feed-not-verified" (get (get (#'bot/seen-index @a) (str "api:" bid)) "skipped")))))

(deftest an-announced-boost-kept-off-nostr-is-never-posted
  (let [a (fresh)
        off (entry (bb/gen-ulid) (bb/gen-ulid) "nostr" false)
        on (entry (bb/gen-ulid) (bb/gen-ulid) "group" "g-2")
        feeds {show-url guid}
        {:keys [events]} (run! (ctx a) [off on] feeds)]
    (is (= 1 (count events)) "the boost behind it still goes out")
    (is (some #(= ["r" (get on "url")] %) (:tags (first events))))
    (testing "and it is handled: the next pull does not read it again"
      (is (= "off-nostr" (get (get (#'bot/seen-index @a) (str "api:" (get off "boost_id"))) "skipped")))
      (is (empty? (:events (run! (ctx a) [off on] feeds)))))))
