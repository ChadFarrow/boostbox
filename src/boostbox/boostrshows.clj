(ns boostbox.boostrshows
  "Read-only: which shows Boostr_Bot has posted for, and which of them tag
   nobody. The worklist for Chad's list (boostbox.shownpubs).

   Reads the bot's kind:1 notes from the relays and groups them by the host
   feed's `<podcast:guid>` -- the first `podcast:guid` i tag, which is the
   feed the boost was paid on (a remote album comes second). Prints one line
   per show: notes, notes with a p tag, whether the list names it, the last
   note's date, the guid and every name the apps sent for it. Signs nothing,
   sends nothing but REQs. See scripts/boostr-shows.sh."
  (:require [boostbox.boostbox :as bb]
            [boostbox.mspnotes :as ms]
            [boostbox.nostr :as nostr]
            [boostbox.shownpubs :as shownpubs]
            [clojure.string :as str])
  (:gen-class))

(def default-relays
  "Chad's catch-all relay holds every note the bot published; fountain and
   primal fill in what it missed."
  "wss://chadf.nostr1.com,wss://relay.fountain.fm,wss://relay.primal.net")

(defn- host-guid
  "The first `podcast:guid` i tag, lower-cased, or nil."
  [e]
  (some (fn [[k v]] (when (and (= "i" k) (string? v) (str/starts-with? v "podcast:guid:"))
                      (str/lower-case (subs v (count "podcast:guid:")))))
        (:tags e)))

(defn- show-name
  "The show as the note's body names it: `… boosted N sats → {show}`."
  [e]
  (some-> (re-find #"→ ([^\n]+)" (or (:content e) "")) second str/trim not-empty))

(defn summarize
  "One row per host guid, most notes first: {:guid :names :notes :tagged
   :listed? :last}. `events` are wire->event maps; only `author`'s kind:1
   notes that verify count, each once. `:names` are the names the apps sent,
   most used first."
  [author table events]
  (->> events
       (filter #(and (= 1 (:kind %)) (= author (:pubkey %)) (nostr/verify-event? %)))
       (reduce (fn [m e] (assoc m (:id e) e)) {})
       vals
       (group-by host-guid)
       (map (fn [[guid es]]
              {:guid guid
               :names (->> (keep show-name es) frequencies (sort-by (comp - val)) (mapv key))
               :notes (count es)
               :tagged (count (filter (fn [e] (some #(= "p" (first %)) (:tags e))) es))
               :listed? (boolean (and guid (seq (shownpubs/listed table guid))))
               :last (reduce max (map :created-at es))}))
       (sort-by (juxt (comp - :notes) :guid))
       vec))

(defn- date [epoch] (subs (str (java.time.Instant/ofEpochSecond epoch)) 0 10))

(defn render
  "The rows as text, one show a line."
  [rows]
  (str/join "\n"
            (cons (format "%5s %6s %6s  %-10s  %-36s  %s" "notes" "tagged" "listed" "last" "podcast guid" "show")
                  (for [{:keys [guid names notes tagged listed? last]} rows]
                    (format "%5d %6d %6s  %-10s  %-36s  %s" notes tagged (if listed? "yes" "-")
                            (date last) (or guid "(none)") (str/join " / " names))))))

(defn -main
  "java -cp boostbox.jar boostbox.boostrshows [npub]
   Reads BBN_RELAYS (default: chadf, fountain, primal). The npub defaults to
   Boostr_Bot's."
  [& [npub]]
  (let [relays (->> (str/split (bb/get-env "BBN_RELAYS" default-relays) #",")
                    (map str/trim) (remove str/blank?) vec)
        author (nostr/bytes->hex (nostr/decode-key (or npub ms/boostr-npub) "npub"))
        results (ms/fetch-from-all! relays {"kinds" [1] "authors" [author]})
        rows (summarize author (shownpubs/load-table) (map ms/wire->event (mapcat :events results)))]
    (doseq [{:keys [relay events error]} results]
      (println (format "%-34s %4d notes%s" relay (count events)
                       (if error (str "  (INCOMPLETE: " error ")") ""))))
    (println)
    (println (render rows))
    (println)
    (println (count rows) "shows. A note does not say if a feed is a podcast or music: an album shows here too.")
    (shutdown-agents)
    (System/exit (if (some :error results) 1 0))))
