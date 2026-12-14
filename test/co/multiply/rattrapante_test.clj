(ns co.multiply.rattrapante-test
  (:require [clojure.test :refer [deftest is]]
    [co.multiply.rattrapante :as r]
    [co.multiply.rattrapante.interop :as i])
  (:import [java.time Instant]))


(deftest scalar-roundtrip
  (let [doc (r/create)
        values {"nil" nil "true" true "false" false "int" Long/MIN_VALUE
                "max" Long/MAX_VALUE "double" 1.25 "empty" "" "str" "hi\u0000😀"
                "counter" (r/counter 7) "uint" (r/uint 18446744073709551615N)
                "timestamp" (Instant/ofEpochMilli -12345)}]
    (r/with-change [tx doc {:message "scalars" :time 123}]
      (doseq [[k v] values] (r/put! tx k v)))
    (is (= values (i/to-clj (r/hydrate doc))))
    (is (= values (i/to-clj (r/hydrate (r/load (r/save doc))))))
    (is (= (count values) (r/size doc)))
    (is (= (set (keys values)) (set (r/keys doc))))))


(deftest binary-and-null-vs-missing
  (let [doc (r/create)
        data (byte-array [0 127 -128 -1])]
    (r/with-change [tx doc]
      (r/put! tx "blob" data)
      (r/put! tx "nil" nil))
    (aset data 0 (byte 99))
    (is (= [0 127 -128 -1] (vec (r/bytes (r/get doc "blob")))))
    (is (nil? (r/get doc "nil" :absent)))
    (is (= :absent (r/get doc "no" :absent)))
    (is (= [] (r/get-all doc "no")))))


(deftest nested-objects-and-lists
  (let [doc (r/create)
        obj (r/with-change [tx doc]
              (let [m (r/put! tx "map" (r/map-value))
                    l (r/put! tx m "list" (r/list-value))]
                (r/insert! tx l 0 "a")
                (r/insert! tx l 1 "b")
                (let [nested (r/insert! tx l 1 (r/map-value))]
                  (r/put! tx nested "n" 42))
                (r/put! tx l 0 "A")
                (r/delete! tx l 2)
                m))]
    (is (= :map (r/object-type obj)))
    (is (= {"map" {"list" ["A" {"n" 42}]}} (i/plain-data (r/hydrate doc))))
    (is (= 42 (r/get-in doc ["map" "list" 1 "n"])))
    (is (= :absent (r/get-in doc ["map" "list" 0 "n"] :absent)))
    (is (= (r/object-id (r/root doc)) (r/object-id (r/get-in doc []))))
    (is (= (r/object-id obj) (r/object-id (r/get doc "map"))))))


(deftest rollback-and-change-lifetime
  (let [doc (r/create) saved-tx (atom nil) escaped (atom nil)]
    (is (thrown? Exception
          (r/with-change [tx doc]
            (reset! saved-tx tx)
            (reset! escaped (r/put! tx "bad" (r/map-value)))
            (r/put! tx @escaped "nested" 1)
            (throw (ex-info "abort" {})))))
    (is (= {} (i/plain-data (r/hydrate doc))))
    (is (= [] (r/heads doc)))
    (is (thrown? Exception (r/get @escaped "nested")))
    (is (thrown? Exception (r/put! @saved-tx "bad" 2)))
    (is (= :return-value
           (r/with-change [tx doc]
             (reset! saved-tx tx)
             (r/put! tx "good" 1)
             :return-value)))
    (is (thrown? Exception (r/get @saved-tx "good")))
    (is (= {"good" 1} (i/plain-data (r/hydrate doc))))))


(deftest guardrails
  (let [doc (r/create) other (r/create)]
    (is (thrown? Exception (r/put! doc "x" 1)))
    (r/with-change [tx doc]
      (let [l (r/put! tx "list" (r/list-value))]
        (is (thrown? Exception (r/put! tx l 0 1)))
        (is (thrown? Exception (r/insert! tx l -1 1)))
        (is (thrown? Exception (r/insert! tx l 2 1)))
        (is (thrown? Exception (r/put! tx :keyword 1)))
        (is (thrown? Exception (r/put! tx "map" {})))
        (is (thrown? Exception (r/put! tx "big" 9223372036854775808N)))
        (is (thrown? Exception (r/with-change [_ doc] nil)))
        (is (thrown? Exception (r/save doc)))
        (is (thrown? Exception (r/heads doc)))
        (is (thrown? Exception (r/get other "x")))
        (is (= :rejected (deref (future (try (r/get doc "x") :bad
                                          (catch Exception _ :rejected))) 2000 :timeout)))
        (r/put! tx "valid" true)))
    (let [obj (r/get doc "list")]
      (is (thrown? Exception (r/with-change [tx other] (r/insert! tx obj 0 42)))))))


