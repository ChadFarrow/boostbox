(ns boostbox.nwc
  "Nostr Wallet Connect (NIP-47) client -- enough of it to watch a wallet for
   incoming payments and read their boostagram metadata.

   NWC is itself Nostr: requests and responses are events on a relay, encrypted
   to the wallet with NIP-04. That is why this bot needs no inbound webhook and
   no open port, and why the signing stack it already needs to publish notes is
   the same stack it uses to talk to the wallet."
  (:require [clojure.string :as str]
            [jsonista.core :as json]
            [manifold.stream :as s]
            [com.brunobonacci.mulog :as u]
            [boostbox.nostr :as nostr]
            [boostbox.relay :as relay]
            [boostbox.boostagram :as bg]))

(def request-kind 23194)
(def response-kind 23195)
(def notification-kind 23196) ;; NIP-04 flavour; 23197 is the NIP-44 one

(def default-timeout-ms 30000)

;; ~~~~~~~~~~~~~~~~~~~ Connection URI ~~~~~~~~~~~~~~~~~~~

(defn- url-decode [^String s]
  (java.net.URLDecoder/decode s java.nio.charset.StandardCharsets/UTF_8))

(defn parse-uri
  "Parse nostr+walletconnect://<wallet-pubkey>?relay=<url>&secret=<hex>[&lud16=]

   Parsed by hand rather than via java.net.URI: the '+' in the scheme and the
   64-char hex authority are handled inconsistently by URI parsers."
  [^String uri]
  (let [uri (str/trim uri)
        [_ pubkey query] (re-matches #"(?i)^nostr\+walletconnect://([0-9a-f]{64})\??(.*)$" uri)]
    (when-not pubkey
      (throw (ex-info "malformed NWC connection URI (expected nostr+walletconnect://<64-hex>?...)"
                      {})))
    (let [params (for [pair (str/split (or query "") #"&")
                       :when (str/includes? pair "=")
                       :let [[k v] (str/split pair #"=" 2)]]
                   [(url-decode k) (url-decode v)])
          by-key (group-by first params)
          one (fn [k] (some-> (get by-key k) first second))
          secret (one "secret")
          relays (mapv second (get by-key "relay"))]
      (when (str/blank? secret)
        (throw (ex-info "NWC URI has no secret" {})))
      (when (empty? relays)
        (throw (ex-info "NWC URI names no relay" {})))
      {:wallet-pubkey (str/lower-case pubkey)
       :relays relays
       :secret secret
       :secret-bytes (nostr/decode-key secret)
       :lud16 (one "lud16")})))

;; ~~~~~~~~~~~~~~~~~~~ Session ~~~~~~~~~~~~~~~~~~~

(defn open!
  "Connect to the wallet, trying each relay the URI listed in turn. The caller
   owns the session and must close! it. Kept explicit rather than per-call so
   the notification subscription can live on the same socket.

   A connection URI may name several relays precisely because any one of them
   can be down; stopping at the first would leave the bot retrying a dead relay
   forever while a working one sat unused."
  [{:keys [relays] :as nwc}]
  (loop [[url & more] relays
         failures []]
    (if-not url
      (throw (ex-info "no NWC relay accepted a connection"
                      {:relays relays :failures failures}))
      (if-let [conn (try (relay/connect! url)
                         (catch Exception e
                           (u/log ::nwc-relay-unreachable :relay url :error (ex-message e))
                           nil))]
        {:nwc nwc :relay url :conn conn}
        (recur more (conj failures url))))))

(defn close! [{:keys [conn]}]
  (when conn (s/close! conn)))

(defn- encrypt-for-wallet [{:keys [secret-bytes wallet-pubkey]} payload]
  (nostr/nip04-encrypt secret-bytes (nostr/hex->bytes wallet-pubkey)
                       (json/write-value-as-string payload)))

(defn- decrypt-from-wallet [{:keys [secret-bytes wallet-pubkey]} content]
  (json/read-value
   (nostr/nip04-decrypt secret-bytes (nostr/hex->bytes wallet-pubkey) content)))

(defn call!
  "Make an NWC request and return its `result` map. Throws on a wallet-reported
   error or a timeout."
  ([session method params] (call! session method params default-timeout-ms))
  ([{:keys [conn nwc]} method params timeout-ms]
   (let [{:keys [wallet-pubkey secret-bytes]} nwc
         req (nostr/sign-event secret-bytes
                               {:kind request-kind
                                :tags [["p" wallet-pubkey]]
                                :content (encrypt-for-wallet
                                          nwc {:method method :params (or params {})})})
         sub-id (str "nwc-" (subs (:id req) 0 16))]
     (u/log ::nwc-request :method method)
     @(relay/send-json! conn ["REQ" sub-id {"kinds" [response-kind]
                                            "authors" [wallet-pubkey]
                                            "#e" [(:id req)]}])
     (try
       @(s/put! conn (str "[\"EVENT\"," (nostr/event->json req) "]"))
       (let [msg (relay/await-message
                  conn
                  (fn [m] (and (vector? m)
                               (= "EVENT" (first m))
                               (= sub-id (second m))
                               (= response-kind (get (nth m 2 nil) "kind"))))
                  timeout-ms)]
         (when-not msg
           ;; :timeout? lets a caller tell silence -- which a wait can cure --
           ;; from a refusal the wallet actually sent, which it cannot
           (throw (ex-info "NWC request timed out"
                           {:method method :timeout-ms timeout-ms :timeout? true})))
         (let [body (decrypt-from-wallet nwc (get (nth msg 2) "content"))]
           (when-let [err (get body "error")]
             (throw (ex-info (str "NWC error: " (get err "message"))
                             {:method method :code (get err "code")})))
           (get body "result")))
       (finally
         @(relay/send-json! conn ["CLOSE" sub-id]))))))

(defn get-info! [session]
  (call! session "get_info" {}))

(defn list-transactions!
  "One page of incoming transactions, newest first. `from` is epoch seconds
   (exclusive-ish; the wallet decides) and is the cursor that keeps this cheap.

   A response is capped at `limit`, so a caller that needs everything since the
   cursor must page with `offset` until a short page comes back -- see
   boostbox.nostrbot/fetch-transactions!."
  [session {:keys [from limit offset] :or {limit 50 offset 0}}]
  (let [params (cond-> {:type "incoming" :limit limit :offset offset :unpaid false}
                 from (assoc :from from))]
    (get (call! session "list_transactions" params) "transactions")))

(defn subscribe-notifications!
  "Subscribe to the wallet's live notifications. Returns the subscription id.

   Notifications are best-effort -- they are lost across reconnects and are not
   replayed -- so this is an latency optimisation layered on top of polling,
   never the only delivery path."
  [{:keys [conn nwc]}]
  (let [{:keys [wallet-pubkey secret-bytes]} nwc
        sub-id "nwc-notifications"]
    @(relay/send-json! conn ["REQ" sub-id
                             {"kinds" [notification-kind]
                              "authors" [wallet-pubkey]
                              "#p" [(nostr/bytes->hex (nostr/x-only-pubkey secret-bytes))]
                              "since" (quot (System/currentTimeMillis) 1000)}])
    (u/log ::nwc-notifications-subscribed)
    sub-id))

(defn next-payment-received
  "Wait up to timeout-ms for a payment_received notification. Returns the
   transaction map, or nil."
  [{:keys [conn nwc]} timeout-ms]
  (when-let [msg (relay/await-message
                  conn
                  (fn [m] (and (vector? m)
                               (= "EVENT" (first m))
                               (= notification-kind (get (nth m 2 nil) "kind"))))
                  timeout-ms)]
    (try
      (let [body (decrypt-from-wallet nwc (get (nth msg 2) "content"))]
        (when (= "payment_received" (get body "notification_type"))
          (get body "notification")))
      (catch Exception e
        (u/log ::nwc-notification-undecryptable :error (ex-message e))
        nil))))

;; ~~~~~~~~~~~~~~~~~~~ Boostagram extraction ~~~~~~~~~~~~~~~~~~~

(defn- ->long [v]
  (cond (number? v) (long v)
        (string? v) (try (Long/parseLong (str/trim v)) (catch Exception _ nil))
        :else nil))

(def ^:private tlv-decoders
  [bg/tlv-hex->string
   (fn [^String v] (String. (.decode (java.util.Base64/getDecoder) v) "UTF-8"))])

(defn decode-tlv-value
  "TLV record values are hex in every implementation checked, but the NWC
   transaction extension is not part of core NIP-47 and the encoding is not
   pinned by a spec, so fall back to base64 rather than dropping a boost.

   Only the *first decoding that yields a JSON object* is accepted. Trying hex
   first and keeping whatever it returns is not enough: a base64 payload that
   happens to be an even number of hex digits decodes as hex too, just into
   garbage, and the base64 branch would never be reached."
  [^String v]
  (some (fn [decode]
          (try
            (let [s (decode v)]
              (when (map? (json/read-value s)) s))
            (catch Exception _ nil)))
        tlv-decoders))

(defn boostagram-tlv
  "The raw blip-10 TLV record value on a transaction, or nil.

   Broken out because \"this payment carried no TLV\" and \"this payment carried
   a TLV we could not read\" are the same nil to extract-boostagram and very
   different things to whoever is working out why a boost went missing. See
   transaction->boost."
  [tx]
  (some (fn [r]
          (when (= bg/boostagram-tlv-type (->long (get r "type")))
            (get r "value")))
        (get-in tx ["metadata" "tlv_records"])))

(defn extract-boostagram
  "Pull the blip-10 boostagram out of a transaction's metadata.

   The raw TLV record is preferred and the wallet's own pre-parsed object is
   only a fallback: Alby Hub's Boostagram struct keeps feedID/itemID but drops
   every GUID, and without the feed GUID the note cannot be tagged to the
   podcast under NIP-73. Returns a normalized map, or nil for an ordinary
   payment that carries no boostagram.

   The payer's no to Nostr (bg/off-nostr?) counts from either one."
  [tx]
  (let [raw (boostagram-tlv tx)
        parsed (get-in tx ["metadata" "boostagram"])
        b (or (when raw
                (try
                  (some-> (decode-tlv-value raw) (json/read-value) (bg/normalize))
                  (catch Exception e
                    (u/log ::boostagram-tlv-unparseable :error (ex-message e))
                    nil)))
              (when parsed
                (u/log ::boostagram-from-wallet-fallback
                       :note "GUIDs unavailable; note will not carry NIP-73 tags")
                (bg/normalize parsed)))]
    (cond-> b
      (and b (bg/off-nostr? (bg/normalize parsed))) (assoc :nostr false))))

(def skip-reasons
  "Why a transaction is not a republishable boost, as far as its own metadata
   can say.

   `:no-boostagram` and `:not-a-boost` are ordinary and expected -- a wallet
   that also takes normal payments sees the first constantly, and the second is
   normally a per-minute stream, which is filtered on purpose. `:tlv-unreadable`
   is a defect: a TLV record was there and could not be read.
   `:other-recipient` only arises when a bot names the split it announces, and
   on a wallet shared with other splits it is as constant as an ordinary
   payment.

   There is deliberately no separate \"decoded but did not parse\" reason.
   decode-tlv-value only accepts a decoding that is a JSON object, and
   bg/normalize turns any object into a boostagram, so that case cannot occur
   and a reason for it would only ever be seen in a test."
  #{:no-boostagram :not-a-boost :tlv-unreadable :other-recipient})

(defn transaction->boost
  "Combine a transaction and its boostagram into everything downstream needs,
   or a `{:skip <reason>}` map saying why this payment is not a republishable
   boost.

   The reason is not decoration. It used to be nil for all three cases below,
   and `poll-once!` only counted transactions, so a boost that went missing
   left no trace anywhere -- working out why meant asking the payer to send
   their TLV by hand. Distinguishing an ordinary payment from a stream from a
   TLV that would not decode is the difference between reading one log line and
   guessing.

   Callers test for `:boostagram`, never for nil."
  ([tx] (transaction->boost tx {}))
  ([tx {:keys [actions recipient-names] :or {actions #{"boost"}}}]
   (let [raw (boostagram-tlv tx)
         b (extract-boostagram tx)
         ;; the payer's own bytes, for boostbox.forward: MSP must see what Helipad saw
         tlv-json (some-> raw decode-tlv-value)
         wallet (get-in tx ["metadata" "boostagram"])]
     (cond
       ;; before the action check: on a wallet shared with other splits, a
       ;; boost to somebody else is not "not a boost", and must not be narrated
       ;; as one
       (and b (not (bg/recipient-match? b recipient-names)))
       {:skip :other-recipient}

       (and b (bg/boost? b actions))
       (cond-> {:payment-hash (get tx "payment_hash")
                :boostagram b
                :received-msat (->long (get tx "amount"))
                :settled-at (->long (get tx "settled_at"))}
         tlv-json (assoc :tlv-json tlv-json)
         (and (nil? tlv-json) (map? wallet)) (assoc :wallet-boostagram wallet))

       ;; a boostagram we could read, for something we do not republish
       b (cond-> {:skip :not-a-boost :action (:action b)}
           ;; for a boost link on the same payment; see nostrbot/tx->boost!
           (bg/off-nostr? b) (assoc :nostr false))

       ;; a TLV record was present, neither hex nor base64 yielded a JSON
       ;; object, and the wallet offered no parsed copy to fall back on
       raw {:skip :tlv-unreadable}

       :else {:skip :no-boostagram}))))
