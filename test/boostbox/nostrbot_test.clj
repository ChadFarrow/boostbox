(ns boostbox.nostrbot-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [boostbox.boostagram :as bg]
            [boostbox.forward :as fwd]
            [boostbox.nostrbot :as bot]
            [boostbox.podcastindex]
            [boostbox.nostr :as nostr]
            [boostbox.nwc :as nwc]
            [boostbox.relay :as relay]
            [boostbox.mastodon :as mastodon]
            [boostbox.banner :as banner]
            [boostbox.safefetch :as sf]
            [boostbox.zaps :as zaps]
            [com.brunobonacci.mulog.core :as mulog-core]
            [jsonista.core :as json]))

(def seckey (nostr/hex->bytes (apply str (repeat 64 "9"))))

(defn- mem-state-io
  "An in-memory stand-in for the FS/S3 state store."
  [a]
  {:read #(deref a) :write #(reset! a %)})

(defn- ctx [a & {:as overrides}]
  (merge {:state-io (mem-state-io a)
          :seckey seckey
          :relays ["wss://relay.example"]
          :dry-run? false
          :min-sats 0
          :boostbox-url "https://tardbox.com"
          :boostbox-api-key "test-key"
          :boost-link-origins ["https://tardbox.com"]}
         overrides))

(defn- boost [hash settled-at]
  {:payment-hash hash
   :settled-at settled-at
   :received-msat 21000
   :boostagram (bg/normalize
                {"action" "boost"
                 "podcast" "Podcasting 2.0"
                 "guid" "c90e609a-df1e-596a-bd5e-57bcc8aad6cc"
                 "message" "hi"
                 "value_msat_total" 2100000})})

;; ~~~~~~~~~~~~~~~~~~~ State bookkeeping ~~~~~~~~~~~~~~~~~~~

(deftest remembering-is-bounded-and-deduplicated
  (let [remember #'bot/remember
        seen-index #'bot/seen-index]
    (testing "re-remembering a hash replaces rather than duplicates it"
      (let [s (-> {"recent" []}
                  (remember {"payment_hash" "a" "boost_id" "1"})
                  (remember {"payment_hash" "a" "boost_id" "1" "event_id" "e"}))]
        (is (= 1 (count (get s "recent"))))
        (is (= "e" (get (get (seen-index s) "a") "event_id")))))
    (testing "the recent list is capped so state cannot grow without bound"
      (let [s (reduce (fn [s i] (remember s {"payment_hash" (str i)}))
                      {"recent" []}
                      (range (+ 50 bot/max-recent)))]
        (is (= bot/max-recent (count (get s "recent"))))
        (is (nil? (get (seen-index s) "0")) "oldest entries are dropped")
        (is (some? (get (seen-index s) (str (dec (+ 50 bot/max-recent)))))
            "newest are kept")))))

;; ~~~~~~~~~~~~~~~~~~~ The poll loop ~~~~~~~~~~~~~~~~~~~

(deftest poll-publishes-and-advances-the-cursor
  (let [a (atom {"cursor" nil "recent" []})
        posted (atom [])
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1 ::tx2])
                  nwc/transaction->boost {::tx1 (boost "h1" 100) ::tx2 (boost "h2" 200)}
                  bot/store-boost! (fn [_ payload]
                                     (swap! posted conj payload)
                                     {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ event]
                                             (swap! published conj event)
                                             {:ok? true :results []})]
      (bot/poll-once! (ctx a) ::session)
      (is (= 2 (count @posted)) "both boosts stored in BoostBox")
      (is (= 2 (count @published)) "both notes published")
      (is (= 200 (get @a "cursor")) "cursor advances to the newest processed boost")
      (testing "the published note is a valid, tagged kind:1 event"
        (let [e (first @published)]
          (is (= 1 (:kind e)))
          (is (nostr/verify-event? e))
          (is (some #(= ["k" "podcast:guid"] %) (:tags e)))
          (is (some #(= ["r" "https://tardbox.com/boost/01K9"] %) (:tags e))))))))

(deftest a-failed-publish-holds-the-cursor-back
  (let [a (atom {"cursor" 50 "recent" []})
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1 ::tx2])
                  nwc/transaction->boost {::tx1 (boost "h1" 100) ::tx2 (boost "h2" 200)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ _]
                                             (swap! published conj :attempt)
                                             {:ok? false :results [{:ok? false}]})]
      (bot/poll-once! (ctx a) ::session)
      (is (= 50 (get @a "cursor"))
          "cursor must not advance past a boost that was never published")
      (is (= 1 (count @published))
          "processing stops at the first failure instead of racing ahead")
      (testing "the BoostBox record is remembered so a retry does not create a second one"
        (let [entry (first (get @a "recent"))]
          (is (= "01K9" (get entry "boost_id")))
          (is (nil? (get entry "event_id"))))))))

(deftest a-retry-reuses-the-existing-boostbox-record
  (let [a (atom {"cursor" 50
                 "recent" [{"payment_hash" "h1"
                            "boost_id" "01K9"
                            "url" "https://tardbox.com/boost/01K9"}]})
        posted (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ p] (swap! posted conj p) {:id "NEW" :url "new"})
                  relay/publish-to-relays! (fn [_ _] {:ok? true :results []})]
      (bot/poll-once! (ctx a) ::session)
      (is (empty? @posted) "no second POST /boost for a payment already stored")
      (is (= 100 (get @a "cursor"))))))

(deftest an-already-published-boost-is-skipped
  (let [a (atom {"cursor" 50
                 "recent" [{"payment_hash" "h1" "boost_id" "01K9"
                            "url" "u" "event_id" "abc"}]})
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] (throw (AssertionError. "must not store again")))
                  relay/publish-to-relays! (fn [_ _] (swap! published conj :x) {:ok? true})]
      (bot/poll-once! (ctx a) ::session)
      (is (empty? @published) "de-duplicated by payment hash"))))

(deftest dry-run-publishes-nothing
  (let [a (atom {"cursor" nil "recent" []})
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "u"})
                  relay/publish-to-relays! (fn [_ _] (swap! published conj :x) {:ok? true})]
      (bot/poll-once! (ctx a :dry-run? true) ::session)
      (is (empty? @published) "dry run must not touch the relays"))))

(deftest below-threshold-boosts-are-skipped-but-remembered
  (let [a (atom {"cursor" nil "recent" []})
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "u"})
                  relay/publish-to-relays! (fn [_ _] (swap! published conj :x) {:ok? true})]
      ;; the boost is 2100 sats
      (bot/poll-once! (ctx a :min-sats 5000) ::session)
      (is (empty? @published))
      (is (= "below-threshold" (get (first (get @a "recent")) "skipped"))
          "remembered so it is not re-examined every poll"))))

;; ~~~~~~~~~~~~~~~~~~~ Profile ~~~~~~~~~~~~~~~~~~~

