(ns boostbox.feed-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.string :as str]
            [boostbox.feed :as feed]))

;; Real npubs, so the bech32 checksum in decode-npub has something to verify.
(def npub-a "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6")
(def npub-b "npub1sg6plzptd64u62a878hep2kev88swjh3tw00gjsfl8f237lmu63q0uf63m")

(def feed-xml
  (str "<?xml version=\"1.0\"?><rss><channel>"
       "<title>Podcasting 2.0</title>"
       "<itunes:image href=\"https://cdn.example.com/show.png\"/>"
       "<podcast:txt purpose=\"nostr\">" npub-a "</podcast:txt>"
       "<podcast:txt purpose=\"applepodcastsverify\">not-an-npub</podcast:txt>"
       ;; a decoy attribute, one character away from the real one
       "<podcast:person role=\"host\" x-npub=\"" npub-b "\">Decoy</podcast:person>"
       "<podcast:person role=\"host\" npub=\"nostr:" npub-b "\">Adam</podcast:person>"
       ;; must not match <podcast:person>
       "<podcast:personality npub=\"" npub-a "\">nope</podcast:personality>"
       "<!-- <podcast:txt purpose=\"nostr\">npub1commented</podcast:txt> -->"
       "<item><title>Ep 41</title><guid>https://ex.com/41</guid>"
       "<itunes:image href=\"https://cdn.example.com/ep41.png\"/></item>"
       "<item><title>Ep 42</title><guid>https://ex.com/42?a=B</guid>"
       "<itunes:image href=\"https://cdn.example.com/ep42.png\"/></item>"
       "</channel></rss>"))