(deftest text-unicode-and-cursors
  (let [doc (r/create)
        txt (r/with-change [tx doc]
              (let [txt (r/put! tx "body" (r/text-value))]
                (r/splice-text! tx txt 0 0 "A😀éZ") txt))
        token (r/cursor txt 3)]
    (is (= 5 (r/size txt)))
    (is (= "A😀éZ" (r/text txt)))
    (r/with-change [tx doc]
      (r/splice-text! tx txt 0 1 "Hello ")
      (is (thrown? Exception (r/splice-text! tx txt 100 0 "bad"))))
    (is (= "Hello 😀éZ" (r/text txt)))
    (is (= 8 (r/cursor-position txt token)))
    (r/with-change [tx doc] (r/splice-text! tx txt 6 2 ""))
    (is (= "Hello éZ" (r/text txt)))
    (is (= {"body" "Hello éZ"} (i/plain-data (r/hydrate (r/load (r/save doc))))))))


(deftest branches-conflicts-and-counters
  (let [a (r/create)
        _ (r/with-change [tx a]
            (r/put! tx "count" (r/counter 0))
            (r/put! tx "value" "initial"))
        initial (r/heads a)
        b (r/fork a)]
    (is (not= (r/actor-id a) (r/actor-id b)))
    (is (not= (r/actor-id a) (r/actor-id (r/load (r/save a)))))
    (r/with-change [tx a] (r/increment! tx "count" 3) (r/put! tx "value" "A"))
    (r/with-change [tx b] (r/increment! tx "count" 5) (r/put! tx "value" "B"))
    (r/merge! a b)
    (r/merge! b a)
    (is (= (r/hydrate a) (r/hydrate b)))
    (is (= (r/counter 8) (r/get a "count")))
    (is (= #{"A" "B"} (set (map :value (r/conflicts a "value")))))
    (is (= 2 (count (set (map :id (r/conflicts a "value"))))))
    (is (= "initial" (r/get (r/fork a initial) "value")))
    (is (= {} (i/plain-data (r/hydrate (r/fork a [])))))
    (r/with-change [tx a] (r/put! tx "value" "resolved"))
    (is (= [] (r/conflicts a "value")))))


(deftest text-marks
  (let [doc (r/create)
        obj (r/with-change [tx doc]
              (let [obj (r/put! tx "body" (r/text-value))]
                (r/splice-text! tx obj 0 0 "hello")
                (r/mark! tx obj 0 5 "bold" true :both)
                obj))]
    (is (= [{:start 0 :end 5 :name "bold" :value true}] (r/marks obj)))
    (r/with-change [tx doc] (r/splice-text! tx obj 5 0 "!"))
    (is (= 6 (:end (first (r/marks obj)))))
    (let [other (r/fork doc)]
      (is (= (r/marks obj) (r/marks (r/get other "body")))))
    (r/with-change [tx doc] (r/unmark! tx obj 0 6 "bold"))
    (is (= [] (r/marks obj)))))


(deftest mark-ranges-are-copied-maps-with-typed-values
  (let [doc (r/create (r/map-value {"body" (r/text-value "a😀b")}))
        body (r/get doc "body")
        id (r/uint 18446744073709551615N)]
    (r/with-change [tx doc] (r/mark! tx body 1 3 "id" id))
    (let [[{:keys [start end name value] :as mark} :as ranges] (r/marks body)]
      (is (vector? ranges))
      (is (map? mark))
      (is (not (record? mark)))
      (is (= [1 3 "id" id] [start end name value]))
      (is (= :uint (r/value-type value)))
      (r/with-change [tx doc] (r/unmark! tx body start end name))
      (is (empty? (r/marks body)))
      (is (= [{:start 1 :end 3 :name "id" :value id}] ranges)))))


(deftest put-argument-diagnostics
  (let [doc (r/create)]
    (r/with-change [tx doc]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"options map.*live target"
            (r/put! tx "a" "b" "c")))
      (is (nil? (r/get doc "a")))
      (let [nested (r/put! tx "a" (r/map-value) {:default-expand :none})]
        (r/put! tx nested "b" "c")))
    (is (= "c" (r/get-in doc ["a" "b"])))))


