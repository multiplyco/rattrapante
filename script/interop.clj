(require
  '[clojure.java.io :as io]
  '[clojure.java.shell :as shell]
  '[co.multiply.rattrapante :as r]
  '[co.multiply.rattrapante.interop :as i])


(import
  '[java.io BufferedReader File InputStreamReader OutputStream PrintWriter]
  '[java.lang ProcessBuilder$Redirect]
  '[java.nio.file Files]
  '[java.util Base64 Base64$Decoder Base64$Encoder]
  '[java.util List])


(let [doc (r/create)]
  (r/with-change [tx doc]
    (r/put! tx "title" "literal")
    (r/put! tx "count" (r/counter 1))
    (let [text  (r/put! tx "body" (r/text-value))
          items (r/put! tx "items" (r/list-value))]
      (r/splice-text! tx text 0 0 "😀Hello")
      (r/insert! tx items 0 1)
      (r/insert! tx items 1 2)))
  (with-open [out (io/output-stream "target/interop/clojure.automerge")]
    (OutputStream/.write out ^bytes (r/bytes doc)))
  (let [{:keys [exit out err]} (shell/sh "node" "script/interop.cjs" "document")]
    (assert (zero? exit) (str out err))
    (print out))
  (let [saved (r/saved-document (Files/readAllBytes (File/.toPath (io/file "target/interop/javascript.automerge"))))
        loaded (r/load saved)]
    (r/merge! doc loaded)
    (assert (= {"title" "literal" "count" 3 "items" [1 2 3]
                "body"  "😀 from JS Hello" "fromJS" "collaborative"}
               (i/plain-data (r/hydrate doc))))))


(let [doc     (r/create)
      _       (r/with-change [tx doc] (r/put! tx "fromClj" 42))
      state   (r/sync-state doc)
      process (ProcessBuilder/.start (doto (ProcessBuilder/new ^List ["node" "script/interop.cjs" "sync"])
                                       (ProcessBuilder/.redirectError ProcessBuilder$Redirect/INHERIT)))
      encoder (Base64/getEncoder)
      decoder (Base64/getDecoder)]
  (try
    (with-open [reader (BufferedReader/new (InputStreamReader/new (Process/.getInputStream process)))
                writer (PrintWriter/new (Process/.getOutputStream process) true)]
      (loop [round 0]
        (assert (< round 20) "Cross-runtime sync did not converge")
        (let [message (r/generate-sync-message! state)]
          (PrintWriter/.println writer (if message (Base64$Encoder/.encodeToString encoder message) "-"))
          (let [response (BufferedReader/.readLine reader)]
            (assert response "JS sync process exited unexpectedly")
            (when-not (= "-" response) (r/receive-sync-message! state (Base64$Decoder/.decode decoder response)))
            (when (or message (not= "-" response)) (recur (inc round))))))
      (PrintWriter/.println writer "save")
      (let [other (r/load (Base64$Decoder/.decode decoder (BufferedReader/.readLine reader)))]
        (assert (= (set (r/heads doc)) (set (r/heads other))))))
    (assert (= {"fromClj" 42 "fromJS" "over sync"} (i/plain-data (r/hydrate doc))))
    (finally (Process/.destroy process))))


(let [doc (r/create)
      body (r/with-change [tx doc]
             (let [body (r/put! tx "body" (r/text-value))]
               (r/splice-text! tx body 0 0 "Hello😀")
               (r/split-block! tx body 0 (i/from-clj {"type" "paragraph" "parents" []}))
               (r/mark! tx body 1 6 "strong" true)
               (r/put! tx "linked" (r/text-value [(r/text-span "link" {"link" "url" "strong" true})])
                 {:default-expand :both :per-mark-expand {"link" :none}})
               body))]
  (r/with-change [tx doc] (r/put! tx "endCursor" (r/cursor body :end)))
  (with-open [out (io/output-stream "target/interop/rich-clojure.automerge")]
    (OutputStream/.write out ^bytes (r/bytes (r/save doc))))
  (let [{:keys [exit out err]} (shell/sh "node" "script/interop.cjs" "rich-text")]
    (assert (zero? exit) (str out err))
    (print out))
  (let [loaded (r/load (r/saved-document (Files/readAllBytes (File/.toPath (io/file "target/interop/rich-javascript.automerge")))))
        base (r/heads doc)]
    (r/apply-changes! doc (:changes (r/capture-delta loaded base)))
    (let [[first-block :as blocks] (filterv :object-id (r/span-index body {:include-block-values? true}))]
      (assert (= 2 (count blocks)))
      (assert (= "heading" (get (i/plain-data (:value first-block)) "type")))
      (assert (= (:object-id first-block) (r/object-id (r/block-at body 0)))))
    (assert (seq (r/diff doc base)))
    (assert (= (r/size body) (r/cursor-position body (r/get doc "jsEndCursor"))))
    (r/with-change [tx doc]
      (r/put! tx (r/get (r/block-at body 0) "attrs") "level" 3)
      (r/join-block! tx body (:index (last (filter #(= :block (:type %)) (r/span-index body))))))
    (with-open [out (io/output-stream "target/interop/rich-final.automerge")]
      (OutputStream/.write out ^bytes (r/bytes doc)))
    (let [{:keys [exit out err]} (shell/sh "node" "script/interop.cjs" "rich-check")]
      (assert (zero? exit) (str out err)))))


(let [{:keys [exit err]} (shell/sh "node" "script/interop.cjs" "reconciliation")]
  (assert (zero? exit) err)
  (let [doc (r/load (Files/readAllBytes (File/.toPath (io/file "target/interop/reconciliation-js.automerge"))))
        body (r/get doc "body")
        outline (r/get doc "outline")
        marker (r/block-at outline 0)
        desired (-> (i/spans->clj (r/spans outline))
                  (update-in [0 :value "parents"] pop)
                  (assoc-in [0 :value "attrs" "level"] 3))]
    (assert (= (r/text-value "paragraph") (get-in desired [0 :value "type"])))
    (assert (= {"strong" true} (r/marks-at (r/get doc "unicode") 3)))
    (assert (= {} (r/marks-at (r/get doc "unicode") 4)))
    (r/with-change [tx doc]
      (r/update-spans! tx outline (i/clj->spans desired))
      (r/update-spans! tx body (conj (r/spans body) (r/text-span "!")) {:default-expand :none}))
    (assert (= (r/object-id marker) (r/object-id (r/block-at outline 0))))
    (assert (= desired (i/spans->clj (r/spans outline))))
    (with-open [out (io/output-stream "target/interop/reconciliation-jvm.automerge")]
      (OutputStream/.write out ^bytes (r/bytes doc))))
  (let [{:keys [exit err]} (shell/sh "node" "script/interop.cjs" "reconciliation-check")]
    (assert (zero? exit) err)))


(let [author (byte-array [10 -1])
      doc (r/create (r/map-value {"rate" 12}) {:author author})
      first-heads (r/heads doc)]
  (r/with-change [tx doc] (r/put! tx "rate" 14))
  (r/mask-author! doc author first-heads)
  (with-open [out (io/output-stream "target/interop/view-clojure.automerge")]
    (OutputStream/.write out ^bytes (r/bytes doc)))
  (let [{:keys [heads write-frontier] :as point} (r/capture-observation doc)
        [[id [limit]]] (seq write-frontier)
        {:keys [exit err]} (shell/sh "node" "script/interop.cjs" "view-point" (first heads) id limit (r/actor-id doc))]
    (assert (zero? exit) err)
    (let [loaded (r/load (Files/readAllBytes (File/.toPath (io/file "target/interop/view-javascript.automerge"))))]
      (assert (= 14 (r/get loaded "rate")))
      (assert (= point (r/capture-observation loaded point)))
      (assert (= 12 (r/get (r/fork loaded point) "rate")))
      (assert (true? (r/get loaded "reviewed")))
      (r/mask-author! loaded (byte-array [2]) [])
      (assert (= [2] (vec (r/author-for-actor loaded "AB12"))))
      (assert (= [10 -1] (vec (r/author-for-actor loaded (r/actor-id doc)))))
      (assert (nil? (r/get loaded "reviewed"))))))


(println "Clojure ↔ Automerge 3.6.0 document, view point, rich-text, reconciliation and sync interoperability passed.")
(shutdown-agents)
