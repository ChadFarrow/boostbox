(ns boostbox.appkeys-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.string :as str]
            [boostbox.appkeys :as ak]
            [boostbox.version :as version]
            [jsonista.core :as json]))

(def key-a "app-a-secret-key")
(def key-b "app-b-secret-key")

(defn- entry-json [m] (json/write-value-as-string [m]))

(def registry
  (:entries (ak/parse (json/write-value-as-string
                       [{"id" "app-a" "name" "App A" "key_sha256" (ak/sha256-hex key-a)
                         "scopes" ["store"]}
                        {"id" "app-b" "key_sha256" (ak/sha256-hex key-b)
                         "scopes" ["announce"] "per_min" 30 "per_day" 1000}]))))

(deftest sha256-hex-is-lower-case-hex
  (is (= "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
         (ak/sha256-hex "test"))))

(deftest parse-reads-good-entries
  (is (= [{:id "app-a" :name "App A" :key-sha256 (ak/sha256-hex key-a) :scopes #{:store}}
          {:id "app-b" :name "app-b" :key-sha256 (ak/sha256-hex key-b) :scopes #{:announce}
           :per-min 30 :per-day 1000}]
         registry)))

(deftest parse-never-throws-and-names-no-content
  (testing "blank means no entries and no error"
    (is (= {:entries [] :errors []} (ak/parse nil)))
    (is (= {:entries [] :errors []} (ak/parse "  "))))
  (testing "not JSON, or not a list"
    (is (= {:entries [] :errors [{:index nil :reason :not-json}]} (ak/parse "[{")))
    (is (= {:entries [] :errors [{:index nil :reason :not-a-list}]} (ak/parse "{}"))))
  (let [good {"id" "ok" "key_sha256" (ak/sha256-hex "k") "scopes" ["store"]}
        reason (fn [m] (-> (ak/parse (entry-json m)) :errors first :reason))]
    (testing "each bad field has its own reason"
      (is (= :not-an-object (reason "x")))
      (is (= :bad-id (reason (assoc good "id" "Bad Id"))))
      (is (= :bad-id (reason (assoc good "id" (apply str (repeat 33 "a"))))))
      (is (= :reserved-id (reason (assoc good "id" "legacy"))))
      (is (= :bad-name (reason (assoc good "name" ""))))
      (is (= :bad-key-sha256 (reason (assoc good "key_sha256" "the-key-itself"))))
      (is (= :bad-key-sha256 (reason (assoc good "key_sha256" (str/upper-case (ak/sha256-hex "k"))))))
      (is (= :bad-scopes (reason (assoc good "scopes" []))))
      (is (= :bad-scopes (reason (assoc good "scopes" ["store" "admin"]))))
      (is (= :bad-scopes (reason (assoc good "scopes" "store"))))
      (is (= :bad-limit (reason (assoc good "per_min" 0))))
      (is (= :bad-limit (reason (assoc good "per_day" "100")))))
    (testing "an error carries only a position and a reason, never the value"
      (let [{:keys [errors]} (ak/parse (entry-json (assoc good "key_sha256" "the-key-itself")))]
        (is (= [{:index 0 :reason :bad-key-sha256}] errors))
        (is (not (str/includes? (pr-str errors) "the-key-itself")))))
    (testing "a bad entry is dropped and the good ones stay"
      (let [{:keys [entries errors]}
            (ak/parse (json/write-value-as-string [(assoc good "id" "BAD") good]))]
        (is (= ["ok"] (map :id entries)))
        (is (= [{:index 0 :reason :bad-id}] errors))))
    (testing "a repeated id or key keeps the first"
      (let [{:keys [entries errors]}
            (ak/parse (json/write-value-as-string
                       [good (assoc good "key_sha256" (ak/sha256-hex "other"))
                        (assoc good "id" "other")]))]
        (is (= ["ok"] (map :id entries)))
        (is (= [{:index 1 :reason :duplicate-id} {:index 2 :reason :duplicate-key}] errors))))))

(deftest legacy-keys-drops-blanks
  (is (= #{} (ak/legacy-keys "")))
  (is (= #{} (ak/legacy-keys " , ,")))
  (is (= #{"a" "b"} (ak/legacy-keys " a ,b,,"))))

(deftest authenticate-respects-scopes
  (let [legacy #{"old-shared-key"}]
    (testing "an app key opens its own scopes and no other"
      (is (= "app-a" (:id (ak/authenticate registry legacy key-a :store))))
      (is (nil? (ak/authenticate registry legacy key-a :announce)))
      (is (= "app-b" (:id (ak/authenticate registry legacy key-b :announce))))
      (is (nil? (ak/authenticate registry legacy key-b :store))))
    (testing "the old shared key opens store and never announce"
      (is (= ak/legacy-entry (ak/authenticate registry legacy "old-shared-key" :store)))
      (is (nil? (ak/authenticate registry legacy "old-shared-key" :announce))))
    (testing "nothing, blank or unknown opens nothing"
      (doseq [k [nil "" "   " "unknown" (ak/sha256-hex key-a)]]
        (is (nil? (ak/authenticate registry legacy k :store)) (pr-str k))))))

(deftest one-user-agent-from-the-version-file
  (is (re-matches #"\d+\.\d+\.\d+" version/version))
  (is (= (str "Boostr_Bot/" version/version " (+https://tardbox.com)") version/user-agent)))
