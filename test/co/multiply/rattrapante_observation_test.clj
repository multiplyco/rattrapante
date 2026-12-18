(ns co.multiply.rattrapante-observation-test
  (:require [clojure.edn :as edn]
    [clojure.test :refer [deftest is testing]]
    [co.multiply.rattrapante :as r])
  (:import [java.util Random]))


(defn- put-n!
  [doc n]
  (r/with-change [tx doc] (r/put! tx "n" n))
  (r/heads doc))


(defn- refusal
  [& args]
  (try
    (apply r/capture-observation args)
    nil
    (catch clojure.lang.ExceptionInfo e (ex-data e))))


(deftest pending-and-future-boundaries-are-not-replayable
  (let [id (byte-array [1])
        doc (r/create {:author id})
        one (put-n! doc 1)
        lagging (r/fork doc)
        two (put-n! doc 2)
        three (put-n! doc 3)
        error {:type :rattrapante/unreplayable-observation :heads one :boundary (first two)}
        visible (fn [d at] (mapv :value (r/diff d [] at)))]
    (r/mask-author! doc id two)
    (r/mask-author! lagging id two)
    (let [pending (r/view-point lagging)
          current (r/capture-observation doc)
          unmasked (r/capture-observation doc {:heads one :write-frontier {}})]
      (is (= pending (r/view-at doc one)))
      (is (= [] (visible lagging pending)))
      (is (= [1] (visible doc pending)))
      (is (nil? (r/get (r/fork doc pending) "n")))
      (is (= (assoc error :reason :pending-boundary) (refusal lagging) (refusal lagging pending)))
      (is (= (assoc error :reason :boundary-outside-history)
             (refusal doc one) (refusal doc {:heads one}) (refusal doc pending)))
      (is (= {:heads three :write-frontier {"01" two}} current (r/view-point doc)))
      (is (= pending (r/view-point lagging)))
      (is (= {:heads one :write-frontier {}} unmasked (r/capture-observation lagging unmasked)))
      (r/merge! lagging doc)
      (is (= [1] (visible lagging pending)))
      (is (= (assoc error :reason :boundary-outside-history) (refusal lagging pending)))
      (is (= current (r/capture-observation lagging)))
      (r/reveal-author! lagging id)
      (put-n! lagging 4)
      (let [reopened (r/load (r/save lagging))]
        (doseq [[point n] [[unmasked 1] [current 2]]]
          (let [stored (edn/read-string (pr-str point))]
            (is (= point (r/capture-observation reopened stored)))
            (is (= [n] (visible reopened stored)))
            (is (= n (r/get (r/fork reopened stored) "n")))))))))


(deftest boundaries-must-belong-to-the-selected-ancestry
  (let [id (byte-array [10])
        root (r/create {:author id})
        base (put-n! root 1)
        left (r/fork root)
        right (r/fork root)
        branch (put-n! left 2)
        tip (put-n! left 3)
        sibling (put-n! right 4)
        both (into tip sibling)]
    (r/merge! root right)
    (r/merge! root left)
    (r/mask-author! root id (into base sibling))
    (is (= :boundary-outside-history (:reason (refusal root tip))))
    (is (= (first sibling) (:boundary (refusal root tip))))
    (is (= :boundary-outside-history (:reason (refusal root []))))
    (r/mask-author! root id branch)
    (let [point (r/capture-observation root (reverse (concat both both)))]
      (is (= point (r/capture-observation root)))
      (is (= 2 (r/get (r/fork root point) "n")))
      (is (= 2 (r/get (r/fork root (r/capture-observation root tip)) "n")))
      (is (= branch (:heads (r/capture-observation root branch))))
      (is (= :boundary-outside-history (:reason (refusal root sibling))))
      ;; The boundary need only be reachable from one of the selected heads,
      ;; even after the source has advanced beyond both.
      (put-n! root 5)
      (is (= point (r/capture-observation root both))))
    (r/mask-author! root id [])
    (let [hidden (r/capture-observation root tip)
          shown (r/capture-observation root {:heads tip :write-frontier {}})]
      (is (= {"0a" []} (:write-frontier hidden)))
      (is (nil? (r/get (r/fork root hidden) "n")))
      (is (= 3 (r/get (r/fork root shown) "n")))
      (is (= {:heads [] :write-frontier {"0a" []}} (r/capture-observation root []))))))


