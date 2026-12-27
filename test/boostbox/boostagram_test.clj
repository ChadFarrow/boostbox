(ns boostbox.boostagram-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.string :as str]
            [boostbox.boostagram :as bg]
            [boostbox.nostr :as nostr]))

;; A realistic blip-10 payload as a podcast app sends it in TLV 7629169.
;; Note `ts` is seconds into the episode and `value_msat` is only this split's
;; share -- both are routinely misread.

;; The booster's identity from a real BoostMeBitch boost: sender_npub and
;; sender_id are the same key, in bech32 and in hex.
(def bmb-npub "npub177fz5zkm87jdmf0we2nz7mm7uc2e7l64uzqrv6rvdrsg8qkrg7yqx0aaq7")
(def bmb-hex "f7922a0adb3fa4dda5eecaa62f6f7ee6159f7f55e08036686c68e08382c34788")

(def fountain-tlv
  {"podcast" "Podcasting 2.0"
   "feedID" 920666
   "episode" "Episode 158: The Big One"
   "itemID" "16795090"
   "guid" "c90e609a-df1e-596a-bd5e-57bcc8aad6cc"
   "episode_guid" "d98d189b-dc7b-45b1-8720-d4b98690f31f"
   "action" "boost"
   "app_name" "Fountain"
   "app_version" "1.1.9"
   "message" "Great show!"
   "sender_name" "Alice"
   "sender_id" "abc123"
   "name" "TardBox"
   "ts" 1435
   "time" "00:23:55"
   "value_msat" 21000
   "value_msat_total" 2100000})

;; What Alby Hub's own parsed Boostagram struct looks like: numeric ids only,
;; every GUID dropped.
(def alby-parsed
  {"podcast" "Podcasting 2.0"
   "feedID" 920666
   "itemID" 16795090
   "episode" "Episode 158"
   "action" "boost"
   "app_name" "Fountain"
   "message" "Great show!"
   "sender_name" "Alice"
   "value_msat_total" 2100000})

(deftest normalize-reads-blip10-fields
  (let [b (bg/normalize fountain-tlv)]
    (is (= "boost" (:action b)))
    (is (= "Great show!" (:message b)))
    (is (= "Alice" (:sender-name b)))
    (is (= "TardBox" (:recipient-name b)) "blip-10 'name' is the recipient split name")
    (is (= "c90e609a-df1e-596a-bd5e-57bcc8aad6cc" (:feed-guid b)) "'guid' is the feed guid")
    (is (= "d98d189b-dc7b-45b1-8720-d4b98690f31f" (:item-guid b)) "'episode_guid' is the item guid")
    (is (= 1435 (:position b)) "'ts' is seconds into the episode")
    (is (= 2100000 (:value-msat-total b)))
    (is (= "920666" (:feed-id b)) "StringOrNumber coerced to string")))

(deftest normalize-handles-albys-lossy-struct
  (let [b (bg/normalize alby-parsed)]
    (is (= "boost" (:action b)))
    (is (nil? (:feed-guid b))
        "Alby's parsed boostagram has no GUIDs -- this is why the raw TLV is preferred")
    (is (nil? (:item-guid b)))
    (is (= "16795090" (:item-id b)) "numeric itemID still coerces to string")))

(deftest normalize-tolerates-junk
  (is (nil? (bg/normalize nil)))
  (is (nil? (bg/normalize "not a map")))
  (let [b (bg/normalize {"action" "BOOST" "message" "   " "ts" "1435" "value_msat" "21000"})]
    (is (= "boost" (:action b)) "action is lower-cased")
    (is (nil? (:message b)) "blank strings become nil")
    (is (= 1435 (:position b)) "numeric strings coerce")
    (is (= 21000 (:value-msat b)))))

(deftest only-boosts-are-republished
  (is (bg/boost? (bg/normalize fountain-tlv)))
  (is (not (bg/boost? (bg/normalize (assoc fountain-tlv "action" "stream")))))
  (is (not (bg/boost? (bg/normalize {})))))

