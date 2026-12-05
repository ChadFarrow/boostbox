(ns boostbox.ratelimit
  "Fixed-window counters, in memory.

   For the announce route: per app, per sender, per show, and failed keys per
   caller. tardbox runs one replica, so one process sees every request; a
   redeploy starts the counts again, which errs towards letting a boost
   through. Built once in `serve` and passed down, never inside the handler
   factory, which DEV rebuilds on every request.")

(def ^:private max-buckets
  "Past this, buckets from windows that have ended are dropped."
  50000)

(defn limiter [] (atom {}))

(defn- bucket [k {:keys [window-ms]} now-ms]
  [k window-ms (quot (long now-ms) (long window-ms))])

(defn- retry-after-sec [{:keys [window-ms]} now-ms]
  (let [w (long window-ms)
        left (- w (mod (long now-ms) w))]
    (max 1 (long (Math/ceil (/ left 1000.0))))))

(defn- prune [m now-ms]
  (if (< (count m) max-buckets)
    m
    (into {} (filter (fn [[[_ w i] _]] (= i (quot (long now-ms) (long w))))) m)))

(defn blocked
  "Seconds to wait, or nil when every limit has room. Counts nothing.
   `checks` is [[key [{:window-ms :max}...]]...]."
  [lim checks now-ms]
  (let [m @lim
        waits (for [[k limits] checks
                    l limits
                    :when (<= (long (:max l)) (long (get m (bucket k l now-ms) 0)))]
                (retry-after-sec l now-ms))]
    (when (seq waits) (reduce max waits))))

(defn count!
  "Count one event against every limit of every check."
  [lim checks now-ms]
  (swap! lim (fn [m]
               (reduce (fn [m [k limits]]
                         (reduce #(update %1 (bucket k %2 now-ms) (fnil inc 0)) m limits))
                       (prune m now-ms)
                       checks)))
  nil)

(defn take!
  "Seconds to wait when any limit is full (and nothing is counted), else nil,
   with the event counted against all of them. One lock, so two requests
   cannot both take the last slot."
  [lim checks now-ms]
  (locking lim
    (or (blocked lim checks now-ms)
        (count! lim checks now-ms))))
