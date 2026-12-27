(ns boostbox.boostbox-test
  (:require [clojure.test :refer [deftest testing is]]
            [boostbox.boostbox :as bb]
            [boostbox.banner :as banner]
            [boostbox.appkeys :as appkeys]
            [boostbox.images :as images]
            [boostbox.ulid :as ulid]
            [dev.onionpancakes.chassis.core :as html]
            [babashka.http-client :as http]
            [cognitect.aws.client.protocol :as aws-proto]
            [jsonista.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [com.brunobonacci.mulog :as u])
  (:import (java.net ServerSocket)))

;; --- S3 ---
(defn- mock-s3-client
  "A mock client that simulates the cognitect.aws/s3 client behavior. 
   It stores and retrieves data from storage-atom."
  [storage-atom]
  (reify
    aws-proto/Client
    (-get-info [_] (throw (ex-info "not implemented" {})))
    (-stop [_] (throw (ex-info "not implemented" {})))
    (-invoke-async [__ _] (throw (ex-info "not implemented" {})))
    (-invoke [_ {:keys [:op :request]}]
      (case op
        :PutObject
        (let [key (:Key request)
              ;; Read the Body (which is an InputStream/Reader in the real S3 case)
              body (slurp (:Body request))]
          (swap! storage-atom assoc key body)
          {:ETag "mock-etag" :ResponseMetadata {}}) ; Mimic a successful S3 response
        :GetObject
        (let [key (:Key request)]
          (if-let [data (get @storage-atom key)]
            ;; Real S3 returns an InputStream in the body
            {:Body (java.io.ByteArrayInputStream. (.getBytes data "UTF-8"))}
            ;; Real S3 throws an exception, which the S3Storage record must catch
            {:Error {:aws/error-code "NoSuchKey"} :cognitect.anomalies/category :cognitect.anomalies/not-found}))
        :ListObjectsV2
        {:Contents (vec (for [[k _] (sort @storage-atom)
                              :when (str/starts-with? k (or (:Prefix request) ""))]
                          {:Key k}))}
        (throw (ex-info (str "Unknown S3 operation: " op) {:op op}))))))

;; --- Test Server Setup ---

(defn get-free-port []
  (with-open [socket (ServerSocket. 0)]
    (.getLocalPort socket)))

(defn make-test-storage [cfg]
  (case  (:storage cfg)
    "FS" (bb/->LocalStorage (:root-path cfg))
    "S3" (let [{:keys [:access-key :secret-key :region :endpoint :bucket]} cfg
               use_real_s3 (bb/get-env "BB_REAL_S3_IN_TEST" "")
               use_real_s3 (cond
                             (= "true" (str/lower-case use_real_s3)) true
                             (= "1" use_real_s3) true
                             :else false)
               client  (if use_real_s3
                         (bb/s3-client access-key secret-key region endpoint)
                         (mock-s3-client (atom {})))]
           (bb/->S3Storage client bucket))))

(defn- setup-test-server
  "Starts the BoostBox server on a random free port for testing."
  [storage]
  (let [port (get-free-port)
        ;; Create a temporary directory for FS storage
        tmp-dir (io/file (System/getProperty "java.io.tmpdir") (str "boostbox-test-" (System/nanoTime)))
        _ (.mkdirs tmp-dir)
        config {:env "DEV"
                :storage storage
                :port port
                :base-url (str "http://localhost:" port)
                :allowed-keys #{"test-key"}
                :app-keys [{:id "store-app" :name "Store App" :scopes #{:store}
                            :key-sha256 (appkeys/sha256-hex "store-app-key")}
                           {:id "announce-app" :name "Announce App" :scopes #{:announce}
                            :key-sha256 (appkeys/sha256-hex "announce-app-key")}]
                :announce-queue-token "queue-token"
                :max-body-size 1024  ;; <-- Set to 1KB for reliable 413 testing
                :root-path (.getAbsolutePath tmp-dir)
                :access-key "s3accesskey"
                :secret-key "s3secretkey"
                :region "us-east-1"
                :bucket "testbucket"
                :endpoint (bb/parse-s3-endpoint "http://localhost:9000")}
        _ (io/delete-file "logs.test.txt" true)
        logger (u/start-publisher! {:type :simple-file :filename "logs.test.txt"})
        storage-impl (make-test-storage config)
        server (bb/serve config storage-impl)]

;; Clean up the temp directory on shutdown
    (when (= storage "FS")
      (.addShutdownHook (Runtime/getRuntime)
                        (Thread. (fn [] (run! io/delete-file (reverse (file-seq tmp-dir)))))))
    {:srv server :logger logger :config config :storage storage-impl}))

(defn- teardown-test-server
  "Stops the test server."
  [{:keys [:srv :logger]}]
  (when-some [server srv]
    (Thread/sleep 250)
    (bb/stop {:srv server :logger logger})
    (Thread/sleep 250)))

(defn with-test-server
  "Fixture to start/stop the server for each test namespace."
  [storage]
  (fn
    [f]
    (let [data (setup-test-server storage)
          data (assoc data :test-storage-impl storage)]
      (try
        (f data)
        (finally
          (teardown-test-server data))))))

(defn run-with-storage
  ([f] (run-with-storage ["FS"] f))
  ([storages f]
   (doseq [storage storages
           :let [runner (with-test-server storage)]]
     (runner f))))

;; Helper function for a minimal valid boost payload
(defn- minimal-boost-payload []
  {:action "boost"
   :split 1.0
   :value_msat 1000
   :value_msat_total 1000
   :timestamp (str (java.time.Instant/now))
   :message "test boost!"})

;; --- Tests ---

;; --- Unit ---

(deftest smoke-test
  (testing "The test harness is wired up."
    (is (= 1 1) "A basic assertion that should always pass.")))

(deftest urlencode-handles-spaces
  (testing "URL Encode handles spaces"
    (is (= "%7B%22abc%22%3A%22a%20b%20c%22%7D"
           (bb/encode-header {:abc "a b c"})))))

(deftest test-bolt11-desc
  (testing "basic format"
    (is (str/starts-with? (bb/bolt11-desc "boost" "https://example.com" "msg")
                          "rss::payment::")))

  (testing "empty or nil message"
    (is (= "rss::payment::buy https://example.com"
           (bb/bolt11-desc "buy" "https://example.com" "")))
    (is (= "rss::payment::buy https://example.com"
           (bb/bolt11-desc "buy" "https://example.com" nil))))

  (testing "short message passes through"
    (is (= "rss::payment::buy https://example.com hello world"
           (bb/bolt11-desc "buy" "https://example.com" "hello world"))))

  (testing "never exceeds 639 characters (BOLT11 limit) with realistic inputs"
    ;; Realistic: action ~10 chars, url ~50 chars, leaves ~560 for message
    (let [action "stream"
          url "https://very-long-domain.example.com/path/to/item"
          huge-msg (apply str (repeat 1000 "word "))]
      (is (<= (count (bb/bolt11-desc action url huge-msg)) 639))))

  (testing "no trailing whitespace in any case"
    (is (not (str/ends-with? (bb/bolt11-desc "a" "b" "msg") " ")))
    (is (not (str/ends-with? (bb/bolt11-desc "a" "b" "") " ")))
    (is (not (str/ends-with? (bb/bolt11-desc "a" "b" nil) " "))))

  (testing "truncated messages end with ellipsis"
    (let [action "buy"
          url "https://example.com"
          max-desc-len (- 623 (count action) (count url))
          long-msg (apply str (repeat (+ max-desc-len 10) "x"))
          result (bb/bolt11-desc action url long-msg)]
      (is (str/ends-with? result "...")))))

;; --- e2e ---
(deftest smoke-test-homepage
  (run-with-storage
   (fn [{test-config :config}]
     (testing "GET homepage (/)"
       (let [base-url (:base-url test-config)
             get-resp (http/get base-url
                                {:throw false})]
         (is (= 200 (:status get-resp)) "Should return 200")
         (is (seq (:body get-resp))))))))

;; Every page once carried both images as base64 data: URIs, 3.65 MB around a
;; 9 KB boost, and crawlers following the homepage's links cost 96 GB of
;; Railway egress. The pages must name the images by URL.
(deftest pages-link-artwork-instead-of-inlining-it
  (run-with-storage
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)
           api-key (-> test-config :allowed-keys first)
           post-resp (http/post (str base-url "/boost")
                                {:headers {"x-api-key" api-key
                                           "Content-Type" "application/json"}
                                 :body (json/write-value-as-string (minimal-boost-payload))
                                 :throw false})
           boost-url (get (json/read-value (:body post-resp)) "url")]
       (is (= 201 (:status post-resp)))
       (doseq [[page url] [["homepage" base-url] ["boost page" boost-url]]]
         (testing page
           (let [body (:body (http/get url {:throw false}))]
             (is (not (str/includes? body "data:image")))
             (is (str/includes? body (:path images/v4vbox)))
             (is (str/includes? body (:path images/favicon)))
             (is (< (count body) (* 64 1024)) "a page is KB, not MB"))))
       (doseq [{:keys [path content-type bytes]} [images/v4vbox images/favicon]]
         (testing path
           (let [resp (http/get (str base-url path) {:as :bytes :throw false})]
             (is (= 200 (:status resp)))
             (is (= content-type (get-in resp [:headers "content-type"])))
             (is (str/includes? (get-in resp [:headers "cache-control"]) "immutable"))
             (is (= (seq bytes) (seq (:body resp)))))))))))

