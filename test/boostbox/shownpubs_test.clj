(ns boostbox.shownpubs-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [boostbox.boostagram :as bg]
            [boostbox.boostrshows :as shows]
            [boostbox.nostr :as nostr]
            [boostbox.nostrbot :as bot]
            [boostbox.shownpubs :as shownpubs]))

(defn- key-of [c] (nostr/hex->bytes (apply str (repeat 64 c))))
(defn- pubkey-of [c] (nostr/bytes->hex (nostr/x-only-pubkey (key-of c))))
(defn- npub-of [c] (nostr/->npub (nostr/x-only-pubkey (key-of c))))

(def show "c1959795-28f1-502d-ad3e-70abf5a034a9")

(defn- edn [m] (pr-str m))

(deftest the-shipped-list-is-valid
  ;; The bot reads the list at start and refuses a bad entry, so a bad line
  ;; must fail here, in CI, not in production.
  (is (map? (shownpubs/load-table))))

(deftest the-list-is-keyed-by-guid-and-checked
  (let [table (shownpubs/parse (edn {(str/upper-case show) {:show "v4vmusic Show"
                                                            :npubs [(npub-of "1") (npub-of "2") (npub-of "1")]}}))]
    (is (= [(pubkey-of "1") (pubkey-of "2")] (mapv :pubkey (shownpubs/listed table show)))
        "the guid matches in any case, and a person listed twice is tagged once")
    (is (= [] (shownpubs/listed table "41aace28-8679-5ef1-9958-75cf76c2b5f0")) "an unlisted show tags nobody")
    (is (= [] (shownpubs/listed table nil)))
    (is (= [] (shownpubs/listed nil show)) "a bot built without the list tags nobody from it"))
  (testing "a bad entry stops the load, so a person is never silently not tagged"
    (doseq [[why m] [["a name is not a guid" {"v4vmusic Show" {:show "x" :npubs [(npub-of "1")]}}]
                     ["no :show" {show {:npubs [(npub-of "1")]}}]
                     ["no npubs" {show {:show "x" :npubs []}}]
                     ["a list, not a vector" {show {:show "x" :npubs (list (npub-of "1"))}}]
                     ["more than the cap" {show {:show "x" :npubs (mapv npub-of ["1" "2" "3" "4" "5"])}}]
                     ["hex is not an npub" {show {:show "x" :npubs [(pubkey-of "1")]}}]
                     ["a typo'd npub" {show {:show "x" :npubs [(str (subs (npub-of "1") 0 20) "qqqq")]}}]
                     ["one guid twice" {show {:show "x" :npubs [(npub-of "1")]}
                                        (str/upper-case show) {:show "x" :npubs [(npub-of "2")]}}]]]
      (is (thrown? clojure.lang.ExceptionInfo (shownpubs/parse (edn m))) why))
    (is (thrown? clojure.lang.ExceptionInfo (shownpubs/parse "[]")) "not a map")))

(defn- note [table b feed-ctx & {:as overrides}]
  (bot/build-note (merge {:seckey (key-of "9") :boostbox-url "https://tardbox.com" :feed-lookup? false
                          :show-npubs table}
                         overrides)
                  b {:boost-url "u" :received-msat 21000 :feed-ctx feed-ctx}))

(defn- p-tags [e] (vec (for [[k v] (:tags e) :when (= "p" k)] v)))