(deftest relay-list-is-nip65-kind-10002
  (with-redefs [relay/publish-to-relays! (fn [_ _] {:ok? true :results []})]
    (let [e (bot/publish-relay-list! {:seckey seckey
                                      :relays ["wss://relay.damus.io" "wss://nos.lol"]
                                      :dry-run? false})]
      (is (= 10002 (:kind e)))
      (is (= "" (:content e)) "NIP-65 carries everything in tags")
      (is (nostr/verify-event? e))
      (testing "each relay is declared write-only, which is what the bot does"
        (is (= [["r" "wss://relay.damus.io" "write"]
                ["r" "wss://nos.lol" "write"]]
               (:tags e))))
      (testing "the wallet relay is never in the list -- it is a credential"
        (is (not (some #(str/includes? (str %) "getalby") (:tags e))))))))

(deftest profile-event-is-kind-0-json-content
  (with-redefs [relay/publish-to-relays! (fn [_ _] {:ok? true :results []})]
    (let [e (bot/publish-profile!
             {:seckey seckey
              :relays ["wss://relay.example"]
              :dry-run? false
              :profile {:name "boostbot" :display_name "BoostBot"
                        :about nil :lud16 "boostbot@getalby.com"}})]
      (is (= 0 (:kind e)))
      (is (nostr/verify-event? e))
      (testing "content is a JSON string, with blank fields omitted"
        (is (= "{\"name\":\"boostbot\",\"display_name\":\"BoostBot\",\"lud16\":\"boostbot@getalby.com\"}"
               (:content e)))))))

;; ~~~~~~~~~~~~~~~~~~~ First-run safety ~~~~~~~~~~~~~~~~~~~

;; A backfill publishes months of boosts in one sitting. Stamped "now", 289 of
;; them landed in followers' feeds at once; stamped when they were paid, they
;; slot into the bot's history in order.
(deftest a-note-carries-the-time-the-boost-was-paid
  (let [b (:boostagram (boost "h1" 0))
        now (quot (System/currentTimeMillis) 1000)
        note (fn [opts] (bot/build-note (ctx (atom {})) b (merge {:boost-url "u" :received-msat 21000} opts)))]
    (testing "an old payment keeps its own time"
      (let [e (note {:settled-at 1770336000})]
        (is (= 1770336000 (:created-at e)))
        (is (nostr/verify-event? e) "the id and signature cover the backdated time")))
    (testing "no payment time means now"
      (is (<= now (:created-at (note {})) (+ now 5))))
    (testing "a wallet clock ahead of ours never dates a note in the future, which relays refuse"
      (is (<= (:created-at (note {:settled-at (+ now 86400)})) (+ now 5))))))

(deftest a-bot-with-its-own-name-signs-its-banner-with-it
  (let [b (bg/normalize {"action" "boost" "podcast" "Some Album" "value_msat_total" 21000})
        tags-of (fn [client-name]
                  (let [e (bot/build-note (ctx (atom {}) :client-name client-name :feed-lookup? false)
                                          b {:boost-url "u" :received-msat 21000})]
                    {:content (:content e)
                     :client (some #(when (= "client" (first %)) (second %)) (:tags e))}))]
    (let [{:keys [content client]} (tags-of "MSP 2.0")]
      (is (= "MSP 2.0" client))
      (is (clojure.string/includes? content "&by=MSP+2.0") "the picture names the account the tag names"))
    (is (not (clojure.string/includes? (:content (tags-of bg/default-client-name)) "by="))
        "the default bot's banner URL is unchanged")))

(deftest a-music-show-boost-shows-the-albums-cover-and-names-its-artist
  ;; The show's feed describes the show. The song, its cover and its artist
  ;; are in the album the remote item points at, which the bot reads anyway.
  (let [person (fn [c] {:npub (str "npub-" c) :pubkey (apply str (repeat 64 c))})
        b (bg/normalize {"action" "boost" "podcast" "Homegrown Hits" "value_msat_total" 21000})
        note (fn [host remote]
               (bot/build-note (ctx (atom {}) :feed-lookup? false) b
                               {:boost-url "u" :received-msat 21000 :feed-ctx host :remote-ctx remote}))
        p-tags (fn [e] (vec (for [[k v] (:tags e) :when (= "p" k)] v)))
        host {:art "https://show.example/cover.png" :npubs [(person "a") (person "b")]}
        album {:art "https://album.example/cover.png" :npubs [(person "c") (person "a")]}]
    (let [e (note host album)]
      (is (clojure.string/includes? (:content e) "art=https%3A%2F%2Falbum.example%2Fcover.png")
          "the banner shows the album that was boosted, not the show")
      (is (= [(apply str (repeat 64 "c")) (apply str (repeat 64 "a")) (apply str (repeat 64 "b"))]
             (p-tags e))
          "the artist first, then the show's people, each once"))
    (let [tags (p-tags (note {:npubs (mapv person ["a" "b" "d" "e"])} album))]
      (is (= 4 (count tags)) "still no more than one feed may name")
      (is (= (apply str (repeat 64 "c")) (first tags)) "and the artist survives the cap"))
    (is (clojure.string/includes? (:content (note host nil)) "art=https%3A%2F%2Fshow.example%2Fcover.png")
        "with no album read, the show's cover as before")))

(deftest first-run-sets-a-watermark-instead-of-replaying-history
  (let [a (atom {"cursor" nil "recent" []})
        asked (atom nil)
        now (quot (System/currentTimeMillis) 1000)]
    (with-redefs [nwc/list-transactions! (fn [_ opts] (reset! asked opts) [])
                  bot/store-boost! (fn [_ _] (throw (AssertionError. "should not run")))
                  relay/publish-to-relays! (fn [_ _] (throw (AssertionError. "should not run")))]
      (bot/poll-once! (ctx a) ::session)
      (is (>= (:from @asked) now)
          "the first poll starts from now, not from the beginning of wallet history")
      (is (some? (get @a "cursor")) "the watermark is persisted immediately")))

  (testing "BBN_BACKFILL_SEC deliberately reaches back"
    (let [a (atom {"cursor" nil "recent" []})
          asked (atom nil)
          now (quot (System/currentTimeMillis) 1000)]
      (with-redefs [nwc/list-transactions! (fn [_ opts] (reset! asked opts) [])]
        (bot/poll-once! (ctx a :backfill-sec 3600) ::session)
        (is (<= (:from @asked) (- now 3599)))))))

;; ~~~~~~~~~~~~~~~~~~~ Regressions ~~~~~~~~~~~~~~~~~~~

(deftest a-published-note-is-not-republished-after-a-later-boost-fails
  (let [a (atom {"cursor" 50 "recent" []})
        published (atom [])
        stores (atom 0)]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1 ::tx2])
                  nwc/transaction->boost {::tx1 (boost "h1" 100) ::tx2 (boost "h2" 200)}
                  ;; h1 stores fine; BoostBox is down by the time h2 is tried,
                  ;; so h2 throws *before* it can persist anything
                  bot/store-boost! (fn [_ _]
                                     (when (pos? @stores)
                                       (throw (ex-info "BoostBox is down" {})))
                                     (swap! stores inc)
                                     {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ e]
                                             (swap! published conj (:id e))
                                             {:ok? true :results []})]
      (bot/poll-once! (ctx a) ::session)
      (is (= 1 (count @published)) "h1 published, h2 never got as far as a note")
      (is (some? (get (first (get @a "recent")) "event_id"))
          "h1's event_id is persisted, not just returned in memory")

      (testing "the next poll must not mint a second note for h1"
        (bot/poll-once! (ctx a) ::session)
        (is (= 1 (count @published))
            "h1 is recognised as already published rather than republished")))))

(deftest a-full-transaction-page-is-followed-by-the-next
  (let [a (atom {"cursor" 50 "recent" []})
        offsets (atom [])]
    (with-redefs [nwc/list-transactions!
                  (fn [_ {:keys [offset limit]}]
                    (swap! offsets conj offset)
                    (if (zero? offset)
                      (vec (repeat limit {"settled_at" 100}))
                      [{"settled_at" 300}]))
                  nwc/transaction->boost (constantly nil)]
      (bot/poll-once! (ctx a) ::session)
      (is (= [0 bot/transactions-page-size] @offsets)
          "a page that came back full may have older transactions behind it")
      (is (= 300 (get @a "cursor"))
          "a window of ordinary payments still advances the cursor, or it would
           pin forever and the paging walk would grow on every poll"))))

(deftest min-sats-is-measured-against-what-actually-arrived
  (let [a (atom {"cursor" nil "recent" []})
        published (atom [])
        b (-> (boost "h1" 100)
              (update :boostagram dissoc :value-msat-total)
              (assoc :received-msat 50000000))]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 b}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "u"})
                  relay/publish-to-relays! (fn [_ _]
                                             (swap! published conj :x)
                                             {:ok? true :results []})]
      (bot/poll-once! (ctx a :min-sats 1000) ::session)
      (is (= 1 (count @published))
          "a 50,000 sat boost whose TLV omits value_msat_total is not below a
           1,000 sat threshold"))))

;; ~~~~~~~~~~~~~~~~~~~ Boost links (LNURL payments) ~~~~~~~~~~~~~~~~~~~

(def link-tx
  {"payment_hash" "hL" "amount" 10000 "settled_at" 300
   "description" "rss::payment::boost https://tardbox.com/boost/01LINKED hello"})

(def linked-metadata
  {"action" "boost" "feed_title" "LNURL Testing Podcast"
   "item_title" "Episode 3" "feed_guid" "9fe51a32-e08d-5ab7-9540-22a25c6bc2bf"
   "item_guid" "c4dac22d-173f-4442-9b3b-5d89b20b26e6"
   "sender_name" "ChadF" "message" "hi" "value_msat_total" 100000})

(deftest a-boost-link-supplies-the-metadata-an-lnurl-payment-cannot-carry
  (with-redefs [bot/fetch-boost-metadata! (fn [_] linked-metadata)]
    (let [b (bot/tx->boost! (ctx (atom {})) link-tx)]
      (is (some? (:boostagram b)) "an LNURL payment with no TLV is still publishable")
      (is (= "https://tardbox.com/boost/01LINKED" (:boost-url b)))
      (is (= "01LINKED" (:boost-id b)))
      (is (= "9fe51a32-e08d-5ab7-9540-22a25c6bc2bf" (-> b :boostagram :feed-guid))
          "so the note can still carry NIP-73 tags"))))

(deftest a-linked-boost-carries-the-metadata-the-link-returned
  (with-redefs [bot/fetch-boost-metadata! (fn [_] linked-metadata)]
    (is (= linked-metadata (:link-metadata (bot/tx->boost! (ctx (atom {})) link-tx))))))

(deftest a-linked-boost-is-never-stored-twice
  (let [a (atom {"cursor" 50 "recent" []})
        posted (atom [])
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [link-tx])
                  bot/fetch-boost-metadata! (fn [_] linked-metadata)
                  bot/store-boost! (fn [_ p] (swap! posted conj p) {:id "NEW" :url "NEW"})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})]
      (bot/poll-once! (ctx a) ::session)
      (is (empty? @posted)
          "the record already exists at the linked URL; POSTing would mint a duplicate")
      (is (= 1 (count @published)))
      (testing "and the note points at the existing record, not a new one"
        (is (some #(= ["r" "https://tardbox.com/boost/01LINKED"] %) (:tags (first @published)))))
      (is (= "01LINKED" (get (first (get @a "recent")) "boost_id"))))))

(deftest an-unlisted-origin-is-not-fetched-when-origins-are-named
  (let [fetched (atom [])]
    (with-redefs [bot/fetch-boost-metadata! (fn [u] (swap! fetched conj u) nil)]
      (is (nil? (:boostagram (bot/tx->boost! (ctx (atom {}))
                                             {"payment_hash" "x" "amount" 1000
                                              "description" "rss::payment::boost https://evil.example/y hi"}))))
      (is (empty? @fetched)
          "the fixture names tardbox explicitly, so nothing else is requested"))))

(deftest with-no-origins-named-another-boostbox-still-works
  (with-redefs [bot/fetch-boost-metadata! (fn [_] linked-metadata)]
    (let [c (assoc (ctx (atom {})) :boost-link-origins nil)
          b (bot/tx->boost! c {"payment_hash" "y" "amount" 10000 "settled_at" 5
                               "description" "rss::payment::boost https://boostbox.someapp.com/boost/01Z hi"})]
      (is (some? (:boostagram b)) "a podcaster cannot enumerate every app's BoostBox in advance")
      (is (= "https://boostbox.someapp.com/boost/01Z" (:boost-url b))))))

(deftest the-address-behind-a-link-is-what-is-actually-checked
  (testing "public names resolve and are allowed"
    (is (bot/fetchable-url? "https://tardbox.com/boost/01ABC")))
  (testing "anything that resolves into private space is refused, however it is spelled"
    (doseq [u ["https://localhost/x"
               "https://127.0.0.1/x"
               "https://169.254.169.254/latest/meta-data/"
               "https://10.0.0.5/x"
               "https://192.168.1.1/x"
               "https://172.16.0.1/x"
               "https://[::1]/x"
               "https://0.0.0.0/x"]]
      (is (not (bot/fetchable-url? u)) u)))
  (testing "plaintext and unresolvable hosts are refused"
    (is (not (bot/fetchable-url? "http://tardbox.com/x")))
    (is (not (bot/fetchable-url? "https://no-such-host.invalid/x")))
    (is (not (bot/fetchable-url? "not-a-url")))))

(deftest a-refused-address-is-never-contacted
  (testing "the check and the connection use one resolution, so there is no
            window for DNS to answer differently the second time"
    (doseq [u ["https://169.254.169.254/latest/meta-data/"
               "https://127.0.0.1/x"
               "https://10.0.0.5/x"
               "http://tardbox.com/boost/01ABC"
               "https://no-such-host.invalid/x"]]
      (is (nil? (bot/fetch-boost-metadata! u)) u))))

(deftest a-transaction-that-publishes-nothing-still-says-why
  (testing "an ordinary payment is a skip carrying the hash the wallet shows"
    (let [r (bot/tx->boost! (ctx (atom {})) {"payment_hash" "hP" "amount" 1000})]
      (is (nil? (:boostagram r)))
      (is (= :no-boostagram (:skip r)))
      (is (= "hP" (:payment-hash r))
          "so a boost that went missing is findable in the logs by the same id")))

  (testing "a TLV that would not decode is a defect, and reads as one"
    (let [r (bot/tx->boost! (ctx (atom {}))
                            {"payment_hash" "hD" "amount" 1000
                             "metadata" {"tlv_records" [{"type" 7629169 "value" "zzzz"}]}})]
      (is (= :tlv-unreadable (:skip r)))
      (is (= "hD" (:payment-hash r)))))

  (testing "a boost link that yields nothing says so, rather than passing as an ordinary payment"
    (with-redefs [bot/fetch-boost-metadata! (fn [_] nil)]
      (let [r (bot/tx->boost! (ctx (atom {})) link-tx)]
        (is (= :boost-link-unreadable (:skip r))
            "the lightning-address path is the common one; this cannot be a silent count")
        (is (= "https://tardbox.com/boost/01LINKED" (:url r)))
        (is (= "hL" (:payment-hash r))))))

  (testing "a boost link to a stream is a stream"
    (with-redefs [bot/fetch-boost-metadata! (fn [_] (assoc linked-metadata "action" "stream"))]
      (let [r (bot/tx->boost! (ctx (atom {})) link-tx)]
        (is (= :not-a-boost (:skip r)))
        (is (= "stream" (:action r))))))

  (testing "an unreadable TLV keeps its own reason when a link beside it fails too"
    (with-redefs [bot/fetch-boost-metadata! (fn [_] nil)]
      (let [r (bot/tx->boost! (ctx (atom {}))
                              (assoc link-tx "metadata"
                                     {"tlv_records" [{"type" 7629169 "value" "zzzz"}]}))]
        (is (= :tlv-unreadable (:skip r)) "the defect is the TLV; the link is incidental"))))

  (testing "every reason tx->boost! can give is a declared one"
    (with-redefs [bot/fetch-boost-metadata! (fn [_] nil)]
      (doseq [tx [{"payment_hash" "a"}
                  link-tx
                  {"metadata" {"tlv_records" [{"type" 7629169 "value" "zzzz"}]}}
                  {"metadata" {"boostagram" {"action" "stream"}}}]]
        (is (contains? bot/skip-reasons (:skip (bot/tx->boost! (ctx (atom {})) tx)))
            (pr-str tx))))))

(deftest an-unreadable-boost-link-is-read-again-for-ten-minutes
  ;; a tardbox deploy is two minutes of 502s; a boost paid in it used to be lost
  (let [now (quot (System/currentTimeMillis) 1000)
        recent (assoc link-tx "settled_at" (- now 30))
        later (boost "h2" (- now 10))
        a (atom {"cursor" (- now 100) "recent" []})
        link-up? (atom false)
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [recent ::later])
                  nwc/transaction->boost (fn [tx _] (when (= ::later tx) later))
                  bot/fetch-boost-metadata! (fn [_] (when @link-up? linked-metadata))
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})]
      (bot/poll-once! (ctx a) ::session)
      (is (= 1 (count @published)) "a later boost is not held up by the unreadable link")
      (is (= (- now 31) (get @a "cursor"))
          "the cursor stays just before the unreadable link, so the next poll reads it again")
      (reset! link-up? true)
      (bot/poll-once! (ctx a) ::session)
      (is (= 2 (count @published)) "once tardbox answers, the boost is published")
      (is (some #(= ["r" "https://tardbox.com/boost/01LINKED"] %) (:tags (second @published))))
      (is (= (- now 10) (get @a "cursor")) "and the cursor moves on")
      (bot/poll-once! (ctx a) ::session)
      (is (= 2 (count @published)) "the boost re-read on the way through is not published twice")))
  (testing "past ten minutes the payment is skipped, as before"
    (let [now (quot (System/currentTimeMillis) 1000)
          old (assoc link-tx "settled_at" (- now 601))
          a (atom {"cursor" (- now 700) "recent" []})]
      (with-redefs [nwc/list-transactions! (fn [_ _] [old])
                    bot/fetch-boost-metadata! (fn [_] nil)]
        (bot/poll-once! (ctx a) ::session)
        (is (= (- now 601) (get @a "cursor")))))))

(deftest a-boost-link-honours-the-recipient-and-action-filters
  (let [msp (ctx (atom {}) :actions #{"boost" "auto"} :recipient-names #{"msp 2.0"})]
    (testing "a linked boost to another recipient is that recipient's"
      (with-redefs [bot/fetch-boost-metadata! (fn [_] (assoc linked-metadata "name" "Another Show"))]
        (let [r (bot/tx->boost! msp link-tx)]
          (is (= :other-recipient (:skip r)))
          (is (= "hL" (:payment-hash r))))))
    (testing "a linked boost naming no recipient at all cannot be told apart, and says so"
      (with-redefs [bot/fetch-boost-metadata! (fn [_] linked-metadata)]
        (is (= :recipient-unnamed (:skip (bot/tx->boost! msp link-tx))))))
    (testing "a linked auto-boost on the named split publishes"
      (with-redefs [bot/fetch-boost-metadata!
                    (fn [_] (assoc linked-metadata "action" "auto" "name" "MSP 2.0"))]
        (is (some? (:boostagram (bot/tx->boost! msp link-tx))))))
    (testing "and the default bot still refuses it"
      (with-redefs [bot/fetch-boost-metadata!
                    (fn [_] (assoc linked-metadata "action" "auto" "name" "MSP 2.0"))]
        (is (= :not-a-boost (:skip (bot/tx->boost! (ctx (atom {})) link-tx))))))))

(def fountain-link-tx
  {"payment_hash" "hF" "amount" 1000 "settled_at" 1790595877
   "description" "https://fountain.fm/track/BK7VSc4cZ5KChQMcZ1uE?payment=fbMNWUbBpg51sCEQ4Wig"})

(def fountain-link-metadata
  "What fountain.fm's x-rss-payment answered for a real 100-sat boost on
   2026-09-28, the MSP split's leg: an address and no recipient name."
  {"id" "fbMNWUbBpg51sCEQ4Wig" "action" "BOOST" "split" 0.01
   "group" "R7rgk17X0gpYB1g5PQJN" "message" nil
   "link" "https://fountain.fm/track/BK7VSc4cZ5KChQMcZ1uE?payment=fbMNWUbBpg51sCEQ4Wig"
   "app_name" "Fountain" "sender_id" "HzsySSGguZSCUdahmev4"
   "sender_name" "chadf@fountain.fm"
   "sender_npub" "npub177fz5zkm87jdmf0we2nz7mm7uc2e7l64uzqrv6rvdrsg8qkrg7yqx0aaq7"
   "recipient_address" "chadf@getalby.com"
   "value_msat" 1000 "value_usd" 0.000831 "value_msat_total" 100000
   "timestamp" "2026-09-28T11:44:37.690Z" "position" 15
   "feed_guid" "565d0930-74bc-44ba-ab5d-da2f6c4b7b79" "feed_title" "Songs From The Seaside"
   "item_guid" "31561378-6997-4298-9baf-c1671ae6f42e" "item_title" "Penthouses & Pavements"
   "publisher_guid" "4d25f0dd-9270-4fb7-8aeb-ddd4a5213585" "publisher_title" "Longy"
   "remote_item_guid" nil "remote_feed_guid" nil "remote_publisher_guid" nil})

(def seaside-url "https://headstarts.uk/msp/longy/songs%20from%20the%20seaside/Songs_From_The_Seaside.xml")

(def seaside-recipients
  [{:name "longy" :address "longy@fountain.fm"}
   {:name "MSP 2.0" :address "chadf@getalby.com"}
   {:name "Podcastindex.org" :address "podcastindex@getalby.com"}
   {:name "nmnu" :address "nmnu@fountain.fm"}])

(defn- msp-ctx []
  (reset! @#'bot/link-feed-urls {})
  (ctx (atom {}) :actions #{"boost" "auto"} :recipient-names #{"msp 2.0"}
       :boost-link-origins nil :feed-lookup? true :pi-key "k" :pi-secret "s"))

(deftest a-fountain-boost-link-is-named-from-the-feed
  (let [asked (atom [])]
    (with-redefs [bot/fetch-boost-metadata! (fn [_] fountain-link-metadata)
                  boostbox.podcastindex/feed-by-guid
                  (fn [_ guid] (swap! asked conj guid) {:url seaside-url})
                  bot/read-feed-at (fn [_ url item]
                                     (when (and (= url seaside-url)
                                                (= item "31561378-6997-4298-9baf-c1671ae6f42e"))
                                       {:recipients seaside-recipients}))]
      (let [c (msp-ctx)
            r (bot/tx->boost! c fountain-link-tx)]
        (is (some? (:boostagram r)) "the MSP split's leg of a Fountain boost publishes")
        (is (= "MSP 2.0" (-> r :boostagram :recipient-name)))
        (is (= seaside-url (-> r :boostagram :url))
            "so publish-boost! reads the same feed and memoizes its address")
        (testing "MSP receives the name as a keysend would carry it"
          (is (= "MSP 2.0" (get (:link-metadata r) "recipient_name")))
          (is (= "MSP 2.0" (get (json/read-value (get (fwd/->record r) "tlv")) "name"))))
        (testing "the feed's address is looked up once per guid, not per payment"
          (bot/tx->boost! c (assoc fountain-link-tx "payment_hash" "hF2"))
          (is (= ["565d0930-74bc-44ba-ab5d-da2f6c4b7b79"] @asked)))))))

(deftest a-fountain-boost-on-a-listed-album-publishes-end-to-end
  (let [a (atom {"cursor" 50 "recent" []})
        published (atom [])
        posted (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [fountain-link-tx])
                  bot/fetch-boost-metadata! (fn [_] fountain-link-metadata)
                  boostbox.podcastindex/feed-by-guid (fn [_ _] {:url seaside-url})
                  bot/read-feed-at (fn [_ _ _] {:recipients seaside-recipients
                                                :publisher-guid "4d25f0dd-9270-4fb7-8aeb-ddd4a5213585"})
                  bot/store-boost! (fn [_ p] (swap! posted conj p) {:id "01NEW" :url "https://tardbox.com/boost/01NEW"})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})]
      (reset! @#'bot/link-feed-urls {})
      (bot/poll-once! (ctx a :actions #{"boost" "auto"} :recipient-names #{"msp 2.0"}
                           :boost-link-origins nil :feed-lookup? true :pi-key "k" :pi-secret "s"
                           :publish-feed-guids #{"4d25f0dd-9270-4fb7-8aeb-ddd4a5213585"})
                      ::session)
      (is (= 1 (count @published)) "Longy is listed, so the note goes out")
      (is (some #(= ["recipient" "MSP 2.0"] %) (:tags (first @published))))
      (is (= seaside-url (get-in @a ["feeds" "565d0930-74bc-44ba-ab5d-da2f6c4b7b79"]))
          "and the address the lookup found is memoized"))))

(deftest an-address-with-spaces-is-still-read
  (testing "the Podcast Index hands back headstarts.uk addresses with their spaces in"
    (let [fetched (atom [])
          xml (str "<rss><channel><podcast:value>"
                   "<podcast:valueRecipient name=\"longy\" address=\"longy@fountain.fm\" split=\"78\"/>"
                   "<podcast:valueRecipient name=\"MSP 2.0\" address=\"chadf@getalby.com\" split=\"1\"/>"
                   "</podcast:value></channel></rss>")]
      (with-redefs [bot/fetch-boost-metadata! (fn [_] fountain-link-metadata)
                    boostbox.podcastindex/feed-by-guid
                    (fn [_ _] {:url "https://headstarts.uk/msp/longy/songs from the seaside/Songs_From_The_Seaside.xml"})
                    boostbox.safefetch/fetchable-url? (fn [u] (try (java.net.URI. u) true (catch Exception _ false)))
                    boostbox.safefetch/fetch-pinned! (fn [u _] (swap! fetched conj u)
                                                       {:status 200 :body (.getBytes xml "UTF-8")})]
        (reset! @#'bot/feed-cache {})
        (let [r (bot/tx->boost! (msp-ctx) fountain-link-tx)]
          (is (= "MSP 2.0" (-> r :boostagram :recipient-name)))
          (is (= [seaside-url] @fetched) "fetched at its escaped address"))
        (testing "and remembered, escaped"
          (is (= seaside-url
                 (get-in (#'bot/remember-feed {} {:feed-guid "565d0930-74bc-44ba-ab5d-da2f6c4b7b79"
                                                  :url "https://headstarts.uk/msp/longy/songs from the seaside/Songs_From_The_Seaside.xml"})
                         ["feeds" "565d0930-74bc-44ba-ab5d-da2f6c4b7b79"]))))))))

(deftest a-recipient-the-feed-cannot-name-is-said-not-counted
  (testing "a feed that gives the address another name is that recipient's"
    (with-redefs [bot/fetch-boost-metadata! (fn [_] (assoc fountain-link-metadata
                                                           "recipient_address" "longy@fountain.fm"))
                  boostbox.podcastindex/feed-by-guid (fn [_ _] {:url seaside-url})
                  bot/read-feed-at (fn [_ _ _] {:recipients seaside-recipients})]
      (is (= :other-recipient (:skip (bot/tx->boost! (msp-ctx) fountain-link-tx))))))
  (testing "no feed to read: its own reason, narrated, carrying the address"
    (with-redefs [bot/fetch-boost-metadata! (fn [_] fountain-link-metadata)
                  boostbox.podcastindex/feed-by-guid (fn [_ _] nil)
                  bot/read-feed-at (fn [_ _ _] nil)]
      (let [r (bot/tx->boost! (msp-ctx) fountain-link-tx)]
        (is (= :recipient-unnamed (:skip r)))
        (is (= "chadf@getalby.com" (:recipient-address r)))
        (is (= "hF" (:payment-hash r)))
        (is (contains? bot/skip-reasons (:skip r)))
        (is (#'bot/narrate-skip? r)))))
  (testing "a name the payer sent is never looked up or overridden"
    (let [read? (atom false)]
      (with-redefs [bot/fetch-boost-metadata! (fn [_] (assoc fountain-link-metadata "name" "Someone"))
                    bot/read-feed-at (fn [_ _ _] (reset! read? true) {:recipients seaside-recipients})]
        (is (= :other-recipient (:skip (bot/tx->boost! (msp-ctx) fountain-link-tx))))
        (is (not @read?)))))
  (testing "a bot with no recipient filter never reads the feed for a name"
    (let [read? (atom false)]
      (with-redefs [bot/fetch-boost-metadata! (fn [_] fountain-link-metadata)
                    bot/read-feed-at (fn [_ _ _] (reset! read? true) nil)]
        (let [r (bot/tx->boost! (ctx (atom {}) :boost-link-origins nil) fountain-link-tx)]
          (is (some? (:boostagram r)))
          (is (nil? (-> r :boostagram :recipient-name)))
          (is (not @read?)))))))

(deftest the-built-in-relays-include-chads-catch-all
  ;; Chad keeps a copy of everything his bots publish on his own relay. It
  ;; takes writes only from allow-listed pubkeys, so a new bot key must be
  ;; added there too.
  (is (= ["wss://relay.fountain.fm" "wss://relay.primal.net" "wss://nos.lol" "wss://relay.damus.io" "wss://chadf.nostr1.com"]
         (#'bot/csv bot/default-relays))))

(deftest filter-env-vars-parse-to-case-folded-sets
  (let [folded #'bot/folded-set]
    (is (= #{"msp 2.0"} (folded "MSP 2.0")))
    (is (= #{"boost" "auto"} (folded " Boost , AUTO ")))
    (is (= #{} (folded "")))
    (is (= #{"msp 2.0 - music side project studio"}
           (bot/generator-set " MSP 2.0 - Music Side Project Studio "))
        "a generator keeps its spaces and hyphen; only a comma separates two")))

(deftest a-typo-in-the-album-list-stops-the-bot
  (let [guids #'bot/feed-guid-set]
    (is (= #{"c90e609a-df1e-596a-bd5e-57bcc8aad6cc" "917393e3-1b1e-5cef-ace4-edaa54e1f810"}
           (guids " C90E609A-DF1E-596A-BD5E-57BCC8AAD6CC , 917393e3-1b1e-5cef-ace4-edaa54e1f810")))
    (is (= #{} (guids "")) "no list means every album")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"c90e609a-df1e-596a-bd5e-57bcc8aad6c"
                          (guids "c90e609a-df1e-596a-bd5e-57bcc8aad6c"))
        "a guid one character short is refused, not silently matched against nothing")))

;; A wallet in many shows' splits gets a boostagram on nearly every payment,
;; about 2 KB each. relay.getalby.com passed a page of 20 (39 KB) and silently
;; dropped a page of 50 -- the request just timed out, on every poll.
(deftest transactions-are-read-in-pages-the-relay-will-carry
  (let [wallet (vec (for [i (range 25)] {"payment_hash" (str "h" i) "settled_at" (- 1000 i)}))
        limits (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ {:keys [limit offset]}]
                                           (swap! limits conj limit)
                                           (->> wallet (drop offset) (take limit) vec))]
      (is (= wallet (bot/fetch-transactions! ::session 0)) "paging still reaches everything")
      (is (every? #(<= % 10) @limits) (pr-str @limits)))))

(defn- paged-wallet
  "A fake list_transactions over `n` transactions, newest first."
  [n]
  (let [wallet (vec (for [i (range n)] {"payment_hash" (str "h" i) "settled_at" (- 100000 i)}))]
    [wallet (fn [_ {:keys [limit offset]}] (->> wallet (drop offset) (take limit) vec))]))

(def timed-out (ex-info "NWC request timed out" {:method "list_transactions" :timeout? true}))

;; relay.getalby.com stops answering after about sixty requests a minute. A
;; backfill walking hundreds of pages back to back hit it on the 61st, and a
;; poll that fails there restarts the same walk and hits it again, forever.
(deftest a-long-walk-is-paced-and-a-poll-is-not
  (let [pauses (atom [])]
    (testing "every page after the first waits its turn"
      (let [[wallet list-txs] (paged-wallet 25)]
        (with-redefs [nwc/list-transactions! list-txs
                      bot/pause! (fn [ms] (swap! pauses conj ms))]
          (is (= wallet (bot/fetch-transactions! ::session 0)))
          (is (= 2 (count @pauses)) "three pages, two gaps")
          (is (every? pos? @pauses)))))
    (testing "an ordinary poll reads one page and never waits"
      (reset! pauses [])
      (let [[_ list-txs] (paged-wallet 3)]
        (with-redefs [nwc/list-transactions! list-txs
                      bot/pause! (fn [ms] (swap! pauses conj ms))]
          (bot/fetch-transactions! ::session 0)
          (is (empty? @pauses)))))))

(deftest a-timed-out-page-is-waited-out-and-read-again
  (let [[wallet list-txs] (paged-wallet 25)
        calls (atom 0)
        pauses (atom [])]
    (with-redefs [nwc/list-transactions! (fn [s {:keys [offset] :as p}]
                                           (if (and (= 10 offset) (= 1 (swap! calls inc)))
                                             (throw timed-out)
                                             (list-txs s p)))
                  bot/pause! (fn [ms] (swap! pauses conj ms))]
      (is (= wallet (bot/fetch-transactions! ::session 0))
          "the walk finishes rather than failing the whole poll")
      (is (some #(>= % 30000) @pauses) "and it waited long enough for the limit to clear"))))

(deftest a-page-that-never-answers-still-fails-the-poll
  (let [attempts (atom 0)]
    (with-redefs [nwc/list-transactions! (fn [_ _] (swap! attempts inc) (throw timed-out))
                  bot/pause! (fn [_])]
      (is (thrown? clojure.lang.ExceptionInfo (bot/fetch-transactions! ::session 0))
          "loud, so the cursor holds and the next poll starts again")
      (is (< 1 @attempts 10) (str @attempts " attempts")))))

(deftest a-wallet-error-is-not-retried
  (let [attempts (atom 0)]
    (with-redefs [nwc/list-transactions! (fn [_ _] (swap! attempts inc)
                                           (throw (ex-info "NWC error: RESTRICTED" {:code "RESTRICTED"})))
                  bot/pause! (fn [_])]
      (is (thrown? clojure.lang.ExceptionInfo (bot/fetch-transactions! ::session 0)))
      (is (= 1 @attempts) "a refusal will not change by asking again"))))

(deftest only-the-skips-worth-finding-are-narrated
  (let [narrate? #'bot/narrate-skip?]
    (testing "an ordinary payment and a stream are constant traffic, so only counted"
      (is (not (narrate? {:skip :no-boostagram})))
      (is (not (narrate? {:skip :not-a-boost :action "stream"})))
      (is (not (narrate? {:skip :other-recipient}))
          "on a shared wallet every other split is another recipient's"))
    (testing "a defect, a dead link and an unexpected action each get a line"
      (is (narrate? {:skip :tlv-unreadable}))
      (is (narrate? {:skip :boost-link-unreadable}))
      (is (narrate? {:skip :not-a-boost :action "auto"})))
    (testing "a published boost is not a skip"
      (is (not (narrate? {:boostagram {}}))))))

(deftest a-skipped-payment-is-narrated-once-however-often-it-is-re-read
  (let [first-sighting! #'bot/first-sighting!
        h (str "narrate-once-" (System/nanoTime))]
    (is (true? (first-sighting! h)))
    (is (false? (first-sighting! h))
        "the poll re-reads the newest transaction and anything behind a held cursor")
    (is (true? (first-sighting! nil)))
    (is (true? (first-sighting! nil)) "no hash, nothing to de-duplicate on")))

(deftest a-tlv-boostagram-still-wins-and-costs-no-round-trip
  (let [fetched (atom 0)
        tlv (nostr/bytes->hex (.getBytes (json/write-value-as-string
                                          {"action" "boost" "podcast" "From TLV"
                                           "guid" "c90e609a-df1e-596a-bd5e-57bcc8aad6cc"
                                           "value_msat_total" 2100000})
                                         "UTF-8"))]
    (with-redefs [bot/fetch-boost-metadata! (fn [_] (swap! fetched inc) linked-metadata)]
      (let [b (bot/tx->boost! (ctx (atom {}))
                              {"payment_hash" "hT" "amount" 21000 "settled_at" 1
                               "description" "rss::payment::boost https://tardbox.com/boost/01LINKED hi"
                               "metadata" {"tlv_records" [{"type" 7629169 "value" tlv}]}})]
        (is (= "From TLV" (-> b :boostagram :podcast)))
        (is (nil? (:boost-url b)) "so it is stored normally, as before")
        (is (zero? @fetched) "no network round trip when the TLV is right there")))))

;; ~~~~~~~~~~~~~~~~~~~ Feed address memo ~~~~~~~~~~~~~~~~~~~
;;
;; One app's boost supplies the feed address a different app's boost needs:
;; BoostMeBitch sends the address, Castamatic sends only the guid.

(def ^:private remember-feed #'bot/remember-feed)
(def ^:private with-known-feed #'bot/with-known-feed)

(def ^:private podhome "https://serve.podhome.fm/rss/7c6f7875-2b73-491e-b32c-e2c8d6e91d53")
(def ^:private show-guid "7c6f7875-2b73-491e-b32c-e2c8d6e91d53")

(deftest feed-memo-learns-and-recalls
  (testing "a boost carrying both guid and address teaches the memo"
    (let [state (remember-feed {} (bg/normalize {"action" "boost"
                                                 "guid" show-guid
                                                 "boost_link" podhome}))]
      (is (= {show-guid podhome} (get state "feeds")))

      (testing "and a later boost with only the guid picks the address up"
        (let [b (with-known-feed state (bg/normalize {"action" "boost"
                                                      "app_name" "Castamatic"
                                                      "guid" show-guid}))]
          (is (= podhome (:url b)))))

      (testing "a guid the memo has never seen is left alone"
        (is (nil? (:url (with-known-feed
                          state
                          (bg/normalize {"action" "boost"
                                         "guid" "11111111-2222-3333-4444-555555555555"}))))))

      (testing "a boost that brought its own address keeps it"
        (is (= "https://other.example/rss"
               (:url (with-known-feed state
                       (bg/normalize {"action" "boost"
                                      "guid" show-guid
                                      "url" "https://other.example/rss"})))))))))

(deftest feed-memo-refuses-what-safefetch-would
  (testing "a private or non-https address is never memoized: recalling it
            later would only hand safefetch something it has to refuse"
    (doseq [bad ["http://plain.example/rss"
                 "https://127.0.0.1/rss"
                 "https://192.168.1.10/rss"
                 "not-a-url"]]
      (is (nil? (get (remember-feed {} (bg/normalize {"action" "boost"
                                                      "guid" show-guid
                                                      "url" bad}))
                     "feeds"))
          (str "should refuse " (pr-str bad)))))

  (testing "a boost with a guid and no address teaches nothing"
    (is (nil? (get (remember-feed {} (bg/normalize {"action" "boost" "guid" show-guid}))
                   "feeds")))))

(deftest feed-memo-is-bounded
  (testing "the state file is rewritten on every boost, so the memo is capped"
    (let [full (into {} (for [i (range bot/max-feeds)] [(str "guid-" i) "https://x.example/f"]))
          state (remember-feed {"feeds" full}
                               (bg/normalize {"action" "boost"
                                              "guid" show-guid
                                              "url" podhome}))]
      (is (= {show-guid podhome} (get state "feeds"))
          "cleared rather than evicted, exactly as feed-cache is"))))

;; ~~~~~~~~~~~~~~~~~~~ Feed resolution order ~~~~~~~~~~~~~~~~~~~

(def ^:private resolve-feed #'bot/resolve-feed)

(def ^:private pi-creds {:pi-key "K" :pi-secret "S"})

(defn- pi-returns [v]
  (fn [_cfg _guid] v))

(deftest resolve-feed-prefers-cheaper-sources
  (testing "an address the app sent is used as-is, with no API call"
    (with-redefs [boostbox.podcastindex/feed-by-guid
                  (fn [& _] (throw (AssertionError. "must not call the API")))]
      (let [b (bg/normalize {"action" "boost" "guid" show-guid "url" podhome})
            r (resolve-feed pi-creds {} b)]
        (is (= podhome (:url (:boostagram r))))
        (is (nil? (:artwork r))))))

  (testing "the memo is consulted before the API"
    (with-redefs [boostbox.podcastindex/feed-by-guid
                  (fn [& _] (throw (AssertionError. "must not call the API")))]
      (let [b (bg/normalize {"action" "boost" "guid" show-guid})
            r (resolve-feed pi-creds {"feeds" {show-guid podhome}} b)]
        (is (= podhome (:url (:boostagram r)))))))

  (testing "only when both miss does the API answer -- and what it returns is
            memoized, so a show is looked up once rather than per boost"
    (with-redefs [boostbox.podcastindex/feed-by-guid
                  (pi-returns {:url podhome :artwork "https://cdn.example/a.jpg"})]
      (let [b (bg/normalize {"action" "boost" "guid" show-guid})
            r (resolve-feed pi-creds {} b)]
        (is (= podhome (:url (:boostagram r))))
        (is (= "https://cdn.example/a.jpg" (:artwork r)))
        (is (= {show-guid podhome} (get (:state r) "feeds"))
            "memoized, so the next boost for this show needs no lookup")))))

(deftest resolve-feed-degrades-quietly
  (testing "with no credentials the API is never called and the memo is the
            only source -- exactly the behaviour before it existed"
    (with-redefs [boostbox.podcastindex/feed-by-guid
                  (fn [& _] (throw (AssertionError. "must not call the API")))]
      (let [b (bg/normalize {"action" "boost" "guid" show-guid})
            r (resolve-feed {} {} b)]
        (is (nil? (:url (:boostagram r))))
        (is (nil? (:artwork r))))))

  (testing "an API miss leaves the boost exactly as it arrived"
    (with-redefs [boostbox.podcastindex/feed-by-guid (pi-returns nil)]
      (let [b (bg/normalize {"action" "boost" "guid" show-guid})
            r (resolve-feed pi-creds {} b)]
        (is (nil? (:url (:boostagram r))))
        (is (nil? (get (:state r) "feeds"))))))

  (testing "a boost with no feed guid has nothing to look up"
    (with-redefs [boostbox.podcastindex/feed-by-guid
                  (fn [& _] (throw (AssertionError. "must not call the API")))]
      (let [r (resolve-feed pi-creds {} (bg/normalize {"action" "boost"}))]
        (is (nil? (:url (:boostagram r)))))))

  (testing "artwork with no address is still worth having: the API knows the
            show's cover even when it cannot tell us where the feed lives"
    (with-redefs [boostbox.podcastindex/feed-by-guid
                  (pi-returns {:url nil :artwork "https://cdn.example/a.jpg"})]
      (let [b (bg/normalize {"action" "boost" "guid" show-guid})
            r (resolve-feed pi-creds {} b)]
        (is (nil? (:url (:boostagram r))))
        (is (= "https://cdn.example/a.jpg" (:artwork r)))))))

;; ~~~~~~~~~~~~~~~~~~~ Mastodon ~~~~~~~~~~~~~~~~~~~

(defn- masto-ctx [a & {:as overrides}]
  (ctx a (merge {:mastodon-url "https://example.social"
                 :mastodon-token "tok"
                 :mastodon-visibility "public"
                 :bb-cfg {:banner-wordmark "Boostr"}}
                overrides)))

(defn- run-with-mastodon
  "Poll one boost with both destinations stubbed. Returns
   {:state :posts :media :notes}."
  [a ctx-map & {:keys [post-result png]
                :or {post-result {:ok? true :id "109"}}}]
  (let [posts (atom []) media (atom []) notes (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ e] (swap! notes conj e) {:ok? true :results []})
                  banner/banner-png (fn [params _wordmark]
                                      (swap! media conj params)
                                      (or png (byte-array 4)))
                  mastodon/upload-media! (fn [_ _ alt] (str "media-for:" alt))
                  mastodon/post-status! (fn [_ req] (swap! posts conj req) post-result)]
      (bot/poll-once! ctx-map ::session))
    {:state @a :posts @posts :media @media :notes @notes}))

(deftest a-boost-is-announced-on-both-destinations
  (let [a (atom {"cursor" nil "recent" []})
        {:keys [state posts notes media]} (run-with-mastodon a (masto-ctx a))]
    (is (= 1 (count notes)) "the note still goes to the relays")
    (is (= 1 (count posts)) "and the boost is posted to Mastodon")
    (testing "the status id is recorded beside the event id"
      (let [entry (first (get state "recent"))]
        (is (= "109" (get entry "status_id")))
        (is (some? (get entry "event_id")))
        (is (nil? (get entry "mastodon")))))
    (testing "the payment hash is the idempotency key, so a retry cannot
              double-post"
      (is (= "h1" (:idempotency-key (first posts)))))
    (testing "the banner is drawn here from the same parameters the note's URL
              is built from, so the two cannot describe different boosts"
      (is (= 1 (count media)))
      (is (= "Podcasting 2.0" (:title (first media))))
      (is (= 2100 (:sats (first media)))))
    (testing "the attachment carries alt text"
      (is (= ["media-for:Boost banner: 2100 sats to Podcasting 2.0"]
             (:media-ids (first posts)))))))

(deftest mastodon-is-off-without-credentials
  (let [a (atom {"cursor" nil "recent" []})]
    (with-redefs [mastodon/post-status! (fn [& _] (throw (AssertionError. "must not post")))
                  mastodon/upload-media! (fn [& _] (throw (AssertionError. "must not upload")))
                  banner/banner-png (fn [& _] (throw (AssertionError. "must not render")))
                  nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "u"})
                  relay/publish-to-relays! (fn [_ _] {:ok? true :results []})]
      (bot/poll-once! (ctx a) ::session)
      (is (some? (get (first (get @a "recent")) "event_id")) "the note still publishes")
      (is (nil? (get (first (get @a "recent")) "status_id"))))))

(deftest a-mastodon-failure-never-holds-up-a-boost
  (testing "holding the cursor to retry a post would stop every later boost
            being announced anywhere, so a failure is recorded and passed over"
    (let [a (atom {"cursor" nil "recent" []})
          {:keys [state notes]} (run-with-mastodon a (masto-ctx a)
                                                   :post-result {:ok? false :error "HTTP 503"})]
      (is (= 1 (count notes)) "the note was published")
      (is (= 100 (get state "cursor")) "and the cursor advanced")
      (let [entry (first (get state "recent"))]
        (is (some? (get entry "event_id")))
        (is (nil? (get entry "status_id")))
        (is (= "failed" (get entry "mastodon"))
            "recorded, so an outage is visible in the state file")))))

(deftest a-thrown-mastodon-error-is-contained
  (let [a (atom {"cursor" nil "recent" []})
        notes (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "u"})
                  relay/publish-to-relays! (fn [_ e] (swap! notes conj e) {:ok? true :results []})
                  mastodon/post-status! (fn [& _] (throw (ex-info "boom" {})))]
      (bot/poll-once! (masto-ctx a) ::session)
      (is (= 1 (count @notes)))
      (is (= 100 (get @a "cursor")) "the boost is not retried forever"))))

(deftest a-banner-that-will-not-render-still-gets-a-post
  (testing "a picture is worth having, not worth losing the post over"
    (let [a (atom {"cursor" nil "recent" []})
          posts (atom [])]
      (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                    nwc/transaction->boost {::tx1 (boost "h1" 100)}
                    bot/store-boost! (fn [_ _] {:id "01K9" :url "u"})
                    relay/publish-to-relays! (fn [_ _] {:ok? true :results []})
                    banner/banner-png (fn [& _] (throw (ex-info "no fonts" {})))
                    mastodon/upload-media! (fn [& _] (throw (AssertionError. "nothing to upload")))
                    mastodon/post-status! (fn [_ req] (swap! posts conj req) {:ok? true :id "1"})]
        (bot/poll-once! (masto-ctx a) ::session)
        (is (= 1 (count @posts)))
        (is (nil? (:media-ids (first @posts))) "posted with no attachment")))))

(deftest dry-run-posts-nothing
  (let [a (atom {"cursor" nil "recent" []})]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "u"})
                  relay/publish-to-relays! (fn [_ _] {:ok? true :results []})
                  mastodon/post-status! (fn [& _] (throw (AssertionError. "must not post")))
                  mastodon/upload-media! (fn [& _] (throw (AssertionError. "must not upload")))]
      (bot/poll-once! (masto-ctx a :dry-run? true) ::session)
      (is (nil? (get (first (get @a "recent")) "status_id"))))))

(deftest an-already-posted-boost-is-not-posted-twice
  (let [a (atom {"cursor" 50
                 "recent" [{"payment_hash" "h1" "boost_id" "01K9" "url" "u"
                            "event_id" "abc" "status_id" "109"}]})]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  mastodon/post-status! (fn [& _] (throw (AssertionError. "must not post again")))
                  relay/publish-to-relays! (fn [_ _] (throw (AssertionError. "must not publish again")))]
      (bot/poll-once! (masto-ctx a) ::session)
      (is (= "109" (get (first (get @a "recent")) "status_id"))))))

(deftest the-feed-is-read-once-for-both-destinations
  (let [a (atom {"cursor" nil "recent" []})
        reads (atom 0)
        posts (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "u"})
                  relay/publish-to-relays! (fn [_ _] {:ok? true :results []})
                  bot/feed-context (fn [_ _]
                                     (swap! reads inc)
                                     {:npubs [] :art "https://cdn/a.png"
                                      :fediverse "https://example.social/@show"})
                  banner/banner-png (fn [_ _] (byte-array 4))
                  mastodon/upload-media! (fn [& _] "m1")
                  mastodon/post-status! (fn [_ req] (swap! posts conj req) {:ok? true :id "1"})]
      (bot/poll-once! (masto-ctx a) ::session)
      (is (= 1 @reads) "one boost costs one feed read, however many destinations")
      (testing "the account the feed declares is credited as a plain link, never
                as a mention"
        (let [text (:text (first @posts))]
          (is (str/includes? text "https://example.social/@show"))
          (is (not (str/includes? text "@show@"))))))))

;; ~~~~~~~~~~~~~~~~~~~ Banner art fallback ~~~~~~~~~~~~~~~~~~~

(defn- banner-of
  "The banner URL a built note carries in its imeta tag."
  [event]
  (some (fn [[k v]] (when (= k "imeta") (subs v (count "url "))))
        (:tags event)))

(defn- note-with [feed-ctx opts b]
  (with-redefs [bot/feed-context (fn [_ _] feed-ctx)]
    (banner-of (bot/build-note (ctx (atom {}) :pi-key "K" :pi-secret "S") b opts))))

(deftest banner-asks-the-api-when-the-feed-gives-no-cover
  (let [b (bg/normalize {"action" "boost" "guid" show-guid "url" podhome
                         "podcast" "These Four Walls"})
        pi-art "https://cdn.example/a.jpg"
        art-param (str "art=" (java.net.URLEncoder/encode pi-art "UTF-8"))]
    (testing "an app sent a feed address that yielded no cover: the API's is used,
              rather than a banner with no picture"
      (with-redefs [boostbox.podcastindex/feed-by-guid (pi-returns {:url podhome :artwork pi-art})]
        (is (str/includes? (note-with nil {} b) art-param))))

    (testing "the feed's own cover still wins, and the API is not asked"
      (with-redefs [boostbox.podcastindex/feed-by-guid
                    (fn [& _] (throw (AssertionError. "must not call the API")))]
        (is (str/includes?
             (note-with {:art "https://feed.example/ep.png"} {} b)
             (str "art=" (java.net.URLEncoder/encode "https://feed.example/ep.png" "UTF-8"))))))

    (testing "resolve-feed already asked and got no cover: not asked twice"
      (with-redefs [boostbox.podcastindex/feed-by-guid
                    (fn [& _] (throw (AssertionError. "must not call the API")))]
        (is (not (str/includes? (note-with nil {:pi-asked? true} b) "art=")))))

    (testing "with no credentials the banner goes out without a picture, as before"
      (with-redefs [bot/feed-context (fn [_ _] nil)
                    boostbox.podcastindex/feed-by-guid
                    (fn [& _] (throw (AssertionError. "must not call the API")))]
        (is (not (str/includes?
                  (banner-of (bot/build-note (ctx (atom {})) b {}))
                  "art=")))))))

(deftest publish-boost-carries-pi-asked-through-to-the-banner
  (let [pi-art "https://cdn.example/a.jpg"
        art-param (str "art=" (java.net.URLEncoder/encode pi-art "UTF-8"))
        publish (fn [b pi-answer]
                  (let [calls (atom 0)
                        published (atom [])]
                    (with-redefs [bot/feed-context (fn [_ _] nil)
                                  boostbox.podcastindex/feed-by-guid
                                  (fn [_ _] (swap! calls inc) pi-answer)
                                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})]
                      (bot/publish-boost! (ctx (atom {}) :pi-key "K" :pi-secret "S") {}
                                          {:payment-hash "h1" :settled-at 100
                                           :received-msat 111000 :boostagram b}))
                    {:calls @calls :banner (banner-of (first @published))}))]

    (testing "the v4vmusic case: the app sent a feed address, the feed gave no
              cover, and the API's cover lands on the banner of the published note"
      (let [{:keys [calls banner]}
            (publish (bg/normalize {"action" "boost" "guid" show-guid "url" podhome
                                    "podcast" "These Four Walls"})
                     {:url podhome :artwork pi-art})]
        (is (str/includes? banner art-param))
        (is (= 1 calls))))

    (testing "resolve-feed already asked and the API had no cover: one call, not
              two, and the banner goes out without a picture"
      (let [{:keys [calls banner]}
            (publish (bg/normalize {"action" "boost" "guid" show-guid
                                    "podcast" "These Four Walls"})
                     {:url podhome :artwork nil})]
        (is (not (str/includes? banner "art=")))
        (is (= 1 calls) "the answer from resolve-feed is not asked for twice")))))

;; ~~~~~~~~~~~~~~~~~~~ Forwarding to MSP ~~~~~~~~~~~~~~~~~~~

(defn- stream [hash settled-at]
  {:payment-hash hash :settled-at settled-at :received-msat 1000
   :boostagram (bg/normalize {"action" "stream" "name" "MSP 2.0"
                              "guid" "c90e609a-df1e-596a-bd5e-57bcc8aad6cc"})})

(defn- fwd-ctx [a & {:as overrides}]
  (merge (ctx a
              :forward-url "https://msp.example/api/boosts/ingest"
              :forward-token "tok"
              :forward-actions #{"boost" "auto" "stream"}
              :recipient-names #{"msp 2.0"}
              :actions #{"boost" "auto"})
         overrides))

(defn- hashes [records] (mapv #(get % "payment_hash") records))

(deftest a-stream-is-forwarded-and-never-published
  (let [a (atom {"cursor" 50 "recent" []})
        sent (atom [])
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::s1])
                  nwc/transaction->boost {::s1 (stream "s1" 100)}
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})]
      (bot/poll-once! (fwd-ctx a) ::session)
      (is (empty? @published))
      (is (= ["s1"] (hashes @sent))))))

(deftest a-boost-is-forwarded-once-its-note-is-out
  (let [a (atom {"cursor" 50 "recent" []})
        sent (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ _] {:ok? true :results []})
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a) ::session)
      (is (= ["h1"] (hashes @sent)))
      (is (fwd/forwarded? @a "h1") "and the saved state says so"))))

(deftest a-boost-whose-note-failed-is-not-forwarded-yet
  (let [a (atom {"cursor" 50 "recent" []})
        sent (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ _] {:ok? false :results []})
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a) ::session)
      (is (empty? @sent)))))

(deftest msp-being-down-queues-without-holding-the-cursor
  (let [a (atom {"cursor" 50 "recent" []})]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ _] {:ok? true :results []})
                  fwd/send! (fn [_ _] {:ok? false :status 503})]
      (bot/poll-once! (fwd-ctx a) ::session)
      (is (= 100 (get @a "cursor")) "the note went out, so the cursor moves on")
      (is (= ["h1"] (hashes (get @a "forward-pending")))))))

(deftest a-listed-album-is-published
  (let [a (atom {"cursor" 50 "recent" []})
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})
                  fwd/send! (fn [_ _] {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a :publish-feed-guids #{"c90e609a-df1e-596a-bd5e-57bcc8aad6cc"})
                      ::session)
      (is (= 1 (count @published))))))

(deftest nothing-is-forwarded-without-a-recipient-filter
  (let [a (atom {"cursor" 50 "recent" []})
        sent (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::s1])
                  nwc/transaction->boost {::s1 (stream "s1" 100)}
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a :recipient-names #{}) ::session)
      (is (empty? @sent)))))

;; The five tests above stub nwc/transaction->boost as a map, which ignores its
;; second argument (the opts) whenever the key is present -- so they would all
;; still pass even if poll-once! passed plain `ctx` instead of the widened
;; `read-ctx`. These two use a real function stub that honours `opts` the way
;; nwc/transaction->boost actually does, so they are the ones that catch a
;; regression in that wiring.
(defn- honest-stream-stub [result]
  (fn [_tx opts]
    (if (contains? (:actions opts) "stream")
      result
      {:skip :not-a-boost :action "stream"})))

(deftest a-forwarding-bot-reads-a-stream-it-would-otherwise-skip
  (let [a (atom {"cursor" 50 "recent" []})
        sent (atom [])
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::s1])
                  nwc/transaction->boost (honest-stream-stub (stream "s1" 100))
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})]
      (bot/poll-once! (fwd-ctx a) ::session)
      (is (= ["s1"] (hashes @sent)) "forwarding is on, so :actions was widened to include \"stream\"")
      (is (empty? @published)))))

(deftest a-bot-without-forwarding-still-skips-streams
  (let [a (atom {"cursor" 50 "recent" []})
        sent (atom [])
        published (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::s1])
                  nwc/transaction->boost (honest-stream-stub (stream "s1" 100))
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})]
      (bot/poll-once! (ctx a) ::session)
      (is (empty? @sent) "forwarding is off, so :actions was never widened and the stream stays a skip")
      (is (empty? @published)))))

;; ~~~~~~~~~~~~~~~~~~~ Forwarding survives a crash ~~~~~~~~~~~~~~~~~~~

;; A transaction the wallet hands back, carrying the time the cursor moves to.
(defn- tx [hash settled-at] {"payment_hash" hash "settled_at" settled-at})

(defn- wallet-after
  "list_transactions over `txs`, answering only what settled after `from` -- so a
   poll whose cursor has moved past a payment never reads it again."
  [txs]
  (fn [_ {:keys [from]}] (filterv #(> (get % "settled_at") from) txs)))

(deftest a-stream-is-saved-in-the-queue-before-it-is-sent
  (let [a (atom {"cursor" 50 "recent" []})
        at-send (atom nil)
        t1 (tx "s1" 100)]
    (with-redefs [nwc/list-transactions! (wallet-after [t1])
                  nwc/transaction->boost {t1 (stream "s1" 100)}
                  fwd/send! (fn [_ _] (reset! at-send @a) (throw (ex-info "killed mid-send" {})))]
      (is (thrown? Exception (bot/poll-once! (fwd-ctx a) ::session)))
      (is (= ["s1"] (hashes (get @at-send "forward-pending")))
          "the saved state held the stream before any send began")
      (is (= 100 (get @at-send "cursor")) "in the same save that moved the cursor past it"))))

(deftest an-unlisted-album-is-forwarded-and-never-published
  (let [a (atom {"cursor" 50 "recent" []})
        sent (atom [])
        published (atom [])
        t1 (tx "h1" 100)]
    (with-redefs [nwc/list-transactions! (wallet-after [t1])
                  nwc/transaction->boost {t1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] (throw (AssertionError. "an unlisted boost is not stored")))
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a :publish-feed-guids #{"917393e3-1b1e-5cef-ace4-edaa54e1f810"})
                      ::session)
      (is (empty? @published) "its artist never agreed")
      (is (= ["h1"] (hashes @sent)) "the chart still counts it")
      (is (= 100 (get @a "cursor")) "and it is never read again"))))

(def ^:private artist "1a197bac-95ae-53bd-bf6d-40ba8b551088")
(def ^:private album-guid "fe17f4f6-074f-4b2c-a450-611faccfaea2")

(defn- i-tags [e] (set (for [[k v] (:tags e) :when (= "i" k)] v)))

(deftest an-artist-on-the-list-is-published-from-any-of-their-albums
  (let [a (atom {"cursor" 50 "recent" []})
        published (atom [])
        t1 (tx "h1" 100)]
    (with-redefs [nwc/list-transactions! (wallet-after [t1])
                  nwc/transaction->boost {t1 (boost "h1" 100)}
                  bot/feed-context (fn [_ _] {:publisher-guid artist})
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})
                  fwd/send! (fn [_ _] {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a :publish-feed-guids #{artist}) ::session)
      (is (= 1 (count @published)) "the album is not listed, but its artist is")
      (is (contains? (i-tags (first @published)) (str "podcast:publisher:guid:" artist))
          "and the note names the artist as NIP-73's publisher id"))))

(deftest a-music-show-boost-is-listed-by-the-songs-own-album
  ;; The show's feed names the show's publisher, not the artist. The song's
  ;; album is the remote feed, and blip-10 carries no address for it, so the
  ;; bot finds it from what an earlier boost taught it.
  (let [a (atom {"cursor" 50 "recent" [] "feeds" {album-guid "https://x.example/album.xml"}})
        published (atom [])
        t1 (tx "h1" 100)
        b (assoc-in (boost "h1" 100) [:boostagram :remote-feed-guid] album-guid)]
    (with-redefs [nwc/list-transactions! (wallet-after [t1])
                  nwc/transaction->boost {t1 b}
                  bot/read-feed-at (fn [_ url _]
                                     (when (= url "https://x.example/album.xml") {:publisher-guid artist}))
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})
                  fwd/send! (fn [_ _] {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a :publish-feed-guids #{artist} :feed-lookup? true) ::session)
      (is (= 1 (count @published)))
      (is (contains? (i-tags (first @published)) (str "podcast:publisher:guid:" artist))))))

(deftest a-feed-that-cannot-be-read-lists-no-artist
  (let [a (atom {"cursor" 50 "recent" []})
        published (atom [])
        sent (atom [])
        t1 (tx "h1" 100)]
    (with-redefs [nwc/list-transactions! (wallet-after [t1])
                  nwc/transaction->boost {t1 (boost "h1" 100)}
                  bot/feed-context (fn [_ _] nil)
                  bot/store-boost! (fn [_ _] (throw (AssertionError. "an unlisted boost is not stored")))
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a :publish-feed-guids #{artist}) ::session)
      (is (empty? @published) "nothing says whose album it is, so it is nobody's")
      (is (= ["h1"] (hashes @sent)) "and the chart still counts it"))))

;; ~~~~~~~~~~~~~~~~~~~ Only feeds built with MSP ~~~~~~~~~~~~~~~~~~~

(def ^:private msp-generator "MSP 2.0 - Music Side Project Studio")
(def ^:private msp-generators #{"msp 2.0 - music side project studio"})

(defn- generator-poll!
  "One poll of one boost on a forwarding bot that publishes only feeds built
   with MSP. Answers what was published and what was forwarded."
  [b & {:keys [feed-context read-feed-at state overrides]}]
  (let [a (atom (merge {"cursor" 50 "recent" []} state))
        published (atom [])
        sent (atom [])
        t1 (tx (:payment-hash b) 100)]
    (with-redefs [nwc/list-transactions! (wallet-after [t1])
                  nwc/transaction->boost {t1 b}
                  bot/feed-context (fn [_ _] feed-context)
                  bot/read-feed-at (fn [_ url _] (get read-feed-at url))
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})]
      (bot/poll-once! (apply fwd-ctx a (mapcat identity (merge {:publish-generators msp-generators}
                                                               overrides)))
                      ::session)
      {:published @published :sent (hashes @sent) :cursor (get @a "cursor")})))

(deftest a-feed-built-with-msp-is-announced
  (let [{:keys [published sent]} (generator-poll! (boost "h1" 100)
                                                  :feed-context {:generator msp-generator})]
    (is (= 1 (count published)))
    (is (= ["h1"] sent))))

(deftest a-feed-not-built-with-msp-is-forwarded-and-never-announced
  ;; A show that adds an MSP 2.0 split only to support MSP: the recipient
  ;; filter lets it through, its own generator does not.
  (let [{:keys [published sent cursor]}
        (generator-poll! (boost "h1" 100)
                         :feed-context {:generator "Podhome (https://www.podhome.fm)"})]
    (is (empty? published))
    (is (= ["h1"] sent) "the chart still counts it")
    (is (= 100 cursor) "and it is never read again")))

(deftest a-music-show-boost-is-announced-when-the-songs-album-was-built-with-msp
  (let [b (assoc-in (boost "h1" 100) [:boostagram :remote-feed-guid] album-guid)
        {:keys [published]}
        (generator-poll! b
                         :state {"feeds" {album-guid "https://x.example/album.xml"}}
                         :feed-context {:generator "Sovereign Feeds"}
                         :read-feed-at {"https://x.example/album.xml" {:generator msp-generator}}
                         :overrides {:feed-lookup? true})]
    (is (= 1 (count published)) "the show was not built with MSP, the song's album was")))

(deftest a-feed-that-cannot-be-read-was-built-by-nothing
  (let [{:keys [published sent]} (generator-poll! (boost "h1" 100) :feed-context nil)]
    (is (empty? published) "nothing says MSP built it, so it is not announced")
    (is (= ["h1"] sent))))

(deftest the-album-list-and-the-generator-must-both-agree
  (let [{:keys [published]}
        (generator-poll! (boost "h1" 100)
                         :feed-context {:generator msp-generator}
                         :overrides {:publish-feed-guids #{"917393e3-1b1e-5cef-ace4-edaa54e1f810"}})]
    (is (empty? published) "built with MSP, but not the album the list names")))

(deftest an-unlisted-boost-says-which-generators-its-feeds-named
  (let [h (str "gen-" (System/nanoTime))
        logs (atom [])]
    (with-redefs [mulog-core/log* (fn [_ event pairs]
                                    (swap! logs conj (assoc (apply hash-map pairs) :event event)))]
      (generator-poll! (boost h 100) :feed-context {:generator "Podhome (https://www.podhome.fm)"}))
    (is (= [["Podhome (https://www.podhome.fm)"]]
           (map :generators (filter #(= ::bot/boost-not-listed (:event %)) @logs))))))

(deftest a-generator-list-needs-the-feed-read
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"BBN_FEED_LOOKUP"
                        (bot/check-publish-generators! {:publish-generators msp-generators
                                                        :feed-lookup? false}))
      "with no feed read, nothing could ever match")
  (is (nil? (bot/check-publish-generators! {:publish-generators msp-generators :feed-lookup? true})))
  (is (nil? (bot/check-publish-generators! {:publish-generators #{} :feed-lookup? false}))
      "the Boostr bot, which names no generator"))

(deftest a-published-boost-is-saved-in-the-queue-before-it-is-sent
  (let [a (atom {"cursor" 50 "recent" []})
        at-send (atom nil)]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ _] {:ok? true :results []})
                  fwd/send! (fn [_ _] (reset! at-send @a) (throw (ex-info "killed mid-send" {})))]
      (is (thrown? Exception (bot/poll-once! (fwd-ctx a) ::session)))
      (is (= ["h1"] (hashes (get @at-send "forward-pending"))))
      (is (= 100 (get @at-send "cursor"))))))

(deftest the-poll-after-a-crash-sends-what-was-queued
  (let [a (atom {"cursor" 50 "recent" []})
        crash? (atom true)
        sent (atom [])
        t1 (tx "s1" 100)]
    (with-redefs [nwc/list-transactions! (wallet-after [t1])
                  nwc/transaction->boost {t1 (stream "s1" 100)}
                  fwd/send! (fn [_ batch]
                              (when @crash? (throw (ex-info "killed mid-send" {})))
                              (swap! sent into batch)
                              {:ok? true :status 200})]
      (is (thrown? Exception (bot/poll-once! (fwd-ctx a) ::session)))
      (reset! crash? false)
      (bot/poll-once! (fwd-ctx a) ::session)
      (is (= ["s1"] (hashes @sent)) "sent from the queue, though the wallet no longer returns it")
      (is (fwd/forwarded? @a "s1"))
      (is (empty? (get @a "forward-pending"))))))

(deftest a-dry-run-bot-forwards-nothing
  (let [a (atom {"cursor" 50 "recent" []})
        sent (atom [])]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::s1 ::tx1])
                  nwc/transaction->boost {::s1 (stream "s1" 100) ::tx1 (boost "h1" 200)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ _] (throw (AssertionError. "dry run must not publish")))
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a :dry-run? true) ::session)
      (is (empty? @sent) "a dry run never records event_id, so it must not forward either")
      (is (empty? (get @a "forward-pending")) "nor queue anything to send later"))))

(deftest a-full-queue-says-which-payments-it-dropped
  (let [old (mapv #(fwd/->record (stream (str "q" %) (+ 1000 %))) (range fwd/max-pending))
        a (atom {"cursor" 50 "recent" [] "forward-pending" old})
        logs (atom [])
        t1 (tx "s1" 5000)
        t2 (tx "s2" 5001)]
    (with-redefs [nwc/list-transactions! (wallet-after [t2 t1])
                  nwc/transaction->boost {t1 (stream "s1" 5000) t2 (stream "s2" 5001)}
                  fwd/send! (fn [_ _] {:ok? false :status 503})
                  mulog-core/log* (fn [_ event pairs]
                                    (swap! logs conj (assoc (apply hash-map pairs) :event event)))]
      (bot/poll-once! (fwd-ctx a) ::session)
      (let [dropped (filter #(= ::bot/forward-pending-dropped (:event %)) @logs)]
        (is (= 1 (count dropped)) "one line for the poll")
        (is (= {:dropped 2 :oldest-dropped-time 1000 :newest-dropped-time 1001}
               (select-keys (first dropped) [:dropped :oldest-dropped-time :newest-dropped-time]))
            "the times a backfill must reach back to"))
      (is (= fwd/max-pending (count (get @a "forward-pending"))))
      (is (= ["s1" "s2"] (take-last 2 (hashes (get @a "forward-pending"))))
          "queued oldest first, whatever order the wallet answered in"))))

;; ~~~~~~~~~~~~~~~~~~~ One boost, two payments ~~~~~~~~~~~~~~~~~~~

;; v4vmusic.com pays the bot a split of its own on every boost, and an episode
;; whose feed also lists the bot is paid a second time, as the feed's split,
;; with a uuid of its own: two payments, two notes (2026-10-27, 2026-11-07).
(defn- v4vms-leg
  [hash settled-at recipient msat uuid & {:as fields}]
  {:payment-hash hash
   :settled-at settled-at
   :received-msat msat
   :boostagram (bg/normalize (merge {"action" "boost"
                                     "app_name" "v4vmusic-com"
                                     "sender_name" "Sir TJ The Wrathful"
                                     "sender_id" "v4vmusic-com-anon-osx6b042ff"
                                     "message" "Great episode, thanks Matt and inpc😎"
                                     "podcast" "V4V Music Spotlight (Phafe Presents)"
                                     "guid" "31e6e997-df26-59d5-9301-1f5928809566"
                                     "episode_guid" "06fa0fb3-880f-46b5-928e-096c21a2b5c0"
                                     "ts" 5714
                                     "value_msat_total" 777000
                                     "name" recipient
                                     "value_msat" msat
                                     "uuid" uuid}
                                    fields))})

(def ^:private app-split-tx (tx "h-app" 1793111016))
(def ^:private feed-split-tx (tx "h-feed" 1793111034))
(def ^:private app-split
  (v4vms-leg "h-app" 1793111016 "Boostr Bot - Boost to Nostr" 4000
             "e6cc7c2b-12cc-4ce5-8fb5-fdf90672d2fc"))
(def ^:private feed-split
  (v4vms-leg "h-feed" 1793111034 "Boostr" 8000 "5569d650-8cec-4542-8719-2499b1498cdc"))

(defn- two-payments-poll!
  "Poll over `txs`, read as `boosts`, and answer what was stored and published."
  [a c txs boosts & {:keys [polls] :or {polls 1}}]
  (let [stored (atom [])
        published (atom [])]
    (with-redefs [nwc/list-transactions! (wallet-after txs)
                  nwc/transaction->boost boosts
                  bot/store-boost! (fn [_ p]
                                     (swap! stored conj p)
                                     {:id (str "01ID" (count @stored))
                                      :url (str "https://tardbox.com/boost/01ID" (count @stored))})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})
                  fwd/send! (fn [_ _] {:ok? true :status 200})]
      (dotimes [_ polls] (bot/poll-once! c ::session)))
    {:stored @stored :published @published}))

(deftest one-boost-paid-to-the-wallet-twice-is-announced-once
  (testing "both payments in one poll"
    (let [a (atom {"cursor" 1793111000 "recent" []})
          {:keys [stored published]} (two-payments-poll!
                                      a (ctx a) [app-split-tx feed-split-tx]
                                      {app-split-tx app-split feed-split-tx feed-split})]
      (is (= 1 (count published)) "one boost, one note")
      (is (= 1 (count stored)) "and one record: a second would be a second card")
      (is (= 1793111034 (get @a "cursor")) "the second payment is done with, not pending")
      (is (= {"payment_hash" "h-feed" "skipped" "duplicate" "duplicate_of" "h-app"}
             (get (#'bot/seen-index @a) "h-feed"))
          "remembered, and says which payment was announced")))

  (testing "the second payment arriving a poll later, as it did on 2026-11-07"
    (let [a (atom {"cursor" 1793111000 "recent" []})
          {:keys [published]} (two-payments-poll!
                               a (ctx a) [app-split-tx]
                               {app-split-tx app-split})
          later (two-payments-poll! a (ctx a) [app-split-tx feed-split-tx]
                                    {app-split-tx app-split feed-split-tx feed-split})]
      (is (= 1 (count published)))
      (is (empty? (:published later)) "the state file carries what the first note was")
      (is (empty? (:stored later)))))

  (testing "a dry run shows the same one note"
    (let [a (atom {"cursor" 1793111000 "recent" []})
          stored (:stored (two-payments-poll!
                           a (ctx a :dry-run? true) [app-split-tx feed-split-tx]
                           {app-split-tx app-split feed-split-tx feed-split}))]
      (is (= 1 (count stored))))))

(deftest a-second-boost-is-still-a-boost
  (testing "the same boost again, after the window"
    (let [late (+ 1793111016 bot/duplicate-window-sec 1)
          t2 (tx "h-again" late)
          again (v4vms-leg "h-again" late "Boostr" 8000 "0b0e-again")
          a (atom {"cursor" 1793111000 "recent" []})]
      (is (= 2 (count (:published (two-payments-poll!
                                   a (ctx a) [app-split-tx t2]
                                   {app-split-tx app-split t2 again})))))))

  (testing "another listener saying the same thing"
    (let [t2 (tx "h-other" 1793111034)
          other (v4vms-leg "h-other" 1793111034 "Boostr" 8000 "0b0e-other"
                           "sender_id" "v4vmusic-com-anon-someone-else")
          a (atom {"cursor" 1793111000 "recent" []})]
      (is (= 2 (count (:published (two-payments-poll!
                                   a (ctx a) [app-split-tx t2]
                                   {app-split-tx app-split t2 other})))))))

  (testing "an app that names no sender: two boosts that read alike stay two"
    (let [a (atom {"cursor" 50 "recent" []})
          t1 (tx "h1" 100)
          t2 (tx "h2" 118)]
      (is (= 2 (count (:published (two-payments-poll!
                                   a (ctx a) [t1 t2]
                                   {t1 (boost "h1" 100) t2 (boost "h2" 118)}))))))))

(deftest a-payment-announced-in-anothers-note-still-reaches-msp
  (let [a (atom {"cursor" 1793111000 "recent" []})
        sent (atom [])
        msp (fn [leg] (update leg :boostagram assoc :recipient-name "MSP 2.0"))]
    (with-redefs [nwc/list-transactions! (wallet-after [app-split-tx feed-split-tx])
                  nwc/transaction->boost {app-split-tx (msp app-split)
                                          feed-split-tx (msp feed-split)}
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ _] {:ok? true :results []})
                  fwd/send! (fn [_ batch] (swap! sent into batch) {:ok? true :status 200})]
      (bot/poll-once! (fwd-ctx a) ::session)
      (is (= ["h-app" "h-feed"] (hashes @sent))
          "the chart counts payments, and both were paid"))))

;; ~~~~~~~~~~~~~~~~~~~ Rewind ~~~~~~~~~~~~~~~~~~~

(deftest a-rewind-moves-the-cursor-back-once
  (let [now 1790600000
        to (- now 3600)
        state {"cursor" (- now 60) "recent" [{"payment_hash" "p" "event_id" "e"}]}
        {s :state rewound? :rewound?} (bot/rewind-cursor state to now)]
    (is rewound?)
    (is (= to (get s "cursor")))
    (is (= (get state "recent") (get s "recent"))
        "the de-duplication set is what keeps a re-read boost from being announced twice")
    (testing "a restart with the variable still set does not pull the cursor back again"
      (let [later (assoc s "cursor" (- now 10))]
        (is (= {:state later :rewound? false} (bot/rewind-cursor later to now)))))
    (testing "never forward"
      (is (not (:rewound? (bot/rewind-cursor {"cursor" (- to 10)} to now)))))
    (testing "no cursor is a first run, not something to rewind"
      (is (= {:state {} :rewound? false} (bot/rewind-cursor {} to now))))
    (testing "unset is a no-op"
      (is (= {:state state :rewound? false} (bot/rewind-cursor state nil now))))))

(deftest a-rewind-the-dedupe-set-may-not-cover-is-refused
  (let [now 1790600000]
    (is (thrown? clojure.lang.ExceptionInfo
                 (bot/rewind-cursor {"cursor" now} (- now bot/max-rewind-sec 1) now)))
    (is (thrown? clojure.lang.ExceptionInfo
                 (bot/rewind-cursor {"cursor" now} (+ now 60) now)))))

(deftest a-rewind-re-reads-a-skipped-boost-and-publishes-it-once
  (let [a (atom {"cursor" 1790599000 "recent" []})
        published (atom [])
        c (ctx a :actions #{"boost" "auto"} :recipient-names #{"msp 2.0"}
               :boost-link-origins nil :feed-lookup? true :pi-key "k" :pi-secret "s")]
    (with-redefs [nwc/list-transactions! (fn [_ {:keys [from]}]
                                           (if (<= from 1790595877) [fountain-link-tx] []))
                  bot/fetch-boost-metadata! (fn [_] fountain-link-metadata)
                  boostbox.podcastindex/feed-by-guid (fn [_ _] {:url seaside-url})
                  bot/read-feed-at (fn [_ _ _] {:recipients seaside-recipients})
                  bot/store-boost! (fn [_ _] {:id "01NEW" :url "https://tardbox.com/boost/01NEW"})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})]
      (reset! @#'bot/link-feed-urls {})
      (bot/poll-once! c ::session)
      (is (empty? @published) "past the cursor, the boost is not re-read")
      (reset! a (:state (bot/rewind-cursor @a 1790595600 1790600000)))
      (bot/poll-once! c ::session)
      (is (= 1 (count @published)))
      (bot/poll-once! c ::session)
      (reset! a (assoc @a "cursor" 1790595600))
      (bot/poll-once! c ::session)
      (is (= 1 (count @published)) "re-read again, it is already published"))))

;; ~~~~~~~~~~~~~~~~~~~ Lookup caches ~~~~~~~~~~~~~~~~~~~

(deftest a-remembered-miss-expires-and-a-hit-does-not
  (let [memoized! #'bot/memoized!
        cache (atom {})
        calls (atom 0)
        miss #(do (swap! calls inc) nil)
        hit #(do (swap! calls inc) "https://x.example/feed.xml")
        age! (fn [k] (swap! cache update-in [k :at] - @#'bot/miss-ttl-ms 1))]
    (testing "a miss is believed for a while: one lookup per burst, not per payment"
      (memoized! cache 8 :a miss)
      (memoized! cache 8 :a miss)
      (is (= 1 @calls)))
    (testing "then asked again: a Podcast Index timeout must not hide a feed until restart"
      (age! :a)
      (memoized! cache 8 :a miss)
      (is (= 2 @calls)))
    (testing "a found value is kept however old"
      (memoized! cache 8 :b hit)
      (age! :b)
      (is (= "https://x.example/feed.xml" (memoized! cache 8 :b hit)))
      (is (= 3 @calls)))
    (testing "cleared rather than evicted when full"
      (memoized! cache 2 :c hit)
      (is (= [:c] (keys @cache))))))

(deftest a-rewind-is-applied-at-startup-once
  (let [a (atom {"cursor" (quot (System/currentTimeMillis) 1000)})
        to (- (quot (System/currentTimeMillis) 1000) 3600)
        c (ctx a :rewind-to to)]
    (#'bot/apply-rewind! c)
    (is (= to (get @a "cursor")))
    (swap! a assoc "cursor" (+ to 60))
    (#'bot/apply-rewind! c)
    (is (= (+ to 60) (get @a "cursor")) "the same value never rewinds twice")
    (#'bot/apply-rewind! (ctx a))
    (is (= (+ to 60) (get @a "cursor")) "unset is a no-op")))

;; ~~~~~~~~~~~~~~~~~~~ The song a music show's boost was sent for ~~~~~~~~~~~~~~~~~~~

(def ^:private song-album
  "What the bot reads from the song's own album: the remote feed it already
   reads for the artist's publisher guid."
  {:medium "music" :item-title "Cats in the Hall" :artist "Strange Love"})

(deftest a-music-show-boost-names-its-song
  (let [b (bg/normalize {"action" "boost" "podcast" "Homegrown Hits"
                         "episode" "Homegrown Hits Episode 160"
                         "remote_feed_guid" album-guid "remote_item_guid" "03990582"
                         "value_msat_total" 333000})
        note (fn [remote]
               (:content (bot/build-note (ctx (atom {}) :feed-lookup? false :client-name "MSP 2.0") b
                                         {:boost-url "u" :received-msat 3000 :remote-ctx remote})))]
    (is (str/includes? (note song-album) "📻 Homegrown Hits Episode 160\n🎵 Cats in the Hall by Strange Love\n"))
    (is (str/includes? (note song-album) "&by=MSP+2.0&song=Cats+in+the+Hall&artist=Strange+Love")
        "and the picture names it")
    (testing "no album read, or one that names no song, is the note as it was"
      (let [before (note nil)]
        (is (not (str/includes? before "🎵")))
        (is (not (str/includes? before "song=")))
        (is (= before (note {:medium "music" :publisher-guid artist})
               (note {:medium "music" :artist "Strange Love"})))))
    (testing "only a music feed names a song: a remote item can be an episode"
      (is (not (str/includes? (note (assoc song-album :medium "podcast")) "🎵")))
      (is (not (str/includes? (note (dissoc song-album :medium)) "🎵"))))))

(defn- song-poll!
  "One poll of a music show's boost on the plain bot, with the song's album
   answering `album` from its read. Answers the published notes."
  [album]
  (let [a (atom {"cursor" 50 "recent" [] "feeds" {album-guid "https://x.example/album.xml"}})
        published (atom [])
        t1 (tx "h1" 100)
        b (-> (boost "h1" 100)
              (assoc-in [:boostagram :remote-feed-guid] album-guid)
              (assoc-in [:boostagram :remote-item-guid] "03990582"))]
    (with-redefs [nwc/list-transactions! (wallet-after [t1])
                  nwc/transaction->boost {t1 b}
                  bot/feed-context (fn [_ _] nil)
                  bot/read-feed-at (fn [_ url item]
                                     (when (and (= url "https://x.example/album.xml") (= item "03990582"))
                                       (album)))
                  bot/store-boost! (fn [_ _] {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ e] (swap! published conj e) {:ok? true :results []})]
      (bot/poll-once! (ctx a :feed-lookup? true) ::session))
    @published))

(deftest a-song-is-named-end-to-end-and-a-failed-read-costs-only-the-line
  (let [[e] (song-poll! (constantly song-album))]
    (is (str/includes? (:content e) "🎵 Cats in the Hall by Strange Love")))
  (testing "the album read failing -- read-feed-at answers nil for every
            failure -- still publishes the note, as it was"
    (let [published (song-poll! (constantly nil))]
      (is (= 1 (count published)))
      (is (not (str/includes? (:content (first published)) "🎵")))
      (is (str/starts-with? (:content (first published)) "⚡ Boost ⚡\n\nhi\n\nBoosted 2100 sats → Podcasting 2.0")))))

(deftest a-post-names-the-song-the-note-names
  (let [posts (atom []) media (atom [])]
    (with-redefs [banner/banner-png (fn [params _] (swap! media conj params) (byte-array 4))
                  mastodon/upload-media! (fn [_ _ alt] alt)
                  mastodon/post-status! (fn [_ req] (swap! posts conj req) {:ok? true :id "1"})]
      (bot/publish-mastodon! (masto-ctx (atom {}))
                             (bg/normalize {"action" "boost" "podcast" "Homegrown Hits"
                                            "episode" "Homegrown Hits Episode 160"
                                            "value_msat_total" 333000})
                             {:payment-hash "h1" :song {:title "Cats in the Hall" :artist "Strange Love"}}))
    (is (str/includes? (:text (first @posts)) "\n🎵 Cats in the Hall by Strange Love\n"))
    (is (= ["Cats in the Hall" "Strange Love"] ((juxt :song :artist) (first @media)))
        "the attached picture is drawn from the same song")
    (is (str/ends-with? (first (:media-ids (first @posts))) "— Cats in the Hall by Strange Love")
        "and its alt text says it")))

(deftest announced-boosts-never-push-out-a-wallet-entry
  ;; a poll reads its newest transaction again every time; only that
  ;; payment's remembered event_id stops a second note
  (let [a (atom {"cursor" nil "recent" []})
        stored (atom 0)
        published (atom 0)]
    (with-redefs [nwc/list-transactions! (fn [_ _] [::tx1])
                  nwc/transaction->boost {::tx1 (boost "h1" 100)}
                  bot/store-boost! (fn [_ _] (swap! stored inc) {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  relay/publish-to-relays! (fn [_ _] (swap! published inc) {:ok? true :results []})]
      (bot/poll-once! (ctx a) ::session)
      (is (= [1 1] [@stored @published]))
      (swap! a (fn [s] (reduce #(#'bot/remember %1 {"payment_hash" (str "api:" %2) "skipped" "dry-run" "source" "api"})
                               s (range 600))))
      (bot/poll-once! (ctx a) ::session)
      (is (= [1 1] [@stored @published]) "the same payment is not stored or published again")
      (is (= 500 (count (get @a "api_recent")))))))

;; ~~~~~~~~~~~~~~~~~~~ "nostr": false ~~~~~~~~~~~~~~~~~~~
;;
;; The payer chose "Don't post". The payment, its BoostBox record and MSP's
;; chart are as for any boost; no Nostr event is made for it, ever.

(defn- keysend-tx
  "A keysend as the wallet lists it, its TLV holding `fields` over a boost."
  [hash settled-at fields]
  {"payment_hash" hash "amount" 21000 "settled_at" settled-at
   "metadata" {"tlv_records"
               [{"type" 7629169
                 "value" (nostr/bytes->hex
                          (.getBytes (json/write-value-as-string
                                      (merge {"action" "boost" "app_name" "Fountain" "name" "MSP 2.0"
                                              "podcast" "A Show" "message" "hi" "value_msat_total" 2100000
                                              "guid" "c90e609a-df1e-596a-bd5e-57bcc8aad6cc"}
                                             fields))
                                     "UTF-8"))}]}})

(defn- off-poll!
  "Poll `txs` with every way out of the process recorded. Answers what went
   where, and the poll's log pairs by event."
  [c txs & {:keys [link polls] :or {polls 1}}]
  (let [out (atom {:events [] :stored [] :posts [] :zap-lookups 0 :sent [] :logs []})
        put! (fn [k v] (swap! out update k conj v))]
    (with-redefs [nwc/list-transactions! (fn [_ _] txs)
                  bot/fetch-boost-metadata! (fn [_] link)
                  bot/store-boost! (fn [_ p] (put! :stored p) {:id "01K9" :url "https://tardbox.com/boost/01K9"})
                  bot/publish-mastodon! (fn [_ b _] (put! :posts b) "109")
                  zaps/find-spent! (fn [& _] (swap! out update :zap-lookups inc) nil)
                  fwd/send! (fn [_ batch] (swap! out update :sent into batch) {:ok? true :status 200})
                  relay/publish-to-relays! (fn [_ e] (put! :events e) {:ok? true :results []})
                  mulog-core/log* (fn [_ event pairs]
                                    (put! :logs (assoc (apply hash-map pairs) :event event)))]
      (dotimes [_ polls] (bot/poll-once! c ::session)))
    @out))

(defn- poll-line [out] (first (filter #(= ::bot/poll (:event %)) (:logs out))))

(deftest a-boost-kept-off-nostr-is-stored-and-never-announced
  (doseq [v [false "False "]]
    (testing (pr-str v)
      (let [a (atom {"cursor" 50 "recent" []})
            t (keysend-tx (str "off-" (pr-str v)) 100 {"nostr" v})
            out (off-poll! (masto-ctx a :app-zap-lookup? true) [t] :polls 3)]
        (is (empty? (:events out)))
        (is (empty? (:posts out)) "nor on Mastodon, from where a bridge carries posts to Nostr")
        (is (zero? (:zap-lookups out)) "no relay is asked about it either")
        (is (= [false] (map #(get % "nostr") (:stored out)))
            "one BoostBox record, as for any boost, which says so too")
        (is (= {:off-nostr 1} (:skipped (poll-line out))))
        (is (zero? (:boosts (poll-line out))))
        (is (= 1 (count (filter #(= :off-nostr (:reason %)) (:logs out)))) "narrated once in three polls")
        (is (= 100 (get @a "cursor")) "it is done with")
        (is (= "off-nostr" (get (first (get @a "recent")) "skipped")))))))

(deftest a-boost-without-a-no-is-announced-as-before
  (doseq [[i fields] (map-indexed vector [{} {"nostr" nil} {"nostr" true} {"nostr" "x"} {"nostr" {"a" 1}}
                                          {"message" "\"nostr\": false"}])]
    (let [a (atom {"cursor" 50 "recent" []})
          out (off-poll! (ctx a) [(keysend-tx (str "on-" i) 100 fields)])]
      (is (= 1 (count (:events out))) (pr-str fields))
      (is (= {} (:skipped (poll-line out)))))))

(deftest a-boost-link-can-keep-a-boost-off-nostr
  (let [a (atom {"cursor" 50 "recent" []})
        out (off-poll! (ctx a) [link-tx] :link (assoc linked-metadata "nostr" false) :polls 2)]
    (is (empty? (:events out)))
    (is (empty? (:stored out)) "its record is where the link points")
    (is (= {:off-nostr 1} (:skipped (poll-line out))))
    (is (= "off-nostr" (get (first (get @a "recent")) "skipped"))))
  (testing "a TLV that is not a boost still speaks for a link on the same payment"
    (let [a (atom {"cursor" 50 "recent" []})
          t (assoc (keysend-tx "both" 100 {"action" "stream" "nostr" false})
                   "description" (get link-tx "description"))]
      (is (empty? (:events (off-poll! (ctx a) [t] :link linked-metadata)))))))

(deftest a-boost-kept-off-nostr-stays-off-after-a-lost-state-and-a-failed-store
  (testing "a backfill with no memory of it"
    (let [a (atom {})]
      (is (empty? (:events (off-poll! (ctx a :backfill-sec 1000000) [(keysend-tx "lost" 100 {"nostr" false})]))))))
  (testing "a retry of a payment already stored"
    (let [a (atom {"cursor" 50 "recent" [{"payment_hash" "again" "boost_id" "01K9"
                                          "url" "https://tardbox.com/boost/01K9"}]})
          out (off-poll! (ctx a) [(keysend-tx "again" 100 {"nostr" false})])]
      (is (empty? (:events out)))
      (is (empty? (:stored out)))))
  (testing "a dry run shows no note for it"
    (let [a (atom {"cursor" 50 "recent" []})
          out (off-poll! (ctx a :dry-run? true) [(keysend-tx "dry" 100 {"nostr" false})])]
      (is (not-any? #(= ::bot/dry-run-note (:event %)) (:logs out))))))

(deftest a-boost-kept-off-nostr-still-reaches-the-chart
  (let [a (atom {"cursor" 50 "recent" []})
        out (off-poll! (fwd-ctx a) [(keysend-tx "chart" 100 {"nostr" false})])]
    (is (empty? (:events out)))
    (is (= ["chart"] (hashes (:sent out))))
    (is (false? (get (json/read-value (get (first (:sent out)) "tlv")) "nostr")) "with the payer's own bytes")))

(deftest one-leg-kept-off-nostr-keeps-the-boosts-next-leg-off
  (let [off (assoc-in app-split [:boostagram :nostr] false)
        a (atom {"cursor" 1793111000 "recent" []})
        {:keys [published]} (two-payments-poll! a (ctx a) [app-split-tx feed-split-tx]
                                                {app-split-tx off feed-split-tx feed-split})]
    (is (empty? published) "the same boost, paid again by an app that marked only one leg")))