;; Railway bills the bytes the app hands its edge, before the edge compresses
;; them: on 2026-12-10 the homepage was 4.6 MB a copy and 96% of a day's
;; egress. The app must gzip its own pages for a client that takes it.
(deftest pages-are-gzipped-for-a-client-that-takes-it
  (run-with-storage
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)
           api-key (-> test-config :allowed-keys first)
           boost-url (-> (http/post (str base-url "/boost")
                                    {:headers {"x-api-key" api-key
                                               "Content-Type" "application/json"}
                                     :body (json/write-value-as-string (minimal-boost-payload))
                                     :throw false})
                         :body json/read-value (get "url"))
           fetch (fn [url accept-encoding]
                   (http/get url {:headers {"accept-encoding" accept-encoding}
                                  :decompress-body false
                                  :as :bytes
                                  :throw false}))]
       (doseq [[page url] [["homepage" base-url] ["boost page" boost-url]]]
         (testing page
           (let [plain (fetch url "identity")
                 gz (fetch url "gzip, deflate, br")
                 plain-body ^bytes (:body plain)
                 gz-body ^bytes (:body gz)]
             (is (= 200 (:status plain) (:status gz)))
             (is (nil? (get-in plain [:headers "content-encoding"])))
             (is (= "gzip" (get-in gz [:headers "content-encoding"])))
             (is (str/includes? (str (get-in gz [:headers "vary"])) "Accept-Encoding"))
             (is (str/includes? (str (get-in plain [:headers "vary"])) "Accept-Encoding"))
             (is (= (str (alength gz-body)) (get-in gz [:headers "content-length"])))
             (is (< (* 2 (alength gz-body)) (alength plain-body)) "much smaller")
             (is (= (seq plain-body)
                    (seq (.readAllBytes (java.util.zip.GZIPInputStream.
                                         (java.io.ByteArrayInputStream. gz-body)))))
                 "the same page once unzipped"))))
       (testing "the artwork is sent as it is"
         (let [resp (fetch (str base-url (:path images/v4vbox)) "gzip")]
           (is (nil? (get-in resp [:headers "content-encoding"])))
           (is (= (seq (:bytes images/v4vbox)) (seq (:body resp))))))))))

(deftest smoke-test-health
  (run-with-storage
   (fn [{test-config :config}]
     (testing "GET healthcheck (/health)"
       (let [base-url (:base-url test-config)
             get-resp (http/get (str base-url "/health")
                                {:throw false})
             decoded-body (json/read-value (:body get-resp))]
         (is (= 200 (:status get-resp)) "Should return 200")
         (is (= {"status" "ok"} decoded-body)))))))

(deftest e2e-boost-lifecycle
  (run-with-storage
   ["FS" "S3"]
   (fn [data]
     (testing (str "Full POST-then-GET boost lifecycle [" (:test-storage-impl data) "]")
       (let [base-url (-> data :config :base-url)
             api-key (-> data  :config :allowed-keys first)
             ;; 1. Define a minimal, valid boost payload
             boost-payload (minimal-boost-payload)
             boost-payload-json (json/write-value-as-string boost-payload)

             ;; 2. POST the new boost
             post-resp (http/post (str base-url "/boost")
                                  {:headers {"x-api-key" api-key
                                             "Content-Type" "application/json"}
                                   :body boost-payload-json
                                   :throw false})

             _ (is (= 201 (:status post-resp)) "POST should return 201 Created")

             post-body (json/read-value (:body post-resp))
             boost-id (get post-body "id")
             boost-url (get post-body "url")]

         (is (string? boost-id) "Response body includes a string ID")
         (is (= (str base-url "/boost/" boost-id) boost-url) "Response URL is correct")

         (testing "GET request for the new boost"
           (let [;; 3. GET the boost by its new ID
                 get-resp (http/get boost-url {:throw false})]

             (is (= 200 (:status get-resp)) "GET request should return 200 OK")

             ;; 4. Verify the x-rss-payment header
             (let [header (get-in get-resp [:headers "x-rss-payment"])]
               (is (some? header) "x-rss-payment header should be present")

               (when header
                 (let [;; The header is URL-encoded JSON
                       decoded-json (-> (java.net.URLDecoder/decode header "UTF-8")
                                        (json/read-value))
                       expected (assoc (json/read-value boost-payload-json) "id" boost-id)]

                   ;; Check we received our sent payload plus id.
                   (is (= expected decoded-json))))))))))))

