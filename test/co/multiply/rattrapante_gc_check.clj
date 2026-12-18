(ns co.multiply.rattrapante-gc-check
  (:require [co.multiply.rattrapante :as r]
    [co.multiply.rattrapante.interop :as i])
  (:import [co.multiply.rattrapante.internal FFM]
    [java.lang.ref WeakReference Reference]
    [java.util.concurrent SynchronousQueue]))


(defn await-empty
  []
  (loop [attempt 0]
    (System/gc)
    (Thread/sleep 30)
    (cond
      (zero? (FFM/liveResults)) true
      (< attempt 200) (recur (inc attempt))
      :else (throw (ex-info "Native results were not reclaimed" {:live (FFM/liveResults)})))))


(defn abandon
  []
  (dotimes [_ 200]
    (let [doc (r/create)]
      (r/with-change [tx doc]
        (let [m (r/put! tx "map" (r/map-value))] (r/put! tx m "n" 42)))
      (i/plain-data (r/hydrate doc)))))


(defn retain-child
  []
  (let [[obj weak]
        (let [doc (r/create)
              obj (r/with-change [tx doc]
                    (let [obj (r/put! tx "child" (r/map-value))]
                      (r/put! tx obj "n" 42) obj))]
          [obj (WeakReference/new doc)])]
    (System/gc)
    (assert (some? (WeakReference/.get weak)))
    (assert (= 42 (r/get obj "n")))
    (Reference/reachabilityFence obj)))


(defn saved-without-owner
  []
  (let [doc (r/create)]
    (r/with-change [tx doc] (r/put! tx "n" 42))
    [(r/save doc) (WeakReference/new doc)]))


(defn retain-saved
  []
  (let [[saved weak] (saved-without-owner)]
    (await-empty)
    (assert (nil? (WeakReference/.get weak)))
    (assert (= 42 (r/get (r/load saved) "n")))
    (Reference/reachabilityFence saved)))


(defn detached-tree
  []
  (let [value (i/from-clj {"body" (r/text-value [(r/block-span (r/map-value {"id" "a"}))
                                                 (r/text-span "hi" {"bold" true})])})
        doc (r/create value)]
    [(r/hydrate doc) (r/span-index (r/get doc "body") {:include-block-values? true}) (WeakReference/new doc)]))


(defn retain-values
  []
  (let [[value index weak] (detached-tree)]
    (await-empty)
    (assert (nil? (WeakReference/.get weak)))
    (assert (= "a" (r/get (:value (first index)) "id")))
    (assert (= value (r/hydrate (r/create value))))
    (Reference/reachabilityFence value)))


(defn- detached-point
  []
  (let [author (byte-array [1])
        doc (r/create (r/map-value {"rate" 12}) {:author author})]
    (r/mask-author! doc author [])
    [(r/capture-observation doc) (r/save doc)
     (r/author-for-actor doc (r/actor-id doc)) (WeakReference/new doc)]))


(defn- retain-point
  []
  (let [[point saved author weak] (detached-point)]
    (await-empty)
    (assert (nil? (WeakReference/.get weak)))
    (assert (= [1] (vec author)))
    (let [loaded (r/load saved)
          review (r/fork loaded point)]
      (assert (= 12 (r/get loaded "rate")))
      (assert (nil? (r/get review "rate")))
      (assert (seq (r/diff loaded point))))))


(defn churn
  []
  ;; Request a collection alongside every 50 reads. A timer can force
  ;; thousands of full GCs before the reader finishes on an emulated JVM.
  (let [doc (r/create {:author (byte-array [42])})
        actor (r/actor-id doc)
        requests (SynchronousQueue/new)
        gc-thread (doto (Thread/new ^Runnable #(while (SynchronousQueue/.take requests) (System/gc)))
                    (Thread/.setDaemon true) (Thread/.start))]
    (try
      (r/with-change [tx doc]
        (let [obj (r/put! tx "child" (r/map-value))] (r/put! tx obj "n" 42)))
      (dotimes [i 3000]
        (when (zero? (mod i 50)) (SynchronousQueue/.put requests true))
        (let [obj (r/get doc "child")]
          (assert (= 42 (r/get obj "n"))))
        (when (zero? (mod i 100))
          (assert (= [42] (vec (r/author-for-actor doc actor))))
          (assert (= {"child" {"n" 42}} (i/plain-data (r/hydrate (r/load (r/save doc))))))))
      (finally (SynchronousQueue/.put requests false) (Thread/.join gc-thread)))))


(defn bridge-churn
  []
  (dotimes [_ 50]
    (let [doc (r/create)
          body (r/with-change [tx doc]
                 (let [body (r/put! tx "body" (r/text-value))]
                   (r/split-block! tx body 0 (r/map-value {"type" "paragraph"}))
                   (r/splice-text! tx body 1 0 "hello 😀")
                   body))
          replica (r/create)
          {:keys [changes]} (r/capture-delta doc [])]
      (r/apply-changes! replica changes)
      (assert (seq (r/diff doc [])))
      (assert (seq (:hash (r/change-info (first changes)))))
      (let [block (r/resolve-object replica (:object-id (first (r/span-index body))))]
        (System/gc)
        (assert (= "paragraph" (r/get block "type"))))
      (r/generate-sync-message! (r/sync-state replica))
      (try (r/apply-changes! replica [(byte-array [0])]) (catch Exception _)))))


(defn -main
  [& _]
  (abandon)
  (await-empty)
  (retain-child)
  (await-empty)
  (retain-saved)
  (await-empty)
  (retain-values)
  (await-empty)
  (retain-point)
  (await-empty)
  (churn)
  (await-empty)
  (bridge-churn)
  (await-empty)
  (println "Native GC ownership and concurrent collection checks passed."))