(deftest a-queued-boundary-is-still-pending
  (let [id (byte-array [1])
        doc (r/create {:author id})
        one (put-n! doc 1)
        two (put-n! doc 2)
        [first-change second-change] (r/changes-since doc [])
        peer (r/create)]
    (r/apply-changes! peer [second-change])
    (is (= one (r/missing-deps peer)))
    (is (nil? (r/author-for-actor peer (r/actor-id doc))))
    (r/mask-author! peer id two)
    (is (= :pending-boundary (:reason (refusal peer))))
    (r/apply-changes! peer [first-change])
    (is (= [1] (vec (r/author-for-actor peer (r/actor-id doc)))))
    (is (= {:heads two :write-frontier {"01" two}} (r/capture-observation peer)))))


(deftest masked-writes-still-replicate
  (let [id (byte-array [1])
        doc (r/create (r/map-value {"rate" 12 "n" (r/counter 1)}) {:author id})
        base (r/heads doc)
        saved (r/save doc)]
    (r/mask-author! doc id base)
    (is (empty? (r/save-incremental! doc)))
    (is (empty? (:changes (r/capture-delta doc base))))
    (let [before (r/capture-observation doc)]
      (r/with-change [tx doc]
        (r/put! tx "rate" 14)
        (r/increment! tx "n" 3))
      (let [after (r/capture-observation doc)
            delta (r/capture-delta doc base)
            increment (r/save-incremental! doc)
            by-change (r/load saved)
            by-stream (r/load saved)]
        (is (not= before after))
        (is (empty? (r/diff doc before after)))
        (is (= 1 (count (:changes delta))))
        (is (= (:heads after) (:heads delta)))
        (is (seq increment))
        (r/apply-changes! by-change (:changes delta))
        (r/load-incremental! by-stream increment)
        (doseq [copy [by-change by-stream]]
          (is (= (r/heads doc) (r/heads copy)))
          (is (= 14 (r/get copy "rate")))
          (is (= (r/counter 4) (r/get copy "n")))
          (is (= (r/hydrate doc) (r/hydrate (r/fork copy after)))))
        (r/reveal-author! doc id)
        (is (= (r/hydrate doc) (r/hydrate by-change)))
        (is (= #{:put-map :increment} (set (map :action (r/diff doc after)))))
        (is (empty? (r/save-incremental! doc)))
        (is (empty? (:changes (r/capture-delta doc (:heads after)))))))))


(deftest conflicts-follow-the-visible-authors
  (let [doc (r/create (r/map-value {"n" 1}))
        a (byte-array [1])
        b (byte-array [2])
        left (r/fork doc {:author a})
        right (r/fork doc {:author b})]
    (put-n! left 2)
    (put-n! right 3)
    (r/merge! doc left)
    (r/merge! doc right)
    (let [original (set (r/conflicts doc "n"))]
      (is (= #{2 3} (set (map :value original))))
      (r/mask-author! doc a [])
      (is (empty? (r/conflicts doc "n")))
      (is (= [3] (mapv :value (r/get-all doc "n"))))
      (r/mask-author! doc b [])
      (let [hidden (r/capture-observation doc)]
        (is (= 1 (r/get doc "n")))
        (r/reveal-author! doc a)
        (r/reveal-author! doc b)
        (is (= original (set (r/conflicts doc "n"))))
        (is (= 1 (r/get (r/fork doc hidden) "n")))))))


(deftest replay-masked-rich-text-and-edit-at-visible-positions
  (let [id (byte-array [2])
        doc (r/create (r/map-value {"body" (r/text-value "A😀B")}))
        body (r/get doc "body")
        cursor (r/cursor body 3)
        writer (r/fork doc {:author id})
        text (r/get writer "body")
        marker (r/with-change [tx writer]
                 (r/splice-text! tx text 1 0 "é")
                 (r/mark! tx text 2 4 "em" true)
                 (r/split-block! tx text 0 (r/map-value {"type" "paragraph"})))]
    (r/merge! doc writer)
    (let [visible (r/capture-observation doc)]
      (r/mask-author! doc id [])
      (let [hidden (r/capture-observation doc)
            saved (r/save doc)]
        (is (= (:heads visible) (:heads hidden)))
        (is (= "A😀B" (r/text body)))
        (is (= 3 (r/cursor-position body cursor)))
        (is (= {} (r/marks-at body 1)))
        (is (thrown? Exception (r/marks-at body 2)))
        (is (= [{:type :text :value "A😀B" :marks {} :index 0}] (r/span-index body)))
        (r/with-change [tx doc] (r/splice-text! tx body 3 0 "X"))
        (is (= "A😀XB" (r/text body)))
        (r/reveal-author! doc id)
        (is (= "\uFFFCAé😀XB" (r/text body)))
        (is (= 6 (r/cursor-position body cursor)))
        (doseq [source [doc (r/load saved) (r/load (r/save doc))]]
          (let [review (r/get (r/fork source hidden) "body")
                full (r/get (r/fork source visible) "body")]
            (is (= "A😀B" (r/text review)))
            (is (= 3 (r/cursor-position review cursor)))
            (is (empty? (r/marks review)))
            (is (= "\uFFFCAé😀B" (r/text full)))
            (is (= 5 (r/cursor-position full cursor)))
            (is (= (r/object-id marker) (r/object-id (r/block-at full 0))))
            (is (= "paragraph" (r/get (r/block-at full 0) "type")))
            (is (= [{:name "em" :value true :start 3 :end 5}] (r/marks full)))
            (is (= {"em" true} (r/marks-at full 3)))
            (is (thrown? Exception (r/marks-at full 4)))
            (is (= {} (r/marks-at full 5)))))))))


(deftest replay-observations-across-randomized-branches-and-masks
  ;; Compare with the live read at capture, independently of historical fork.
  ;; Each writer advances a separate branch. The reader alone changes masks.
  (let [rng (Random/new 360)
        choose (fn [xs] (nth xs (Random/.nextInt rng (count xs))))
        doc (r/create (r/map-value {"count" (r/counter 0)}))
        ids (mapv #(byte-array [%]) [1 2 3])
        writers (mapv #(r/fork doc {:author %}) ids)
        history (atom [[] (r/heads doc)])
        observations
        (mapv
          (fn [i]
            (let [writer (choose writers)
                  id (choose ids)]
              (r/with-change [tx writer]
                (r/put! tx "n" i)
                (r/increment! tx "count" 1))
              (r/merge! doc writer)
              (swap! history conj (r/heads doc))
              (if (Random/.nextBoolean rng)
                (r/mask-author! doc id (choose @history))
                (r/reveal-author! doc id))
              [(r/capture-observation doc) (r/hydrate doc) (set (r/conflicts doc "n"))]))
          (range 30))]
    (doseq [id ids] (r/mask-author! doc id []))
    (let [reopened (r/load (r/save doc))]
      (doseq [[point value conflicts] observations]
        (testing (pr-str point)
          (let [stored (edn/read-string (pr-str point))
                replay (r/fork reopened stored)]
            (is (= point (r/capture-observation reopened stored)))
            (is (= value (r/hydrate replay) (r/hydrate (r/fork doc stored))))
            (is (= conflicts (set (r/conflicts replay "n"))))))))))