;; v4vmusic sends "auto" for its automatic per-song boosts, and the bot stores
;; them. A schema that knew only boost|stream refused them with a 400, which
;; held the bot's cursor on the first one.
(deftest an-auto-boost-is-stored
  (run-with-storage
   (fn [{test-config :config}]
     (let [resp (http/post (str (:base-url test-config) "/boost")
                           {:headers {"x-api-key" (-> test-config :allowed-keys first)
                                      "Content-Type" "application/json"}
                            :body (json/write-value-as-string
                                   (assoc (minimal-boost-payload) :action "auto"))
                            :throw false})]
       (is (= 201 (:status resp)) (:body resp))))))

(deftest test-oscar-fountain-boost
  (run-with-storage
   ["FS" "S3"]
   (fn [data]
     (testing "Oscar's real Fountain boost - extra fields, nulls, and case handling"
       (let [base-url (-> data :config :base-url)
             api-key (-> data :config :allowed-keys first)
             ;; Oscar's actual boost with extras and nulls
             oscar-boost {:action "BOOST"  ; uppercase to test normalization
                          :split 0.05
                          :message "Test Boost 2 👀👀👀👀👀👀"
                          :link "https://fountain.fm/episode/JCIzq3VyFKQVkEzVNA8v?payment=5XIAt66P29Iv6rjSTZUB"
                          :app_name "Fountain"
                          :sender_id "hIWsCYxdBJzlDvu5zpT3"
                          :sender_name "merryoscar@fountain.fm"
                          :sender_npub "npub1unmftuzmkpdjxyj4en8r63cm34uuvjn9hnxqz3nz6fls7l5jzzfqtvd0j2"
                          :recipient_address "ericpp@getalby.com"
                          :value_msat 50000
                          :value_usd 0.049998
                          :value_msat_total 1000000
                          :timestamp "2025-11-07T14:36:23.861Z"
                          :position 5192
                          :feed_guid "917393e3-1b1e-5cef-ace4-edaa54e1f810"
                          :feed_title "Podcasting 2.0"
                          :item_guid "PC20-240"
                          :item_title "Episode 240: Open Source = People!"
                          :publisher_guid nil
                          :publisher_title nil
                          :remote_feed_guid nil
                          :remote_item_guid nil
                          :remote_publisher_guid nil}

             post-resp (http/post (str base-url "/boost")
                                  {:headers {"x-api-key" api-key
                                             "Content-Type" "application/json"}
                                   :body (json/write-value-as-string oscar-boost)
                                   :throw false})]

         (is (= 201 (:status post-resp)) "Should accept Oscar's boost")

         (let [post-body (json/read-value (:body post-resp))
               boost-id (get post-body "id")]
           (when boost-id
             (let [boost-url (get post-body "url")
                   get-resp (http/get boost-url {:throw false})
                   header (get-in get-resp [:headers "x-rss-payment"])
                   decoded (-> header
                               (java.net.URLDecoder/decode "UTF-8")
                               (json/read-value))]

               (is (= 200 (:status get-resp)) "GET should return 200")

           ;; Verify normalization
               (is (= "boost" (get decoded "action"))
                   "Action should be lowercased from BOOST")

           ;; Verify extra fields pass through (not in schema)
               (is (= "https://fountain.fm/episode/JCIzq3VyFKQVkEzVNA8v?payment=5XIAt66P29Iv6rjSTZUB"
                      (get decoded "link"))
                   "Extra field 'link' should be preserved")
               (is (= "npub1unmftuzmkpdjxyj4en8r63cm34uuvjn9hnxqz3nz6fls7l5jzzfqtvd0j2"
                      (get decoded "sender_npub"))
                   "Extra field 'sender_npub' should be preserved")

           ;; Verify null handling
               (is (nil? (get decoded "publisher_guid"))
                   "Null values should be preserved")
               (is (nil? (get decoded "remote_feed_guid"))
                   "Multiple null fields should be preserved")

           ;; Verify HTML renders without errors
               (is (str/includes? (:body get-resp) "Boost Details")
                   "HTML view should render successfully")
               (is (str/includes? (:body get-resp) "Test Boost 2")
                   "HTML should show the message")))))))))

(deftest e2e-head-boost-returns-header
  (run-with-storage
   ["FS" "S3"]
   (fn [data]
     (testing (str "HEAD /boost/:id returns x-rss-payment header [" (:test-storage-impl data) "]")
       (let [base-url (-> data :config :base-url)
             api-key (-> data :config :allowed-keys first)
             boost-payload (minimal-boost-payload)
             post-resp (http/post (str base-url "/boost")
                                  {:headers {"x-api-key" api-key
                                             "Content-Type" "application/json"}
                                   :body (json/write-value-as-string boost-payload)
                                   :throw false})
             post-body (json/read-value (:body post-resp))
             boost-url (get post-body "url")

             ;; HEAD request
             head-resp (http/request {:method :head
                                      :uri boost-url
                                      :throw false})]

         (is (= 200 (:status head-resp)) "HEAD should return 200")
         (is (some? (get-in head-resp [:headers "x-rss-payment"]))
             "HEAD should include x-rss-payment header")
         (is (or (nil? (:body head-resp)) (= "" (:body head-resp)))
             "HEAD should have empty body"))))))

;; --- Unhappy Path Smoke Tests ---

(deftest smoke-test-413-payload-too-large
  (run-with-storage
   (fn [{test-config :config}]
     (testing "POSTing a body larger than BB_MAX_BODY returns 413 Payload Too Large"
       (let [base-url (:base-url test-config)
             api-key (first (:allowed-keys test-config))
             max-size-bytes (:max-body-size test-config)
             ;; Create a valid payload, but make the 'message' huge.
             payload-template (minimal-boost-payload)
             ;; Generate a message string that, when JSON encoded, will be over max-size-bytes.
             ;; Given max-body-size is 1024, a string of 1100 'A's is guaranteed to be too big.
             large-message (str/join (repeat 1100 "A"))
             large-payload (assoc payload-template :message large-message)
             large-payload-json (json/write-value-as-string large-payload)

             post-resp (http/post (str base-url "/boost")
                                  {:headers {"x-api-key" api-key
                                             "Content-Type" "application/json"}
                                   :body large-payload-json
                                   :throw false})
             decoded-body (json/read-value (:body post-resp))]
         (is (= 413 (:status post-resp))
             (str "Should return 413 Payload Too Large (max size: " max-size-bytes " bytes)"))
         (is (= {"error" "payload too large"} decoded-body)))))))

