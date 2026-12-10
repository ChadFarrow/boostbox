(ns boostbox.compress-test
  (:require [clojure.test :refer [deftest testing is]]
            [boostbox.compress :as compress])
  (:import (java.io ByteArrayInputStream)
           (java.util.zip GZIPInputStream)))

(defn- gunzip ^String [^bytes bs]
  (String. (.readAllBytes (GZIPInputStream. (ByteArrayInputStream. bs))) "UTF-8"))

(def ^:private big (apply str (repeat 400 "<p>a boost, a boost</p>")))

(defn- req [accept-encoding]
  {:headers (if accept-encoding {"accept-encoding" accept-encoding} {})})

(defn- resp
  ([ctype body] (resp ctype body {}))
  ([ctype body headers] {:status 200 :headers (merge {"content-type" ctype} headers) :body body}))

(deftest accept-encoding-is-read-as-rfc-9110-says
  (doseq [[header expected] [["gzip" true]
                             ["gzip, deflate, br" true]
                             ["deflate, GZIP" true]
                             ["br;q=1.0, gzip;q=0.8" true]
                             ["x-gzip" true]
                             ["*" true]
                             ["gzip;q=0" false]
                             ["gzip;q=0.000" false]
                             ["*;q=0.5, gzip;q=0" false]
                             ["gzip;q=nonsense" false]
                             ["identity" false]
                             ["deflate, br" false]
                             ["" false]
                             [nil false]]]
    (testing (pr-str header)
      (is (= expected (compress/accepts-gzip? header))))))

(deftest only-text-is-compressed
  (doseq [t ["text/html; charset=utf-8" "text/css" "text/plain" "application/json"
             "application/json; charset=utf-8" "application/javascript" "image/svg+xml"
             "application/problem+json" "application/rss+xml"]]
    (is (compress/compressible-type? t) t))
  (doseq [t ["image/png" "image/jpeg" "application/octet-stream" "" nil]]
    (is (not (compress/compressible-type? t)) (pr-str t))))

(deftest a-text-body-is-gzipped-for-a-client-that-takes-it
  (doseq [[kind body] [["string" big]
                       ["bytes" (.getBytes ^String big "UTF-8")]
                       ["stream" (ByteArrayInputStream. (.getBytes ^String big "UTF-8"))]]]
    (testing kind
      (let [r (compress/compress-response (req "gzip, deflate")
                                          (resp "text/html; charset=utf-8" body {"Content-Length" "9600"}))]
        (is (= "gzip" (get-in r [:headers "content-encoding"])))
        (is (= "Accept-Encoding" (get-in r [:headers "vary"])))
        (is (= (str (alength ^bytes (:body r))) (get-in r [:headers "content-length"])))
        (is (not (contains? (:headers r) "Content-Length")) "one content-length, whatever its case")
        (is (< (alength ^bytes (:body r)) (quot (count big) 10)))
        (is (= big (gunzip (:body r))))))))

(deftest a-client-that-does-not-take-gzip-gets-the-plain-body
  (doseq [ae [nil "identity" "gzip;q=0"]]
    (testing (pr-str ae)
      (let [r (compress/compress-response (req ae) (resp "text/html" big))]
        (is (nil? (get-in r [:headers "content-encoding"])))
        (is (= big (String. ^bytes (:body r) "UTF-8")))
        (is (= "Accept-Encoding" (get-in r [:headers "vary"]))
            "a cache must not hand this copy to a client that takes gzip")))))

(deftest some-responses-are-left-as-they-are
  (let [png (byte-array 5000)]
    (doseq [[why response] [["an image" (resp "image/png" png)]
                            ["a small body" (resp "application/json" "{\"status\":\"ok\"}")]
                            ["already encoded" (resp "text/html" big {"Content-Encoding" "br"})]
                            ["no-transform" (resp "text/html" big {"cache-control" "public, no-transform"})]
                            ["no body" {:status 304 :headers {"content-type" "text/html"}}]
                            ["a latin-1 string" (resp "text/plain; charset=ISO-8859-1" big)]]]
      (testing why
        (let [r (compress/compress-response (req "gzip") response)]
          (is (nil? (get-in r [:headers "content-encoding"])))
          (is (= (get-in response [:headers "Content-Encoding"]) (get-in r [:headers "Content-Encoding"])))
          (is (nil? (get-in r [:headers "vary"]))))))))

(deftest an-existing-vary-and-etag-are-kept-correct
  (let [r (compress/compress-response (req "gzip")
                                      (resp "application/json" big {"Vary" "Origin" "ETag" "\"abc\""}))]
    (is (= "Origin, Accept-Encoding" (get-in r [:headers "vary"])))
    (is (= "\"abc-gzip\"" (get-in r [:headers "etag"])) "the gzip copy is another representation"))
  (let [r (compress/compress-response (req "gzip")
                                      (resp "application/json" big {"vary" "accept-encoding" "etag" "W/\"x\""}))]
    (is (= "accept-encoding" (get-in r [:headers "vary"])))
    (is (= "W/\"x-gzip\"" (get-in r [:headers "etag"])))))

(deftest a-precompressed-body-is-sent-without-compressing-again
  (let [gz (compress/gzip (.getBytes ^String big "UTF-8"))
        calls (atom 0)
        pre (delay (swap! calls inc) gz)
        response (assoc (resp "text/html" (ByteArrayInputStream. (.getBytes ^String big "UTF-8")))
                        ::compress/gzip pre)]
    (testing "a client that takes gzip"
      (let [r (compress/compress-response (req "gzip") response)]
        (is (identical? gz (:body r)))
        (is (= "gzip" (get-in r [:headers "content-encoding"])))
        (is (not (contains? r ::compress/gzip)))))
    (testing "a client that does not"
      (let [r (compress/compress-response (req nil) (assoc (resp "text/html" big) ::compress/gzip (delay (throw (Exception. "not forced")))))]
        (is (= big (:body r)))
        (is (nil? (get-in r [:headers "content-encoding"])))
        (is (= "Accept-Encoding" (get-in r [:headers "vary"])))))
    (is (= 1 @calls))))