(deftest npubs-from-a-feed
  (let [{:keys [npubs]} (feed/read-feed feed-xml nil)]
    (testing "both spellings are read, and `nostr:` is stripped"
      (is (= [npub-a npub-b] (mapv :npub npubs))))
    (testing "and each carries the 32-byte pubkey a p tag needs"
      (is (every? #(re-matches #"[0-9a-f]{64}" (:pubkey %)) npubs))))

  (testing "podcast:txt comes before podcast:person, because the cap truncates:
            the show's own npub should survive a feed that lists a dozen guests"
    (is (= npub-a (:npub (first (:npubs (feed/read-feed feed-xml nil)))))))

  (testing "a decoy attribute is not read as the real one. `\\bnpub` matches
            inside `x-npub`, which is why read-attr anchors on `(?:^|\\s)`"
    (is (nil? (feed/read-attr "role=\"host\" x-npub=\"abc\"" "npub")))
    (is (= "abc" (feed/read-attr "role=\"host\" npub=\"abc\"" "npub"))))

  (testing "a tag name is matched whole: <podcast:person> is not
            <podcast:personality>"
    (is (= 2 (count (feed/find-tags feed-xml "podcast:person")))))

  (testing "a quoted > does not end the tag early"
    (is (= "a > b" (feed/read-attr "title=\"a > b\" npub=\"x\"" "title"))))

  (testing "a commented-out npub is not read: it is how a feed's old npub
            outlives the person who left the show"
    (is (not (str/includes? (feed/strip-comments feed-xml) "npub1commented"))))

  (testing "only an npub names a person. Bare hex, an nprofile and a typo each
            decode to somebody, or to nobody, and a p tag built from one
            notifies whoever that turns out to be -- permanently"
    (is (nil? (feed/decode-npub "nprofile1qqsw3dy8cpu")))
    (is (nil? (feed/decode-npub (apply str (repeat 64 "a")))))
    (is (nil? (feed/decode-npub "npub1zzzzzzzzzzzzzz")))
    (is (nil? (feed/decode-npub nil))))

  (testing "the cap is four, whatever the feed says"
    (let [many (str "<rss><channel>"
                    (apply str (repeat 10 (str "<podcast:person npub=\"" npub-a "\"/>")))
                    (apply str (repeat 10 (str "<podcast:person npub=\"" npub-b "\"/>")))
                    "</channel></rss>")]
      (is (>= feed/max-feed-npubs (count (:npubs (feed/read-feed many nil)))))
      (testing "and duplicates collapse rather than filling it"
        (is (= 2 (count (:npubs (feed/read-feed many nil)))))))))

(deftest art-from-a-feed
  (testing "the episode's own cover wins, matched on the guid the boostagram
            carries -- an item list is not ordered by anything we know, so the
            wrong item's art is a picture of a different episode"
    (is (= "https://cdn.example.com/ep42.png"
           (:art (feed/read-feed feed-xml "https://ex.com/42?a=B")))))

  (testing "and the show's cover when the episode has none, or is unknown"
    (is (= "https://cdn.example.com/show.png"
           (:art (feed/read-feed feed-xml "https://ex.com/999"))))
    (is (= "https://cdn.example.com/show.png"
           (:art (feed/read-feed feed-xml nil)))))

  (testing "an item's cover is never read as the show's: it would put one
            episode's art on every boost for the feed"
    (let [only-items (str "<rss><channel><item><guid>g</guid>"
                          "<itunes:image href=\"https://cdn/ep.png\"/></item></channel></rss>")]
      (is (nil? (:art (feed/read-feed only-items "other"))))))

  (testing "<image><url> is the fallback for a feed with no itunes:image"
    (is (= "https://x.com/b.png"
           (:art (feed/read-feed
                  "<rss><channel><image><url>https://x.com/b.png</url></image></channel></rss>"
                  nil)))))

  (testing "http art is refused. The banner route fetches this URL, and that
            fetch is https-only"
    (is (nil? (:art (feed/read-feed
                     "<rss><channel><itunes:image href=\"http://x.com/a.png\"/></channel></rss>"
                     nil)))))

  (testing "an absurdly long URL is not a real artwork address"
    (is (nil? (:art (feed/read-feed
                     (str "<rss><channel><itunes:image href=\"https://x/"
                          (apply str (repeat 700 "a")) ".png\"/></channel></rss>")
                     nil))))))

(deftest the-publisher-feed-names-the-artist
  ;; From a real MSP album: Matt Finlay's "Various & Assorted" names his
  ;; publisher feed, which is the one guid all of his albums share.
  (let [album (fn [publisher]
                (str "<rss><channel><title>Various &amp; Assorted</title>"
                     "<podcast:guid>fe17f4f6-074f-4b2c-a450-611faccfaea2</podcast:guid>"
                     publisher
                     "<item><guid>s1</guid></item></channel></rss>"))
        artist "1a197bac-95ae-53bd-bf6d-40ba8b551088"]
    (is (= artist (:publisher-guid
                   (feed/read-feed (album (str "<podcast:publisher>"
                                               "<podcast:remoteItem medium=\"publisher\" feedGuid=\""
                                               (str/upper-case artist) "\" feedUrl=\"https://x/a.xml\" />"
                                               "</podcast:publisher>"))
                                   nil)))
        "lower-cased like every podcast:guid, and enough on its own for a result")
    (testing "only a publisher, only inside podcast:publisher, only its own attribute"
      (is (nil? (:publisher-guid
                 (feed/read-feed (album (str "<podcast:publisher><podcast:remoteItem medium=\"music\" feedGuid=\""
                                             artist "\"/></podcast:publisher>"))
                                 nil))))
      (is (nil? (:publisher-guid
                 (feed/read-feed (album (str "<podcast:podroll><podcast:remoteItem medium=\"publisher\" feedGuid=\""
                                             artist "\"/></podcast:podroll>"))
                                 nil))))
      (is (nil? (:publisher-guid
                 (feed/read-feed (album (str "<podcast:publisher><podcast:remoteItem medium=\"publisher\" x-feedGuid=\""
                                             artist "\"/></podcast:publisher>"))
                                 nil)))))
    (testing "a guid that is not a podcast:guid names nobody"
      (is (nil? (:publisher-guid
                 (feed/read-feed (album (str "<podcast:publisher><podcast:remoteItem medium=\"publisher\" "
                                             "feedGuid=\"matt-finlay\"/></podcast:publisher>"))
                                 nil)))))))

(deftest the-generator-says-what-built-the-feed
  ;; From a real MSP album: Longy's "Songs From The Seaside", on headstarts.uk.
  (let [msp "MSP 2.0 - Music Side Project Studio"
        channel (fn [inner] (str "<rss><channel><title>Songs From The Seaside</title>"
                                 inner "<item><guid>s1</guid></item></channel></rss>"))]
    (is (= msp (:generator (feed/read-feed (channel (str "<generator>\n  " msp "  \n</generator>")) nil)))
        "trimmed, and enough on its own for a result")
    (testing "entities and CDATA are decoded"
      (is (= "Podhome (https://www.podhome.fm)"
             (:generator (feed/read-feed (channel "<generator><![CDATA[Podhome (https://www.podhome.fm)]]></generator>") nil))))
      (is (= "Sovereign Feeds & Co"
             (:generator (feed/read-feed (channel "<generator>Sovereign Feeds &amp; Co</generator>") nil)))))
    (testing "only the channel's own, live and readable"
      (is (nil? (:generator (feed/read-feed (str "<rss><channel><title>x</title><item><guid>s1</guid>"
                                                 "<generator>" msp "</generator></item></channel></rss>")
                                            nil)))
          "an item's generator is not the feed's")
      (is (nil? (:generator (feed/read-feed (channel (str "<!-- <generator>" msp "</generator> -->")) nil))))
      (is (nil? (:generator (feed/read-feed (channel "<generator>   </generator>") nil))))
      (is (nil? (:generator (feed/read-feed (channel "<generator/>") nil)))))
    (testing "too long is refused, never cut down to something that matches"
      (is (nil? (:generator (feed/read-feed (channel (str "<generator>" msp (apply str (repeat 300 "x"))
                                                          "</generator>"))
                                            nil)))))
    (testing "control characters are stripped"
      (is (= msp (:generator (feed/read-feed (channel (str "<generator>MSP 2.0 -\u0007 Music Side Project Studio"
                                                           "</generator>"))
                                             nil)))))))

(deftest a-feed-that-says-nothing-answers-nil
  (is (nil? (feed/read-feed "<rss></rss>" nil)))
  (is (nil? (feed/read-feed "" nil)))
  (is (nil? (feed/read-feed nil nil))))

(deftest the-scan-is-linear
  ;; The failure this guards is not hypothetical: locating the close tag from
  ;; each open tag, rather than once for the whole document, measured 72 s on
  ;; the second case below -- on a document a feed can serve by accident, and
  ;; on the thread the bot's poll loop runs on.
  (doseq [[label doc]
          [["800 KB of unclosed comment opens"
            (str "<rss><channel>" (apply str (repeat 200000 "<!--")) "</channel></rss>")]
           ["200k unclosed <podcast:txt> opens"
            (str "<rss>" (apply str (repeat 200000 "<podcast:txt purpose=\"nostr\">")) "</rss>")]
           ["200k unclosed <item> opens"
            (str "<rss><channel>" (apply str (repeat 200000 "<item>")) "</channel></rss>")]
           ["200k unclosed time splits in a value block"
            (str "<rss><channel><podcast:value>"
                 (apply str (repeat 200000 "<podcast:valueTimeSplit>")) "</channel></rss>")]
           ["200k unclosed <generator> opens"
            (str "<rss><channel>" (apply str (repeat 200000 "<generator>")) "</channel></rss>")]]]
    (let [t0 (System/currentTimeMillis)
          _ (feed/read-feed doc "g1")
          ms (- (System/currentTimeMillis) t0)]
      (is (< ms 5000) (str label " took " ms " ms")))))

(deftest a-real-feed-still-parses-quickly
  (let [many (str "<rss><channel>"
                  "<itunes:image href=\"https://cdn/show.png\"/>"
                  (apply str (for [i (range 5000)]
                               (str "<item><guid>g" i "</guid>"
                                    "<itunes:image href=\"https://cdn/" i ".png\"/></item>")))
                  "</channel></rss>")
        t0 (System/currentTimeMillis)
        r (feed/read-feed many "g100")
        ms (- (System/currentTimeMillis) t0)]
    (is (= "https://cdn/100.png" (:art r)))
    (is (< ms 5000) (str "5000 items took " ms " ms"))))

;; ~~~~~~~~~~~~~~~~~~~ Fediverse ~~~~~~~~~~~~~~~~~~~

(deftest fediverse-profiles-are-rebuilt-never-echoed
  (testing "the three spellings a feed uses, all normalised to one form"
    (doseq [[raw expected]
            {"@pc20@podcastindex.social" "https://podcastindex.social/@pc20"
             "pc20@podcastindex.social" "https://podcastindex.social/@pc20"
             "https://podcastindex.social/@pc20" "https://podcastindex.social/@pc20"
             "https://podcastindex.social/users/pc20" "https://podcastindex.social/@pc20"
             ;; a socialInteract URI names a post; the account that wrote it is
             ;; what a boost credits
             "https://podcastindex.social/@pc20/113456789" "https://podcastindex.social/@pc20"
             "  @pc20@PodcastIndex.Social  " "https://podcastindex.social/@pc20"}]
      (is (= expected (feed/fediverse-profile raw)) (pr-str raw))))
  (testing "a feed is reached by a URL whoever paid us chose, so nothing out of
            one is printed verbatim -- the host and username are shape-checked
            and a fresh URL is built from the two"
    (doseq [raw ["http://podcastindex.social/@pc20"     ; not https
                 "javascript:alert(1)"
                 "https://user:pw@evil.test/@a"         ; credentials in the host
                 "https://localhost/@a"                 ; no dot
                 "https://evil.test/@a?x=<script>"      ; query dropped, not echoed
                 "https://evil.test/not-a-profile"
                 "https://evil.test/@"                  ; no username
                 "@@double@example.social"
                 "@waytoolongausernamethatnoinstanceallows@example.social"
                 "" "   " nil]]
      (let [got (feed/fediverse-profile raw)]
        (is (or (nil? got) (= "https://evil.test/@a" got)) (pr-str raw)))))
  (testing "a query string cannot ride along into the post"
    (is (= "https://evil.test/@a" (feed/fediverse-profile "https://evil.test/@a?x=<script>")))))

(deftest fediverse-is-read-from-the-feed-only
  (testing "podcast:txt, in any of the three spellings nobody standardised"
    (doseq [purpose ["fediverse" "mastodon" "activitypub" "FEDIVERSE"]]
      (is (= "https://example.social/@show"
             (feed/feed-fediverse
              (str "<rss><podcast:txt purpose=\"" purpose "\">@show@example.social"
                   "</podcast:txt></rss>"))))))
  (testing "podcast:socialInteract is the fallback, and accountUrl beats uri"
    (is (= "https://example.social/@show"
           (feed/feed-fediverse
            (str "<rss><podcast:socialInteract protocol=\"activitypub\""
                 " accountUrl=\"https://example.social/@show\""
                 " uri=\"https://example.social/@other/1\" /></rss>")))))
  (testing "podcast:txt wins: it is a podcaster naming their account, where
            socialInteract names one episode's discussion"
    (is (= "https://example.social/@show"
           (feed/feed-fediverse
            (str "<rss><podcast:socialInteract protocol=\"activitypub\""
                 " uri=\"https://example.social/@discussion/1\" />"
                 "<podcast:txt purpose=\"fediverse\">@show@example.social</podcast:txt>"
                 "</rss>")))))
  (testing "a decoy attribute is not read as the real one -- \\bprotocol matches
            inside x-protocol"
    (is (nil? (feed/feed-fediverse
               (str "<rss><podcast:socialInteract x-protocol=\"activitypub\""
                    " uri=\"https://evil.test/@bad\" /></rss>")))))
  (testing "a commented-out account does not outlive the person who left"
    (is (nil? (:fediverse
               (feed/read-feed
                (str "<rss><channel><!--<podcast:txt purpose=\"fediverse\">"
                     "@old@example.social</podcast:txt>-->"
                     "<itunes:image href=\"https://cdn/a.png\"/></channel></rss>")
                nil)))))
  (testing "read-feed carries it alongside the npubs and the art"
    (let [r (feed/read-feed
             (str "<rss><channel>"
                  "<podcast:txt purpose=\"fediverse\">@show@example.social</podcast:txt>"
                  "<itunes:image href=\"https://cdn/a.png\"/></channel></rss>")
             nil)]
      (is (= "https://example.social/@show" (:fediverse r)))
      (is (= "https://cdn/a.png" (:art r)))))
  (testing "a feed declaring only an account still reads"
    (is (= "https://example.social/@show"
           (:fediverse (feed/read-feed
                        "<rss><podcast:txt purpose=\"fediverse\">@show@example.social</podcast:txt></rss>"
                        nil))))))

;; ~~~~~~~~~~~~~~~~~~~ Value recipients ~~~~~~~~~~~~~~~~~~~

(def split-feed
  "Songs From The Seaside's shape: the channel's splits, all lightning
   addresses, and an item that repeats them. A second item has its own block,
   and a third a time split whose recipients are not the item's."
  (str "<rss><channel><title>Songs From The Seaside</title>"
       "<podcast:value type=\"lightning\" method=\"lnaddress\">"
       "<podcast:valueRecipient name=\"longy\" address=\"longy@fountain.fm\" split=\"78\" type=\"lnaddress\" />"
       "<podcast:valueRecipient name=\"MSP 2.0\" address=\"chadf@getalby.com\" split=\"1\" type=\"lnaddress\" />"
       "</podcast:value>"
       "<item><guid>no-block</guid></item>"
       "<item><guid isPermaLink=\"false\">31561378-6997-4298-9baf-c1671ae6f42e</guid>"
       "<podcast:value type=\"lightning\" method=\"lnaddress\">"
       "<podcast:valueRecipient name=\"longy\" address=\"longy@fountain.fm\" split=\"78\" type=\"lnaddress\" />"
       "<podcast:valueRecipient name=\"Guest\" address=\"guest@getalby.com\" split=\"21\" type=\"lnaddress\" />"
       "</podcast:value></item>"
       "<item><guid>split-item</guid>"
       "<podcast:value type=\"lightning\" method=\"lnaddress\">"
       "<podcast:valueRecipient name=\"Host\" address=\"host@getalby.com\" split=\"99\" />"
       "<podcast:valueTimeSplit startTime=\"60\" duration=\"120\" remotePercentage=\"95\">"
       "<podcast:valueRecipient name=\"Someone Else\" address=\"chadf@getalby.com\" split=\"1\" />"
       "</podcast:valueTimeSplit>"
       "<podcast:valueRecipient name=\"MSP 2.0\" address=\"chadf@getalby.com\" split=\"1\" />"
       "</podcast:value></item>"
       "</channel></rss>"))

(deftest an-item-without-its-own-splits-pays-the-channels
  (is (= [{:name "longy" :address "longy@fountain.fm"}
          {:name "MSP 2.0" :address "chadf@getalby.com"}]
         (feed/value-recipients split-feed "no-block")))
  (is (= (feed/value-recipients split-feed "no-block")
         (feed/value-recipients split-feed "not-in-this-feed"))
      "an unknown episode reads the channel's, as a player would pay it"))

(deftest an-items-own-splits-replace-the-channels
  (let [rs (feed/value-recipients split-feed "31561378-6997-4298-9baf-c1671ae6f42e")]
    (is (= ["longy" "Guest"] (map :name rs)))
    (is (nil? (feed/recipient-name rs "chadf@getalby.com"))
        "the channel's MSP split is not this item's")))

(deftest a-time-split-is-not-the-items-own
  (let [rs (feed/value-recipients split-feed "split-item")]
    (is (= ["Host" "MSP 2.0"] (map :name rs))
        "and the recipient after the time split is still read")
    (is (= "MSP 2.0" (feed/recipient-name rs "chadf@getalby.com")))))

(deftest a-recipient-is-named-only-when-its-address-is-unambiguous
  (let [rs [{:name "MSP 2.0" :address "chadf@getalby.com"}
            {:name "ChadF" :address "me@getalby.com"}
            {:name "ChadF" :address "me@getalby.com"}
            {:name "One" :address "two@getalby.com"}
            {:name "Two" :address "two@getalby.com"}
            {:name nil :address "nameless@getalby.com"}]]
    (is (= "MSP 2.0" (feed/recipient-name rs " ChadF@GetAlby.com ")) "addresses fold case")
    (is (= "ChadF" (feed/recipient-name rs "me@getalby.com")) "a repeated name is one name")
    (is (nil? (feed/recipient-name rs "two@getalby.com")) "two names could be either split")
    (is (nil? (feed/recipient-name rs "nameless@getalby.com")))
    (is (nil? (feed/recipient-name rs "absent@getalby.com")))
    (is (nil? (feed/recipient-name rs nil)))))

(deftest read-feed-carries-the-splits
  (is (= "MSP 2.0" (-> (feed/read-feed split-feed "no-block")
                       :recipients
                       (feed/recipient-name "chadf@getalby.com"))))
  (testing "a feed with only a value block is still a feed worth answering for"
    (is (some? (feed/read-feed (str "<rss><channel><podcast:value>"
                                    "<podcast:valueRecipient name=\"A\" address=\"a@b.c\"/>"
                                    "</podcast:value></channel></rss>")
                               nil)))))

;; ~~~~~~~~~~~~~~~~~~~ The song ~~~~~~~~~~~~~~~~~~~

(def album-xml
  "An album as MSP 2.0 writes one: the artist is the channel's author, and the
   items carry none of their own."
  (str "<?xml version=\"1.0\"?><rss><channel>"
       "<title>The EP (Amnesia)</title>"
       "<itunes:author>Strange Love</itunes:author>"
       "<podcast:medium>Music</podcast:medium>"
       "<image><title>The EP (Amnesia)</title><url>https://a.example/ep.jpg</url></image>"
       "<item><title>The Middle</title><guid isPermaLink=\"false\">aaa</guid></item>"
       "<item><title>Cats in the Hall</title>"
       "<guid isPermaLink=\"false\">03990582-c211-4b7a-9bca-a673300727c9</guid></item>"
       "<item><title><![CDATA[Rock &amp; Roll\nSuicide]]></title><guid>ccc</guid>"
       "<itunes:author>Guest &amp; Band</itunes:author></item>"
       "</channel></rss>"))

(deftest the-song-is-read-from-its-own-item
  (let [f (feed/read-feed album-xml "03990582-c211-4b7a-9bca-a673300727c9")]
    (is (= "Cats in the Hall" (:item-title f)))
    (is (= "Strange Love" (:artist f)) "the channel's author, when the item names none")
    (is (= "music" (:medium f))))
  (testing "an item's own author wins, and its title is one decoded line"
    (let [f (feed/read-feed album-xml "ccc")]
      (is (= "Rock & Roll Suicide" (:item-title f)))
      (is (= "Guest & Band" (:artist f)))))
  (testing "a guid that matches no item names no song -- never the album's title"
    (let [f (feed/read-feed album-xml "not-on-this-album")]
      (is (nil? (:item-title f)))
      (is (= "Strange Love" (:artist f)))))
  (testing "a title longer than any song's is refused, not cut"
    (is (nil? (:item-title (feed/read-feed (str/replace album-xml "Cats in the Hall"
                                                        (apply str (repeat 300 "x")))
                                           "03990582-c211-4b7a-9bca-a673300727c9"))))))

(deftest the-real-msp-album-names-the-song
  ;; A trimmed copy of the feed MSP hosts for Strange Love's "The EP
  ;; (Amnesia)" on 2026-11-26, the album the note Chad asked about was sent for.
  (let [xml (str "<rss version=\"2.0\" xmlns:itunes=\"http://www.itunes.com/dtds/podcast-1.0.dtd\" xmlns:podcast=\"https://podcastindex.org/namespace/1.0\">\n"
                 "    <channel>\n"
                 "        <title>The EP (Amnesia)</title>\n"
                 "        <itunes:author>Strange Love</itunes:author>\n"
                 "        <generator>MSP 2.0 - Music Side Project Studio</generator>\n"
                 "        <podcast:medium>music</podcast:medium>\n"
                 "        <podcast:person group=\"music\" role=\"vocalist\">Josh Moroz</podcast:person>\n"
                 "        <item>\n"
                 "            <title>Cats in the Hall</title>\n"
                 "            <pubDate>Mon, 13 Oct 2025 04:22:00 GMT</pubDate>\n"
                 "            <guid isPermaLink=\"false\">03990582-c211-4b7a-9bca-a673300727c9</guid>\n"
                 "            <itunes:image href=\"https://phafe.com/wp-content/uploads/strangelove/EP/EPcovernew.jpeg\" />\n"
                 "        </item>\n"
                 "    </channel>\n"
                 "</rss>\n")
        f (feed/read-feed xml "03990582-c211-4b7a-9bca-a673300727c9")]
    (is (= ["Cats in the Hall" "Strange Love" "music"] ((juxt :item-title :artist :medium) f)))))

(deftest a-song-the-bot-cannot-read-costs-only-the-song
  ;; An emoji written as an entity is past U+FFFF, where `char` throws. That
  ;; once read as no feed at all -- on the msp-bot, no generator, so the boost
  ;; was not announced.
  (let [xml (str "<rss><channel><generator>MSP 2.0 - Music Side Project Studio</generator>"
                 "<podcast:medium>music</podcast:medium>"
                 "<itunes:author>Band &#x1F3B8;</itunes:author>"
                 "<item><title>Song &#127925; &#99999999999; &#xD800; &#x110000;</title>"
                 "<guid>g1</guid></item></channel></rss>")
        f (feed/read-feed xml "g1")]
    (is (= "MSP 2.0 - Music Side Project Studio" (:generator f)))
    (is (= "Song \uD83C\uDFB5 &#99999999999; &#xD800; &#x110000;" (:item-title f))
        "a real character decodes; a number that names none stays as written")
    (is (= "Band \uD83C\uDFB8" (:artist f))))
  (is (= "a\uD83C\uDFB5b" (feed/decode-xml-text "a&#x1F3B5;b")))
  (is (= "\u00e9" (feed/decode-xml-text "&#233;"))))

(deftest a-feed-names-its-own-guid
  (let [xml (str "<rss><channel><title>Show</title>"
                 "<podcast:guid> 72D5E069-F907-5EE7-B0D7-45404F4F0AA5 </podcast:guid>"
                 "<podcast:podroll><podcast:remoteItem feedGuid=\"0e2d5c79-0c1d-4ba1-9d3b-6e86a7f5e9a1\"/></podcast:podroll>"
                 "<item><guid>e1</guid><podcast:guid>0e2d5c79-0c1d-4ba1-9d3b-6e86a7f5e9a1</podcast:guid></item>"
                 "</channel></rss>")]
    (is (= "72d5e069-f907-5ee7-b0d7-45404f4f0aa5" (:guid (feed/read-feed xml nil))))
    (testing "an item's is not the feed's"
      (is (nil? (:guid (feed/read-feed (str "<rss><channel><title>x</title><item><guid>e1</guid>"
                                            "<podcast:guid>0e2d5c79-0c1d-4ba1-9d3b-6e86a7f5e9a1</podcast:guid>"
                                            "</item></channel></rss>")
                                       nil)))))))
