(ns boostbox.boostbox
  (:gen-class)
  (:require [clojure.java.io :as io]
            [aleph.http :as httpd]
            [cognitect.aws.client.api :as aws]
            [cognitect.aws.endpoint]
            [cognitect.aws.credentials :as aws-creds]
            [dev.onionpancakes.chassis.core :as html]
            [manifold.deferred :as mf]
            [muuntaja.core :as muuntaja]
            [jsonista.core :as json]
            [reitit.ring :as ring]
            [reitit.ring.malli]
            [reitit.ring.coercion :as coercion]
            [reitit.ring.middleware.muuntaja :as muuntaja-middleware]
            [reitit.ring.middleware.parameters :as parameters]
            [reitit.ring.middleware.exception :as exception]
            [reitit.swagger :as swagger]
            [reitit.swagger-ui :as swagger-ui]
            [reitit.coercion.malli]
            [ring.util.codec :as rcodec]
            [clj-uuid :as uuid]
            [boostbox.ulid :as ulid]
            [com.brunobonacci.mulog :as u]
            [boostbox.images :as images]
            [boostbox.compress :as compress]
            [boostbox.banner :as banner]
            [boostbox.boostagram :as bg]
            [boostbox.appkeys :as appkeys]
            [boostbox.version :as version]
            [boostbox.validate :as validate]
            [boostbox.ratelimit :as rl]
            [clojure.string :as str]
            [malli.core :as m]
            [malli.util :as mu]))

;; ~~~~~~~~~~~~~~~~~~~ Setup & Config ~~~~~~~~~~~~~~~~~~~
(defn get-env
  "System/getenv that throws with no default."
  ([key] (let [val (System/getenv key)]
           (if (nil? val)
             (throw (ex-info (str "Missing ENV VAR: " key) {:missing-var key}))
             val)))
  ([key default] (let [val (System/getenv key)]
                   (or val default))))

(defn assert-in-set [allowed val]
  (let [valid? (allowed val)]
    (assert valid? (str "Invalid value: " val ", allowed: " allowed))))

(def S3Endpoint
  [:map
   [:protocol [:enum :http :https]]
   [:hostname [:string {:min 1}]]
   [:port {:optional true} [:int {:min 1 :max 65535}]]])

(defn parse-s3-endpoint [url-string]
  (let [uri (java.net.URI. url-string)
        data {:protocol (keyword (.getScheme uri))
              :hostname (.getHost uri)}
        port (let [p (.getPort uri)] (when (pos? p) p))
        data (if port (assoc data :port port) data)]
    (if (m/validate S3Endpoint data)
      data
      (throw (ex-info "Invalid S3 endpoint configuration"
                      {:cognitect.anomalies/category :cognitect.anomalies/incorrect
                       :url url-string
                       :errors (m/explain S3Endpoint data)})))))

