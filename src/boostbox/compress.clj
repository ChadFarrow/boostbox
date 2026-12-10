(ns boostbox.compress
  "Gzip for the text the web app sends: HTML, JSON, CSS, JS, SVG.

   Railway bills a service's egress as the bytes it hands to the edge, before
   the edge compresses them. On 2026-12-10 one day of tardbox sent 1,815 MB,
   1,744 MB of it the homepage (4.6 MB a copy, 385 copies, 312 of them to
   Facebook's link crawler). The same page gzipped is 0.3 MB, so the app now
   compresses its own responses and the edge passes them through.

   Images are left alone: a JPEG or PNG is already compressed, and gzip only
   costs CPU on it. Brotli would shrink HTML a little more, but the JDK has no
   encoder, and the one library (brotli4j) ships native code for each platform
   -- a new dependency, a new lock entry and a native library on the alpine
   image, for a few per cent on top of gzip's 94."
  (:require [clojure.string :as str])
  (:import (java.io ByteArrayOutputStream InputStream)
           (java.util.zip GZIPOutputStream)))

(def min-bytes
  "Smaller bodies go out as they are: the gzip header and the CPU cost more
   than they save."
  1024)

(defn gzip
  "The gzip encoding of `bs`."
  ^bytes [^bytes bs]
  (let [out (ByteArrayOutputStream. (max 64 (quot (alength bs) 8)))]
    (with-open [gz (GZIPOutputStream. out)]
      (.write gz bs))
    (.toByteArray out)))

(defn- header-key
  "The key `headers` stores `name` under, in whatever case it was written."
  [headers name]
  (some #(when (.equalsIgnoreCase (str %) ^String name) %) (keys headers)))

(defn- header [headers name]
  (some->> (header-key headers name) (get headers)))

(defn- without-header [headers name]
  (if-let [k (header-key headers name)]
    (recur (dissoc headers k) name)
    headers))

(defn- set-header [headers name value]
  (assoc (without-header headers name) name value))

(defn- codings
  "Accept-Encoding as a map of coding -> q, lower case. A coding with no q has
   q 1; a q that does not parse is 0, so a garbled header never turns gzip on."
  [accept-encoding]
  (into {}
        (for [part (str/split (str accept-encoding) #",")
              :let [[coding & params] (map str/trim (str/split part #";"))
                    coding (str/lower-case (str coding))
                    q (some (fn [p]
                              (when-let [[_ v] (re-matches #"(?i)q\s*=\s*(.*)" p)]
                                (or (parse-double v) 0.0)))
                            params)]
              :when (seq coding)]
          [coding (double (or q 1.0))])))

(defn accepts-gzip?
  "Does a request with this Accept-Encoding take a gzip body? An explicit
   `gzip;q=0` refuses it even when `*` would allow it (RFC 9110 12.5.3)."
  [accept-encoding]
  (let [cs (codings accept-encoding)
        q (get cs "gzip" (get cs "x-gzip" (get cs "*" 0.0)))]
    (pos? (double q))))

(defn compressible-type?
  "Text worth compressing. Not images other than SVG: those are compressed
   already."
  [content-type]
  (let [t (-> (str content-type) (str/split #";") first str/trim str/lower-case)]
    (boolean
     (or (str/starts-with? t "text/")
         (#{"application/json" "application/javascript" "application/xml"
            "application/xhtml+xml" "image/svg+xml"} t)
         (re-matches #"application/[a-z0-9.+-]+\+(json|xml)" t)))))

(defn- body-bytes
  "The body as bytes, or nil for a body this cannot read without guessing
   (a file, a stream of chunks, a string in a charset other than UTF-8)."
  ^bytes [body content-type]
  (cond
    (bytes? body) body
    (instance? InputStream body) (with-open [^InputStream in body] (.readAllBytes in))
    (string? body) (when-not (re-find #"(?i)charset=(?!\s*\"?utf-?8)" (str content-type))
                     (.getBytes ^String body "UTF-8"))
    :else nil))

(defn- add-vary [headers]
  (let [vary (header headers "vary")]
    (if (and vary (re-find #"(?i)(^|[,\s])(accept-encoding|\*)($|[,\s])" vary))
      headers
      (set-header headers "vary" (if (str/blank? vary) "Accept-Encoding" (str vary ", Accept-Encoding"))))))

(defn- gzip-etag
  "The compressed body is a different representation, so it needs a
   different ETag than the plain one (RFC 9110 8.8.3)."
  [etag]
  (if-let [[_ weak tag] (re-matches #"(W/)?\"(.*)\"" (str etag))]
    (str weak "\"" tag "-gzip\"")
    etag))

(defn- gzipped [response headers ^bytes gz]
  (let [etag (header headers "etag")]
    (assoc response
           :body gz
           :headers (cond-> (-> headers
                                (set-header "content-encoding" "gzip")
                                (set-header "content-length" (str (alength gz))))
                      etag (set-header "etag" (gzip-etag etag))))))

(defn compress-response
  "`response`, gzipped when `request` accepts it and the body is text of at
   least `min-bytes`. A response that also carries `::gzip` -- a byte array,
   or a delay of one, holding the same body already compressed -- sends that
   instead of compressing again: the homepage keeps its gzip in its cache."
  [request response]
  (let [{:keys [status headers body]} response
        pre (::gzip response)
        response (dissoc response ::gzip)
        headers (or headers {})
        ctype (header headers "content-type")]
    (if (or (nil? body)
            (contains? #{204 206 304} status)
            (header headers "content-encoding")
            (re-find #"(?i)no-transform" (str (header headers "cache-control")))
            (not (compressible-type? ctype)))
      response
      (let [accepts (accepts-gzip? (get-in request [:headers "accept-encoding"]))]
        (if pre
          (let [headers (add-vary headers)]
            (if accepts
              (gzipped response headers (force pre))
              (assoc response :headers headers)))
          (if-let [bs (body-bytes body ctype)]
            (if (< (alength bs) (long min-bytes))
              (assoc response :body bs)
              (let [headers (add-vary headers)]
                (if accepts
                  (gzipped response headers (gzip bs))
                  (assoc response :body bs :headers headers))))
            response))))))

(defn wrap-gzip
  "Ring middleware around `compress-response`."
  [handler]
  (fn [request]
    (compress-response request (handler request))))