(deftest smoke-test-401-unauthorized
  (run-with-storage
   (fn [{test-config :config}]
     (testing "POST without a valid x-api-key returns 401 Unauthorized"
       (let [base-url (:base-url test-config)
             post-resp (http/post (str base-url "/boost")
                                  {:headers {"Content-Type" "application/json"} ; Missing x-api-key
                                   :body (json/write-value-as-string (minimal-boost-payload))
                                   :throw false})
             decoded-body (json/read-value (:body post-resp))]
         (is (= 401 (:status post-resp)) "Should return 401 Unauthorized")
         (is (= decoded-body {"error" "unauthorized"})))))))

(deftest app-keys-open-only-their-scopes
  (run-with-storage
   (fn [{test-config :config}]
     (let [post (fn [headers]
                  (:status (http/post (str (:base-url test-config) "/boost")
                                      {:headers (assoc headers "Content-Type" "application/json")
                                       :body (json/write-value-as-string (minimal-boost-payload))
                                       :throw false})))]
       (testing "an app key with the store scope stores, by either header"
         (is (= 201 (post {"x-api-key" "store-app-key"})))
         (is (= 201 (post {"Authorization" "Bearer store-app-key"})))
         (is (= 201 (post {"Authorization" "bearer   store-app-key "}))))
       (testing "the old shared key still stores"
         (is (= 201 (post {"x-api-key" "test-key"}))))
       (testing "an announce-only key cannot store"
         (is (= 401 (post {"x-api-key" "announce-app-key"})))
         (is (= 401 (post {"Authorization" "Bearer announce-app-key"}))))
       (testing "a key's hash is not a key"
         (is (= 401 (post {"x-api-key" (appkeys/sha256-hex "store-app-key")}))))
       (testing "an empty key is no key"
         (is (= 401 (post {"x-api-key" ""})))
         (is (= 401 (post {"Authorization" "Bearer "}))))
       (testing "each header is judged on its own: a bad one does not hide a good one"
         (is (= 201 (post {"x-api-key" "wrong" "Authorization" "Bearer store-app-key"})))
         (is (= 201 (post {"x-api-key" "store-app-key" "Authorization" "Bearer wrong"}))))
       (testing "GET /boosts takes the store scope too"
         (is (= 200 (:status (http/get (str (:base-url test-config) "/boosts")
                                       {:headers {"x-api-key" "store-app-key"} :throw false}))))
         (is (= 401 (:status (http/get (str (:base-url test-config) "/boosts")
                                       {:headers {"x-api-key" "announce-app-key"} :throw false})))))))))

(deftest smoke-test-404-not-found
  (run-with-storage
   ["FS" "S3"]
   (fn [{test-config :config}]
     (testing "GET request for a non-existent boost returns 404 Not Found"
       (let [base-url (:base-url test-config)
             ;; A valid-looking ULID that certainly doesn't exist
             non-existent-id (bb/gen-ulid)
             get-resp (http/get (str base-url "/boost/" non-existent-id)
                                {:throw false})
             decoded-body (json/read-value (:body get-resp))]
         (is (= 404 (:status get-resp)) "Should return 404 Not Found")
         (is (= {"error" "unknown boost" "id" non-existent-id}
                decoded-body)))))))

(deftest smoke-test-400-invalid-id
  (run-with-storage
   (fn [{test-config :config}]
     (doseq [non-existent-id [;; valid ULID that is not valid by our standards (does not correspond to UUIDv7 exactly)
                              "01K9TJFCFENBC87GR7M7CFA8P1"
                              ;; not even a valid uuid or ulid
                              "abc123"]]
       (testing (str "GET request for an invalid ID " non-existent-id)
         (let [base-url (:base-url test-config)
               get-resp (http/get (str base-url "/boost/" non-existent-id)
                                  {:throw false})
               decoded-body (json/read-value (:body get-resp))]
           (is (= 400 (:status get-resp)) "Should return 400")
           (is (= {"humanized" {"id" ["must be valid ULID"]}, "in" ["request" "path-params"]}
                  decoded-body))))))))

