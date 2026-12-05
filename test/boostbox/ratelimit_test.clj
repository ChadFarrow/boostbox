(ns boostbox.ratelimit-test
  (:require [clojure.test :refer [deftest testing is]]
            [boostbox.ratelimit :as rl]))

(def per-min [{:window-ms 60000 :max 2}])

(deftest take-counts-until-full
  (let [lim (rl/limiter)
        t 120000]
    (is (nil? (rl/take! lim [[:a per-min]] t)))
    (is (nil? (rl/take! lim [[:a per-min]] (+ t 1000))))
    (is (= 59 (rl/take! lim [[:a per-min]] (+ t 1000))) "full: wait for the window to end")
    (is (nil? (rl/take! lim [[:b per-min]] (+ t 1000))) "another key has its own count")
    (is (nil? (rl/take! lim [[:a per-min]] (+ t 60000))) "a new window starts again")))

(deftest one-full-limit-blocks-and-counts-nothing
  (let [lim (rl/limiter)
        checks [[:app [{:window-ms 60000 :max 10}]] [:sender [{:window-ms 60000 :max 1}]]]]
    (is (nil? (rl/take! lim checks 0)))
    (is (some? (rl/take! lim checks 1)))
    (testing "the app's count did not grow on the refused request"
      (is (nil? (rl/blocked lim [[:app [{:window-ms 60000 :max 2}]]] 2))))))

(deftest blocked-counts-nothing
  (let [lim (rl/limiter)]
    (dotimes [_ 5] (is (nil? (rl/blocked lim [[:a per-min]] 0))))
    (rl/count! lim [[:a per-min]] 0)
    (rl/count! lim [[:a per-min]] 0)
    (is (some? (rl/blocked lim [[:a per-min]] 0)))))

(deftest several-windows
  (let [lim (rl/limiter)
        limits [{:window-ms 60000 :max 100} {:window-ms 86400000 :max 3}]]
    (dotimes [i 3] (is (nil? (rl/take! lim [[:a limits]] (* i 60000)))))
    (is (< 60 (rl/take! lim [[:a limits]] 300000)) "the day limit holds across minutes")))