(deftest a-listed-show-tags-its-people
  (let [table (shownpubs/parse (edn {show {:show "v4vmusic Show" :npubs [(npub-of "1") (npub-of "2")]}}))
        b (bg/normalize {"action" "boost" "podcast" "v4vmusic" "guid" show "value_msat_total" 21000})
        person (fn [c] {:npub (npub-of c) :pubkey (pubkey-of c)})]
    (is (= [(pubkey-of "1") (pubkey-of "2")] (p-tags (note table b nil)))
        "the feed names nobody (or could not be read): the list's people")
    (is (= [(pubkey-of "3") (pubkey-of "1") (pubkey-of "2")]
           (p-tags (note table b {:npubs [(person "3") (person "1")]})))
        "the feed's own npubs first, then the list's, each once")
    (is (= 4 (count (p-tags (note table b {:npubs (mapv person ["3" "4" "5" "6"])}))))
        "still no more than four")
    (is (= [] (p-tags (note table (assoc b :feed-guid "41aace28-8679-5ef1-9958-75cf76c2b5f0") nil)))
        "another show's boost tags nobody")
    (is (str/includes? (:content (note table b nil))
                       (str "\n\n👥 nostr:" (npub-of "1") " nostr:" (npub-of "2")))
        "a tag notifies; the body names them, so a client shows who")
    (is (= [(pubkey-of "3")]
           (p-tags (note table b {:npubs [(person "3")]} :recipient-names #{"msp 2.0"})))
        "the msp-bot keeps the feed's npubs but not the list: Boostr's note already tags them")))

(defn- mentions
  "The pubkeys a note's body mentions as nostr:npub1…, in order."
  [e]
  (vec (for [[_ n] (re-seq #"nostr:(npub1[02-9ac-hj-np-z]+)" (:content e))]
         (nostr/bytes->hex (nostr/decode-key n "npub")))))

(deftest every-tagged-person-is-named-in-the-text
  ;; Chad, 2026-12-14: a YATA note p-tagged both hosts and Nostur showed
  ;; nobody. Clients show a person where the body mentions them (NIP-27).
  (let [table (shownpubs/parse (edn {show {:show "v4vmusic Show" :npubs [(npub-of "1") (npub-of "2")]}}))
        b (bg/normalize {"action" "boost" "podcast" "v4vmusic" "guid" show "value_msat_total" 21000
                         "sender_npub" (npub-of "7")})
        person (fn [c] {:npub (npub-of c) :pubkey (pubkey-of c)})]
    (doseq [[why e] [["the list only" (note table b nil)]
                     ["the feed's, then the list's" (note table b {:npubs [(person "3") (person "1")]})]
                     ["over the cap" (note table b {:npubs (mapv person ["3" "4" "5" "6"])})]
                     ["the msp-bot: the feed's only" (note table b {:npubs [(person "3")]} :recipient-names #{"msp 2.0"})]
                     ["a feed that wrote nostr:npub1…" (note table b {:npubs [{:npub (str "nostr:" (npub-of "3")) :pubkey (pubkey-of "3")}]})]]]
      (testing why
        (is (seq (p-tags e)))
        (is (= (p-tags e) (mentions e)) "the same people, in the same order, each once")
        (is (= 1 (count (re-seq #"👥" (:content e)))) "on one line")
        (is (re-find #"\n\nhttps://tardbox\.com/og/boost\.png\?[^\n]+$" (:content e))
            "the banner is still the last line, on its own, so it still previews")))
    (is (not (str/includes? (:content (note table b nil)) (npub-of "7")))
        "never the sender: payer-written, and not a p tag")
    (let [e (note table (assoc b :feed-guid "41aace28-8679-5ef1-9958-75cf76c2b5f0") nil)]
      (is (= [] (p-tags e)))
      (is (not (str/includes? (:content e) "👥")) "nobody tagged: no line")
      (is (not (str/includes? (:content e) "nostr:"))))))

(deftest the-show-list-groups-notes-by-the-host-guid
  (let [table (shownpubs/parse (edn {show {:show "v4vmusic Show" :npubs [(npub-of "1")]}}))
        sign (fn [k b] (bot/build-note {:seckey (key-of k) :boostbox-url "https://tardbox.com" :feed-lookup? false
                                        :show-npubs table}
                                       (bg/normalize (merge {"action" "boost" "value_msat_total" 21000} b))
                                       {:boost-url "u" :received-msat 21000 :settled-at 1790000000}))
        album "8d3aa9e5-1e42-5108-a7e0-463883d35e14"
        a (sign "9" {"podcast" "v4vmusic" "guid" show})
        b (sign "9" {"podcast" "v4vmusic Show" "guid" show "remote_feed_guid" album})
        c (sign "9" {"podcast" "v4vmusic Show" "guid" show "message" "again"})
        other (sign "9" {"podcast" "Some Album" "guid" album})
        stranger (sign "8" {"podcast" "v4vmusic" "guid" show})
        forged (assoc c :id (:id other))
        rows (shows/summarize (pubkey-of "9") table [a b c c other stranger forged])]
    (is (= [{:guid show :names ["v4vmusic Show" "v4vmusic"] :notes 3 :tagged 3 :listed? true :last 1790000000}
            {:guid album :names ["Some Album"] :notes 1 :tagged 0 :listed? false :last 1790000000}]
           rows)
        "a remote album counts for the show it was played on; another key's notes, copies and forgeries do not count")
    (is (str/includes? (shows/render rows) show))))

(deftest a-boost-with-no-feed-guid-finds-the-show
  ;; Chad, 2026-12-14: "this didn't tag the hosts". BoostMeBitch and
  ;; BoostMeBuddy never send blip-10's `guid`. They send the show's feed
  ;; address as `url`, and `remote_feed_guid` names the show on an episode
  ;; boost but the album inside a song window. Four Boostr notes for listed
  ;; shows (v4vmusic Show twice, YATA, Homegrown Hits) tagged nobody.
  (let [table (shownpubs/parse (edn {show {:show "v4vmusic Show" :npubs [(npub-of "1") (npub-of "2")]}}))
        album "8d3aa9e5-1e42-5108-a7e0-463883d35e14"
        episode "da49acad-582e-460f-a18b-7bb6e69db6fc"
        wire {"action" "boost" "app_name" "BoostMeBitch" "feed_title" "v4vmusic Show"
              "url" "https://cdn.kolomona.com/podcasts/v4vmusic/v4vmusic-rss.xml" "feedID" 7037193
              "episode_guid" episode "value_msat_total" 21000}
        episode-boost (bg/normalize (assoc wire "remote_feed_guid" show "remote_item_guid" episode))
        song-boost (bg/normalize (assoc wire "remote_feed_guid" album
                                        "remote_item_guid" "514b299d-935b-4424-9ab4-62eecf7ef0a7"))
        listed [(pubkey-of "1") (pubkey-of "2")]]
    (is (nil? (:feed-guid episode-boost)) "the shape BMB sends: no feed guid")
    (is (= listed (p-tags (note table episode-boost {:guid show})))
        "an episode boost: the show's feed, read from `url`, names its own guid")
    (is (= listed (p-tags (note table episode-boost nil)))
        "an episode boost whose feed could not be read: remote_feed_guid is the show")
    (is (= listed (p-tags (note table song-boost {:guid show})))
        "a song-window boost: remote_feed_guid is the album, and the show's feed names the show")
    (is (str/includes? (:content (note table song-boost {:guid show}))
                       (str "👥 nostr:" (npub-of "1") " nostr:" (npub-of "2")))
        "and the body names them")
    (is (= [] (p-tags (note table song-boost nil)))
        "a song-window boost with no feed read: the album is not the show")
    (is (= [] (p-tags (note table (bg/normalize (assoc wire "remote_feed_guid" show
                                                       "remote_item_guid" "514b299d-935b-4424-9ab4-62eecf7ef0a7"))
                            nil)))
        "remote_feed_guid stands for the show only when it names the boosted episode")
    (is (= [] (p-tags (note table (assoc episode-boost :feed-guid "41aace28-8679-5ef1-9958-75cf76c2b5f0")
                            {:guid show})))
        "a feed guid the app sent still wins: the feed read does not add a second show")))