(comment
  (remove-ns 'boostbox.boostbox-test)
  (smoke-test))

;; ~~~~~~~~~~~~~~~~~~~ Storage listing ~~~~~~~~~~~~~~~~~~~

(deftest boost-key-only-matches-keys-we-wrote
  (let [id (bb/gen-ulid)]
    (is (bb/boost-key? (bb/id->storage-key id)))
    (is (bb/boost-key? (str id ".json")) "FS listing sees only the file name")
    (testing "sidecar state sharing the root is not a boost"
      (is (not (bb/boost-key? "nostrbot/state.json")))
      (is (not (bb/boost-key? "state.json")))
      (is (not (bb/boost-key? "2026/09/07/notaulid.json")))
      (is (not (bb/boost-key? (str id ".txt")))))))

(deftest list-all-ignores-sidecar-json
  (testing "the nostrbot cursor lives in the same root and must not list as a boost"
    (let [root (str (System/getProperty "java.io.tmpdir")
                    "/boostbox-listing-test-" (bb/gen-ulid))
          storage (bb/make-storage {:storage "FS" :root-path root})
          id (bb/gen-ulid)]
      (try
        (bb/store storage id {"id" id "action" "boost" "value_msat_total" 1000})
        (let [sidecar (io/file root "nostrbot" "state.json")]
          (-> sidecar .getParentFile .mkdirs)
          (spit sidecar "{\"cursor\":1757275200,\"recent\":[]}"))
        (let [listed (bb/list-all storage)]
          (is (= 1 (count listed)))
          (is (= id (get (first listed) "id"))))
        (finally
          (doseq [f (reverse (file-seq (io/file root)))]
            (.delete f)))))))

;; ~~~~~~~~~~~~~~~~~~~ Homepage cache ~~~~~~~~~~~~~~~~~~~
;; The homepage reads and parses every stored boost, so a crawler burst of
;; uncached renders is what drove the web app's memory peak.

(deftest concurrent-misses-share-one-render
  (let [pages (bb/page-cache 60000)
        renders (atom 0)
        render (fn [] (swap! renders inc) (Thread/sleep 100) "page")
        results (->> (range 16)
                     (mapv (fn [_] (future (bb/cached-page pages "date" render))))
                     (mapv deref))]
    (is (every? #{"page"} results))
    (is (= 1 @renders) "a burst on an empty cache renders once, not once per request")))

(deftest a-cached-page-is-rendered-again-after-invalidation
  (let [pages (bb/page-cache 60000)
        renders (atom 0)
        render #(swap! renders inc)]
    (is (= 1 (bb/cached-page pages "date" render)))
    (is (= 1 (bb/cached-page pages "date" render)) "served from the cache")
    (bb/invalidate-pages! pages)
    (is (= 2 (bb/cached-page pages "date" render)))))

(deftest a-cached-page-expires-after-its-ttl
  (let [pages (bb/page-cache 0)
        renders (atom 0)
        render #(swap! renders inc)]
    (bb/cached-page pages "date" render)
    (bb/cached-page pages "date" render)
    (is (= 2 @renders))))

(deftest a-failed-render-is-not-cached
  (testing "a storage error is retried by the next request, not served until the ttl runs out"
    (let [pages (bb/page-cache 60000)
          calls (atom 0)
          render #(if (= 1 (swap! calls inc)) (throw (ex-info "storage down" {})) "page")]
      (is (thrown? Exception (bb/cached-page pages "date" render)))
      (is (= "page" (bb/cached-page pages "date" render))))))

(deftest unknown-sort-orders-share-the-date-page
  (testing "the cache is keyed by sort order, so a caller-chosen value must not become a key"
    (doseq [s ["date" "amount" "podcast" "from"]]
      (is (= s (bb/homepage-sort s))))
    (doseq [s [nil "" "garbage" "DATE" ["amount" "from"]]]
      (is (= "date" (bb/homepage-sort s)) (pr-str s)))))

(deftest homepage-is-cached-until-a-boost-is-posted
  (run-with-storage
   ["FS" "S3"]
   (fn [{test-config :config storage :storage :as data}]
     (testing (str "[" (:test-storage-impl data) "]")
       (let [base-url (:base-url test-config)
             homepage #(http/get base-url {:throw false})
             _ (is (= 200 (:status (homepage))))
             ;; Written behind the app's back, so only a re-read would see it.
             side-id (bb/gen-ulid)
             _ (bb/store storage side-id (assoc (minimal-boost-payload) :id side-id))
             cached (homepage)]
         (is (= 200 (:status cached)))
         (is (str/starts-with? (get-in cached [:headers "content-type"]) "text/html"))
         (is (not (str/includes? (:body cached) side-id))
             "served from the cache, not re-read from storage")
         (let [post-resp (http/post (str base-url "/boost")
                                    {:headers {"x-api-key" (-> test-config :allowed-keys first)
                                               "Content-Type" "application/json"}
                                     :body (json/write-value-as-string (minimal-boost-payload))
                                     :throw false})
               posted-id (get (json/read-value (:body post-resp)) "id")
               body (:body (homepage))]
           (is (= 201 (:status post-resp)))
           (is (str/includes? body posted-id) "a POST clears the cache")
           (is (str/includes? body side-id))))))))

;; ~~~~~~~~~~~~~~~~~~~ One card per boost ~~~~~~~~~~~~~~~~~~~
;; BoostBox stores a record per payment leg, and a boost split five ways over
;; LNURL is five records sharing one `group`. On 2026-09-26 tardbox held 2,983
;; records for 1,463 boosts, and the homepage drew a card for every record.

(defn- ulid-at
  "A ULID minted `minutes` after a fixed instant; `tail` tells apart ULIDs
   minted in the same millisecond. The id is what dates a leg, because the
   server mints it -- every other field is written by the app that POSTed."
  [minutes tail]
  (str (ulid/encode (+ 1790397000000 (* minutes 60000)) 10)
       (subs (str tail "0000000000000000") 0 16)))

(deftest the-homepage-shows-one-card-per-boost
  (let [leg (fn [id group recipient]
              {"id" id "group" group "recipient_name" recipient
               "sender_name" "Permanerd" "value_msat_total" 321000})
        first-leg (leg (ulid-at 0 "1") "g1" "candr show")
        no-group {"id" (ulid-at 1 "2") "sender_name" "no group"}
        blanks [(leg (ulid-at 3 "3") "" "blank group")
                (leg (ulid-at 3 "2") "" "blank group")
                (leg (ulid-at 3 "1") " " "blank group")]
        ;; list-all's order: newest first
        boosts (concat [(assoc (leg (ulid-at 2 "1") "g1" "boostr") "message" "written by a later leg")
                        (leg (ulid-at 1 "1") "g1" "Reed")
                        no-group]
                       blanks
                       [first-leg])
        cards (bb/one-card-per-boost boosts)]
    (is (= (map #(get % "id") (concat [no-group] blanks [first-leg]))
           (map #(get % "id") cards))
        "a group keeps its first leg, and the order is kept")
    (is (= first-leg (dissoc (last cards) ::bb/legs))
        "the card is the first leg as stored: a later leg cannot rewrite it")))

(deftest a-split-boost-card-lists-every-leg
  (let [leg (fn [minutes recipient]
              {"id" (ulid-at minutes "1") "group" "a37b242b-73f8-4886-b481-1ed12dc5a936"
               "recipient_name" recipient "value_msat" 105000})
        legs [(leg 0 "candr show") (leg 2 "Reed") (leg 4 "boostr")]
        [card & more] (bb/one-card-per-boost (reverse legs))]
    (is (nil? more) "one card")
    (is (= (map #(get % "id") legs) (map #(get % "id") (::bb/legs card)))
        "every leg, the first included, oldest first")
    (is (nil? (::bb/legs (first (bb/one-card-per-boost [{"id" (ulid-at 0 "9") "group" "solo"}]))))
        "a boost of one record has no leg list")))

(deftest a-leg-an-hour-after-the-first-is-its-own-boost
  ;; The bot files a keysend under whatever `uuid` its payer wrote, so a few
  ;; sats can claim any group id. The slowest real boost on tardbox took 54
  ;; minutes to land every leg; a leg claiming an older boost gets its own card.
  (let [first-leg {"id" (ulid-at 0 "1") "group" "g1" "recipient_name" "ChadF"}
        slowest-real {"id" (ulid-at 54 "1") "group" "g1" "recipient_name" "Reed"}
        late {"id" (ulid-at 61 "1") "group" "g1" "recipient_name" "not a leg"}
        cards (bb/one-card-per-boost [late slowest-real first-leg])]
    (is (= [(get late "id") (get first-leg "id")] (map #(get % "id") cards)))
    (is (= [(get first-leg "id") (get slowest-real "id")]
           (map #(get % "id") (::bb/legs (last cards)))))))

(deftest a-leg-whose-time-cannot-be-read-is-its-own-boost
  (let [first-leg {"id" (ulid-at 0 "1") "group" "g1"}
        odd {"id" "not-a-ulid" "group" "g1"}]
    (is (= ["not-a-ulid" (get first-leg "id")]
           (map #(get % "id") (bb/one-card-per-boost [odd first-leg]))))))

(deftest a-split-boost-card-links-each-leg
  (let [legs [{"id" (ulid-at 0 "1") "group" "g1" "recipient_name" "candr show"
               "value_msat" 105000 "value_msat_total" 321000 "sender_name" "Permanerd"}
              {"id" (ulid-at 1 "1") "group" "g1" "recipient_address" "reed@getalby.com"
               "value_msat" 105000}
              {"id" (ulid-at 2 "1") "group" "g1" "value_msat" 3000}]
        page (html/html (bb/boost-card (first (bb/one-card-per-boost (reverse legs)))))]
    (is (str/includes? page "Legs recorded (3)"))
    (doseq [leg legs]
      (is (str/includes? page (str "href=\"/boost/" (get leg "id") "\""))))
    (is (str/includes? page "candr show") "a leg is named by its recipient")
    (is (str/includes? page "reed@getalby.com") "or by its address, when it has no name")
    (is (str/includes? page "(unnamed)") "or says it has neither")
    (is (str/includes? page "3 sats"))
    (is (not (re-find #"(?s)<a [^>]*>(?:(?!</a>).)*<a " page)) "no link inside a link")))

(deftest every-card-says-who-its-record-paid
  ;; Half of tardbox's cards are one record of a split boost whose other legs
  ;; went by keysend. The card's amount is the whole boost's, so without its
  ;; leg line it never says who this record paid, or how much.
  (let [solo {"id" (ulid-at 5 "1") "group" "g2" "recipient_name" "candr show"
              "value_msat" 33000 "value_msat_total" 100000}
        page (html/html (bb/boost-card (first (bb/one-card-per-boost [solo]))))]
    (is (str/includes? page "Legs recorded (1)"))
    (is (str/includes? page "candr show"))
    (is (str/includes? page "33 sats"))
    (is (str/includes? page (str "href=\"/boost/" (get solo "id") "\"")))
    (is (not (re-find #"(?s)<a [^>]*>(?:(?!</a>).)*<a " page)) "no link inside a link")))

(deftest homepage-counts-a-split-boost-once
  (run-with-storage
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)
           post! (fn [recipient]
                   (-> (http/post (str base-url "/boost")
                                  {:headers {"x-api-key" (-> test-config :allowed-keys first)
                                             "Content-Type" "application/json"}
                                   :body (json/write-value-as-string
                                          (assoc (minimal-boost-payload)
                                                 :group "48964d4a-51d1-4328-a1b2-02a6bb4aed97"
                                                 :recipient_name recipient))
                                   :throw false})
                       :body json/read-value (get "id")))
           first-id (post! "candr show")
           second-id (post! "boostr")
           body (:body (http/get base-url {:throw false}))]
       (is (str/includes? body first-id))
       (is (= 1 (count (re-seq #"class=\"boost-card\"" body))) "one card")
       (is (str/includes? body (str "href=\"/boost/" second-id "\""))
           "which links the other leg")
       (is (= "1 boost" (second (re-find #"class=\"boost-count\">([^<]*)" body))))
       (is (= 200 (:status (http/get (str base-url "/boost/" second-id) {:throw false})))
           "the other leg's own page still answers")))))

(deftest the-banner-route-passes-the-song-through
  ;; /og/boost.png is a permanent contract: a URL without `song` must draw the
  ;; very picture it drew before, and one with it must reach the renderer.
  (with-redefs [banner/fetch-art (fn [_] nil)]
    (let [handler (bb/boost-banner {:banner-wordmark "tardbox.com"})
          route (fn [q]
                  (let [r (handler {:query-params q :remote-addr (str "test-" (System/nanoTime))})]
                    (is (= 200 (:status r)))
                    (vec (.readAllBytes ^java.io.InputStream (:body r)))))
          direct (fn [m] (vec (banner/banner-png m "tardbox.com")))]
      (is (= (direct {:title "Homegrown Hits" :ep "Episode 160" :sats "21"})
             (route {"title" "Homegrown Hits" "ep" "Episode 160" "sats" "21"})))
      (is (= (direct {:title "Homegrown Hits" :ep "Episode 160" :sats "21"
                      :song "Cats in the Hall" :artist "Strange Love"})
             (route {"title" "Homegrown Hits" "ep" "Episode 160" "sats" "21"
                     "song" "Cats in the Hall" "artist" "Strange Love"})))
      (is (not= (route {"title" "Homegrown Hits" "ep" "Episode 160" "sats" "21"})
                (route {"title" "Homegrown Hits" "ep" "Episode 160" "sats" "21"
                        "song" "Cats in the Hall"}))))))

;; ~~~~~~~~~~~~~~~~~~~ POST /v1/announce ~~~~~~~~~~~~~~~~~~~

(def ^:private announce-npub "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6")

(defn- boostagram [& {:as overrides}]
  (merge {"action" "boost" "uuid" (str (random-uuid)) "value_msat_total" 100000
          "app_name" "Announce App" "app_version" "1.0" "sender_name" "Satoshi"
          "message" "Great show" "guid" "72d5e069-f907-5ee7-b0d7-45404f4f0aa5"
          "episode_guid" "https://example.com/ep/1" "podcast" "A Show" "episode" "One"
          "ts" 754 "url" "https://example.com/feed.xml" "feedID" 920666 "itemID" "1"}
         overrides))

(defn- announce! [base-url headers body]
  (let [resp (http/post (str base-url "/v1/announce")
                        {:headers (merge {"Content-Type" "application/json"} headers)
                         :body (if (string? body) body (json/write-value-as-string body))
                         :throw false})]
    (assoc resp :json (try (json/read-value (:body resp)) (catch Exception _ nil)))))

(def ^:private announce-key {"Authorization" "Bearer announce-app-key"})

(defn- queue [base-url & [query token]]
  (let [resp (http/get (str base-url "/v1/announce/queue" (or query ""))
                       {:headers {"Authorization" (str "Bearer " (or token "queue-token"))}
                        :throw false})]
    (assoc resp :json (try (json/read-value (:body resp)) (catch Exception _ nil)))))

(defn- queued
  "Every queue entry after `after` (nil: all), across pages. With real S3 the
   bucket is shared by every test, so a test reads only its own entries."
  [base-url & [after]]
  (loop [after after acc []]
    (let [page (get-in (queue base-url (str "?limit=50" (when after (str "&after=" after))))
                       [:json "entries"])
          acc (into acc page)]
      (if (= 50 (count page)) (recur (get (last page) "id") acc) acc))))

(defn- boost-ids [entries] (mapv #(get % "boost_id") entries))

(deftest announce-stores-queues-and-answers-a-retry
  (run-with-storage
   ["FS" "S3"]
   (fn [{test-config :config storage :storage :as data}]
     (testing (str "[" (:test-storage-impl data) "]")
       (let [base-url (:base-url test-config)
             body (boostagram "sender_npub" announce-npub)
             resp (announce! base-url announce-key body)
             id (get-in resp [:json "id"])]
         (is (= 202 (:status resp)))
         (is (= {"status" "queued"} (get-in resp [:json "announce"])))
         (is (= (str base-url "/boost/" id) (get-in resp [:json "url"])))
         (is (str/starts-with? (get-in resp [:json "desc"]) (str "rss::payment::boost " base-url "/boost/" id)))
         (testing "the record is the whole boost, dated now, with the app the key names"
           (let [r (.retrieve storage id)]
             (is (= {"app" "announce-app"} (get r "announce")))
             (is (= 100000 (get r "value_msat") (get r "value_msat_total")))
             (is (= 100.0 (get r "split")))
             (is (= "72d5e069-f907-5ee7-b0d7-45404f4f0aa5" (get r "feed_guid")))
             (is (= (get body "uuid") (get r "group")))
             (is (= "https://example.com/feed.xml" (get r "url")))
             (is (= announce-npub (get r "sender_npub")))
             (is (= 754 (get r "position")))
             (is (= ["920666" "1"] [(get r "feedID") (get r "itemID")]) "for the note's app link")
             (is (nil? (get r "recipient_name")))))
         (testing "the queue mark is written and nothing is read as a boost"
           (is (some? (.get-object storage (bb/announced-key id))))
           (is (= 1 (count (filter #(= id (get % "id")) (.list-all storage)))))
           (is (every? #(contains? % "action") (.list-all storage))
               "a queue file or a mark would list as a boost with no action"))
         (testing "the same uuid from the same app is the first answer again"
           (let [again (announce! base-url announce-key body)]
             (is (= 200 (:status again)))
             (is (= id (get-in again [:json "id"])))
             (is (= {"status" "duplicate"} (get-in again [:json "announce"])))
             (is (= 1 (count (filter #(= (get body "uuid") (get % "group")) (.list-all storage))))
                 "no second record")))
         (testing "the bot's queue returns it, with its record and app"
           (let [q (queue base-url)
                 entries (filter #(= id (get % "boost_id")) (queued base-url))
                 e (first entries)]
             (is (= 200 (:status q)))
             (is (= 1 (count entries)))
             (is (= id (get e "boost_id")))
             (is (bb/valid-ulid? (get e "id")))
             (is (= (str base-url "/boost/" id) (get e "url")))
             (is (= "announce-app" (get e "app")))
             (is (= "Announce App" (get e "app_name")) "the key list's name, for the note's app tag")
             (is (= "Great show" (get-in e ["record" "message"])))
             (is (not-any? #(= id (get % "boost_id")) (queued base-url (get e "id")))))))))))

(deftest announce-takes-only-an-announce-key
  (run-with-storage
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)
           status #(:status (announce! base-url % (boostagram)))]
       (testing "the old shared key never opens it, by either header"
         (is (= 401 (status {"x-api-key" "test-key"})))
         (is (= 401 (status {"Authorization" "Bearer test-key"}))))
       (testing "a store-only key does not either"
         (is (= 401 (status {"x-api-key" "store-app-key"}))))
       (is (= 401 (status {})))
       (is (= 202 (status {"x-api-key" "announce-app-key"})))
       (is (= 202 (status announce-key)))))))

(deftest announce-names-each-rule-it-refuses
  (run-with-storage
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)
           rules #(set (map (fn [r] (get r "rule")) (get-in % [:json "rules"])))]
       (let [r (announce! base-url announce-key (boostagram "message" "a\u0007b" "url" "http://x.example/f"))]
         (is (= 400 (:status r)))
         (is (= #{"control-character" "bad-url"} (rules r))))
       (testing "well formed but not a boost to post: 422"
         (let [r (announce! base-url announce-key (boostagram "action" "stream"))]
           (is (= 422 (:status r)))
           (is (= #{"not-a-boost"} (rules r))))
         (is (= #{"no-feed-guid"} (rules (announce! base-url announce-key (dissoc (boostagram) "guid")))))
         (is (= #{"no-uuid"} (rules (announce! base-url announce-key (dissoc (boostagram) "uuid"))))))
       (testing "not an object, and a field the server owns"
         (is (= 400 (:status (announce! base-url announce-key "[1,2]"))))
         (is (= #{"reserved-field"} (rules (announce! base-url announce-key (boostagram "announce" "x"))))))
       (testing "a body over the limit"
         (is (= 413 (:status (announce! base-url announce-key
                                        (boostagram "extra" (apply str (repeat 2000 "x"))))))))))))

(deftest announce-limits-a-sender-and-wrong-keys
  (run-with-storage
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)]
       (testing "five a minute from one sender in one app"
         (dotimes [_ 5]
           (is (= 202 (:status (announce! base-url announce-key (boostagram "sender_npub" announce-npub))))))
         (let [r (announce! base-url announce-key (boostagram "sender_npub" announce-npub))]
           (is (= 429 (:status r)))
           (is (some? (get-in r [:headers "retry-after"])))))
       (testing "twenty wrong keys a minute from one caller, then 429"
         (dotimes [_ 20]
           (is (= 401 (:status (announce! base-url {"Authorization" "Bearer wrong"} (boostagram))))))
         (is (= 429 (:status (announce! base-url {"Authorization" "Bearer wrong"} (boostagram))))))
       (testing "a right key from the same address still passes: the address can be forged"
         (is (= 202 (:status (announce! base-url announce-key (boostagram))))))))))

(deftest announce-a-record-already-stored
  (run-with-storage
   ["FS" "S3"]
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)
           store! (fn [app-name]
                    (-> (http/post (str base-url "/boost")
                                   {:headers {"x-api-key" "test-key" "Content-Type" "application/json"}
                                    :body (json/write-value-as-string
                                           (assoc (minimal-boost-payload)
                                                  :app_name app-name :group "g-1"
                                                  :value_msat_total 50000
                                                  :feed_guid "72d5e069-f907-5ee7-b0d7-45404f4f0aa5"))})
                        :body json/read-value (get "id")))
           mine (store! "Announce App")
           theirs (store! "Other App")]
       (is (= 202 (:status (announce! base-url announce-key {"boost_id" mine}))))
       (is (= {"status" "duplicate"} (get-in (announce! base-url announce-key {"boost_id" mine})
                                             [:json "announce"])))
       (is (= 403 (:status (announce! base-url announce-key {"boost_id" theirs})))
           "one app cannot announce another app's record")
       (is (= 404 (:status (announce! base-url announce-key {"boost_id" (bb/gen-ulid)}))))
       (is (= 400 (:status (announce! base-url announce-key {"boost_id" "nope"}))))
       (is (= 400 (:status (announce! base-url announce-key {"boost_id" mine "message" "x"}))))
       (let [ids (set (boost-ids (queued base-url)))]
         (is (contains? ids mine))
         (is (not (contains? ids theirs))))
       (testing "a stored record announced after a newer boost is still ahead of the cursor"
         (let [older (store! "Announce App")
               _ (Thread/sleep 5)
               newer (announce! base-url announce-key (boostagram))
               newer-qid (->> (queued base-url)
                              (filter #(= (get-in newer [:json "id"]) (get % "boost_id")))
                              first
                              (#(get % "id")))]
           (is (= 202 (:status (announce! base-url announce-key {"boost_id" older}))))
           (is (some #{older} (boost-ids (queued base-url newer-qid))))))))))

(deftest announce-routes-send-no-cors-headers
  (run-with-storage
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)
           pre (http/request {:method :options :uri (str base-url "/v1/announce") :throw false})
           post (announce! base-url announce-key (boostagram))]
       (is (nil? (get-in pre [:headers "access-control-allow-origin"])))
       (is (nil? (get-in post [:headers "access-control-allow-origin"])))
       (testing "the other routes keep theirs"
         (is (= "*" (get-in (http/get (str base-url "/health")) [:headers "access-control-allow-origin"]))))))))

(deftest the-queue-is-the-bots-alone
  (run-with-storage
   ["FS" "S3"]
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)]
       (is (= 401 (:status (queue base-url nil "wrong"))))
       (is (= 401 (:status (queue base-url nil ""))))
       (is (= 400 (:status (queue base-url "?after=nope"))))
       (is (= 400 (:status (queue base-url "?limit=0"))))
       (is (= 400 (:status (queue base-url "?limit=51"))))
       (testing "a limit holds, oldest first"
         (let [start (get (last (queued base-url)) "id")
               ids (vec (for [_ (range 3)]
                          (get-in (announce! base-url announce-key (boostagram)) [:json "id"])))
               entries (queued base-url start)
               page #(get-in (queue base-url (str "?limit=2" (when % (str "&after=" %)))) [:json "entries"])]
           (is (= ids (boost-ids entries)))
           (is (= (take 2 ids) (boost-ids (page start))))
           (is (= [(last ids)] (boost-ids (queued base-url (get (second entries) "id")))))))))))

(deftest the-queue-is-off-without-a-token
  (let [handler (bb/announce-queue {:announce-queue-token "" :base-url "x"} nil)]
    (is (= 404 (:status (handler {:headers {"authorization" "Bearer "}}))))))

(deftest a-queue-file-is-never-a-boost
  (is (not (bb/boost-key? (bb/announce-queue-key (bb/gen-ulid)))))
  (is (not (bb/boost-key? (bb/announced-key (bb/gen-ulid)))))
  (is (str/ends-with? (bb/announce-queue-key (bb/gen-ulid)) ".req")))

(defn- temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory "bb-announce" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- delete-tree [^java.io.File f]
  (doseq [x (reverse (file-seq f))] (.delete ^java.io.File x)))

(deftest the-announce-body-limit-is-8-kb
  ;; The test server's global limit is 1 KB, so this calls the handler.
  (let [dir (temp-dir)
        handler (bb/announce-boost {:base-url "https://bb.example"} (bb/->LocalStorage (str dir))
                                   (bb/page-cache 60000) (bb/announce-state))
        call #(handler {::bb/app {:id "a" :name "Announce App" :scopes #{:announce}}
                        ::bb/body-size %
                        :body-params (boostagram)})]
    (try
      (is (= 202 (:status (call 8192))))
      (is (= 413 (:status (call 8193))))
      (finally (delete-tree dir)))))

(deftest odd-numbers-are-refused-not-a-500
  (run-with-storage
   ["FS" "S3"]
   (fn [{test-config :config}]
     (let [base-url (:base-url test-config)]
       (doseq [[field v] [["ts" "1e30"] ["ts" "123456789012345678901234567890"]
                          ["position" "-1e30"] ["value_msat_total" "1e30"]
                          ["value_msat_total" "123456789012345678901234567890"]
                          ["app_version" "1.5"] ["guid" "12"] ["uuid" "7"] ["message" "true"]]]
         (let [raw (str/replace (json/write-value-as-string (boostagram field "PLACEHOLDER"))
                                "\"PLACEHOLDER\"" v)
               r (announce! base-url announce-key raw)]
           (is (contains? #{400 422} (:status r)) (str field " " v))))
       (testing "value_msat is not read on announce (the total is the amount), so it only must not throw"
         (let [raw (str/replace (json/write-value-as-string (boostagram "value_msat" "PLACEHOLDER"))
                                "\"PLACEHOLDER\"" "123456789012345678901234567890")]
           (is (= 202 (:status (announce! base-url announce-key raw))))))
       (testing "the store route never answers 500 for them"
         (doseq [v ["1e30" "123456789012345678901234567890"]]
           (let [raw (str/replace (json/write-value-as-string
                                   (assoc (minimal-boost-payload) :position "PLACEHOLDER"))
                                  "\"PLACEHOLDER\"" v)
                 r (http/post (str base-url "/boost")
                              {:headers {"x-api-key" "test-key" "Content-Type" "application/json"}
                               :body raw :throw false})]
             (is (not= 500 (:status r)) v))))))))

(deftest the-store-route-only-warns-about-new-rules
  (run-with-storage
   (fn [{test-config :config}]
     (is (= 201 (:status (http/post (str (:base-url test-config) "/boost")
                                    {:headers {"x-api-key" "test-key" "Content-Type" "application/json"}
                                     :body (json/write-value-as-string
                                            (assoc (minimal-boost-payload)
                                                   :feed_guid "unknown:72d5e069-f907-5ee7-b0d7-45404f4f0aa5"
                                                   :position 1764878400))
                                     :throw false})))
         "a record that breaks a rule is still stored, as today"))))

(deftest the-payers-nostr-choice-survives-from-post-to-header
  (run-with-storage
   ["FS" "S3"]
   (fn [{test-config :config storage :storage}]
     (let [base-url (:base-url test-config)
           post! (fn [extra]
                   (http/post (str base-url "/boost")
                              {:headers {"x-api-key" "test-key" "Content-Type" "application/json"}
                               :body (json/write-value-as-string (merge (minimal-boost-payload) extra))
                               :throw false}))]
       ;; an odd value is kept as sent: this field refuses no record
       (doseq [v [false true "false" "maybe" nil 0]]
         (testing (pr-str v)
           (let [resp (post! {:nostr v})
                 {:strs [id url]} (json/read-value (:body resp))
                 header (-> (http/head url) (get-in [:headers "x-rss-payment"])
                            (java.net.URLDecoder/decode "UTF-8") json/read-value)]
             (is (= 201 (:status resp)))
             (is (= v (get (.retrieve storage id) "nostr" ::lost)))
             (is (= v (get header "nostr" ::lost))))))
       (testing "a record without it does not gain it"
         (let [{:strs [id]} (json/read-value (:body (post! {})))]
           (is (not (contains? (.retrieve storage id) "nostr")))))
       (testing "app developers can find it in the API's own document"
         (is (str/includes? (:body (http/get (str base-url "/openapi.json"))) "\"nostr\"")))))))

(deftest an-announced-record-keeps-the-payers-nostr-choice
  (is (false? (get (bb/announce-record (boostagram "nostr" false) "app" 1796434244) "nostr")))
  (is (not (contains? (bb/announce-record (boostagram) "app" 1796434244) "nostr"))))