(deftest the-actions-republished-can-be-widened
  (let [auto (bg/normalize (assoc fountain-tlv "action" "auto"))]
    (is (not (bg/boost? auto)) "the default is still manual boosts only")
    (is (bg/boost? auto #{"boost" "auto"}) "v4vmusic's auto-boosts, when asked for")
    (is (not (bg/boost? (bg/normalize (assoc fountain-tlv "action" "stream")) #{"boost" "auto"}))
        "naming other actions does not let streams through")))

(deftest recipient-names-pick-out-one-split
  (let [msp (bg/normalize (assoc fountain-tlv "name" " MSP 2.0 "))]
    (is (bg/recipient-match? msp nil) "no names means every recipient")
    (is (bg/recipient-match? msp #{}) "no names means every recipient")
    (is (bg/recipient-match? msp #{"msp 2.0"})
        "trimmed and case-folded, as MSP-2.0's own isMspSplit reads it")
    (is (not (bg/recipient-match? msp #{"boostr"})))
    (is (not (bg/recipient-match? (bg/normalize (dissoc fountain-tlv "name")) #{"msp 2.0"}))
        "a boostagram naming no recipient is nobody's split")))

(deftest feed-guids-pick-out-the-albums-that-agreed
  (let [album "c90e609a-df1e-596a-bd5e-57bcc8aad6cc"
        song-feed "917393e3-1b1e-5cef-ace4-edaa54e1f810"
        show (bg/normalize fountain-tlv)
        remote (bg/normalize (assoc fountain-tlv
                                    "guid" "8d9ea0ef-ca36-5e1f-9a1a-ea7fc1dd4b77"
                                    "remote_feed_guid" (str/upper-case song-feed)))]
    (is (bg/feed-listed? show nil) "no list means every feed")
    (is (bg/feed-listed? show #{}) "no list means every feed")
    (is (bg/feed-listed? show #{album}) "the feed the boost was sent on")
    (is (bg/feed-listed? remote #{song-feed})
        "the remote song's feed, case-folded: a music show's boost names the artist's album there")
    (is (not (bg/feed-listed? remote #{album})))
    (is (not (bg/feed-listed? (bg/normalize (dissoc fountain-tlv "guid")) #{album}))
        "a boost naming no feed is nobody's album")
    (is (bg/feed-listed? show #{song-feed} [(str/upper-case song-feed)])
        "or the artist, from the publisher feed the album names")
    (is (not (bg/feed-listed? show #{song-feed} [nil])))))

(deftest generators-pick-out-the-feeds-built-with-msp
  (let [msp "MSP 2.0 - Music Side Project Studio"
        listed #{(str/lower-case msp)}]
    (is (bg/generator-listed? nil ["Fountain"]) "no generators means every feed")
    (is (bg/generator-listed? #{} []) "no generators means every feed, read or not")
    (is (bg/generator-listed? listed [msp]))
    (is (bg/generator-listed? listed [(str "  " (str/upper-case msp) " ")])
        "trimmed and case-folded, as the recipient name is")
    (is (bg/generator-listed? listed ["Podhome (https://www.podhome.fm)" msp])
        "either feed: a music show's boost is MSP's when the song's album is")
    (is (not (bg/generator-listed? listed ["MSP 2.0"])) "the whole name, not a prefix")
    (is (not (bg/generator-listed? listed [(str msp " (fork)")])))
    (is (not (bg/generator-listed? listed ["Sovereign Feeds" "Fountain"]))
        "a show that only supports MSP with a split")
    (is (not (bg/generator-listed? listed [])) "a feed that could not be read was built by nothing")
    (is (not (bg/generator-listed? listed [nil])))))

(deftest boost-payload-mapping
  (let [b (bg/normalize fountain-tlv)
        p (bg/->boost-payload b {:received-msat 21000 :settled-at 1757275200})]
    (is (= "boost" (get p "action")))
    (is (= 21000 (get p "value_msat")))
    (is (= 2100000 (get p "value_msat_total")))
    (is (= 1.0 (get p "split")) "1% of the total landed here")
    (is (= "2025-09-07T20:00:00Z" (get p "timestamp")) "wall clock comes from the payment")
    (is (= 1435 (get p "position")) "position is seconds into the episode")
    (is (= "Podcasting 2.0" (get p "feed_title")))
    (is (= "c90e609a-df1e-596a-bd5e-57bcc8aad6cc" (get p "feed_guid")))
    (is (= "d98d189b-dc7b-45b1-8720-d4b98690f31f" (get p "item_guid")))
    (is (not (contains? p "value_usd")) "absent fields are omitted, not sent as null")))

;; BoostBox stores one record per payment leg and ties a boost's legs together
;; with `group`; blip-10 calls the same id `uuid`, and BoostMeBitch sends it on
;; every leg. A keysend leg stored without it is a boost of its own on the
;; homepage, beside the LNURL legs the app stored itself.
(deftest a-stored-leg-keeps-its-boost-group
  (let [uuid "48964d4a-51d1-4328-a1b2-02a6bb4aed97"
        payload #(bg/->boost-payload (bg/normalize %) {})]
    (is (= uuid (get (payload (assoc fountain-tlv "uuid" uuid)) "group")))
    (is (= uuid (get (payload (assoc fountain-tlv "group" uuid)) "group"))
        "BoostBox's own spelling")
    (is (not (contains? (payload fountain-tlv) "group")))))

(deftest received-amount-beats-the-apps-claim
  (let [b (bg/normalize (assoc fountain-tlv "value_msat" 999999))
        p (bg/->boost-payload b {:received-msat 21000 :settled-at 0})]
    (is (= 21000 (get p "value_msat"))
        "what actually arrived wins over what the app said it sent")))

(deftest boost-payload-always-satisfies-required-schema-bounds
  (testing "BoostMetadata requires action/split/value_msat/value_msat_total/timestamp"
    (doseq [tlv [{} {"action" "boost"} {"value_msat_total" 0} fountain-tlv]]
      (let [p (bg/->boost-payload (bg/normalize tlv) {})]
        (is (contains? #{"boost" "stream"} (get p "action")))
        (is (>= (get p "value_msat") 1) "schema requires min 1")
        (is (>= (get p "value_msat_total") 1) "schema requires min 1")
        (is (>= (get p "split") 0.0))
        (is (string? (get p "timestamp")))
        (is (inst? (java.time.Instant/parse (get p "timestamp"))) "must be ISO-8601")))))

(deftest nip73-tags
  (testing "the full tag set, in boostmebitch's emission order"
    (is (= [["i" "podcast:guid:c90e609a-df1e-596a-bd5e-57bcc8aad6cc"]
            ["k" "podcast:guid"]
            ["i" "podcast:item:guid:d98d189b-dc7b-45b1-8720-d4b98690f31f"]
            ["k" "podcast:item:guid"]
            ["r" "https://tardbox.com/boost/01K9"]
            ["p" "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"]
            ["imeta" "url https://tardbox.com/og/boost.png?sats=2100"
             "m image/png" "dim 1200x300"]
            ["amount" "2100000"]
            ["client" "Boostr_Bot"]
            ["app" "Fountain" "1.1.9"]
            ["recipient" "TardBox"]
            ["t" "boostagram"]
            ["t" "value4value"]]
           (bg/->nip73-tags (bg/normalize fountain-tlv)
                            {:boost-url "https://tardbox.com/boost/01K9"
                             :npubs [{:npub "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
                                      :pubkey "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"}]
                             :banner-url "https://tardbox.com/og/boost.png?sats=2100"
                             :total-msat 2100000}))))

  (testing "the artist, from the album feed's podcast:publisher, is NIP-73's
            publisher id: one guid every album of theirs shares. Validated and
            lower-cased like a feed guid, and named once however many feeds
            named it"
    (is (= [["i" "podcast:guid:c90e609a-df1e-596a-bd5e-57bcc8aad6cc"]
            ["k" "podcast:guid"]
            ["i" "podcast:item:guid:d98d189b-dc7b-45b1-8720-d4b98690f31f"]
            ["k" "podcast:item:guid"]
            ["i" "podcast:publisher:guid:1a197bac-95ae-53bd-bf6d-40ba8b551088"]
            ["k" "podcast:publisher:guid"]]
           (take 6 (bg/->nip73-tags (bg/normalize fountain-tlv)
                                    {:publisher-guids ["1A197BAC-95AE-53BD-BF6D-40BA8B551088"
                                                       "1a197bac-95ae-53bd-bf6d-40ba8b551088"
                                                       "not-a-guid" nil]})))))

  (testing "Alby's parsed struct drops every GUID, so a boost through it is
            publishable but untagged -- the constants and the paying app are
            all that is left to say"
    (is (= [["client" "Boostr_Bot"] ["app" "Fountain"]
            ["t" "boostagram"] ["t" "value4value"]]
           (bg/->nip73-tags (bg/normalize alby-parsed) {}))))

  (testing "a malformed feed guid is dropped rather than emitted"
    (is (= [["client" "Boostr_Bot"] ["recipient" "TardBox"]
            ["t" "boostagram"] ["t" "value4value"]]
           (bg/->nip73-tags (bg/normalize (assoc fountain-tlv
                                                 "guid" "920666"
                                                 "episode_guid" ""
                                                 "app_name" nil))
                            {}))))

  (testing "a non-UUID item guid is still tagged: RSS <item><guid> is an
            arbitrary string, and requiring a UUID would drop episode tags for
            almost every real feed"
    (let [tags (bg/->nip73-tags
                (bg/normalize (assoc fountain-tlv
                                     "episode_guid" "https://example.com/ep/42?a=B"))
                {})]
      (is (some #(= ["i" "podcast:item:guid:https://example.com/ep/42?a=B"] %) tags))
      (is (some #(= ["k" "podcast:item:guid"] %) tags))))

  (testing "a remote item boost tags the remote feed and episode too: the
            payment settles on the host feed's splits, but the thing boosted
            lives elsewhere and its own audience must be able to find this"
    (let [tags (bg/->nip73-tags
                (bg/normalize (assoc fountain-tlv
                                     "remote_feed_guid" "8A9FBFA9-6C4C-5C3F-89A6-C1B4E1A0F9F1"
                                     "remote_item_guid" "https://example.com/track/7"))
                {})]
      (is (some #(= ["i" "podcast:guid:8a9fbfa9-6c4c-5c3f-89a6-c1b4e1a0f9f1"] %) tags)
          "a remote feed guid is a UUID, so it is lower-cased like any other")
      (is (some #(= ["i" "podcast:item:guid:https://example.com/track/7"] %) tags)
          "a remote item guid is an arbitrary string, taken verbatim")
      (testing "and k names each kind once, not once per id"
        (is (= 1 (count (filter #(= ["k" "podcast:guid"] %) tags))))
        (is (= 1 (count (filter #(= ["k" "podcast:item:guid"] %) tags)))))))

  (testing "an app that repeats the host guid in the remote field does not get
            the same i tag twice"
    (let [tags (bg/->nip73-tags
                (bg/normalize (assoc fountain-tlv
                                     "remote_feed_guid" (get fountain-tlv "guid")))
                {})]
      (is (= 1 (count (filter #(and (= "i" (first %))
                                    (str/starts-with? (second %) "podcast:guid:"))
                              tags))))))

  (testing "a malformed remote guid is dropped, exactly as a local one is: a
            bad i tag pollutes the global NIP-73 index forever"
    (let [tags (bg/->nip73-tags
                (bg/normalize (assoc fountain-tlv "remote_feed_guid" "not-a-uuid"))
                {})]
      (is (= 1 (count (filter #(and (= "i" (first %))
                                    (str/starts-with? (second %) "podcast:guid:"))
                              tags))))))

  (testing "a remote feed guid still tags even when the host feed sent none,
            and brings its own k with it"
    (let [tags (bg/->nip73-tags
                (bg/normalize (assoc fountain-tlv
                                     "guid" nil
                                     "remote_feed_guid" "8a9fbfa9-6c4c-5c3f-89a6-c1b4e1a0f9f1"))
                {})]
      (is (some #(= ["i" "podcast:guid:8a9fbfa9-6c4c-5c3f-89a6-c1b4e1a0f9f1"] %) tags))
      (is (= 1 (count (filter #(= ["k" "podcast:guid"] %) tags))))))

  (testing "the app version rides along as a third item, and its absence
            leaves a plain two-item app tag"
    (is (= ["app" "Fountain" "1.1.9"]
           (first (filter #(= "app" (first %))
                          (bg/->nip73-tags (bg/normalize fountain-tlv) {})))))
    (is (= ["app" "Fountain"]
           (first (filter #(= "app" (first %))
                          (bg/->nip73-tags (bg/normalize alby-parsed) {}))))))

  (testing "the booster's own npub rides along as a `sender` tag -- never as a
            `p`, which would notify whatever stranger a payer named"
    (let [tags (bg/->nip73-tags
                (bg/normalize (assoc fountain-tlv "sender_npub" bmb-npub))
                {})]
      (is (some #(= ["sender" bmb-npub] %) tags))
      (is (empty? (filter #(= "p" (first %)) tags))
          "a p tag here is a notification the recipient cannot decline")))

  (testing "BoostMeBitch's sender_id is the same key in hex, so it is read when
            no sender_npub arrives"
    (is (some #(= ["sender" bmb-npub] %)
              (bg/->nip73-tags
               (bg/normalize (assoc fountain-tlv "sender_id" bmb-hex "sender_npub" nil))
               {}))))

  (testing "every other app's sender_id is an app-internal string and must not
            be mistaken for a pubkey"
    (let [tags (bg/->nip73-tags (bg/normalize fountain-tlv) {})]
      (is (= "abc123" (:sender-id (bg/normalize fountain-tlv))))
      (is (empty? (filter #(= "sender" (first %)) tags)))))

  (testing "a malformed npub is dropped rather than published"
    (doseq [bad ["npub1notarealkey" "" "   " "nsec1abc" "zzzz"]]
      (is (empty? (filter #(= "sender" (first %))
                          (bg/->nip73-tags
                           (bg/normalize (assoc fountain-tlv "sender_npub" bad))
                           {})))
          (str "should drop " (pr-str bad)))))

  (testing "client vs app: `client` names who SIGNED the note, `app` who PAID.
            Putting the paying app in `client` would have every reader's client
            render this bot's note as 'via Fountain'."
    (let [tags (bg/->nip73-tags (bg/normalize fountain-tlv) {})]
      (is (= ["client" "Boostr_Bot"] (first (filter #(= "client" (first %)) tags))))
      (is (= ["app" "Fountain" "1.1.9"] (first (filter #(= "app" (first %)) tags)))))
    (testing "and the client name is the operator's to set"
      (is (= ["client" "MyBox"]
             (first (filter #(= "client" (first %))
                            (bg/->nip73-tags (bg/normalize fountain-tlv)
                                             {:client-name "MyBox"})))))))

  (testing "no app_name means no app tag, rather than an empty one"
    (is (not-any? #(= "app" (first %))
                  (bg/->nip73-tags (bg/normalize (dissoc fountain-tlv "app_name")) {}))))

  (testing "an over-long banner drops its imeta tag and nothing else.

            A relay that bounds a tag item rejects the whole event, so an
            artwork URL long enough to push the tag over would stop the note
            publishing at all. The body still names the banner, so every
            client that scans text still renders the picture."
    (let [long-url (str "https://tardbox.com/og/boost.png?art=" (apply str (repeat 520 "a")))
          tags (bg/->nip73-tags (bg/normalize fountain-tlv) {:banner-url long-url})]
      (is (not-any? #(= "imeta" (first %)) tags))
      (is (some #(= "client" (first %)) tags)))
    (testing "and one that just fits is kept"
      (let [url (str "https://x/" (apply str (repeat (- bg/max-tag-item-length 4 10) "a")))]
        (is (some #(= "imeta" (first %))
                  (bg/->nip73-tags (bg/normalize fountain-tlv) {:banner-url url}))))))

  (testing "a zero amount emits no amount tag: 0 msat is not a fact about a
            payment, it is the absence of one"
    (is (not-any? #(= "amount" (first %))
                  (bg/->nip73-tags (bg/normalize alby-parsed) {:total-msat 0})))))

(deftest guid-validation
  (testing "a feed guid must be a UUID"
    (is (bg/valid-feed-guid? "c90e609a-df1e-596a-bd5e-57bcc8aad6cc"))
    (is (bg/valid-feed-guid? "C90E609A-DF1E-596A-BD5E-57BCC8AAD6CC"))
    (is (not (bg/valid-feed-guid? "920666")))
    (is (not (bg/valid-feed-guid? "")))
    (is (not (bg/valid-feed-guid? nil)))
    (is (not (bg/valid-feed-guid? "c90e609a-df1e-596a-bd5e-57bcc8aad6c"))))
  (testing "an item guid is any non-blank string of sane length"
    (is (bg/valid-item-guid? "c90e609a-df1e-596a-bd5e-57bcc8aad6cc"))
    (is (bg/valid-item-guid? "https://example.com/episodes/42"))
    (is (bg/valid-item-guid? "PC20-0042"))
    (is (not (bg/valid-item-guid? "")))
    (is (not (bg/valid-item-guid? "   ")))
    (is (not (bg/valid-item-guid? nil)))
    (is (not (bg/valid-item-guid? (apply str (repeat 257 "x")))))))

(deftest feed-url-spellings
  (testing "blip-10 calls the feed address `url`"
    (is (= "https://example.com/rss"
           (:url (bg/normalize {"action" "boost" "url" "https://example.com/rss"})))))

  (testing "BoostMeBitch sends it as `boost_link`, and without reading that the
            feed is never fetched: no cover art on the banner, no p tags"
    (is (= "https://serve.podhome.fm/rss/7c6f7875-2b73-491e-b32c-e2c8d6e91d53"
           (:url (bg/normalize
                  {"action" "boost"
                   "boost_link" "https://serve.podhome.fm/rss/7c6f7875-2b73-491e-b32c-e2c8d6e91d53"})))))

  (testing "`url` wins when an app sends both: boost_link means a BoostBox
            permalink everywhere else in this repo, so it is read last"
    (is (= "https://example.com/rss"
           (:url (bg/normalize {"action" "boost"
                                "url" "https://example.com/rss"
                                "boost_link" "https://tardbox.com/boost/01K9"}))))))

(deftest real-boostmebitch-boost
  (testing "the whole tag set for a boost this bot actually received, taken
            verbatim from the stored record"
    (let [b (bg/normalize
             {"sender_id" bmb-hex
              "sender_name" "ChadF and 33 others"
              "app_version" "0.1.0"
              "app_name" "BoostMeBitch"
              "group" "06219bb3-546e-4cc7-92a5-215fbe20882b"
              "remote_feed_guid" "7c6f7875-2b73-491e-b32c-e2c8d6e91d53"
              "feed_title" "Chad and Reeds Podcast"
              "sender_npub" bmb-npub
              "action" "boost"
              "boost_link" "https://serve.podhome.fm/rss/7c6f7875-2b73-491e-b32c-e2c8d6e91d53"
              "value_msat" 1000
              "value_msat_total" 100000
              "recipient_name" "boostr"
              "feed_guid" "7c6f7875-2b73-491e-b32c-e2c8d6e91d53"})]
      (is (= [["i" "podcast:guid:7c6f7875-2b73-491e-b32c-e2c8d6e91d53"]
              ["k" "podcast:guid"]
              ["amount" "100000"]
              ["client" "Boostr_Bot"]
              ["app" "BoostMeBitch" "0.1.0"]
              ["recipient" "boostr"]
              ["sender" bmb-npub]
              ["t" "boostagram"]
              ["t" "value4value"]]
             (bg/->nip73-tags b {:total-msat 100000})))
      (testing "remote_feed_guid repeats feed_guid, and one i tag is emitted"
        (is (= 1 (count (filter #(= "i" (first %))
                                (bg/->nip73-tags b {}))))))
      (testing "and the feed address is now reachable for artwork and p tags"
        (is (= "https://serve.podhome.fm/rss/7c6f7875-2b73-491e-b32c-e2c8d6e91d53"
               (:url b)))))))

(deftest note-content
  (testing "the whole note, laid out as boostmebitch lays its own out"
    (is (= (str "\u26a1 Boost \u26a1\n"
                "\n"
                "Great show!\n"
                "\n"
                "Alice boosted 2100 sats \u2192 Podcasting 2.0\n"
                "\ud83d\udcfb Episode 158: The Big One\n"
                "\u25b6\ufe0f Listen on Fountain\n"
                "https://fountain.fm/episode/16795090\n"
                "\n"
                ;; no BoostBox permalink: it stays on the `r` tag, where a
                ;; client can still find it and a reader is not shown a preview
                ;; card whose whole content is a boost id
                "https://tardbox.com/og/boost.png?sats=2100")
           (bg/->note-content (bg/normalize fountain-tlv)
                              {:boost-url "https://tardbox.com/boost/01K9"
                               :banner-url "https://tardbox.com/og/boost.png?sats=2100"}))))

  (testing "the BoostBox permalink stays out of the body and on the `r` tag:
            a client that wants the full metadata still finds it, and a reader
            is not shown a preview card whose whole content is a boost id"
    (let [b (bg/normalize fountain-tlv)
          opts {:boost-url "https://tardbox.com/boost/01K9"
                :banner-url "https://tardbox.com/og/boost.png?sats=2100"}
          body (bg/->note-content b opts)
          tags (bg/->nip73-tags b opts)]
      (is (not (str/includes? body "/boost/01K9")))
      (is (some #(= ["r" "https://tardbox.com/boost/01K9"] %) tags))
      (testing "and the banner is still the last line, so it still renders"
        (is (str/ends-with? body "https://tardbox.com/og/boost.png?sats=2100")))))

  (testing "a boost with no message, show or sender still reads sensibly"
    (is (= "\u26a1 Boost \u26a1\n\nBoosted 1 sats"
           (bg/->note-content (bg/normalize {"action" "boost" "value_msat_total" 1000}) {}))))

  (testing "the headline falls back to what actually arrived when the
            boostagram omits value_msat_total, rather than reading 0 sats"
    (is (= "\u26a1 Boost \u26a1\n\nBoosted 21 sats"
           (bg/->note-content (bg/normalize {"action" "boost"})
                              {:received-msat 21000})))
    (is (= "\u26a1 Boost \u26a1\n\nBoosted 5 sats"
           (bg/->note-content (bg/normalize {"action" "boost" "value_msat" 5000})
                              {}))
        "and to the boostagram's own share if even that is missing"))

  (testing "the banner stands alone on the last line even with no permalink:
            a Nostr client decides whether a bare URL is an image from the text
            around it"
    (is (= "\u26a1 Boost \u26a1\n\nBoosted 1 sats\n\nhttps://b/x.png"
           (bg/->note-content (bg/normalize {"action" "boost" "value_msat_total" 1000})
                              {:banner-url "https://b/x.png"}))))

  (testing "the people the p tags notify are named in the body, above the
            banner, so a client shows who was tagged"
    (let [b (bg/normalize {"action" "boost" "value_msat_total" 1000})
          person {:npub bmb-npub :pubkey bmb-hex}]
      (is (= (str "\u26a1 Boost \u26a1\n\nBoosted 1 sats\n\n\ud83d\udc65 nostr:" bmb-npub "\n\nhttps://b/x.png")
             (bg/->note-content b {:banner-url "https://b/x.png" :npubs [person person]}))
          "once each, and the banner still last on its own")
      (is (= (str "\u26a1 Boost \u26a1\n\nBoosted 1 sats\n\n\ud83d\udc65 nostr:" bmb-npub)
             (bg/->note-content b {:npubs [person]}))
          "no banner: the line ends the note")
      (is (= (str "\u26a1 Boost \u26a1\n\nBoosted 1 sats\n\n\ud83d\udc65 nostr:" bmb-npub)
             (bg/->note-content b {:npubs [{:npub "npub1typo" :pubkey bmb-hex}]}))
          "named by the key the tag carries, not by the feed's spelling")
      (doseq [npubs [nil [] [{:pubkey "zz"}] [{:pubkey "abcd"}]]]
        (is (= "\u26a1 Boost \u26a1\n\nBoosted 1 sats" (bg/->note-content b {:npubs npubs}))
            "nobody, or no valid key: the note as it was")))))

(deftest banner-url-is-a-permanent-contract
  (testing "the parameter names are boostmebitch's, and every note ever
            published writes this URL into a signed kind:1"
    (is (= (str "https://tardbox.com/og/boost.png"
                "?art=https%3A%2F%2Fcdn.x%2Fa.png"
                "&title=Podcasting+2.0"
                "&ep=Episode+158%3A+The+Big+One"
                "&sats=2100")
           (bg/banner-url "https://tardbox.com" (bg/normalize fountain-tlv)
                          "https://cdn.x/a.png" 2100000))))

  (testing "an art URL is encoded, so a payer cannot smuggle another parameter
            in through their feed's cover address"
    (let [u (bg/banner-url "https://tardbox.com" (bg/normalize {"action" "boost"})
                           "https://evil/a.png&sats=999999" 1000)]
      (is (str/includes? u "%26sats%3D999999"))
      (is (= 1 (count (re-seq #"[?&]sats=" u))))))

  (testing "an account signing with its own name says so in `by`, added last so
            every URL published before it stays byte-identical"
    (is (= "https://tardbox.com/og/boost.png?sats=2100&by=MSP+2.0"
           (bg/banner-url "https://tardbox.com" (bg/normalize {"action" "boost"})
                          nil 2100000 "MSP 2.0"))))

  (testing "the default name adds nothing: that is the server's wordmark already"
    (is (= "https://tardbox.com/og/boost.png?sats=2100"
           (bg/banner-url "https://tardbox.com" (bg/normalize {"action" "boost"})
                          nil 2100000 bg/default-client-name)
           (bg/banner-url "https://tardbox.com" (bg/normalize {"action" "boost"})
                          nil 2100000 nil))))

  (testing "no base URL means no picture, never a broken link"
    (is (nil? (bg/banner-url nil (bg/normalize fountain-tlv) "https://cdn.x/a.png" 1000)))
    (is (nil? (bg/banner-url "  " (bg/normalize fountain-tlv) nil 1000))))

  (testing "a trailing slash on the base URL does not double up"
    (is (= "https://tardbox.com/og/boost.png"
           (bg/banner-url "https://tardbox.com//" (bg/normalize {"action" "boost"}) nil 0)))))

(deftest sats-formatting-is-locale-independent
  (is (= "1 sat" (bg/format-sats 1000)))
  (is (= "0 sats" (bg/format-sats 999)) "sub-sat amounts truncate")
  (is (= "2,100 sats" (bg/format-sats 2100000)))
  (is (= "0 sats" (bg/format-sats nil))))

(deftest the-note-and-the-html-page-count-sats-differently-on-purpose
  (testing "format-sats renders the HTML pages: grouped, and singular at one"
    (is (= ["1 sat" "2,100 sats"] [(bg/format-sats 1000) (bg/format-sats 2100000)])))
  (testing "note-sats renders the note, matching boostmebitch exactly: plain,
            always plural. Two functions rather than one because a boost note
            and a boost card showing different strings for the same payment is
            worse than either choice on its own -- change both or neither."
    (is (= ["1 sats" "2100 sats" "0 sats"]
           [(bg/note-sats 1000) (bg/note-sats 2100000) (bg/note-sats nil)]))))

(deftest tlv-hex-decoding
  (let [json "{\"action\":\"boost\",\"message\":\"héllo 🚀\"}"
        hex (nostr/bytes->hex (.getBytes json "UTF-8"))]
    (is (= json (bg/tlv-hex->string hex)) "round trips through hex as UTF-8")))

;; ~~~~~~~~~~~~~~~~~~~ Sender field-naming ~~~~~~~~~~~~~~~~~~~

(deftest titles-accept-boostbox-style-field-names
  (testing "blip-10 says podcast/episode, but senders modelled on BoostBox's own
            schema send feed_title/item_title -- a real BoostMeBitch payload"
    (let [b (bg/normalize {"action" "boost"
                           "feed_title" "LNURL Testing Podcast"
                           "item_title" "LNURL Test Episode 3"
                           "feed_guid" "9fe51a32-e08d-5ab7-9540-22a25c6bc2bf"
                           "item_guid" "c4dac22d-173f-4442-9b3b-5d89b20b26e6"
                           "sender_name" "ChadF"
                           "value_msat" 10000
                           "value_msat_total" 100000})]
      (is (= "LNURL Testing Podcast" (:podcast b)))
      (is (= "LNURL Test Episode 3" (:episode b)))
      (testing "so the note names the show instead of trailing off after the amount"
        (let [c (bg/->note-content b {})]
          (is (str/includes? c "ChadF boosted 100 sats \u2192 LNURL Testing Podcast"))
          (is (str/includes? c "LNURL Test Episode 3"))))
      (testing "and the stored boost keeps both titles"
        (let [p (bg/->boost-payload b {:received-msat 10000 :settled-at 1757288117})]
          (is (= "LNURL Testing Podcast" (get p "feed_title")))
          (is (= "LNURL Test Episode 3" (get p "item_title")))))))

  (testing "every BoostMetadata field name round-trips, not just the titles"
    (let [b (bg/normalize {"action" "boost"
                           "recipient_name" "boostr"
                           "position" 42
                           "feed_title" "Show" "item_title" "Ep"
                           "feed_guid" "9fe51a32-e08d-5ab7-9540-22a25c6bc2bf"
                           "value_msat_total" 100000})
          p (bg/->boost-payload b {:received-msat 10000 :settled-at 1757288117})]
      (is (= "boostr" (get p "recipient_name")))
      (is (= 42 (get p "position")))
      (is (= "Show" (get p "feed_title")))
      (is (= "Ep" (get p "item_title")))))

  (testing "the blip-10 names still win when both are present"
    (let [b (bg/normalize {"action" "boost"
                           "podcast" "canonical" "feed_title" "fallback"
                           "episode" "canonical-ep" "item_title" "fallback-ep"})]
      (is (= "canonical" (:podcast b)))
      (is (= "canonical-ep" (:episode b))))))

;; ~~~~~~~~~~~~~~~~~~~ Boost links ~~~~~~~~~~~~~~~~~~~

(deftest boost-link-is-origin-restricted
  (let [trusted ["https://tardbox.com"]]
    (testing "a BoostBox permalink is found however the description frames it"
      (is (= "https://tardbox.com/boost/01ABC"
             (bg/boost-link "rss::payment::boost https://tardbox.com/boost/01ABC hi" trusted)))
      (is (= "https://tardbox.com/boost/01ABC"
             (bg/boost-link "https://tardbox.com/boost/01ABC" trusted))
          "apps that do not use the rss::payment:: prefix still work")
      (is (= "https://tardbox.com/boost/01ABC"
             (bg/boost-link "see https://tardbox.com/boost/01ABC." trusted))
          "trailing sentence punctuation is not part of the URL"))

    (testing "naming origins locks the bot down to exactly those"
      (is (nil? (bg/boost-link "rss::payment::boost https://evil.example/x hi" trusted)))
      (is (nil? (bg/boost-link "https://tardbox.com.evil.example/x" trusted))
          "a lookalike host is a different origin")
      (is (nil? (bg/boost-link "just a message" trusted)))
      (is (nil? (bg/boost-link "http://tardbox.com/boost/01ABC" trusted))
          "http and https are different origins"))

    (testing "with no origins named, any https link is in scope -- apps POST to
              whichever BoostBox they run, and a podcaster cannot enumerate
              those in advance"
      (is (= "https://boostbox.someapp.com/boost/01X"
             (bg/boost-link "rss::payment::boost https://boostbox.someapp.com/boost/01X hi" [])))
      (testing "but plaintext http never is, and the address itself is checked
                separately at fetch time -- see nostrbot/fetchable-url?"
        (is (nil? (bg/boost-link "http://169.254.169.254/latest/meta-data/" [])))
        (is (nil? (bg/boost-link "http://localhost:8080/admin" [])))))))

(deftest payer-written-text-is-bounded
  (testing "every one of these is written by whoever paid us and ends up signed
            under the bot's own key"
    (let [b (bg/normalize {"action" "boost"
                           "message" (apply str (repeat 900 "x"))
                           "feed_title" (apply str (repeat 400 "t"))
                           "sender_name" (apply str (repeat 300 "n"))})]
      (is (= (inc bg/max-message-length) (count (:message b))) "capped, plus the ellipsis")
      (is (= (inc bg/max-title-length) (count (:podcast b))))
      (is (= (inc bg/max-name-length) (count (:sender-name b))))
      (is (str/ends-with? (:message b) "…"))))

  (testing "control characters are stripped so a payer cannot forge structure"
    (let [b (bg/normalize {"action" "boost"
                           "feed_title" (str "Ti" (char 7) "tle" (char 13) "X")
                           "message" (str "line1" (char 13) "overwrite")})]
      (is (= "TitleX" (:podcast b)))
      (is (= "line1overwrite" (:message b)))))

  (testing "a newline is ordinary in a message and not in a title"
    (let [b (bg/normalize {"action" "boost" "message" "a\nb" "feed_title" "a\nb"})]
      (is (= "a\nb" (:message b)))
      (is (= "ab" (:podcast b)))))

  (testing "short text is untouched"
    (is (= "row of ducks" (:message (bg/normalize {"action" "boost" "message" "row of ducks"}))))))

;; The two payments v4vmusic.com made to boostr@ for one boost on 2026-10-27
;; (tardbox 01M5YVXJ0TE31VHMMN55BDFPGV and 01M5YVY42FE12VG1HDJM726JZB): its own
;; split, then the feed's. They differ only in what each split is -- its name,
;; its share, and a uuid v4vmusic minted for each pass.
(def v4vms-leg
  {"action" "boost"
   "app_name" "v4vmusic-com"
   "app_version" "0.17.15"
   "sender_name" "Sir TJ The Wrathful"
   "sender_id" "v4vmusic-com-anon-osx6b042ff"
   "message" "Great episode, thanks Matt and inpc😎"
   "podcast" "V4V Music Spotlight (Phafe Presents)"
   "episode" "v4vms 007 inpc"
   "guid" "31e6e997-df26-59d5-9301-1f5928809566"
   "episode_guid" "06fa0fb3-880f-46b5-928e-096c21a2b5c0"
   "ts" 5714
   "value_msat_total" 777000})

(deftest the-legs-of-one-boost-share-a-key
  (let [app-split (bg/normalize (assoc v4vms-leg "name" "Boostr Bot - Boost to Nostr"
                                       "value_msat" 4000
                                       "uuid" "e6cc7c2b-12cc-4ce5-8fb5-fdf90672d2fc"))
        feed-split (bg/normalize (assoc v4vms-leg "name" "Boostr"
                                        "value_msat" 8000
                                        "uuid" "5569d650-8cec-4542-8719-2499b1498cdc"))
        k (bg/boost-key app-split)]
    (is (string? k))
    (is (= k (bg/boost-key feed-split))
        "the recipient, the share and the uuid are the split's, not the boost's")
    (testing "anything that makes it another boost makes it another key"
      (doseq [[field v] {"message" "Another one"
                         "value_msat_total" 1554000
                         "ts" 5800
                         "sender_id" "v4vmusic-com-anon-someone-else"
                         "episode_guid" "c498fddf-ce54-4e1c-a967-4e84958108ad"
                         "app_name" "Fountain"
                         "action" "auto"}]
        (is (not= k (bg/boost-key (bg/normalize (assoc v4vms-leg field v)))) field)))
    (testing "no sender id, no key: two listeners' boosts must never be taken for one"
      (is (nil? (bg/boost-key (bg/normalize (dissoc v4vms-leg "sender_id")))))
      (is (nil? (bg/boost-key (bg/normalize (assoc v4vms-leg "sender_id" "  "))))))))

(deftest boost-id-comes-off-the-end-of-the-url
  (is (= "01M1Z3KRQ0E27RZ2T0CT1B2NEE"
         (bg/boost-id-from-url "https://tardbox.com/boost/01M1Z3KRQ0E27RZ2T0CT1B2NEE")))
  (is (= "01ABC" (bg/boost-id-from-url "https://tardbox.com/boost/01ABC/")))
  (is (nil? (bg/boost-id-from-url nil))))

;; ~~~~~~~~~~~~~~~~~~~ Mastodon content ~~~~~~~~~~~~~~~~~~~

(deftest mastodon-content
  (let [b (bg/normalize {"podcast" "Podcasting 2.0"
                         "episode" "Episode 158: The Big One"
                         "sender_name" "Alice"
                         "message" "Great show!"
                         "app_name" "Fountain"
                         "itemID" "16795090"})]
    (testing "the note's layout, with the picture attached instead of linked"
      (is (= (str "⚡ Boost ⚡\n"
                  "\n"
                  "Great show!\n"
                  "\n"
                  "Alice boosted 2100 sats → Podcasting 2.0\n"
                  "📻 Episode 158: The Big One\n"
                  "▶️ Listen on Fountain\n"
                  "https://fountain.fm/episode/16795090\n"
                  "\n"
                  "#boostagram #value4value")
             (bg/->mastodon-content b {:received-msat 2100000}))))
    (testing "a declared fediverse account sits above the hashtags"
      (is (str/includes? (bg/->mastodon-content
                          b {:received-msat 2100000
                             :fediverse "https://podcastindex.social/@pc20"})
                         "\nhttps://podcastindex.social/@pc20\n\n#boostagram")))
    (testing "the sats figure is note-sats, so a post and a note never disagree
              about one payment"
      (is (str/includes? (bg/->mastodon-content b {:received-msat 2100000})
                         (bg/note-sats 2100000))))))

(deftest mastodon-content-degrades-like-the-note
  (testing "with no message, sender, episode or app there is still a post"
    (is (= (str "⚡ Boost ⚡\n\nBoosted 100 sats → Some Show\n\n"
                "#boostagram #value4value")
           (bg/->mastodon-content (bg/normalize {"podcast" "Some Show"})
                                  {:received-msat 100000}))))
  (testing "value_msat_total absent falls back to what arrived, or the headline
            reads 0 sats on a real boost"
    (is (str/includes? (bg/->mastodon-content (bg/normalize {"value_msat" 5000})
                                              {:received-msat 5000})
                       "Boosted 5 sats"))))

(deftest a-post-never-carries-a-nostr-identifier
  (testing "sender_npub reaches a note's sender tag; on Mastodon it is forty
            characters a reader's client cannot resolve"
    (let [npub "npub1sg6plzptd64u62a878hep2kev88swjh3tw00gjsfl8f237lmu63q0uf63m"
          b (bg/normalize {"podcast" "Show" "sender_npub" npub "sender_name" "Alice"})
          out (bg/->mastodon-content b {:received-msat 1000})]
      (is (= npub (bg/sender-npub b)) "the note still gets it")
      (is (not (str/includes? out "npub1"))
          "the post does not carry it as text")
      (is (str/includes? out "Alice boosted") "the human name is what is used"))))

(deftest payer-text-cannot-address-anyone-or-go-anywhere
  (testing "Mastodon parses a status body: @user@host notifies that account and
            #word files the post under that tag. Either would be chosen by
            whoever paid, on a post this bot signs its own name to."
    (let [b (bg/normalize {"podcast" "@showhandle@evil.social"
                           "episode" "#trending"
                           "sender_name" "@victim@example.social"
                           "message" "hi @dave@example.social see #crypto"})
          out (bg/->mastodon-content b {:received-msat 1000})]
      (doseq [handle ["@dave@example.social" "@victim@example.social"
                      "@showhandle@evil.social"]]
        (is (not (str/includes? out handle))
            (str handle " would have become a real mention")))
      (doseq [tag ["#crypto" "#trending"]]
        (is (not (str/includes? out tag))
            (str tag " would have filed the post under a payer's hashtag")))
      (testing "nothing is deleted -- the text still reads as written"
        (is (str/includes? (str/replace out "\u200b" "") "hi @dave@example.social"))
        (is (str/includes? (str/replace out "\u200b" "") "see #crypto")))
      (testing "the post's own two hashtags are ours and survive intact"
        (is (str/includes? out "#boostagram #value4value"))))))

(deftest the-post-fits-the-instance-limit
  (let [b (bg/normalize {"podcast" "Podcasting 2.0"
                         "episode" "Episode 158: The Big One"
                         "sender_name" "Alice"
                         "app_name" "Fountain"
                         "itemID" "16795090"
                         ;; normalize already caps a message at 500; the rest of
                         ;; the post then pushes it past any 500-char limit
                         "message" (apply str (repeat 600 "x"))})]
    (doseq [limit [500 1000]]
      (let [out (bg/->mastodon-content b {:received-msat 2100000
                                          :fediverse "https://podcastindex.social/@pc20"
                                          :max-chars limit})]
        (is (<= (count out) limit) (str "limit " limit " produced " (count out)))
        (testing "the payer's message is what gives way, never the attribution,
                  the app link or the account being credited"
          (is (str/includes? out "Alice boosted 2100 sats → Podcasting 2.0"))
          (is (str/includes? out "https://fountain.fm/episode/16795090"))
          (is (str/includes? out "https://podcastindex.social/@pc20"))
          (is (str/includes? out "#boostagram #value4value")))))
    (testing "default is Mastodon's stock limit"
      (is (= 500 bg/default-mastodon-max-chars))
      (is (<= (count (bg/->mastodon-content b {:received-msat 2100000})) 500)))
    (testing "a limit too small for the fixed lines drops the message rather
              than emitting a broken post"
      (let [out (bg/->mastodon-content b {:received-msat 2100000 :max-chars 60})]
        (is (not (str/includes? out "xxx")))))))

(deftest truncation-does-not-split-an-emoji
  (testing "a cut between the halves of a surrogate pair leaves a replacement
            box and is not valid UTF-8 on the wire"
    (let [b (bg/normalize {"podcast" "S" "message" (apply str (repeat 200 "🎧"))})]
      (doseq [limit (range 40 80)]
        (let [out (bg/->mastodon-content b {:received-msat 1000 :max-chars limit})]
          (is (not (some #(Character/isHighSurrogate ^char %)
                         (take-last 2 (vec out))))
              (str "limit " limit " ended mid-pair")))))))

(deftest banner-alt-text-describes-the-picture
  (let [b (bg/normalize {"podcast" "Podcasting 2.0" "episode" "Ep 158"})]
    (is (= "Boost banner: 2100 sats to Podcasting 2.0 — Ep 158"
           (bg/banner-alt-text b 2100000)))
    (is (= "Boost banner: 5 sats" (bg/banner-alt-text (bg/normalize {}) 5000)))))

(deftest banner-params-and-banner-url-agree
  (testing "one set of names, so the URL a note carries and the picture posted
            beside it cannot describe different boosts"
    (let [b (bg/normalize {"podcast" "Show & Co" "episode" "Ep 1"})
          params (bg/banner-params b "https://cdn.test/a.png" 2100000)]
      (is (= {:art "https://cdn.test/a.png" :title "Show & Co" :ep "Ep 1" :sats 2100}
             params))
      (testing "every param in the map appears in the URL, under the same name"
        (let [url (bg/banner-url "https://tardbox.com" b "https://cdn.test/a.png" 2100000)]
          (doseq [k (keys params)]
            (is (str/includes? url (str (name k) "=")))))))
    (testing "no art, no title, no episode and a zero amount yield no params"
      (is (= {} (bg/banner-params (bg/normalize {}) nil 0))))))

;; ~~~~~~~~~~~~~~~~~~~ The song a music show's boost was sent for ~~~~~~~~~~~~~~~~~~~

(def ^:private homegrown-boost
  "The record behind the note Chad asked about on 2026-11-26 (tardbox
   01M8DCMPMFE2A887HJHR3SBGQ4): a BoostMeBitch boost on Homegrown Hits 160,
   sent for a song inside it. The song is only the two remote guids."
  (bg/normalize {"action" "boost"
                 "message" "https://gifs.nostr.build/d7bc445e4104b2fb4203eee116a8086b10f7534a44f6ed3a5e2e5a3d36bf28eb.gif"
                 "sender_name" "ChadF and 33 others"
                 "app_name" "BoostMeBitch"
                 "app_version" "0.1.0"
                 "feed_title" "Homegrown Hits"
                 "item_title" "Homegrown Hits Episode 160"
                 "item_guid" "homegrownhits-160"
                 "remote_feed_guid" "27735a10-3775-503d-b038-70b4b7d536ab"
                 "remote_item_guid" "03990582-c211-4b7a-9bca-a673300727c9"
                 "recipient_name" "MSP 2.0"
                 "value_msat_total" 333000}))

(def ^:private cats-in-the-hall {:title "Cats in the Hall" :artist "Strange Love"})

(deftest a-note-names-the-song-it-was-sent-for
  (let [b homegrown-boost
        song (bg/note-song b cats-in-the-hall)
        before (bg/->note-content b {:banner-url (bg/banner-url "https://tardbox.com" b nil 333000 "MSP 2.0")})
        after (bg/->note-content b {:banner-url (bg/banner-url "https://tardbox.com" b nil 333000 "MSP 2.0" song)
                                    :song song})]
    (testing "with no song, the note is exactly what it was"
      (is (= (str "⚡ Boost ⚡\n"
                  "\n"
                  "https://gifs.nostr.build/d7bc445e4104b2fb4203eee116a8086b10f7534a44f6ed3a5e2e5a3d36bf28eb.gif\n"
                  "\n"
                  "ChadF and 33 others boosted 333 sats → Homegrown Hits\n"
                  "📻 Homegrown Hits Episode 160\n"
                  "\n"
                  "https://tardbox.com/og/boost.png?title=Homegrown+Hits&ep=Homegrown+Hits+Episode+160&sats=333&by=MSP+2.0")
             before))
      (is (= before (bg/->note-content b {:banner-url (bg/banner-url "https://tardbox.com" b nil 333000 "MSP 2.0" nil)
                                          :song nil}))))
    (testing "with one, the song goes under the episode, and the picture names it"
      (is (= (str "⚡ Boost ⚡\n"
                  "\n"
                  "https://gifs.nostr.build/d7bc445e4104b2fb4203eee116a8086b10f7534a44f6ed3a5e2e5a3d36bf28eb.gif\n"
                  "\n"
                  "ChadF and 33 others boosted 333 sats → Homegrown Hits\n"
                  "📻 Homegrown Hits Episode 160\n"
                  "🎵 Cats in the Hall by Strange Love\n"
                  "\n"
                  "https://tardbox.com/og/boost.png?title=Homegrown+Hits&ep=Homegrown+Hits+Episode+160&sats=333&by=MSP+2.0&song=Cats+in+the+Hall&artist=Strange+Love")
             after)))))

(deftest which-song-a-note-names
  (let [b homegrown-boost]
    (is (= cats-in-the-hall (bg/note-song b cats-in-the-hall)))
    (is (= {:title "Cats in the Hall"} (bg/note-song b {:title "Cats in the Hall"}))
        "no artist, no \"by\"")
    (is (= {:title "Strange Love"} (bg/note-song b {:title "Strange Love" :artist " strange love "}))
        "an artist that only repeats the title is left out")
    (is (nil? (bg/note-song b {:title " homegrown hits EPISODE 160 " :artist "X"}))
        "a title the 📻 line already says is not said twice")
    (is (nil? (bg/note-song b {:artist "Strange Love"})) "an artist alone names no song")
    (is (nil? (bg/note-song b {:title "  "})))
    (is (nil? (bg/note-song b nil)))
    (testing "feed text is bounded like the payer's: one line, and no longer
              than a title may be"
      (let [{:keys [title artist]} (bg/note-song b {:title (str "Cats\nin the Hall" (char 7))
                                                    :artist (apply str (repeat 300 "a"))})]
        (is (not (re-find #"\p{Cntrl}" title)))
        (is (= (inc bg/max-name-length) (count artist)))
        (is (str/ends-with? artist "…"))))))

(deftest the-song-is-a-new-banner-parameter-and-nothing-else-moves
  (let [b homegrown-boost
        url (fn [& [song]] (bg/banner-url "https://tardbox.com" b "https://a.example/c.jpg" 333000 "MSP 2.0" song))]
    (is (= (url) (bg/banner-url "https://tardbox.com" b "https://a.example/c.jpg" 333000 "MSP 2.0"))
        "no song, the same URL byte for byte")
    (is (= (str (url) "&song=Cats+in+the+Hall&artist=Strange+Love") (url cats-in-the-hall))
        "the two new parameters come last, so every existing one keeps its place")
    (is (= (str (url) "&song=Cats+in+the+Hall") (url {:title "Cats in the Hall"})))
    (is (= (url) (url {:artist "Strange Love"})) "an artist with no song adds nothing")
    (testing "a long title is cut before it reaches the URL, whose imeta tag has
              a limit of its own"
      (let [p (bg/banner-params b nil 333000 nil {:title (apply str (repeat 300 "x"))
                                                  :artist (apply str (repeat 300 "y"))})]
        (is (= bg/max-banner-song-length (count (:song p))))
        (is (= bg/max-banner-artist-length (count (:artist p))))))))

(deftest a-post-names-the-song-as-the-note-does
  (let [b homegrown-boost
        song (bg/note-song b cats-in-the-hall)]
    (is (str/includes? (bg/->mastodon-content b {:song song})
                       "📻 Homegrown Hits Episode 160\n🎵 Cats in the Hall by Strange Love\n"))
    (is (not (str/includes? (bg/->mastodon-content b {}) "🎵")))
    (testing "feed text is defanged like the payer's: it cannot mention or tag"
      (let [out (bg/->mastodon-content b {:song {:title "#cats @dave@example.social"
                                                 :artist "@band"}})]
        (is (str/includes? out "#​cats @​dave@​example.social by @​band"))))
    (testing "the song line counts against the limit, and the message gives way"
      (let [limit (+ 20 (count (bg/->mastodon-content (assoc b :message nil) {:song song})))
            out (bg/->mastodon-content b {:song song :max-chars limit})]
        (is (<= (count out) limit))
        (is (str/includes? out "🎵 Cats in the Hall by Strange Love"))
        (is (str/includes? out "…") "the message was cut to make room")))
    (is (= "Boost banner: 333 sats to Homegrown Hits — Homegrown Hits Episode 160 — Cats in the Hall by Strange Love"
           (bg/banner-alt-text b 333000 song)))
    (is (= (bg/banner-alt-text b 333000) (bg/banner-alt-text b 333000 nil)))))

(deftest normalize-survives-numbers-a-long-cannot-hold
  (let [b (bg/normalize {"ts" 1e30 "value_msat_total" (biginteger 1e30) "value_msat" -1e30
                         "position" Double/MAX_VALUE})]
    (is (nil? (:position b)))
    (is (nil? (:value-msat-total b)))
    (is (nil? (:value-msat b))))
  (is (= 754 (:position (bg/normalize {"ts" 754.9})))))

;; ~~~~~~~~~~~~~~~~~~~ "nostr": false ~~~~~~~~~~~~~~~~~~~

(deftest only-a-payers-false-keeps-a-boost-off-nostr
  (let [off? #(bg/off-nostr? (bg/normalize (merge {"action" "boost" "message" "hi"} %)))]
    (testing "false, and the text false however it is written"
      (doseq [v [false "false" "False" " FALSE\n"]]
        (is (true? (off? {"nostr" v})) (pr-str v))))
    (testing "absent, null and anything else are as before the field existed"
      (is (false? (off? {})))
      (doseq [v [nil true "true" "" "no" "0" 0 1 {} {"nostr" false} [] [false]]]
        (is (false? (off? {"nostr" v})) (pr-str v))))
    (testing "the word in a text is not the field, nor is another spelling of the key"
      (is (false? (off? {"message" "\"nostr\": false"})))
      (is (false? (off? {"Nostr" false}))))
    (testing "no boostagram has no choice"
      (is (false? (bg/off-nostr? nil)))
      (is (false? (bg/off-nostr? (bg/normalize "nostr: false")))))))

(deftest a-stored-leg-keeps-the-payers-nostr-choice
  (let [stored #(bg/->boost-payload (bg/normalize (merge {"action" "boost"} %)) {:received-msat 1000})]
    (is (false? (get (stored {"nostr" false}) "nostr")))
    (is (false? (get (stored {"nostr" "False"}) "nostr")))
    (is (true? (get (stored {"nostr" true}) "nostr")))
    (is (not (contains? (stored {}) "nostr")) "a record of a boost without it does not gain it")
    (is (not (contains? (stored {"nostr" "maybe"}) "nostr")))))