(defn config []
  (let [env (get-env "ENV" "PROD")
        _ (assert-in-set #{"DEV" "STAGING" "PROD"} env)
        storage (get-env "BB_STORAGE" "FS")
        _ (assert-in-set #{"FS" "S3"} storage)
        port' (get-env "BB_PORT" "8080")
        port (Integer/parseInt port')
        base-url (get-env "BB_BASE_URL" (str "http://localhost:" port))
        ;; The old shared list: `store` only, logged as key id "legacy". Unset
        ;; still means upstream's default; set but blank means no shared key.
        allowed-keys (appkeys/legacy-keys (get-env "BB_ALLOWED_KEYS" "v4v4me"))
        ;; One key per app, by hash, with scopes. Never stops the boot: the
        ;; errors are logged by -main, which starts the logger.
        {app-keys :entries app-key-errors :errors} (appkeys/parse (get-env "BB_APP_KEYS" ""))
        ;; The bot's token for GET /v1/announce/queue. Unset, the route answers 404.
        announce-queue-token (str/trim (get-env "BB_ANNOUNCE_QUEUE_TOKEN" ""))
        max-body-size (Long/parseLong (get-env "BB_MAX_BODY" "102400"))
        ;; What the boost banner signs itself with. The banner is served by
        ;; this app but only ever appears on the bot's notes, so it carries the
        ;; bot's name rather than this host's -- the same name BBN_CLIENT_NAME
        ;; defaults to, and the two should not disagree on one note. Set the
        ;; variable to override it; set it to empty to fall back to the host in
        ;; BB_BASE_URL.
        banner-wordmark (get-env "BB_BANNER_WORDMARK" bg/default-client-name)
        base-config {:env env :storage storage :port port :base-url base-url
                     :banner-wordmark banner-wordmark
                     :allowed-keys allowed-keys :max-body-size max-body-size
                     :app-keys app-keys :app-key-errors app-key-errors
                     :announce-queue-token announce-queue-token}
        storage-config (case storage
                         "FS" {:root-path (get-env "BB_FS_ROOT_PATH" "boosts")}
                         "S3" {:endpoint (parse-s3-endpoint (get-env "BB_S3_ENDPOINT"))
                               :region (get-env "BB_S3_REGION")
                               :access-key (get-env "BB_S3_ACCESS_KEY")
                               :secret-key (get-env "BB_S3_SECRET_KEY")
                               :bucket (get-env "BB_S3_BUCKET")})]
    (into base-config storage-config)))

;; ~~~~~~~~~~~~~~~~~~~ UUID/ULID ~~~~~~~~~~~~~~~~~~~

(defn gen-ulid []
  (let [id (uuid/v7)
        id-bytes (uuid/as-byte-array id)
        ;; n.b. treat as unsigned
        id-int (BigInteger. 1 id-bytes)]
    (ulid/encode id-int 26)))

(defn ulid->uuid [u]
  (-> u ulid/ulid->bytes uuid/as-uuid))

(defn valid-ulid? [u]
  (try
    (let [as-uuid (ulid->uuid u)]
      (= 7 (uuid/get-version as-uuid)))
    (catch Exception _ false)))

(defn boost-key?
  "True only for keys this app wrote: `.../<26-char ULID>.json`.

   The storage root is shared -- the nostrbot keeps its cursor and
   de-duplication state alongside the boosts -- so a listing that took every
   `.json` file would render sidecar state as a phantom boost."
  [^String path]
  (let [file-name (peek (str/split path #"/"))]
    (boolean (and file-name
                  (str/ends-with? file-name ".json")
                  (valid-ulid? (subs file-name 0 (- (count file-name) 5)))))))

;; ~~~~~~~~~~~~~~~~~~~ Storage ~~~~~~~~~~~~~~~~~~~
(defprotocol IStorage
  (store [this id data])
  (retrieve [this id])
  (list-all [this])
  ;; Raw objects beside the boosts, by key: the announce queue. A key must
  ;; never end in `<ULID>.json`, or list-all would read it as a boost.
  (put-object [this key content])
  (get-object [this key])
  (list-keys [this prefix]))

;; ~~~~~~~~~~~~~~~~~~~ FS ~~~~~~~~~~~~~~~~~~~
(defn timestamp->prefix
  "Convert unix timestamp (milliseconds) to \"YYYY/MM/DD\" string.
   
   (timestamp->prefix 1762637504140) => \"2025/11/08\""
  [unix-ms]
  (let [inst (java.time.Instant/ofEpochMilli unix-ms)
        zdt (java.time.ZonedDateTime/ofInstant inst (java.time.ZoneId/of "UTC"))
        year (.getYear zdt)
        month (format "%02d" (.getMonthValue zdt))
        day (format "%02d" (.getDayOfMonth zdt))]
    (str year "/" month "/" day)))

(defn id->storage-key [id]
  (let [timestamp (ulid/ulid->timestamp id)
        prefix (timestamp->prefix timestamp)]
    (str prefix "/" id ".json")))

(defrecord LocalStorage [root-path]
  IStorage
  (store [_ id data]
    (let [output-file (io/file root-path (id->storage-key id))
          _ (-> output-file .getParentFile .mkdirs)]
      (json/write-value output-file data)))
  (retrieve [_ id]
    (let [input-file (io/file root-path (id->storage-key id))]
      (try
        (json/read-value input-file)
        (catch java.io.FileNotFoundException e
          (throw (ex-info "File not found during LocalStorage retrieve"
                          {:cognitect.anomalies/category :cognitect.anomalies/not-found :exception e}))))))
  (list-all [_]
    (let [root (io/file root-path)
          json-files (->> (file-seq root)
                          (filter #(boost-key? (.getName ^java.io.File %))))]
      (->> json-files
           (map #(try (json/read-value %) (catch Exception _ nil)))
           (remove nil?)
           (sort-by #(get % "id") #(compare %2 %1)))))
  (put-object [_ key content]
    (let [f (io/file root-path key)]
      (-> f .getParentFile .mkdirs)
      (spit f content :encoding "UTF-8")))
  (get-object [_ key]
    (let [f (io/file root-path key)]
      (when (.isFile f) (slurp f :encoding "UTF-8"))))
  (list-keys [_ prefix]
    (let [dir (io/file root-path prefix)]
      (if (.isDirectory dir)
        (->> (.listFiles dir)
             (filter #(.isFile ^java.io.File %))
             (map #(str prefix (.getName ^java.io.File %)))
             sort
             vec)
        []))))

;; ~~~~~~~~~~~~~~~~~~~ S3 ~~~~~~~~~~~~~~~~~~~
(defn s3-client
  [access-key secret-key region endpoint-override]
  (aws/client (merge
               (if region
                 {:region region}
                 {:region "us-east-1"})
               (when endpoint-override
                 {:endpoint-override endpoint-override})
               {:api :s3
                :credentials-provider
                (aws-creds/basic-credentials-provider
                 {:access-key-id access-key
                  :secret-access-key secret-key})})))

(defn s3-put [s3c bucket-name key-name content-type content]
  (aws/invoke s3c {:op :PutObject
                   :request {:Bucket bucket-name
                             :Key key-name
                             :Body (.getBytes content "UTF-8")
                             :ContentType content-type}}))
(defn s3-get [s3c bucket-name key-name]
  (aws/invoke s3c {:op :GetObject
                   :request {:Bucket bucket-name
                             :Key key-name}}))

(defn s3-list [s3c bucket-name]
  (aws/invoke s3c {:op :ListObjectsV2
                   :request {:Bucket bucket-name}}))

(defn- check-aws-response [response operation]
  (when (contains? response :cognitect.anomalies/category)
    (throw (ex-info (str "AWS Error during " operation) response)))
  response)

(defn- s3-list-prefix
  "Every key under `prefix`, across pages."
  [s3c bucket-name prefix]
  (loop [token nil acc []]
    (let [resp (check-aws-response
                (aws/invoke s3c {:op :ListObjectsV2
                                 :request (cond-> {:Bucket bucket-name :Prefix prefix}
                                            token (assoc :ContinuationToken token))})
                "S3Storage list-keys")
          acc (into acc (map :Key) (:Contents resp))]
      (if (and (:IsTruncated resp) (:NextContinuationToken resp))
        (recur (:NextContinuationToken resp) acc)
        acc))))

(defrecord S3Storage [client bucket]
  IStorage
  (store [_ id data]
    (let [key (id->storage-key id)
          response (s3-put client bucket key "application/json"
                           (json/write-value-as-string data))]
      (check-aws-response response "S3Storage store")))
  (retrieve [_ id]
    (let [get-response (check-aws-response
                        (s3-get client bucket (id->storage-key id))
                        "S3Storage retrieve")]
      (json/read-value (:Body get-response))))
  (list-all [_]
    (let [response (check-aws-response (s3-list client bucket) "S3Storage list-all")]
      (->> (:Contents response)
           (map :Key)
           (filter boost-key?)
           (map (fn [key-name]
                  (let [get-response (s3-get client bucket key-name)]
                    (when-not (contains? get-response :cognitect.anomalies/category)
                      (json/read-value (:Body get-response))))))
           (remove nil?)
           (sort-by #(get % "id") #(compare %2 %1)))))
  (put-object [_ key content]
    (check-aws-response (s3-put client bucket key "application/json" content)
                        "S3Storage put-object"))
  (get-object [_ key]
    (let [resp (s3-get client bucket key)]
      (if (= :cognitect.anomalies/not-found (:cognitect.anomalies/category resp))
        nil
        (slurp (:Body (check-aws-response resp "S3Storage get-object"))))))
  (list-keys [_ prefix]
    (vec (sort (s3-list-prefix client bucket prefix)))))

;; ~~~~~~~~~~~~~~~~ IStorage Utils ~~~~~~~~~~~~~~~~

(defn make-storage [cfg]
  (case  (:storage cfg)
    "FS" (LocalStorage. (:root-path cfg))
    "S3" (let [{:keys [:access-key :secret-key :region :endpoint :bucket]} cfg
               client  (s3-client access-key secret-key region endpoint)]
           (S3Storage. client bucket))))

;; ~~~~~~~~~~~~~~~~~~~ Shared Helpers ~~~~~~~~~~~~~~~~~~~
(defn format-sats
  "Convert millisatoshis to satoshis with comma formatting"
  [value-msat]
  (when value-msat
    (let [sats (Math/round (double (/ value-msat 1000)))
          formatter (java.text.DecimalFormat. "#,##0")]
      (.format formatter sats))))

(defn boost-metadata-row
  "Renders a single metadata row if value exists"
  [label value]
  (when value
    [:div.boost-field
     [:strong.boost-label label]
     [:span.boost-value value]]))

(defn format-timestamp
  "Format ISO-8601 timestamp to readable string like 'Feb 24, 2026 1:54 AM UTC'"
  [ts]
  (when ts
    (try
      (let [inst (java.time.Instant/parse ts)
            zdt (java.time.ZonedDateTime/ofInstant inst (java.time.ZoneId/of "UTC"))
            fmt (java.time.format.DateTimeFormatter/ofPattern "MMM d, yyyy h:mm a z")]
        (.format zdt fmt))
      (catch Exception _ ts))))

(defn boost-sats-row
  "Renders the amount row with special styling for sats"
  [value-msat]
  (when-let [sats (format-sats value-msat)]
    [:div.boost-field
     [:strong.boost-label "Amount:"]
     [:span.boost-value.sats (str "⚡ " sats " sats")]]))

(defn boost-detail-rows
  "Extracts common boost fields and renders metadata rows"
  [data]
  [(boost-metadata-row "ID:" (get data "id"))
   (boost-metadata-row "Time:" (format-timestamp (get data "timestamp")))
   (boost-metadata-row "From:" (get data "sender_name"))
   (boost-sats-row (get data "value_msat_total"))
   (boost-metadata-row "Show:" (get data "feed_title"))
   (boost-metadata-row "Episode:" (get data "item_title"))
   (boost-metadata-row "App:" (get data "app_name"))
   (boost-metadata-row "Message:" (get data "message"))])

;; ~~~~~~~~~~~~~~~~~~~ Sorting & Grouping ~~~~~~~~~~~~~~~~~~~
(defn boost-date-key
  "Extract YYYY-MM-DD date string from boost timestamp"
  [boost]
  (when-let [ts (get boost "timestamp")]
    (try
      (let [inst (java.time.Instant/parse ts)
            zdt (java.time.ZonedDateTime/ofInstant inst (java.time.ZoneId/of "UTC"))]
        (.format zdt (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd")))
      (catch Exception _ nil))))

(defn format-date-header
  "Format YYYY-MM-DD to readable date like 'Monday, Feb 24, 2026'"
  [date-str]
  (try
    (let [ld (java.time.LocalDate/parse date-str)
          fmt (java.time.format.DateTimeFormatter/ofPattern "EEEE, MMM d, yyyy")]
      (.format ld fmt))
    (catch Exception _ date-str)))

(defn section-total-sats
  "Sum value_msat_total for a group of boosts, return formatted sats string"
  [boosts]
  (let [total-msat (reduce (fn [acc b] (+ acc (or (get b "value_msat_total") 0))) 0 boosts)]
    (format-sats total-msat)))

(defn group-boosts-by-date
  "Group boosts by date, returns seq of [header boosts] newest first"
  [boosts]
  (->> boosts
       (group-by #(or (boost-date-key %) "Unknown"))
       (sort-by first #(compare %2 %1))
       (map (fn [[date-str bs]]
              [(if (= date-str "Unknown") "Unknown Date" (format-date-header date-str))
               bs]))))

(defn sort-boosts-by-amount
  "Sort boosts by value_msat_total descending"
  [boosts]
  (sort-by #(or (get % "value_msat_total") 0) #(compare %2 %1) boosts))

(defn group-boosts-by-podcast
  "Group boosts by feed_title, sorted by boost count descending"
  [boosts]
  (->> boosts
       (group-by #(or (get % "feed_title") "Unknown Podcast"))
       (sort-by (fn [[_ bs]] (- (count bs))))))

(defn group-boosts-by-sender
  "Group boosts by sender_name, sorted by boost count descending"
  [boosts]
  (->> boosts
       (group-by #(or (get % "sender_name") "Unknown Sender"))
       (sort-by (fn [[_ bs]] (- (count bs))))))

;; ~~~~~~~~~~~~~~~~~~~ Shared CSS ~~~~~~~~~~~~~~~~~~~
(def base-boost-css
  (str ".boost-field { display: grid; align-items: start; }"
       ".boost-field:last-child { border-bottom: none; }"
       ".boost-label { font-weight: 600; white-space: nowrap; font-size: 0.8rem; letter-spacing: 0.04em; text-transform: uppercase; }"
       ".boost-value { word-break: break-word; }"
       ".npub-ref { color: #f7931a; cursor: help; }"))

;; ~~~~~~~~~~~~~~~~~~~ Nostr npub resolution ~~~~~~~~~~~~~~~~~~~
(def npub-resolve-js
  "(function(){
    function npubToHex(npub){
      var cs='qpzry9x8gf2tvdw0s3jn54khce6mua7l';
      var data=npub.slice(5,-6);
      var bits=0,val=0,out=[];
      for(var i=0;i<data.length;i++){
        var b=cs.indexOf(data[i]);
        if(b<0)return null;
        val=(val<<5)|b;
        bits+=5;
        if(bits>=8){bits-=8;out.push((val>>bits)&0xff);}
      }
      return out.map(function(b){return('0'+b.toString(16)).slice(-2);}).join('');
    }
    var re=/(?:nostr:)?(npub1[a-z0-9]{58})/g;
    var tw=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT,null,false);
    var nodes=[],n;
    while((n=tw.nextNode())){if(re.test(n.textContent))nodes.push(n);re.lastIndex=0;}
    var seen={};
    nodes.forEach(function(node){
      var t=node.textContent,f=document.createDocumentFragment(),last=0,m;
      re.lastIndex=0;
      while((m=re.exec(t))!==null){
        if(m.index>last)f.appendChild(document.createTextNode(t.slice(last,m.index)));
        var s=document.createElement('span');
        s.className='npub-ref';
        s.dataset.npub=m[1];
        s.title=m[1];
        s.textContent=m[1].slice(0,10)+'...'+m[1].slice(-4);
        f.appendChild(s);
        seen[m[1]]=1;
        last=m.index+m[0].length;
      }
      if(last<t.length)f.appendChild(document.createTextNode(t.slice(last)));
      node.parentNode.replaceChild(f,node);
    });
    function updateSpans(npub,name){
      document.querySelectorAll('[data-npub=\"'+npub+'\"]').forEach(function(el){el.textContent=name;});
    }
    var RELAYS=['wss://relay.damus.io','wss://nos.lol','wss://relay.primal.net'];
    Object.keys(seen).forEach(function(npub){
      var hex=npubToHex(npub);
      if(!hex)return;
      var resolved=false;
      var sockets=[];
      function closeAll(){sockets.forEach(function(s){try{s.close();}catch(e){}});}
      RELAYS.forEach(function(url){
        try{
          var ws=new WebSocket(url);
          sockets.push(ws);
          var sub='bb'+Math.random().toString(36).slice(2,8);
          ws.onopen=function(){
            try{ws.send(JSON.stringify(['REQ',sub,{'kinds':[0],'authors':[hex],'limit':1}]));}catch(e){}
          };
          ws.onmessage=function(e){
            if(resolved)return;
            try{
              var msg=JSON.parse(e.data);
              if(msg[0]==='EVENT'){
                var meta=JSON.parse(msg[2].content);
                var name=meta.display_name||meta.name;
                if(name){resolved=true;updateSpans(npub,name);closeAll();}
              }else if(msg[0]==='EOSE'){try{ws.close();}catch(e){}}
            }catch(err){try{ws.close();}catch(e){}}
          };
          ws.onerror=function(){try{ws.close();}catch(e){}};
          setTimeout(function(){if(!resolved)try{ws.close();}catch(e){}},8000);
        }catch(e){}
      });
    });
  })();")

;; ~~~~~~~~~~~~~~~~~~~ Homepage ~~~~~~~~~~~~~~~~~~~
(def homepage-css
  (str base-boost-css
       "*, *::before, *::after { box-sizing: border-box; margin: 0; padding: 0; }"
       "body { font-family: 'Inter', system-ui, -apple-system, sans-serif; text-align: center; margin: 0; padding: 0; background: #0f0a07; color: #e5e5e5; }"
       "main { width: 100vw; min-height: 100vh; background-size: cover; background-position: center; background-repeat: no-repeat; background-attachment: fixed; display: flex; flex-direction: column; align-items: center; overflow-y: auto; padding: 0 1rem; }"

       ;; Header / hero section
       ".overlay-top { margin-top: 2.5rem; width: 100%; max-width: 640px; padding: 2.5rem 2rem; "
       "background: rgba(15,10,7,0.6); backdrop-filter: blur(20px); -webkit-backdrop-filter: blur(20px); "
       "border: 1px solid rgba(255,255,255,0.08); border-radius: 16px; flex-shrink: 0; }"
       ".overlay-top h1 { margin: 0; color: #fff; font-size: 2.75rem; font-weight: 800; letter-spacing: -0.02em; }"
       ".overlay-top h1 .accent { color: #f7931a; }"
       ".overlay-top p { font-size: 1.05rem; color: rgba(255,255,255,0.6); margin: 0.75rem 0 0; font-weight: 400; letter-spacing: 0.01em; }"

       ;; Boost count badge
       ".boost-count { display: inline-block; margin-top: 1rem; padding: 0.3rem 0.9rem; background: rgba(247,147,26,0.15); border: 1px solid rgba(247,147,26,0.3); border-radius: 100px; color: #f7931a; font-size: 0.8rem; font-weight: 600; letter-spacing: 0.03em; }"

       ;; Cards section
       ".overlay-middle { width: 100%; max-width: 640px; padding: 1.25rem 0; display: flex; flex-direction: column; gap: 0.75rem; flex-shrink: 0; }"
       ".boost-card-link { text-decoration: none; color: inherit; display: block; }"
       ".boost-card { background: rgba(20,15,10,0.65); backdrop-filter: blur(12px); -webkit-backdrop-filter: blur(12px); "
       "border: 1px solid rgba(255,255,255,0.06); border-radius: 12px; padding: 1rem 1.25rem; text-align: left; "
       "transition: all 0.25s cubic-bezier(0.4, 0, 0.2, 1); }"
       ".boost-card:hover { background: rgba(25,20,15,0.8); border-color: rgba(247,147,26,0.2); transform: translateY(-1px); "
       "box-shadow: 0 8px 25px rgba(0,0,0,0.3), 0 0 0 1px rgba(247,147,26,0.1); }"
       ".boost-card .boost-field { grid-template-columns: 5.5rem 1fr; gap: 0.5rem; padding: 0.35rem 0; border-bottom: 1px solid rgba(255,255,255,0.05); }"
       ".boost-card .boost-label { color: rgba(255,255,255,0.4); font-size: 0.75rem; }"
       ".boost-card .boost-value { color: rgba(255,255,255,0.9); font-size: 0.85rem; }"
       ".boost-card .boost-value.sats { color: #f7931a; font-weight: 600; }"
       ;; A split boost's leg list, under its card's rows
       ".boost-card-main { text-decoration: none; color: inherit; display: block; }"
       ".boost-legs { margin-top: 0.6rem; padding-top: 0.5rem; border-top: 1px solid rgba(255,255,255,0.08); }"
       ".boost-legs-title { color: rgba(255,255,255,0.4); font-size: 0.7rem; font-weight: 600; letter-spacing: 0.04em; "
       "text-transform: uppercase; margin-bottom: 0.2rem; }"
       ".boost-leg { display: flex; justify-content: space-between; gap: 0.75rem; padding: 0.3rem 0.5rem; margin: 0 -0.5rem; "
       "border-radius: 6px; color: rgba(255,255,255,0.85); font-size: 0.82rem; text-decoration: none; }"
       ".boost-leg:hover { background: rgba(247,147,26,0.1); color: #fff; }"
       ".boost-leg-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }"
       ".boost-leg-sats { color: #f7931a; font-weight: 600; white-space: nowrap; font-variant-numeric: tabular-nums; }"

       ;; Empty state
       ".empty-state { color: rgba(255,255,255,0.4); font-size: 1rem; padding: 3rem 2rem; "
       "background: rgba(20,15,10,0.5); backdrop-filter: blur(12px); -webkit-backdrop-filter: blur(12px); "
       "border: 1px dashed rgba(255,255,255,0.1); border-radius: 12px; }"
       ".empty-state-icon { font-size: 2.5rem; margin-bottom: 0.75rem; opacity: 0.5; }"
       ".empty-state-text { font-size: 1rem; }"

       ;; Footer
       ".overlay-bottom { margin-bottom: 2.5rem; margin-top: 0.5rem; width: 100%; max-width: 640px; padding: 1rem; flex-shrink: 0; }"
       ".button-group { display: flex; gap: 0.75rem; justify-content: center; flex-wrap: wrap; }"
       ".button-group a { margin: 0; display: inline-flex; align-items: center; gap: 0.5rem; "
       "padding: 0.6rem 1.25rem; border-radius: 8px; font-size: 0.85rem; font-weight: 500; "
       "text-decoration: none; transition: all 0.2s ease; }"
       ".btn-primary { background: #f7931a; color: #fff; border: none; }"
       ".btn-primary:hover { background: #e8850f; transform: translateY(-1px); box-shadow: 0 4px 12px rgba(247,147,26,0.3); }"
       ".btn-secondary { background: rgba(255,255,255,0.06); color: rgba(255,255,255,0.7); border: 1px solid rgba(255,255,255,0.1); }"
       ".btn-secondary:hover { background: rgba(255,255,255,0.1); color: #fff; border-color: rgba(255,255,255,0.2); }"

       ;; Sort bar
       ".sort-bar { display: flex; align-items: center; gap: 0.4rem; justify-content: center; margin-top: 1rem; flex-wrap: wrap; }"
       ".sort-label { color: rgba(255,255,255,0.4); font-size: 0.8rem; font-weight: 500; }"
       ".sort-option { color: rgba(255,255,255,0.5); font-size: 0.8rem; font-weight: 500; text-decoration: none; padding: 0.25rem 0.6rem; border-radius: 6px; border: 1px solid transparent; transition: all 0.2s; }"
       ".sort-option:hover { color: rgba(255,255,255,0.8); background: rgba(255,255,255,0.06); }"
       ".sort-option.active { color: #f7931a; background: rgba(247,147,26,0.12); border-color: rgba(247,147,26,0.25); }"
       ".sort-divider { color: rgba(255,255,255,0.15); font-size: 0.75rem; }"

       ;; Section headers
       ".section { margin-bottom: 0.25rem; }"
       ;; the same space .overlay-middle's gap puts between unsectioned cards
       ".section .boost-card-link + .boost-card-link { margin-top: 0.75rem; }"
       ".section-header { display: flex; align-items: center; gap: 0.75rem; padding: 0.6rem 0.25rem; }"
       ".section-line { flex: 1; height: 1px; background: rgba(255,255,255,0.1); }"
       ".section-title { color: rgba(255,255,255,0.7); font-size: 0.8rem; font-weight: 600; white-space: nowrap; }"
       ".section-stats { color: rgba(255,255,255,0.35); font-size: 0.7rem; white-space: nowrap; }"

       ;; Responsive
       "@media (max-width: 640px) { "
       ".overlay-top { margin-top: 1.5rem; padding: 1.75rem 1.25rem; } "
       ".overlay-top h1 { font-size: 2rem; } "
       ".overlay-top p { font-size: 0.95rem; } "
       ".boost-card { padding: 0.85rem 1rem; } "
       ".boost-card .boost-field { grid-template-columns: 4.5rem 1fr; } "
       "main { padding: 0 0.75rem; } "
       "}"))

(defn- leg-name
  "Who a leg paid: its recipient's name, else its address. Both are written by
   the app that POSTed, and render as escaped text."
  [leg]
  (or (some #(let [v (get leg %)] (when (and (string? v) (not (str/blank? v))) v))
            ["recipient_name" "recipient_address"])
      "(unnamed)"))

(defn boost-legs
  "One line per leg of a split boost, each linking to its own record.
   \"Recorded\", not \"paid\": an app POSTs before it pays, so a record is not
   proof a payment settled, and a keysend leg the app never POSTed is missing
   from the list without anything being wrong."
  [legs]
  (into [:div.boost-legs
         [:div.boost-legs-title (str "Legs recorded (" (count legs) ")")]]
        (for [leg legs
              :let [v (get leg "value_msat")
                    sats (when (number? v) (format-sats v))]]
          [:a.boost-leg {:href (str "/boost/" (get leg "id"))}
           [:span.boost-leg-name (leg-name leg)]
           [:span.boost-leg-sats (if sats (str "⚡ " sats " sats") "–")]])))

(defn boost-card
  "Renders a single boost as a card for the homepage overlay. Every card lists
   its legs -- a boost of one record as its one leg -- because the card's
   amount is the whole boost's: half of tardbox's cards are one record of a
   split boost, and only the leg line says who that record paid, and how much."
  [boost]
  ;; Links cannot nest, so a card is a box of links: its rows open the first
  ;; leg, and each leg line opens its own record.
  [:div.boost-card-link
   [:div.boost-card
    (into [:a.boost-card-main {:href (str "/boost/" (get boost "id"))}]
          (boost-detail-rows boost))
    (boost-legs (or (seq (::legs boost)) [boost]))]])

(defn homepage-head []
  (html/html
   [:head
    [:meta {:charset "utf-8"}]
    [:meta {:name "viewport", :content "width=device-width, initial-scale=1"}]
    [:meta {:name "color-scheme", :content "dark"}]
    [:meta {:name "theme-color", :content "#0f0a07"}]
    [:title "TardBox"]
    [:link {:rel "icon" :type (:content-type images/favicon) :href (:path images/favicon)}]
    [:link {:rel "preconnect" :href "https://fonts.googleapis.com"}]
    [:link {:rel "preconnect" :href "https://fonts.gstatic.com" :crossorigin ""}]
    [:link {:rel "stylesheet" :href "https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700;800&display=swap"}]
    [:style homepage-css]]))

(defn sort-bar
  "Renders sort option links for the homepage"
  [active-sort]
  [:div.sort-bar
   [:span.sort-label "Sort:"]
   [:a {:href "/?sort=date" :class (str "sort-option" (when (= active-sort "date") " active"))} "By Date"]
   [:span.sort-divider "|"]
   [:a {:href "/?sort=amount" :class (str "sort-option" (when (= active-sort "amount") " active"))} "By Amount"]
   [:span.sort-divider "|"]
   [:a {:href "/?sort=podcast" :class (str "sort-option" (when (= active-sort "podcast") " active"))} "By Podcast"]
   [:span.sort-divider "|"]
   [:a {:href "/?sort=from" :class (str "sort-option" (when (= active-sort "from") " active"))} "By Sender"]])

(defn section-block
  "Renders a section with header (title + stats) and boost cards"
  [title boosts]
  (let [count-str (str (count boosts) (if (= 1 (count boosts)) " boost" " boosts"))
        sats-str (section-total-sats boosts)]
    (into [:div.section
           [:div.section-header
            [:div.section-line]
            [:span.section-title title]
            [:span.section-stats (str count-str (when sats-str (str " \u00b7 \u26a1 " sats-str " sats")))]
            [:div.section-line]]]
          (map boost-card boosts))))

(defn homepage-body [boosts sort-param]
  (let [boost-count (count boosts)]
    (html/html
     [:body
      [:main {:style (str "background-image: url('" (:path images/v4vbox) "');")}
       [:div.overlay-top
        [:h1 "Tard" [:span.accent "Box"]]
        [:p "Store and serve your boostagrams"]
        (when (pos? boost-count)
          [:div.boost-count (str boost-count (if (= 1 boost-count) " boost" " boosts"))])
        (when (pos? boost-count)
          (sort-bar sort-param))]
       [:div.overlay-middle
        (if (seq boosts)
          (case sort-param
            "amount" (map boost-card (sort-boosts-by-amount boosts))
            "podcast" (map (fn [[title group-boosts]] (section-block title group-boosts))
                          (group-boosts-by-podcast boosts))
            "from" (map (fn [[title group-boosts]] (section-block title group-boosts))
                        (group-boosts-by-sender boosts))
            ;; default: group by date
            (map (fn [[title group-boosts]] (section-block title group-boosts))
                 (group-boosts-by-date boosts)))
          [:div.empty-state
           [:div.empty-state-icon "⚡"]
           [:div.empty-state-text "No boosts yet"]])]
       [:div.overlay-bottom
        [:div.button-group
         [:a.btn-secondary {:href "/docs"} "API Docs"]
         [:a.btn-secondary {:href "https://github.com/ChadFarrow/boostbox"} "GitHub"]]]]
      [:script (html/raw npub-resolve-js)]])))


;; ~~~~~~~~~~~~~~~~~~~ Homepage cache ~~~~~~~~~~~~~~~~~~~
(def homepage-ttl-ms
  "How long a rendered homepage is served before it is rendered again. POST
   /boost clears the cache at once, so this only bounds how long a write that
   did not come through this process -- a hand edit on the volume, another
   writer to the bucket -- takes to show."
  60000)

(defn page-cache
  "Rendered pages, each kept for `ttl-ms`. Built by `serve`, outside the
   handler factory: in DEV that factory runs on every request, and a cache
   built inside it would never be hit."
  [ttl-ms]
  {:ttl-ms ttl-ms :pages (atom {})})

(defn invalidate-pages! [{:keys [pages]}]
  (reset! pages {}))

(defn cached-page
  "The page cached under `k`, rendered by `render` when there is none or it
   is older than the cache's ttl.

   The homepage reads and parses every stored boost, and a crawler burst of
   those renders, all at once, was the web app's memory peak -- one that grew
   with the boost count. Concurrent misses therefore share one render: the
   entry is a delay, installed before anything is read, so a burst arriving on
   an empty cache waits on a single read of storage. Installing first is also
   what makes invalidation safe: an entry that exists when the cache is
   cleared is dropped with it, and one installed after reads after the write.

   A render that throws is dropped rather than kept, so a storage error is
   retried by the next request instead of being served until the ttl runs out."
  [{:keys [ttl-ms pages]} k render]
  (let [now (System/currentTimeMillis)
        entry (-> (swap! pages
                         (fn [m]
                           (let [e (get m k)]
                             (if (and e (< (- now (long (:at e))) (long ttl-ms)))
                               m
                               (assoc m k {:at now :page (delay (render))})))))
                  (get k))]
    (try
      @(:page entry)
      (catch Exception e
        (swap! pages #(if (identical? entry (get % k)) (dissoc % k) %))
        (throw e)))))

(defn homepage-sort
  "The `sort` parameter as one of the four orders the page offers. The page is
   cached per order, so anything else -- a typo, a repeated parameter, a
   crawler's garbage -- must fold into the default rather than become a cache
   entry of its own."
  [param]
  (get #{"date" "amount" "podcast" "from"} param "date"))

(def leg-window-ms
  "How long after a boost's first leg another leg may still join its card.
   On 2026-09-26 the slowest of tardbox's 699 split boosts landed its last leg
   54 minutes after its first (median 14 s, 95th percentile 67 s). The bound
   exists because a group id is not proof of anything: the bot files a keysend
   under whatever `uuid` its payer wrote, so a few sats can claim any group,
   and a leg claiming an older boost would otherwise be listed under it."
  (* 60 60 1000))

(defn- leg-time
  "When the server minted this record's id, in epoch ms, or nil if the id is
   not a ULID. The id is the one field no app writes, so it dates a leg."
  [b]
  (let [id (get b "id")]
    (when (and (string? id) (= 26 (count id)))
      (try (ulid/ulid->timestamp id) (catch Exception _ nil)))))

(defn one-card-per-boost
  "`boosts` with one card per split boost: the first leg, carrying every leg
   in order under `::legs` when there is more than one.

   BoostBox stores a record per payment leg, and the legs of one boost share a
   `group`: a boost split five ways over LNURL is five records, and drawing a
   card for each counted it five times -- on 2026-09-26 the homepage showed
   2,983 cards for 1,463 boosts, and every count and section total with them.

   The card is the first leg exactly as stored, never a merge: each leg is
   written by whoever paid, so letting a later one fill in a field would let
   any payer who learns a group id write onto someone else's card. The legs
   are listed, not merged, and only those within `leg-window-ms` of the first.
   A record with no group, a blank one, or an id that is not a ULID is its
   own boost, and so is a leg outside the window. Order is kept."
  [boosts]
  (let [group-of (fn [b] (let [g (get b "group")]
                           (when (and (string? g) (not (str/blank? g)) (leg-time b)) g)))
        first-leg (reduce (fn [m b]
                            (if-let [g (group-of b)]
                              (update m g #(if (and % (neg? (compare (get % "id") (get b "id"))))
                                             %
                                             b))
                              m))
                          {}
                          boosts)
        joins? (fn [b] (when-let [g (group-of b)]
                         (let [f (first-leg g)]
                           (and (not (identical? b f))
                                (<= (- (leg-time b) (leg-time f)) leg-window-ms)))))
        more-legs (group-by group-of (filter joins? boosts))]
    (keep (fn [b]
            (let [g (group-of b)]
              (cond
                (and g (identical? b (first-leg g)))
                (if-let [more (seq (more-legs g))]
                  (assoc b ::legs (vec (sort-by #(get % "id") (cons b more))))
                  b)
                (joins? b) nil
                :else b)))
          boosts)))

(defn render-homepage ^bytes [boosts sort-param]
  (.getBytes (str "<!DOCTYPE html><html>" (homepage-head) (homepage-body boosts sort-param) "</html>")
             "UTF-8"))

(defn- page-with-gzip
  "A rendered page and, made on first use, its gzip. The homepage is MBs, so
   it is compressed once per render, not once per request:
   `compress/wrap-gzip` sends `::compress/gzip` to a client that takes it."
  [^bytes page]
  {:page page :gzip (delay (compress/gzip page))})

(defn homepage [storage pages]
  (fn [request]
    (let [sort-param (homepage-sort (get (:query-params request) "sort"))
          {:keys [^bytes page gzip]}
          (try
            (cached-page pages sort-param
                         #(page-with-gzip
                           (render-homepage (one-card-per-boost (.list-all storage))
                                            sort-param)))
            ;; The empty state, as before, but never cached.
            (catch Exception _ (page-with-gzip (render-homepage [] sort-param))))]
      {:status 200
       :headers {"content-type" "text/html; charset=utf-8"
                 "content-length" (str (alength page))}
       :body (java.io.ByteArrayInputStream. page)
       ::compress/gzip gzip})))

;; ~~~~~~~~~~~~~~~~~~~ Boost Schemas ~~~~~~~~~~~~~~~~~~~

(defn valid-iso8601? [s]
  (try
    (java.time.Instant/parse s)
    true
    (catch Exception _ false)))

(def BoostMetadata
  [:map
   ;; provided by us
   #_[:id {:optional true} :string]
   ;; provided by boost client
   [:action {:decode/json str/lower-case
             :decode/string str/lower-case} [:enum "boost" "stream" "auto"]]
   [:split {:json-schema/default 1.0} [:double {:min 0.0}]]
   [:value_msat {:json-schema/default 2222000} [:int {:min 1}]]
   [:value_msat_total {:json-schema/default 2222000} [:int {:min 1}]]
   [:timestamp {:json-schema/default (java.time.Instant/now)}
    [:and :string
     [:fn {:error/message "must be ISO-8601"} valid-iso8601?]]]
   ;; optional keys
   [:group {:optional true} [:maybe :string]]
   [:message {:optional true :json-schema/default "row of ducks"} [:maybe :string]]
   [:app_name {:optional true} [:maybe :string]]
   [:app_version {:optional true} [:maybe :string]]
   [:sender_id {:optional true} [:maybe :string]]
   [:sender_name {:optional true} [:maybe :string]]
   ;; The booster's own Nostr identity, when the sending app knows it. Declared
   ;; because the map is open and apps were already sending it -- an undeclared
   ;; field is stored but invisible in the OpenAPI docs, so app authors cannot
   ;; discover it.
   [:sender_npub {:optional true} [:maybe :string]]
   ;; The payer's choice, experimental (podcast-namespace discussion 809).
   ;; Declared so app authors can find it, and :any so that no value of it can
   ;; refuse a record: the bot decides what counts as a no (bg/off-nostr?).
   [:nostr {:optional true
            :json-schema {:type "boolean"
                          :description "false: no Nostr event of any kind for this payment. Experimental."}}
    :any]
   [:recipient_name {:optional true} [:maybe :string]]
   [:recipient_address {:optional true} [:maybe :string]]
   [:value_usd {:optional true} [:maybe [:double {:min 0.0}]]]
   [:position {:optional true} [:maybe :int]]
   [:feed_guid {:optional true} [:maybe :string]]
   [:feed_title {:optional true} [:maybe :string]]
   [:item_guid {:optional true} [:maybe :string]]
   [:item_title {:optional true} [:maybe :string]]
   [:publisher_guid {:optional true} [:maybe :string]]
   [:publisher_title {:optional true} [:maybe :string]]
   [:remote_feed_guid {:optional true} [:maybe :string]]
   [:remote_item_guid {:optional true} [:maybe :string]]
   [:remote_publisher_guid {:optional true} [:maybe :string]]
   ;; The feed this boost came from. blip-10 calls it "url"; BoostMeBitch sends
   ;; "boost_link". Both are read, "url" first.
   [:url {:optional true} [:maybe :string]]
   [:boost_link {:optional true} [:maybe :string]]])

;; ~~~~~~~~~~~~~~~~~~~ GET View ~~~~~~~~~~~~~~~~~~~
(defn encode-header [data]
  (let [json-str (json/write-value-as-string data)
        encoded (rcodec/url-encode json-str)]
    encoded))

(def boost-view-css
  (str base-boost-css
       "*, *::before, *::after { box-sizing: border-box; margin: 0; padding: 0; }"
       "body { font-family: 'Inter', system-ui, -apple-system, sans-serif; margin: 0; padding: 0; background: #0f0a07; color: #e5e5e5; }"
       "main { width: 100vw; min-height: 100vh; background-size: cover; background-position: center; background-repeat: no-repeat; background-attachment: fixed; "
       "display: flex; flex-direction: column; align-items: center; overflow-y: auto; padding: 0 1rem; }"

       ;; Nav bar
       ".nav-bar { width: 100%; max-width: 720px; padding: 1.25rem 0; display: flex; justify-content: space-between; align-items: center; flex-shrink: 0; }"
       ".nav-back { display: inline-flex; align-items: center; gap: 0.4rem; color: rgba(255,255,255,0.5); text-decoration: none; font-size: 0.85rem; font-weight: 500; transition: color 0.2s; }"
       ".nav-back:hover { color: #f7931a; }"
       ".nav-title { color: #fff; font-size: 1rem; font-weight: 700; }"
       ".nav-title .accent { color: #f7931a; }"

       ;; Boost detail card
       ".boost-detail-card { width: 100%; max-width: 720px; "
       "background: rgba(15,10,7,0.6); backdrop-filter: blur(20px); -webkit-backdrop-filter: blur(20px); "
       "border: 1px solid rgba(255,255,255,0.08); border-radius: 16px; padding: 2rem; margin-bottom: 1rem; }"
       ".boost-detail-card h2 { color: #fff; font-size: 1.25rem; font-weight: 700; margin: 0 0 1.25rem; padding-bottom: 0.75rem; border-bottom: 1px solid rgba(255,255,255,0.08); }"
       ".boost-detail-card .boost-field { grid-template-columns: 6.5rem 1fr; gap: 0.75rem; padding: 0.6rem 0; border-bottom: 1px solid rgba(255,255,255,0.05); }"
       ".boost-detail-card .boost-label { color: rgba(255,255,255,0.4); }"
       ".boost-detail-card .boost-value { color: rgba(255,255,255,0.9); font-size: 0.9rem; }"
       ".boost-detail-card .boost-value.sats { color: #f7931a; font-weight: 600; }"

       ;; JSON section
       ".json-section { width: 100%; max-width: 720px; margin-bottom: 2.5rem; "
       "background: rgba(15,10,7,0.6); backdrop-filter: blur(20px); -webkit-backdrop-filter: blur(20px); "
       "border: 1px solid rgba(255,255,255,0.08); border-radius: 16px; padding: 2rem; overflow: hidden; }"
       ".json-section h2 { color: #fff; font-size: 1.25rem; font-weight: 700; margin: 0 0 1rem; padding-bottom: 0.75rem; border-bottom: 1px solid rgba(255,255,255,0.08); }"
       "pre { background: rgba(0,0,0,0.3); border: 1px solid rgba(255,255,255,0.06); padding: 1.25rem; border-radius: 10px; overflow-x: auto; margin: 0; }"
       "code { font-size: 0.8rem; font-family: 'JetBrains Mono', 'Fira Code', 'Cascadia Code', monospace; line-height: 1.6; }"

       ;; Responsive
       "@media (max-width: 640px) { "
       ".boost-detail-card { padding: 1.25rem; } "
       ".boost-detail-card .boost-field { grid-template-columns: 5rem 1fr; } "
       ".json-section { padding: 1.25rem; } "
       "pre { padding: 1rem; } "
       "main { padding: 0 0.75rem; } "
       "}"))

(defn boost-view
  "Renders RSS payment metadata in a simple HTML page with JSON display."
  [data]
  (let [boost-id (get data "id")
        json-pretty (json/write-value-as-string data (json/object-mapper {:pretty true}))]
    [html/doctype-html5
     [:html
      [:head
       [:meta {:charset "utf-8"}]
       [:meta {:name "viewport", :content "width=device-width, initial-scale=1"}]
       [:meta {:name "color-scheme", :content "dark"}]
       [:meta {:name "theme-color", :content "#0f0a07"}]
       [:title (str "Boost " boost-id " | TardBox")]
       [:link {:rel "icon" :type (:content-type images/favicon) :href (:path images/favicon)}]
       [:link {:rel "preconnect" :href "https://fonts.googleapis.com"}]
       [:link {:rel "preconnect" :href "https://fonts.gstatic.com" :crossorigin ""}]
       [:link {:rel "stylesheet" :href "https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700;800&display=swap"}]
       [:link {:rel "stylesheet" :href "https://cdnjs.cloudflare.com/ajax/libs/highlight.js/11.11.1/styles/atom-one-dark.min.css"}]
       [:script {:src "https://cdnjs.cloudflare.com/ajax/libs/highlight.js/11.11.1/highlight.min.js"}]
       [:style boost-view-css]]
      [:body
       [:main {:style (str "background-image: url('" (:path images/v4vbox) "');")}
        [:nav.nav-bar
         [:a.nav-back {:href "/"} "\u2190 All Boosts"]
         [:span.nav-title "Tard" [:span.accent "Box"]]]
        (into [:div.boost-detail-card [:h2 "Boost Details"]] (boost-detail-rows data))
        [:div.json-section
         [:h2 "Raw Metadata"]
         [:pre [:code {:class "language-json"} json-pretty]]]]
       [:script "hljs.highlightAll();"]
       [:script (html/raw npub-resolve-js)]]]]))

(defn get-boost-by-id [cfg storage]
  (fn [{{:keys [:id]} :path-params :as request}]
    (try
      (let [data (.retrieve storage id)
            data-header (encode-header data)
            data-hiccup (boost-view data)]
        {:status 200
         :headers {"access-control-expose-headers" "x-rss-payment"
                   "x-rss-payment" data-header
                   "content-type" "text/html; charset=utf-8"}
         :body (html/html data-hiccup)})
      (catch clojure.lang.ExceptionInfo e
        (let [{:keys [:cognitect.anomalies/category]} (ex-data e)]
          (if (= category :cognitect.anomalies/not-found)
            {:status 404 :body {:error "unknown boost" :id id}}
            (throw e)))))))

;; ~~~~~~~~~~~~~~~~~~~ POST View ~~~~~~~~~~~~~~~~~~~

(defn- subs-max [^String s n]
  (if (< n (count s)) (subs s 0 n) s))

(defn- string-keys
  "A decoded JSON object with the keys as sent: muuntaja makes them keywords."
  [m]
  (when (map? m)
    (into {} (map (fn [[k v]] [(if (keyword? k) (subs (str k) 1) (str k)) v])) m)))

(defn bolt11-desc [action url message]
  (if-let [s (seq message)]
    (let [s-len (count s)
          action-len (count action)
          url-len (count url)
          ;; n.b. bolt11 max is 639, rss:payment:: + two spaces is 16; 639 - 16 = 623
          max-desc-len (max 0 (- 623 url-len action-len))
          ;; truncate to fit in desc
          truncd-s (take max-desc-len s)
          truncd-s-len (count truncd-s)
          ;; when truncated replace last 3 digits to ... to indicate truncation
          new-s (if (<= truncd-s-len 2)
                  ""
                  (if (< truncd-s-len s-len)
                    (concat (take (- truncd-s-len 3) truncd-s) "...")
                    truncd-s))
          new-message (str/join new-s)
          ;; only add space if message is non-empty
          separator (if (seq new-message) " " "")]
      (str "rss::payment::" action " " url separator new-message))
    (str "rss::payment::" action " " url)))

(defn add-boost [cfg storage pages]
  (fn [{{body-params :body} :parameters :as request}]
    (let [id (gen-ulid)
          url (str (:base-url cfg) "/boost/" id)
          boost (assoc body-params :id id)
          desc (bolt11-desc (:action boost) url (:message boost))]
      (try
        (.store storage id boost)
        ;; Which key stored it. Read before the shared key is removed: every
        ;; app still on it shows here as "legacy", with the name it sends.
        (u/log ::boost-stored :id id :key-id (:id (::app request))
               :app-name (some-> (:app_name boost) str (subs-max 100)))
        ;; Warn only: every record on tardbox passed these on 2026-12-04, so
        ;; an app that starts failing one is found here before any rule can
        ;; refuse it. Rule and field names only, never the content. Its own
        ;; try: the boost is already stored, and a warning must never turn
        ;; that into a 500.
        (try
          (let [failures (validate/check (string-keys body-params) :store)]
            (when (seq failures)
              (u/log ::validation-warn :id id :key-id (:id (::app request))
                     :app-name (some-> (:app_name boost) str (subs-max 100))
                     :rules (validate/rule-names failures))))
          (catch Exception e
            (u/log ::validation-error :id id :exception-class (.getName (class e)))))
        {:status 201
         :body {:id id
                :url url
                :desc desc}}
        (catch Exception e
          {:status 500
           ::exception e
           :body {:error "error during boost storage"}})
        ;; Even a store that threw may have written the boost.
        (finally
          (invalidate-pages! pages))))))

;; ~~~~~~~~~~~~~~~~~~~ GET /boosts ~~~~~~~~~~~~~~~~~~~
(defn list-boosts [cfg storage]
  (fn [request]
    (let [boosts (vec (.list-all storage))]
      {:status 200
       :body boosts})))

;; ~~~~~~~~~~~~~~~~~~~ HTTP Server ~~~~~~~~~~~~~~~~~~~
(defn presented-keys
  "The keys a request carries, in the order they are tried: `X-Api-Key`, then
   `Authorization: Bearer`."
  [request]
  (let [headers (:headers request)
        bearer (some->> (get headers "authorization")
                        (re-matches #"(?i)bearer\s+(\S+)\s*")
                        second)]
    (remove str/blank? [(get headers "x-api-key") bearer])))

(defn auth-middleware
  "401 unless one of the request's keys holds `scope` (`boostbox.appkeys`).
   The app the key belongs to goes on the request as ::app. Each header is
   checked on its own, so a scope is never put together from two keys."
  [cfg scope]
  (let [entries (vec (:app-keys cfg))
        legacy (set (:allowed-keys cfg))]
    (fn [handler]
      (fn [request]
        (if-let [app (some #(appkeys/authenticate entries legacy % scope)
                           (presented-keys request))]
          (handler (assoc request ::app app))
          {:status 401
           :body {:error :unauthorized}})))))

;; ~~~~~~~~~~~~~~~~~~~ Boost banner ~~~~~~~~~~~~~~~~~~~

(defn client-address
  "The caller, for rate limiting. The proxy headers are set by whoever is in
   front of us and are trivially forged, so this bounds an ordinary caller and
   is not a security control."
  [request]
  (or (some-> (get-in request [:headers "x-forwarded-for"])
              (str/split #",") first str/trim not-empty)
      (get-in request [:headers "x-real-ip"])
      (:remote-addr request)))

(defn boost-banner
  "The picture a boost note carries:
   GET /og/boost.png?art=&title=&ep=&sats=&by=&song=&artist=

   THIS URL IS A PERMANENT PUBLIC CONTRACT. Every boost note the bot publishes
   writes it into a signed kind:1, which cannot be edited, so renaming the path
   or a parameter blanks the picture on every note ever published, all at once.
   Add parameters; never repurpose one. The `.png` is in the PATH because a
   Nostr client decides whether a bare URL is an image before it fetches it.

   The parameter names are boostmebitch's, deliberately: the two routes are
   then interchangeable, and a note published by either app renders the same
   way. `by` is ours alone: the name of the account that signed the note, in
   place of this server's wordmark, for a bot publishing under a key of its
   own. So are `song` and `artist`: the song a music show's boost was sent
   for, drawn under the episode. A URL without `song` draws exactly the
   picture it drew before the two existed."
  [cfg]
  (fn [request]
    (if-not (banner/allow? (client-address request))
      {:status 429
       :headers {"retry-after" "60"}
       :body {:error "too many requests"}}
      (try
        (let [q (:query-params request)
              wordmark (or (not-empty (str (:banner-wordmark cfg)))
                           (some-> (:base-url cfg) (str/replace #"^https?://" "")
                                   (str/replace #"/.*$" "") not-empty)
                           "boostbox")
              png (banner/banner-png
                   {:title (get q "title") :ep (get q "ep") :sats (get q "sats")
                    :art (get q "art") :art2 (get q "art2") :art3 (get q "art3")
                    :by (get q "by")
                    :song (get q "song") :artist (get q "artist")}
                   wordmark)]
          {:status 200
           :headers {"content-type" "image/png"
                     "content-length" (str (count png))
                     "cache-control" "public, max-age=3600, s-maxage=86400, stale-while-revalidate=604800"}
           :body (java.io.ByteArrayInputStream. png)})
        (catch Exception e
          ;; A fixed message, never the exception: safefetch names the host it
          ;; refused, so reflecting it turns the address check into an oracle.
          (u/log ::banner-render-failed :error (ex-message e))
          {:status 502 :body {:error "banner render failed"}})))))

;; ~~~~~~~~~~~~~~~~~~~ POST /v1/announce ~~~~~~~~~~~~~~~~~~~
;;
;; An app that paid a boost sends its metadata here, and Boostr_Bot posts it to
;; Nostr: the Boostr split's note, with no split. This process never signs; it
;; stores the record, as POST /boost does, and writes a queue entry the bot
;; pulls (GET /v1/announce/queue). Only an app key with the `announce` scope
;; opens it -- never a BB_ALLOWED_KEYS key, which many apps share.

(def announce-prefix "announce/")

(defn announce-queue-key
  "`announce/YYYY/MM/DD/<ULID>.req`, named by a ULID minted when the entry is
   written -- never by the record's own id, which can be an hour old (form B)
   and would land behind the bot's cursor. Not `.json`: boost-key? would read
   that as a boost and draw it on the homepage."
  [queue-id]
  (str announce-prefix (timestamp->prefix (ulid/ulid->timestamp queue-id)) "/" queue-id ".req"))

(defn announced-key
  "The mark that a record is queued, named by the record's id. Outside the day
   folders, so the queue never lists it."
  [boost-id]
  (str announce-prefix "boost/" boost-id ".req"))

(def announce-max-body
  "Bytes. The largest record stored by 2026-12-04 was 1,283."
  8192)

(def ^:private minute-ms 60000)
(def ^:private hour-ms 3600000)
(def ^:private day-ms 86400000)

(def default-app-limits {:per-min 30 :per-day 1000})
(def sender-limits [{:window-ms minute-ms :max 5} {:window-ms day-ms :max 100}])
(def anonymous-limits
  "Boosts with no sender_npub and no sender_id share one bucket per app."
  [{:window-ms minute-ms :max 10}])
(def show-limits [{:window-ms hour-ms :max 60}])
(def failed-key-limits [{:window-ms minute-ms :max 20}])

(def ^:private retry-ttl-ms day-ms)
(def ^:private max-retries 10000)

(defn announce-state
  "Built once in `serve`: the rate limits and the index that answers a retry."
  []
  {:limits (rl/limiter) :failed (rl/limiter) :retries (atom {})})

(defn- recall-retry [retries k now]
  (let [e (get @retries k)]
    (when (and e (< (- now (:at e)) retry-ttl-ms)) (:answer e))))

(defn- remember-retry! [retries k answer now]
  (swap! retries
         (fn [m]
           (let [m (if (< (count m) max-retries)
                     m
                     (into {} (filter #(< (- now (:at (val %))) retry-ttl-ms)) m))
                 m (if (< (count m) max-retries) m {})]
             (assoc m k {:at now :answer answer})))))

(defn- announce-limits
  "Per app, per sender within the app, and per show across apps."
  [app body]
  (let [sender (some #(validate/present body %) ["sender_npub" "sender_id"])
        show (some #(let [g (validate/present body %)]
                      (when (bg/valid-feed-guid? g) (str/lower-case (str/trim g))))
                   ["feed_guid" "guid" "remote_feed_guid"])]
    (cond-> [[[:app (:id app)]
              [{:window-ms minute-ms :max (:per-min app (:per-min default-app-limits))}
               {:window-ms day-ms :max (:per-day app (:per-day default-app-limits))}]]
             (if sender
               [[:sender (:id app) (str sender)] sender-limits]
               [[:anonymous (:id app)] anonymous-limits])]
      show (conj [[:show show] show-limits]))))

(defn- refusal
  "400 for malformed data, 422 when it is well formed but not a boost to post."
  [failures]
  {:status (if (every? (comp validate/announce-only-rules :rule) failures) 422 400)
   :body {:error "invalid boost" :rules (validate/rule-names failures)}})

(defn- too-many [wait]
  {:status 429 :headers {"retry-after" (str wait)} :body {:error "too many requests"}})

(defn announce-record
  "The record an announced boostagram is stored as: the bot's own shape
   (bg/->boost-payload) for the whole boost, dated now, with the feed address
   and the message as sent, and the app the key belongs to."
  [body app-id now-sec]
  (let [b (bg/normalize body)
        total (:value-msat-total b)
        message (some-> (validate/present body "message") str str/trim)]
    (cond-> (-> (bg/->boost-payload b {:received-msat total :settled-at now-sec})
                ;; the note stands for the whole boost, not one split
                (dissoc "recipient_name")
                (assoc "announce" {"app" app-id}))
      (:url b) (assoc "url" (:url b))
      ;; the Podcast Index ids, under bLIP-10's names so bg/normalize reads
      ;; them back: the bot builds the note's app link from them, and
      ;; ->boost-payload has no place for them
      (:feed-id b) (assoc "feedID" (:feed-id b))
      (:item-id b) (assoc "itemID" (:item-id b))
      message (assoc "message" message))))

(defn- fold [s] (some-> s str str/trim str/lower-case not-empty))

(defn- enqueue!
  "Queue record `boost-id` for the bot, then mark it queued. The entry names
   the app from the key list, by id and by the name Chad gave it: the note's
   `app` tag uses that name, not the body's."
  [storage app boost-id]
  (let [queue-id (gen-ulid)]
    (.put-object storage (announce-queue-key queue-id)
                 (json/write-value-as-string {"boost_id" boost-id "app" (:id app) "app_name" (:name app)}))
    (.put-object storage (announced-key boost-id) (json/write-value-as-string {"queue_id" queue-id}))
    queue-id))

(defn- announce-existing
  "Form B, {\"boost_id\": ...}: queue a record the app stored with POST /boost
   before it paid by LNURL, so one boost does not get two records."
  [cfg storage {:keys [limits]} app body now]
  (let [id (validate/present body "boost_id")]
    (cond
      (< 1 (count body))
      (refusal [{:rule :boost-id-with-other-fields :field "boost_id"}])

      (not (and (string? id) (valid-ulid? id)))
      (refusal [{:rule :bad-boost-id :field "boost_id"}])

      (< leg-window-ms (- now (ulid/ulid->timestamp id)))
      (assoc (refusal [{:rule :too-old :field "boost_id"}]) :status 422)

      (.get-object storage (announced-key id))
      {:status 200 :body {:id id :url (str (:base-url cfg) "/boost/" id)
                          :announce {:status "duplicate"}}}

      :else
      (let [record (try (.retrieve storage id)
                        (catch clojure.lang.ExceptionInfo e
                          (when-not (= :cognitect.anomalies/not-found
                                       (:cognitect.anomalies/category (ex-data e)))
                            (throw e))))]
        (cond
          (nil? record)
          {:status 404 :body {:error "unknown boost" :id id}}

          ;; the record's app_name is what that app wrote, and the key list's
          ;; name is Chad's: one app cannot announce another's records
          (not= (fold (get record "app_name")) (fold (:name app)))
          (assoc (refusal [{:rule :other-app :field "app_name"}]) :status 403)

          :else
          (let [failures (validate/check record :announce now)]
            (cond
              (seq failures)
              (do (u/log ::announce-refused :key-id (:id app) :rules (validate/rule-names failures))
                  (refusal failures))

              :else
              (if-let [wait (rl/take! limits (announce-limits app record) now)]
                (do (u/log ::announce-rate-limited :key-id (:id app)) (too-many wait))
                (let [url (str (:base-url cfg) "/boost/" id)]
                  (enqueue! storage app id)
                  (u/log ::announce-accepted :id id :key-id (:id app) :form :boost-id)
                  {:status 202
                   :body {:id id :url url
                          :desc (bolt11-desc (get record "action") url (get record "message"))
                          :announce {:status "queued"}}})))))))))

(defn announce-boost
  "POST /v1/announce. Form A: the boostagram itself, as an app puts it in TLV
   7629169 (bLIP-10 or BoostBox names). Form B: {\"boost_id\": ...}."
  [cfg storage pages {:keys [limits retries] :as announce}]
  (fn [request]
    (let [app (::app request)
          now (System/currentTimeMillis)
          body (string-keys (:body-params request))]
      (cond
        (< announce-max-body (long (::body-size request 0)))
        {:status 413 :body {:error "payload too large"}}

        (nil? body)
        (refusal [{:rule :not-an-object}])

        (contains? body "boost_id")
        (announce-existing cfg storage announce app body now)

        (contains? body "announce")
        (refusal [{:rule :reserved-field :field "announce"}])

        :else
        (let [failures (validate/check body :announce now)]
          (if (seq failures)
            (do (u/log ::announce-refused :key-id (:id app) :rules (validate/rule-names failures))
                (refusal failures))
            (let [retry-key [(:id app) (str/trim (str (some #(validate/present body %) ["uuid" "group"])))]]
              (if-let [answer (recall-retry retries retry-key now)]
                {:status 200 :body (assoc answer :announce {:status "duplicate"})}
                (if-let [wait (rl/take! limits (announce-limits app body) now)]
                  (do (u/log ::announce-rate-limited :key-id (:id app)) (too-many wait))
                  (let [id (gen-ulid)
                        url (str (:base-url cfg) "/boost/" id)
                        record (assoc (announce-record body (:id app) (quot now 1000)) "id" id)
                        answer {:id id :url url
                                :desc (bolt11-desc "boost" url (get record "message"))}]
                    (try
                      (.store storage id record)
                      (enqueue! storage app id)
                      (remember-retry! retries retry-key answer now)
                      (u/log ::announce-accepted :id id :key-id (:id app) :form :boostagram)
                      {:status 202 :body (assoc answer :announce {:status "queued"})}
                      (catch Exception e
                        {:status 500 ::exception e :body {:error "error during boost storage"}})
                      (finally
                        (invalidate-pages! pages)))))))))))))

(defn announce-auth-middleware
  "The announce scope, and at most `failed-key-limits` wrong keys a minute from
   one caller; past that a wrong key gets 429. A right key always passes: the
   caller is whatever the proxy headers say, so anyone could otherwise spend an
   app's allowance with that app's address. This slows a guesser and is not a
   control -- a 256-bit key is not guessed."
  [cfg failed]
  (let [inner (auth-middleware cfg :announce)]
    (fn [handler]
      (let [h (inner handler)]
        (fn [request]
          (let [response (h request)]
            (if (not= 401 (:status response))
              response
              (let [check [[[:failed (client-address request)] failed-key-limits]]
                    now (System/currentTimeMillis)]
                (or (some-> (rl/take! failed check now) too-many)
                    response)))))))))

;; ~~~~~~~~~~~~~~~~~~~ GET /v1/announce/queue ~~~~~~~~~~~~~~~~~~~

(def queue-max-limit 50)
(def queue-default-limit 20)
(def queue-reach-days
  "How far back a pull with no cursor, or an old one, looks."
  7)

(defn- bearer [request]
  (some->> (get-in request [:headers "authorization"])
           (re-matches #"(?i)bearer\s+(\S+)\s*")
           second))

(defn queue-entries
  "Queue entries after the ULID `after` (or from `queue-reach-days` ago), oldest
   first, at most `limit`, each with its stored record."
  [cfg storage after limit now]
  (let [start (max (- now (* queue-reach-days day-ms))
                   (if after (ulid/ulid->timestamp after) 0))
        days (take-while #(<= (quot % day-ms) (quot now day-ms))
                         (iterate #(+ % day-ms) start))
        ids (->> days
                 (map #(str announce-prefix (timestamp->prefix %) "/"))
                 distinct
                 (mapcat #(.list-keys storage %))
                 (keep #(second (re-find #"/([0-9A-Z]{26})\.req$" %)))
                 (filter valid-ulid?)
                 (filter #(or (nil? after) (pos? (compare % after))))
                 sort
                 (take limit))]
    ;; An entry with no readable record is still listed, so the cursor passes it.
    (vec (for [qid ids
               :let [entry (some-> (.get-object storage (announce-queue-key qid)) json/read-value)
                     boost-id (get entry "boost_id")
                     boost-id (when (and (string? boost-id) (valid-ulid? boost-id)) boost-id)]]
           {"id" qid
            "boost_id" boost-id
            "url" (some->> boost-id (str (:base-url cfg) "/boost/"))
            "app" (get entry "app")
            "app_name" (get entry "app_name")
            "record" (when boost-id (try (.retrieve storage boost-id) (catch Exception _ nil)))}))))

(defn announce-queue
  "The bot's pull. 404 until BB_ANNOUNCE_QUEUE_TOKEN is set."
  [cfg storage]
  (fn [request]
    (let [token (:announce-queue-token cfg)
          after (not-empty (get-in request [:query-params "after"]))
          limit (try (Long/parseLong (str (get-in request [:query-params "limit"] queue-default-limit)))
                     (catch Exception _ nil))]
      (cond
        (str/blank? token) {:status 404 :body {:error "not found"}}
        (not (appkeys/same-secret? token (bearer request))) {:status 401 :body {:error :unauthorized}}
        (and after (not (valid-ulid? after))) {:status 400 :body {:error "after must be a ULID"}}
        (not (and limit (<= 1 limit queue-max-limit))) {:status 400 :body {:error "limit must be 1 to 50"}}
        :else {:status 200
               :body {:entries (queue-entries cfg storage after limit (System/currentTimeMillis))}}))))

;; ~~~~~~~~~~~~~~~~~~~ Page artwork ~~~~~~~~~~~~~~~~~~~
(defn asset-handler
  "Serve one of the images in `boostbox.images`. Its path carries a hash of
   its bytes, so the response is cached as immutable: a changed picture gets a
   new URL rather than a stale cache entry."
  [{:keys [content-type ^bytes bytes]}]
  (fn [_]
    {:status 200
     :headers {"content-type" content-type
               "content-length" (str (alength bytes))
               "cache-control" "public, max-age=31536000, immutable"}
     :body (java.io.ByteArrayInputStream. bytes)}))

(defn routes [cfg storage pages announce]
  [["/" {:get {:no-doc true :handler (homepage storage pages)}}]
   ["/og/boost.png" {:get {:no-doc true :handler (boost-banner cfg)}}]
   [(:path images/v4vbox) {:get {:no-doc true :handler (asset-handler images/v4vbox)}}]
   [(:path images/favicon) {:get {:no-doc true :handler (asset-handler images/favicon)}}]
   ["/openapi.json" {:get {:no-doc true :handler (swagger/create-swagger-handler)
                           :swagger {:info {:title "BoostBox API"
                                            :description "simple API to store boost metadata"
                                            :version version/version}
                                     :tags [{:name "boosts" :description "boost api"}
                                            {:name "announce" :description "post a paid boost to Nostr as Boostr_Bot"}
                                            {:name "admin" :description "admin api"}]
                                     :securityDefinitions {"auth" {:type :apiKey
                                                                   :in :header
                                                                   :name "x-api-key"}
                                                           "bearer" {:type :apiKey
                                                                     :in :header
                                                                     :name "Authorization"
                                                                     :description "Bearer <app key with the announce scope>"}}
                                     :definitions {}}}}]
   ["/health" {:get {:handler (fn [_] {:status 200 :body {:status :ok}})
                     :tags #{"admin"}
                     :summary "healthcheck"
                     :responses {200 {:body [:map [:status [:enum :ok]]]}}}}]
   ["/boosts" {:get {:handler (list-boosts cfg storage)
                     :tags #{"boosts"}
                     :middleware [(auth-middleware cfg :store)]
                     :summary "List all boosts"
                     :swagger {:security [{"auth" []}]}
                     :responses {200 {:body [:vector :map]}}}}]
   ["/boost" {:post {:handler (add-boost cfg storage pages)
                     :tags #{"boosts"}
                     :middleware [(auth-middleware cfg :store)]
                     :summary "Store boost metadata"
                     :swagger {:security [{"auth" []}]}
                     :parameters {:body BoostMetadata}
                     :responses {201 {:body [:map [:id :string] [:url :string] [:desc :string]]}}}}]
   ["/v1/announce" {:post {:handler (announce-boost cfg storage pages announce)
                           :middleware [(announce-auth-middleware cfg (:failed announce))]
                           :tags #{"announce"}
                           :summary "Post a paid boost to Nostr as Boostr_Bot"
                           :description (str "Send a boost after it settled. Body: the boostagram as in "
                                             "TLV 7629169 (bLIP-10 or BoostBox names), with uuid and the "
                                             "feed's podcast:guid; or {\"boost_id\": \"<id>\"} for a record "
                                             "stored with POST /boost in the last 60 minutes. Server to "
                                             "server only. 202 queued, 200 duplicate (same uuid), 400 "
                                             "malformed, 401 no or wrong key, 413 over 8 KB, 422 not a "
                                             "boost to post, 429 rate limit (Retry-After). Errors name "
                                             "each rule.")
                           :swagger {:security [{"bearer" []}]
                                     :consumes ["application/json"]
                                     :parameters [{:in "body" :name "body" :required true
                                                   :schema {:type "object"
                                                            :example {"action" "boost"
                                                                      "uuid" "4f1c6e2a-8f0d-4b5e-9a3c-2d7e1b6f9a10"
                                                                      "value_msat_total" 100000
                                                                      "app_name" "My App"
                                                                      "sender_name" "Satoshi"
                                                                      "message" "Great show"
                                                                      "guid" "72d5e069-f907-5ee7-b0d7-45404f4f0aa5"
                                                                      "episode_guid" "https://example.com/ep/1"
                                                                      "podcast" "A Show"
                                                                      "episode" "Episode 1"
                                                                      "url" "https://example.com/feed.xml"}}}]}}}]
   ["/v1/announce/queue" {:get {:no-doc true :handler (announce-queue cfg storage)}}]
   ["/boost/:id" {:get {:handler (get-boost-by-id cfg storage)
                        :tags #{"boosts"}
                        :summary "lookup boost by id"
                        :parameters {:path {:id [:and :string
                                                 [:fn {:error/message "must be valid ULID"} valid-ulid?]]}}
                        :responses {200 {:body :string}
                                    400 {:body [:map [:error :string] [:id :string]]}
                                    401 {:body [:map [:error :string] [:id :string]]}
                                    404 {:body [:map [:error :string] [:id :string]]}}}
                   :head {:handler (get-boost-by-id cfg storage)
                          :no-doc true
                          :parameters {:path {:id [:and :string
                                                   [:fn {:error/message "must be valid ULID"} valid-ulid?]]}}}}]])

(def cors-middleware
  {:name ::cors
   :wrap (fn [handler]
           (fn [request]
             (cond
               ;; Server to server only: a key in a page is a public key.
               (str/starts-with? (str (:uri request)) "/v1/")
               (handler request)

               (= :options (:request-method request))
               {:status 204
                :headers {"Access-Control-Allow-Origin" "*"
                          "Access-Control-Allow-Methods" "GET, HEAD, POST, OPTIONS"
                          "Access-Control-Allow-Headers" "Content-Type, X-API-Key"
                          "Access-Control-Max-Age" "3600"}}
               :else
               (let [response (handler request)]
                 (assoc-in response [:headers "Access-Control-Allow-Origin"] "*")))))})

(defn default-exception-handler
  "Default safe handler for any exception."
  [^Exception e _]
  {:status 500
   :headers {}
   ::exception e
   :body {:error "internal server error"}})

(defn body-size-limiter-middleware [max-body-size]
  (fn [handler]
    (fn [request]
      (let
       [body-stream (:body request)
        body-bytes (when body-stream (-> body-stream slurp (.getBytes "UTF-8")))
        body-size (if body-stream (alength body-bytes) 0)
        request (if body-stream (assoc request :body (java.io.ByteArrayInputStream. body-bytes)) request)]
        (if (< max-body-size body-size)
          {:status 413 :body {:error "payload too large"}}
          ;; a route with a smaller limit reads it here
          (handler (assoc request ::body-size body-size)))))))

(defn http-handler [cfg storage pages announce]
  (ring/ring-handler
   (ring/router
    (routes cfg storage pages announce)
    {:data {:muuntaja muuntaja/instance
            :coercion (reitit.coercion.malli/create
                       {:error-keys #{:in :humanized}
                        :compile mu/open-schema
                        :strip-extra-keys false
                        :default-values true})
            :middleware [swagger/swagger-feature
                         parameters/parameters-middleware
                         muuntaja-middleware/format-negotiate-middleware
                         ;; end of response middleware
                         muuntaja-middleware/format-response-middleware
                         (exception/create-exception-middleware
                          (assoc exception/default-handlers
                                 ;; replace default handler with ours
                                 ::exception/default
                                 default-exception-handler))
                         (body-size-limiter-middleware (:max-body-size cfg))
                         cors-middleware
                         muuntaja-middleware/format-request-middleware
                         coercion/coerce-response-middleware
                         coercion/coerce-request-middleware]}})
   (ring/routes
    (swagger-ui/create-swagger-ui-handler
     {:path "/docs"
      :config {:urls [{:name "openapi" :url "/openapi.json"}]}})
    (ring/create-default-handler))))

(defn exception-wrapper-of-last-resort [handler]
  (fn [request]
    (try
      (handler request)
      (catch Exception e
        {:status 500
         ::exception e
         :headers {"content-type" "application/json"}
         :body "{\"error\": \"internal server error\"}"}))))

(defn correlation-id-wrapper
  [handler]
  (fn [request]
    (let [existing (get-in request [:headers "x-correlation-id"])
          correlation-id (or existing (gen-ulid))
          request (assoc request :correlation-id correlation-id)
          response (handler request)]
      (assoc-in response [:headers "x-correlation-id"] correlation-id))))

(defn mulog-wrapper [handler]
  (fn [{:keys [:request-method :uri :correlation-id] :as request}]
    (u/trace ::http-request
             {:pairs [:correlation-id correlation-id
                      :method request-method
                      :uri uri]
              :capture (fn [{:keys [:status ::exception] :as response}]
                         (let [success (< status 400)
                               base {:status status
                                     :success success}]
                           (if exception
                             (assoc base :exception exception)
                             base)))}
             (handler request))))

(defn vthread-wrapper [handler]
  (fn [request]
    (let [df (mf/deferred)]
      (Thread/startVirtualThread
       (fn []
         (mf/success! df (handler request))))
      df)))

(def runner
  (comp vthread-wrapper
        correlation-id-wrapper
        mulog-wrapper
        exception-wrapper-of-last-resort
        ;; innermost, so a throw in it still gets the 500 above
        compress/wrap-gzip))

(defn serve
  [cfg storage]
  (let [env (:env cfg)
        dev (= env "DEV")
        pages (page-cache homepage-ttl-ms)
        ;; rate limits and the retry index outlive the handler, which DEV
        ;; rebuilds on every request
        announce (announce-state)
        handler-factory (fn [] (runner (http-handler cfg storage pages announce)))
        handler (if dev (ring/reloading-ring-handler handler-factory) (handler-factory))]
    (httpd/start-server
     handler
     {:port (:port cfg)
      ;; When other than :none our handler is run on a thread pool.
      ;; As we are wrapping our handler in a new virtual thread per request
      ;; on our own, we have no risk of blocking the (aleph) handler thread and
      ;; don't need an additional threadpool onto which to offload.
      :executor :none})))

(defn -main [& _]
  ;; Before anything can load an AWT class. The banner route draws with Java2D,
  ;; and on a server with no display an un-headless JVM throws
  ;; HeadlessException on the first draw -- a 502 on a URL that is already
  ;; written into signed, unfixable notes. Setting it here rather than as a
  ;; -D covers the Docker CMD, the Nix wrapper and a bare `java -jar` alike.
  (System/setProperty "java.awt.headless" "true")
  (let [cfg (config)
        storage (make-storage cfg)
        logger (u/start-publisher! {:type :console :pretty? (= (:env cfg) "DEV")})
        srv (serve cfg storage)]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. (fn []
                                 (u/log ::app-shutting-down)
                                 (.close srv)
                                 (Thread/sleep 500)
                                 (logger)
                                 (Thread/sleep 500))))
    (u/log ::app-starting-up :app "BoostBox" :version version/version)
    ;; ids and positions only: an entry may hold a key pasted in the wrong field
    (u/log ::app-keys-loaded :ids (mapv :id (:app-keys cfg))
           :legacy-keys (count (:allowed-keys cfg)))
    (doseq [{:keys [index reason]} (:app-key-errors cfg)]
      (u/log ::app-keys-invalid :index index :reason reason))
    (when (and (empty? (:allowed-keys cfg))
               (not-any? #(contains? (:scopes %) :store) (:app-keys cfg)))
      (u/log ::no-store-keys))
    {:srv srv :logger logger :config cfg :storage storage}))

(defn stop [state]
  (.close (:srv state))
  ((:logger state)))

(comment
  (def state (-main))
  (stop state)
  state)
