(ns co.multiply.rattrapante-values-test
  (:require [clojure.test :refer [deftest is]]
    [co.multiply.rattrapante :as r]
    [co.multiply.rattrapante.input :as input]
    [co.multiply.rattrapante.interop :as i])
  (:import [java.time Instant]))


(defn- sample-spans
  []
  (i/clj->spans
    [{:type :block :value {"type" (r/text-value "heading")
                           "parents" [(r/text-value "blockquote") (r/text-value "unordered-list-item")]
                           "attrs" {"level" 2 "id" "a"}}}
     {:type :text :value "Hi 😀" :marks {"strong" true "link" "url"}}
     {:type :text :value "!" :marks {}}]))


(deftest detached-values
  (let [data (byte-array [0 -1 42])
        rich (r/text-value (sample-spans))
        value (i/from-clj {"map" {} "list" [] "nil" nil "bool" true "text" rich "scalar" "Hi 😀"
                           "scalars" [data Long/MIN_VALUE Long/MAX_VALUE 1.25 (r/uint 18446744073709551615N)
                                      (r/counter -3) (Instant/ofEpochMilli -10)]})
        view (i/to-clj value)
        binary (get-in view ["scalars" 0])
        copy (r/bytes binary)]
    (aset data 0 (byte 9))
    (aset copy 0 (byte 8))
    (is (= [0 -1 42] (vec (r/bytes binary))))
    (is (= binary (r/binary (byte-array [0 -1 42]))))
    (is (= value (i/from-clj view)))
    (is (= (hash value) (hash (i/from-clj view))))
    (is (= rich (get view "text")))
    (is (nil? (meta (r/spans (r/text-value (with-meta (sample-spans) {:owner :caller}))))))
    (is (= rich (r/get value "text")))
    (is (= binary (r/get-in value ["scalars" 0])))
    (is (= (count view) (r/size value)))
    (is (= (set (keys view)) (set (r/keys value))))
    (is (= 7 (r/size rich)))
    (is (= :absent (r/get value "missing" :absent)))
    (is (nil? (r/get value "nil" :absent)))
    (is (= "\uFFFCHi 😀!" (r/text rich)))
    (is (= "Hi 😀" (get view "scalar")))
    (is (= (r/text rich) (get (i/plain-data value) "text")))
    (is (not= (r/counter 1) (r/uint 1)))
    (is (not= (r/text-value "a") "a"))
    (is (not= (r/text-value) (r/list-value)))
    (doseq [x [value rich binary (r/counter 0) (r/uint 0) (first (sample-spans))]]
      (is (not (or (map? x) (vector? x) (seqable? x) (instance? clojure.lang.ILookup x)))))
    (let [doc (r/create value)]
      (is (= value (r/hydrate doc) (r/hydrate (r/load (r/save doc)))))
      (is (= 1 (count (r/changes-since doc []))))
      (is (= (sample-spans) (r/spans (r/get doc "text"))))
      (is (= [0 1 6] (mapv :index (r/span-index (r/get doc "text")))))
      (is (= (r/map-value) (r/hydrate (r/create))))
      (is (r/map-ref? (r/root doc)))
      (is (r/list-ref? (r/get doc "list")))
      (is (r/text-ref? (r/get doc "text")))
      (is (= :string (r/value-type (r/get doc "scalar")))))))


(defn- error-path
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:path (ex-data e)))))