(deftest concurrent-sequence-edits
  (let [a (r/create)]
    (r/with-change [tx a]
      (r/put! tx "list" (r/list-value))
      (r/put! tx "text" (r/text-value)))
    (let [b (r/fork a)]
      (doseq [[d s] [[a "A"] [b "B"]]]
        (r/with-change [tx d]
          (r/insert! tx (r/get tx "list") 0 s)
          (r/splice-text! tx (r/get tx "text") 0 0 s)))
      (r/merge! a b)
      (r/merge! b a)
      (is (= (r/hydrate a) (r/hydrate b)))
      (is (= #{"A" "B"} (set (get (i/plain-data (r/hydrate a)) "list"))))
      (is (= #{\A \B} (set (get (i/plain-data (r/hydrate a)) "text")))))))


(deftest object-identity-is-not-a-path
  (let [doc (r/create)
        old (r/with-change [tx doc]
              (let [old (r/put! tx "map" (r/map-value))]
                (r/put! tx old "old" true) old))
        fresh (r/with-change [tx doc] (r/put! tx "map" (r/map-value)))]
    (is (not= (r/object-id old) (r/object-id fresh)))
    (r/with-change [tx doc] (r/put! tx old "orphan-edit" true))
    (is (= {"map" {}} (i/plain-data (r/hydrate doc))))
    (r/with-change [tx doc]
      (let [list (r/put! tx "list" (r/list-value))
            child (r/insert! tx list 0 (r/map-value))]
        (r/insert! tx list 0 "before")
        (r/put! tx child "moved" true)))
    (is (= ["before" {"moved" true}] (get (i/plain-data (r/hydrate doc)) "list")))))


(deftest wide-history-heads
  (let [base (r/create)]
    (doseq [i (range 7)]
      (let [branch (r/fork base [])]
        (r/with-change [tx branch] (r/put! tx (str i) i))
        (r/merge! base branch)))
    (let [heads (r/heads base)]
      (is (= 7 (count heads)))
      (is (= (r/hydrate base) (r/hydrate (r/fork base heads))))
      (is (= [] (r/changes-since base heads))))))


(deftest incremental-persistence-and-changes
  (let [doc (r/create)]
    (r/with-change [tx doc] (r/put! tx "a" 1))
    (let [base (r/save doc) replica (r/load base) before (r/heads doc)]
      (r/with-change [tx doc] (r/put! tx "b" 2))
      (r/load-incremental! replica (r/save-incremental! doc))
      (is (= (r/hydrate doc) (r/hydrate replica)))
      (let [another (r/load base)]
        (r/apply-changes! another (r/changes-since doc before))
        (is (= (r/hydrate doc) (r/hydrate another)))))
    (let [another (r/create) changes (r/changes-since doc [])]
      (r/apply-changes! another (reverse changes))
      (r/apply-changes! another changes)
      (is (= (r/heads doc) (r/heads another))))))


(defn exchange!
  [a b]
  (loop [round 0]
    (when (> round 20) (throw (ex-info "Sync did not converge" {})))
    (let [ab (r/generate-sync-message! a)
          _ (when ab (r/receive-sync-message! b ab))
          ba (r/generate-sync-message! b)
          _ (when ba (r/receive-sync-message! a ba))]
      (when (or ab ba) (recur (inc round))))))


(deftest sync-protocol
  (let [a (r/create) b (r/create) sa (r/sync-state a) sb (r/sync-state b)]
    (is (thrown? Exception (r/receive-sync-message! sa (byte-array [0 1 2]))))
    (r/with-change [tx a] (r/put! tx "one" 1))
    (r/with-change [tx b] (r/put! tx "two" 2))
    (exchange! sa sb)
    (is (= {"one" 1 "two" 2} (i/plain-data (r/hydrate a)) (i/plain-data (r/hydrate b))))
    (is (= (r/heads a) (r/heads b)))
    (is (bytes? (r/encode-sync-state sa)))
    (let [sa2 (r/sync-state a (r/encode-sync-state sa))]
      (r/with-change [tx b] (r/put! tx "three" 3))
      (exchange! sa2 sb)
      (is (= (r/hydrate a) (r/hydrate b))))))


(deftest concurrent-access
  (let [doc (r/create)]
    (r/with-change [tx doc] (r/put! tx "n" (r/counter 0)))
    (let [workers (doall (repeatedly 4 #(future (dotimes [_ 50]
                                                  (r/with-change [tx doc]
                                                    (r/increment! tx "n" 1))))))]
      (doseq [worker workers] (is (not= :timeout (deref worker 10000 :timeout))))
      (is (= (r/counter 200) (r/get doc "n"))))))


(deftest native-error-recovery
  (is (thrown? Exception (r/load (byte-array [1 2 3 4]))))
  (let [doc (r/create)]
    (r/with-change [tx doc] (r/put! tx "n" 1))
    (let [before (r/heads doc)]
      (is (thrown? Exception
            (r/with-change [tx doc]
              (r/put! tx "would-leak" 2)
              (r/increment! tx "n" 1))))
      (is (= before (r/heads doc)))
      (is (= {"n" 1} (i/plain-data (r/hydrate doc)))))))


(deftest gc-ownership
  ;; A fresh process prevents test reporters and completed futures from keeping
  ;; earlier test documents alive and invalidating the zero-live-results check.
  (let [java (str (System/getProperty "java.home") "/bin/java")
        process (-> (ProcessBuilder/new
                      ^java.util.List
                      [java "--enable-native-access=ALL-UNNAMED"
                       "-Drattrapante.track-native=true" "-cp"
                       (System/getProperty "java.class.path") "clojure.main"
                       "-m" "co.multiply.rattrapante-gc-check"])
                  (ProcessBuilder/.redirectErrorStream true)
                  (ProcessBuilder/.start))]
    (try
      (let [finished? (Process/.waitFor process 30 java.util.concurrent.TimeUnit/SECONDS)]
        (is finished? "The native ownership subprocess timed out")
        (when finished?
          (is (zero? (Process/.exitValue process)) (slurp (Process/.getInputStream process)))))
      (finally (Process/.destroyForcibly process)))))