(deftest invalid-values
  (let [invalid (String/new (char-array [(char 0xD800)]))
        ref (r/root (r/create))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"object-type" (r/value-type ref)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"hydrate" (i/to-clj ref)))
    (doseq [x [ref (r/create) #{1} '(1) :keyword 9223372036854775808N invalid]]
      (is (= ["k" 0] (error-path #(i/from-clj {"k" [x]})))))
    (is (= ["a" :bad] (error-path #(i/from-clj {"a" {:bad 1}}))))
    (is (= [0 :value "a" 0] (error-path #(i/clj->spans [{:type :block :value {"a" [ref]}}]))))
    (is (= [0 :marks "m"] (error-path #(i/clj->spans [{:type :text :value "x" :marks {"m" {}}}]))))
    (is (thrown? Exception (r/text-value invalid)))
    (is (thrown? Exception (r/list-value [{}])))
    (is (thrown? Exception (r/create {"k" 1})))
    (is (thrown? Exception (i/clj->spans [{:type :text :value "x" :index 0}])))
    (is (thrown? Exception (i/clj->spans [{:type :block :value ["not-a-map"]}])))
    (is (thrown? Exception (r/text-span "x" {"strong" nil})))
    (is (thrown? Exception (r/text-value [{:type :text :value "x"}])))))


(deftest text-content-equality
  (let [m {"strong" true}
        marker (r/block-span (r/map-value))
        split [(r/text-span "a") (r/text-span "") (r/text-span "b")
               (r/text-span "c" m) (r/text-span "d" m) marker (r/text-span "e" m)]
        joined [(r/text-span "ab") (r/text-span "cd" m) marker (r/text-span "e" m)]
        value (r/text-value split)
        doc (r/create (r/map-value {"body" value}))
        body (r/get doc "body")
        before (r/heads doc)]
    (is (= (r/text-value) (r/text-value [(r/text-span "")])))
    (is (= (r/text-value "ab") (r/text-value [(r/text-span "a") (r/text-span "b")])))
    (is (= joined (r/spans value)))
    (is (= value (r/text-value joined) (r/hydrate body)))
    (is (= (hash value) (hash (r/text-value joined))))
    (is (not= (r/text-value) (r/text-value [(r/text-span "" m)])))
    (r/with-change [tx doc] (r/update-spans! tx body split))
    (is (= before (r/heads doc)))))


(deftest malformed-native-input
  ;; Exercise the private decoder without exposing a native pointer to tests.
  (let [doc (r/create (r/map-value {"keep" 42}))
        before (r/heads doc)]
    (doseq [wire [[77 0 0 0 1]             ; truncated map
                  [77 0 0 0 0 42]          ; trailing data
                  [76 -1 -1 -1 -1]         ; impossible list length
                  [84 0 0 0 1 -1]          ; invalid UTF-8
                  [0]]]                    ; unknown type
      (with-redefs [input/tree (fn [_ _] [(byte-array wire) nil])]
        (r/with-change [tx doc]
          (is (thrown? clojure.lang.ExceptionInfo (r/update-object! tx doc (r/map-value)))))))
    (is (= before (r/heads doc)))
    (is (= 42 (r/get doc "keep")))))


(deftest invalid-span-input-leaves-the-transaction-usable
  (let [doc (r/create (r/map-value {"body" (r/text-value (sample-spans))}))
        body (r/get doc "body")
        before (r/span-index body {:include-block-values? true})
        valid (input/spans [(r/text-span "changed" {"bold" true})] {})]
    (r/with-change [tx doc]
      (doseq [wire [(butlast valid) (concat valid [0]) (cons 99 (rest valid))]]
        (with-redefs [input/spans (fn [_ _] (byte-array wire))]
          (is (thrown? clojure.lang.ExceptionInfo (r/update-spans! tx body [(r/text-span "changed")])))))
      (r/put! tx "ok" true))
    (is (true? (r/get doc "ok")))
    (is (= before (r/span-index body {:include-block-values? true})))))


(deftest root-reference-survives-rollback
  (let [doc (r/create (r/map-value {"n" 1}))
        roots (atom nil)]
    (is (thrown? Exception
          (r/with-change [tx doc]
            (r/put! tx "n" 2)
            (reset! roots [(r/root tx) (r/root doc) (r/resolve-object tx "_root")])
            (throw (ex-info "abort" {})))))
    (is (= [1 1 1] (mapv #(r/get % "n") @roots)))
    (r/with-change [tx doc] (r/put! tx (first @roots) "n" 3))
    (is (= 3 (r/get doc "n")))
    (is (thrown? Exception (r/with-change [tx (r/fork doc)] (r/put! tx (first @roots) "n" 4))))))


(deftest composite-writes-and-rollback
  (let [doc (r/create)
        value (i/from-clj {"v" [(r/text-value (sample-spans)) (r/uint 9)]})
        refs (atom [])
        xs (r/with-change [tx doc] (r/put! tx "items" (r/list-value)))
        before (r/heads doc)]
    (is (thrown? Exception
          (r/with-change [tx doc]
            (let [child (r/insert! tx xs 0 value)]
              (reset! refs [(r/root tx) child (r/get-in child ["v" 0])])
              (is (= value (r/hydrate child)))
              (throw (ex-info "abort" {}))))))
    (is (= before (r/heads doc)))
    (is (zero? (r/size xs)))
    (let [child (r/with-change [tx doc] (r/insert! tx xs 0 value))
          other (r/with-change [tx doc] (r/put! tx xs 0 value))]
      (is (= value (r/hydrate other)))
      (is (not= (r/object-id child) (r/object-id other)))
      (is (= (r/object-id other) (r/object-id (r/get xs 0))))
      (is (= 3 (count @refs)))
      (is (= (r/hydrate doc) (r/hydrate (first @refs))))
      (doseq [ref (rest @refs)]
        (is (thrown? Exception (r/hydrate ref)))
        (is (thrown? Exception (r/root ref)))
        (is (thrown? Exception (r/resolve-object ref "_root")))))
    (is (thrown? Exception (r/with-change [tx (r/fork doc)] (r/insert! tx xs 0 value))))))


(deftest update-object-retains-identity
  (let [doc (r/create (i/from-clj {"items" [{"title" (r/text-value "old")} 2 3] "remove" true}))
        xs (r/get doc "items")
        child (r/get xs 0)
        title (r/get child "title")
        desired (i/from-clj {"items" [{"title" (r/text-value "new 😀")}] "add" nil})]
    (r/with-change [tx doc] (r/update-object! tx doc desired))
    (is (= desired (r/hydrate doc)))
    (is (= "new 😀" (r/text title)))
    (is (= (r/object-id child) (r/object-id (r/get xs 0))))
    (is (= (r/object-id xs) (r/object-id (r/get doc "items"))))
    (is (= :absent (r/get doc "remove" :absent)))
    (is (nil? (r/get doc "add" :absent)))
    (let [before (r/heads doc)]
      (r/with-change [tx doc]
        (r/update-object! tx (r/root tx) desired)
        (is (thrown? Exception (r/update-object! tx xs (r/map-value)))))
      (is (= before (r/heads doc))))
    (doseq [desired [[1 2 3] [2 3 4] [0] [] [1]]]
      (r/with-change [tx doc] (r/update-object! tx xs (i/from-clj desired)))
      (is (= desired (i/to-clj (r/hydrate xs)))))))


(deftest reconcile-map-and-list-value-transitions
  ;; Exercise the same replacement as a map field and as the surviving
  ;; element of a shortened list. Use typed equality to catch flattening.
  (let [values [nil false 0 2.5 "abc" (r/text-value "abc") (r/text-value "a😀b")
                (r/uint 2) (r/counter -1) (r/binary (byte-array [0 -1]))
                (r/map-value {"child" true}) (r/list-value [true])]]
    (doseq [old values new values]
      (let [doc (r/create (i/from-clj {"field" old "items" [old 1 2]}))
            desired (i/from-clj {"field" new "items" [new]})]
        (r/with-change [tx doc] (r/update-object! tx doc desired))
        (is (= desired (r/hydrate doc)) (str "Replacing " old " with " new))))))


(deftest update-blocks-and-annotations
  (let [doc (r/create (r/map-value {"body" (r/text-value (sample-spans))}))
        body (r/get doc "body")
        block (r/block-at body 0)
        parent (r/get-in block ["parents" 0])
        original (r/spans body)
        desired (-> (i/spans->clj original)
                  (assoc-in [0 :value "attrs"] {"level" 3})
                  (update-in [0 :value "parents"] pop)
                  (update-in [1 :marks] dissoc "link")
                  i/clj->spans)]
    (is (= original (i/clj->spans (i/spans->clj original))))
    (r/with-change [tx doc] (r/update-spans! tx body desired))
    (is (= desired (r/spans body)))
    (is (= (r/object-id block) (r/object-id (r/block-at body 0))))
    (is (= (r/object-id parent) (r/object-id (r/get-in block ["parents" 0]))))
    (is (= "blockquote" (r/text parent)))
    (is (= (sample-spans) original))
    (is (= {"level" 3} (i/to-clj (r/hydrate (r/get block "attrs")))))
    (let [before (r/heads doc)]
      (r/with-change [tx doc]
        (r/update-spans! tx body desired)
        (is (thrown? Exception (r/update-spans! tx body [] {:default-expand :bad})))
        (is (thrown? Exception (r/update-spans! tx body [] {:per-mark-expand {:bad :none}})))
        (is (thrown? Exception (r/update-spans! tx body [] {:typo :after})))
        (is (thrown? Exception (r/update-spans! tx block [])))
        (is (thrown? Exception (r/update-object! tx doc (r/map-value))))
        (is (thrown? Exception (r/update-object! tx block (r/map-value {"v" (r/text-value desired)})))))
      (is (= before (r/heads doc))))
    (is (thrown? Exception
          (r/with-change [tx doc]
            (r/update-spans! tx body [])
            (throw (ex-info "abort" {})))))
    (is (= desired (r/spans body)))))


(deftest unchanged-overlap-preserves-subsequent-typing
  (doseq [append? [true false] index [2 4]]
    (let [doc (r/create (r/map-value {"body" (r/text-value "abcdef")}))
          body (r/get doc "body")]
      (r/with-change [tx doc]
        (r/mark! tx body 0 6 "bold" true :none)
        (r/mark! tx body 2 4 "italic" true :none))
      (let [before (r/heads doc)
            desired (cond-> (r/spans body) append? (conj (r/text-span "!")))]
        (r/with-change [tx doc]
          (r/update-spans! tx body desired {:default-expand :none}))
        (is (= desired (r/spans body)))
        (let [changes (r/changes-since doc before)]
          (is (= (if append? 1 0) (count changes)))
          (when append?
            (let [{:keys [start-op max-op]} (r/change-info (first changes))]
              (is (= start-op max-op) "Only the appended character should produce an operation"))))
        (r/with-change [tx doc] (r/splice-text! tx body index 0 "X"))
        (is (= {"bold" true}
               (->> (i/spans->clj (r/spans body))
                 (some #(when (String/.contains ^String (:value %) "X") (:marks %))))))))))


(deftest expansion-policy
  (doseq [[mode left right] [[:before true false] [:after false true] [:both true true] [:none false false] [nil false true]]]
    (let [doc (r/create)
          body (r/with-change [tx doc]
                 (let [body (r/put! tx "body" (r/text-value))]
                   (r/update-spans! tx body [(r/text-span "ab" {"strong" true "link" true})]
                     (cond-> {:per-mark-expand {"link" :none}} mode (assoc :default-expand mode)))
                   (r/splice-text! tx body 2 0 "R")
                   (r/splice-text! tx body 0 0 "L")
                   body))]
      (is (= {"link" [1 3] "strong" [(if left 0 1) (if right 4 3)]}
             (into {} (map (fn [{:keys [start end name]}] [name [start end]])) (r/marks body)))))))


(deftest recursive-expansion-options
  (let [opts {:default-expand :both :per-mark-expand {"link" :none}}
        label (r/text-value [(r/text-span "ab" {"strong" true "link" "url"})])
        tree (i/from-clj {"nested" [label]})
        doc (r/create tree opts)
        texts (r/with-change [tx doc]
                (let [xs (r/put! tx "items" (r/list-value))
                      note (r/put! tx "note" (r/map-value))
                      body (r/put! tx "body" (r/text-value))]
                  [(r/get-in doc ["nested" 0])
                   (r/put! tx "root" label opts)
                   (r/put! tx note "title" label opts)
                   (r/get-in (r/insert! tx xs 0 tree opts) ["nested" 0])
                   (r/get-in (r/split-block! tx body 0 tree opts) ["nested" 0])]))]
    (r/with-change [tx doc]
      (doseq [text texts]
        (r/splice-text! tx text 2 0 "R")
        (r/splice-text! tx text 0 0 "L")))
    (doseq [text texts]
      (is (= [(r/text-span "L" {"strong" true})
              (r/text-span "ab" {"strong" true "link" "url"})
              (r/text-span "R" {"strong" true})]
             (r/spans text))))
    (let [before (r/heads doc)]
      (doseq [bad [{:typo :after} {:default-expand :bad} {:per-mark-expand {"link" nil}} nil]]
        (is (thrown? Exception (r/create tree bad)))
        (r/with-change [tx doc]
          (is (thrown? Exception (r/put! tx "root" label bad)))
          (is (thrown? Exception (r/insert! tx (r/get tx "items") 0 tree bad)))
          (is (thrown? Exception (r/replace-block! tx (r/get tx "body") 0 (r/map-value) bad)))))
      (is (= before (r/heads doc))))))


(def ^:private paragraph
  (i/from-clj {"type" "paragraph" "parents" [] "attrs" {}}))


(defn- paragraphs
  [& lines]
  (into [] (mapcat #(vector (r/block-span paragraph) (r/text-span %))) lines))


(defn- marker-ids
  [body]
  (into [] (keep :object-id) (r/span-index body)))


(deftest marks-at-uses-utf16-offsets
  (let [doc (r/create (r/map-value {"body" (r/text-value (paragraphs "a😀bc" "😀de"))}))
        body (r/get doc "body")
        before (r/heads doc)
        expected {"id" (r/uint 18446744073709551615N) "flag" false
                  "when" (Instant/ofEpochMilli -123) "data" (r/binary (byte-array [0 -1]))}]
    ;; U+FFFC at 0 and 6. The emoji at 2 and 7 each occupy two units.
    (r/with-change [tx doc]
      (doseq [[k v] expected] (r/mark! tx body 2 5 k v))
      (r/mark! tx body 9 10 "em" true))
    (is (= (set (r/marks body)) (set (mapcat :marks (r/diff doc before)))))
    (doseq [text [body (r/get (r/load (r/save doc)) "body")]]
      (is (= [0 1 2 5 6 7 9 10] (mapv :index (r/span-index text))))
      (is (= expected (:marks (nth (r/span-index text) 2))))
      (is (= [{} {} expected expected {} {} {} {"em" true} {} {}]
             (mapv #(r/marks-at text %) [0 1 2 4 5 6 7 9 10 11])))
      (is (thrown? Exception (r/marks-at text 3)))
      (is (thrown? Exception (r/marks-at text 8))))))


(deftest value-diff-does-not-track-paragraph-identity
  ;; Characterize this pin. A future native diff may choose different alignments.
  (doseq [[initial desired alignment]
          [[["One" "Two"] ["Zero" "One" "Two"] [:a :new :b]]
           [["One" "Two"] ["Two"] [:a]]
           [["Red fox" "jumps"] ["Red" "fox jumps"] [:a :new]]]]
    (let [doc (r/create (r/map-value {"body" (r/text-value (apply paragraphs initial))}))
          body (r/get doc "body")
          original (zipmap (marker-ids body) [:a :b])
          proposed (apply paragraphs desired)]
      (r/with-change [tx doc] (r/update-spans! tx body proposed))
      (is (= proposed (r/spans body)))
      (is (= alignment (mapv #(get original % :new) (marker-ids body)))))))


(deftest targeted-edits-keep-concurrent-annotations-on-their-paragraphs
  (let [doc (r/create (r/map-value {"body" (r/text-value (paragraphs "One" "Two"))}))
        body (r/get doc "body")
        [one two] (marker-ids body)
        agent (r/fork doc)
        target (r/resolve-object agent (r/object-id body))
        zero (r/with-change [tx agent]
               (let [marker (r/split-block! tx target 0 paragraph)]
                 (r/splice-text! tx target 1 0 "Zero")
                 (r/object-id marker)))]
    (r/with-change [tx doc]
      (doseq [[id note] [[one "on One"] [two "on Two"]]]
        (r/put! tx (r/get (r/resolve-object tx id) "attrs") "note" note)))
    (r/merge! doc agent)
    (let [read-blocks (fn []
                        (mapv (fn [[block run]]
                                [(:object-id block) (:value run) (r/get-in (:value block) ["attrs" "note"])])
                          (partition 2 (r/span-index body {:include-block-values? true}))))]
      (is (= [[zero "Zero" nil] [one "One" "on One"] [two "Two" "on Two"]] (read-blocks)))
      (r/with-change [tx agent]
        (r/splice-text! tx target 6 3 "")
        (r/join-block! tx target 5))
      (r/merge! doc agent)
      (is (= [[zero "Zero" nil] [two "Two" "on Two"]] (read-blocks)))
      (is (= one (r/object-id (r/resolve-object doc one))) "Resolution alone cannot establish membership"))))


(deftest initialized-marker-snapshot-and-guards
  (let [doc (r/create (r/map-value {"body" (r/text-value "😀")}))
        body (r/get doc "body")
        embed (i/from-clj {"type" "mention" "isEmbed" true "parents" [] "attrs" {"user" "alice"}})
        marker (r/with-change [tx doc] (r/split-block! tx body 2 embed))
        id (r/object-id marker)
        index (r/span-index body {:include-block-values? true})
        before (r/heads doc)]
    (is (= [{:type :text :index 0 :value "😀" :marks {}}
            {:type :block :index 2 :object-id id :value embed}] index))
    (is (= (dissoc (last index) :value) (last (r/span-index body))))
    (is (= embed (r/hydrate marker)))
    (is (= (r/hydrate doc) (r/hydrate (r/load (r/save doc)))))
    (doseq [bad [nil {:include-block-values? 1} {:include-values true}]]
      (is (thrown? Exception (r/span-index body bad))))
    (r/with-change [tx doc]
      (doseq [bad [nil {} (r/list-value) marker]]
        (is (thrown? Exception (r/split-block! tx body 0 bad))))
      (is (thrown? Exception (r/split-block! tx body 1 paragraph)))
      (is (thrown? Exception (r/replace-block! tx body 0 paragraph)))
      (with-redefs [input/tree (fn [& _] [(byte-array [77 0 0]) nil])]
        (is (thrown? Exception (r/replace-block! tx body 2 paragraph)))
        (is (thrown? Exception (r/split-block! tx body 2 paragraph)))))
    (is (= before (r/heads doc)))
    (let [fresh (r/with-change [tx doc] (r/replace-block! tx body 2 paragraph))]
      (is (not= id (r/object-id fresh)))
      (is (= paragraph (r/hydrate (r/block-at body 2))))
      (is (= embed (:value (last index)))))))


(deftest initialized-replacement-rollback-and-later-typing
  (let [doc (r/create (r/map-value {"body" (r/text-value (paragraphs "One" "Two"))}))
        body (r/get doc "body")
        before (r/heads doc)
        [old next-id :as original] (marker-ids body)
        caption (r/text-value [(r/text-span "link" {"link" "url" "strong" true})])
        block (i/from-clj {"attrs" {"caption" caption}})
        replace! #(r/replace-block! % body 0 block {:default-expand :both :per-mark-expand {"link" :none}})
        escaped (atom nil)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"abort"
          (r/with-change [tx doc]
            (let [marker (replace! tx)]
              (reset! escaped [marker (r/get-in marker ["attrs" "caption"])])
              (throw (ex-info "abort" {}))))))
    (is (= before (r/heads doc)))
    (is (= original (marker-ids body)))
    (is (= paragraph (r/hydrate (r/block-at body 0))))
    (let [fresh (r/with-change [tx doc] (replace! tx))
          peer (r/load (r/save doc))
          text (r/get peer "body")
          label (r/get-in (r/block-at text 0) ["attrs" "caption"])]
      (doseq [ref @escaped] (is (thrown? Exception (r/hydrate ref))))
      (is (not= old (r/object-id fresh)))
      (is (= [(r/object-id fresh) next-id] (marker-ids text)))
      (r/with-change [tx peer] (r/splice-text! tx label 4 0 "!"))
      (is (= [(r/text-span "link" {"link" "url" "strong" true})
              (r/text-span "!" {"strong" true})]
             (r/spans label))))))


(deftest atomic-index-reads
  (let [doc (r/create (r/map-value {"body" (r/text-value [(r/block-span paragraph)])}))
        body (r/get doc "body")
        write! (fn []
                 (r/with-change [tx doc]
                   (let [marker (r/replace-block! tx body 0 paragraph)]
                     (r/put! tx marker "id" (r/object-id marker)))))
        read! (fn []
                (let [{:keys [object-id value]} (first (r/span-index body {:include-block-values? true}))]
                  (= object-id (r/get value "id"))))]
    (write!)
    (let [writer (future (dotimes [_ 40] (write!)))]
      (is (every? true? (repeatedly 50 read!)))
      (is (not= :timeout (deref writer 10000 :timeout))))))


(deftest reconcile-content-on-a-historical-fork
  (let [doc (r/create (r/map-value {"body" (r/text-value (sample-spans))}))
        body (r/get doc "body")
        base (r/heads doc)
        agent (r/fork doc base)
        ai-body (r/resolve-object agent (r/object-id body))
        proposed (-> (i/spans->clj (r/spans ai-body))
                   (assoc-in [0 :value "attrs" "level"] 1)
                   (assoc-in [2 :value] "!!")
                   i/clj->spans)]
    (r/with-change [tx doc] (r/splice-text! tx body 1 0 "Human: "))
    (r/with-change [tx agent] (r/update-spans! tx ai-body proposed))
    (let [peer (r/fork doc)]
      (r/merge! doc agent)
      (r/apply-changes! peer (:changes (r/capture-delta agent base)))
      (is (= "\uFFFCHuman: Hi 😀!!" (r/text body)))
      (is (= 1 (r/get-in (r/block-at body 0) ["attrs" "level"])))
      (is (= (set (r/heads doc)) (set (r/heads peer))))
      (is (= (r/hydrate doc) (r/hydrate peer) (r/hydrate (r/load (r/save peer))))))))


(deftest span-updates-delete-whole-graphemes
  (doseq [unit ["😀" "e\u0301" "👩‍💻" "🇸🇪" "👨‍👩‍👧" "\r\n"]
          replacement [[] [(r/text-span "Z")] [(r/block-span (r/map-value))]]]
    (let [doc (r/create (r/map-value {"body" (r/text-value (str "a" unit "b"))}))
          body (r/get doc "body")
          desired (into [(r/text-span "a")] (conj replacement (r/text-span "b")))]
      (r/with-change [tx doc] (r/update-spans! tx body desired))
      (is (= (r/text (r/text-value desired)) (r/text body))))))


(deftest conflicts-and-nested-text
  (let [doc (r/create (r/map-value {"v" 0}))
        peer (r/fork doc)]
    (r/with-change [tx doc] (r/put! tx "v" 1))
    (r/with-change [tx peer] (r/put! tx "v" 2))
    (r/merge! doc peer)
    (is (= 2 (count (r/conflicts doc "v"))))
    (r/with-change [tx doc] (r/update-object! tx doc (r/hydrate doc)))
    (is (empty? (r/conflicts doc "v"))))
  (let [doc (r/create)
        text (r/with-change [tx doc]
               (let [body (r/put! tx "body" (r/text-value))
                     block (r/split-block! tx body 0)]
                 (r/put! tx block "caption" (r/text-value [(r/text-span "x" {"em" true})]))
                 body))
        before (r/heads doc)]
    (is (= {"em" true} (-> (r/spans text) i/spans->clj first :value (get "caption") r/spans first r/span-data :marks)))
    (r/with-change [tx doc]
      (is (thrown? Exception (r/update-spans! tx text [])))
      (is (thrown? Exception (r/put! tx "another" (r/hydrate text)))))
    (is (= before (r/heads doc)))))


(deftest atomic-reference-reads
  (let [doc (r/create (i/from-clj {"pair" [0 0]}))
        pair (r/get doc "pair")
        writer (future
                 (dotimes [i 50]
                   (r/with-change [tx doc]
                     (r/put! tx pair 0 i)
                     (r/put! tx pair 1 i))))]
    (is (every? true? (repeatedly 50 #(apply = (i/to-clj (r/hydrate pair))))))
    (is (not= :timeout (deref writer 10000 :timeout)))
    (is (= [49 49] (i/to-clj (r/hydrate pair))))))
