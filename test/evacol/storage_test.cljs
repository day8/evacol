(ns evacol.storage-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.storage :as s]))

(defn- add-all [spec rows]
  (s/apply-delta (s/empty-table spec) (into {} (map #(vector % 1)) rows)))

(defn- expected-index
  "One entity is a bare ID, several are a set, and none leaves no entry."
  [rows]
  (reduce-kv (fn [m v es] (assoc m v (if (= 1 (count es)) (first es) es)))
             {}
             (reduce (fn [m [e v]] (update m v (fnil conj #{}) e)) {} rows)))

(defn- load-all [spec rows]
  (s/load-table (s/empty-table spec) (to-array rows)))

(defn- seek-value
  "The IDs carrying v, as a set: the entities of the rows that seek-rows
   gives, through the reverse index or a scan."
  [t v]
  (into #{} (map first) (s/seek-rows t v)))

(defn- entity-ids
  "Entity IDs in ascending order, one for each entity however many values it has."
  [t]
  (s/select-ids t nil nil))

(defn- shared-blocks
  "How many blocks two tables have in common. retained-info counts a block
   once, however many of the tables hold it."
  [a b]
  (- (+ (:blocks (s/table-info a)) (:blocks (s/table-info b)))
     (:blocks (s/retained-info [a b]))))

(deftest round-trip-columns
  (doseq [[kind width values]
          [[:boolean 1 [false true]]
           [:ref 4 [4294967295 1]]
           [:int 4 [-2147483648 0 2147483647]]
           [:long 8 [-9007199254740991 0 9007199254740991]]
           [:double 8 [-0.25 1.25 8.5]]
           [:string 1 ["" "東京" "字" "東京"]]
           [:keyword 1 [:credit :order/id :credit]]
           [:any 1 [false 0 :yes [:ok 2] {:n 1} #{:ok} {:n 1}]]]
          index? [true false]]
    (testing (str kind ", indexed " index?)
      (let [rows (mapv vector (range 1 (inc (count values))) values)
            table (add-all {:type kind :index? index?} (reverse rows))
            info (s/table-info table)]
        (is (= rows (vec (s/entries table))))
        (is (= rows (seq (s/entries table))))
        (is (= index? (:indexed? info)))
        (is (= (* (count rows) width) (:bytes info)))
        (is (empty? (s/lookup table 4294967295)))
        (is (empty? (seek-value table ::absent)))
        (is (empty? (s/seek-rows table ::absent)))
        (doseq [[e v] rows]
          (is (= #{v} (s/lookup table e)))
          (is (= (into #{} (comp (filter #(= v (second %))) (map first)) rows)
                 (seek-value table v)))
          (is (= (filter #(= v (second %)) rows) (sort (s/seek-rows table v))))
          (is (= (filter #(not= v (second %)) rows)
                 (seq (s/scan table 'not= v)))))))))

(deftest dictionary-code-width
  (doseq [[n width] [[256 1] [257 2]]]
    (let [rows (mapv #(vector % (str "name-" (mod % n))) (range 1 (+ 2 n)))
          t (add-all {:type :string} rows)]
      (is (= rows (vec (s/entries t))))
      (is (= (* (inc n) width) (:bytes (s/table-info t)))))))

(deftest snapshot-sharing
  (let [base (add-all {:type :int :block-size 4 :index? true}
                      (map #(vector % %) (range 1 17)))
        left (s/apply-delta base {[7 7] -1 [7 700] 1})
        right (s/apply-delta base {[7 7] -1 [7 701] 1})
        removed (s/apply-delta left {[5 5] -1 [6 6] -1 [7 700] -1 [8 8] -1})]
    (is (identical? base (s/apply-delta base {})))
    (is (= 4 (:blocks (s/table-info base))))
    (is (= (hash (:blocks base)) (hash (:blocks base))))
    (is (= 3 (shared-blocks base left) (shared-blocks left right)
           (shared-blocks base removed)))
    (is (= [#{7} #{700} #{701} #{}] (mapv #(s/lookup % 7) [base left right removed])))
    (is (= #{7} (seek-value base 7)))
    (is (empty? (seek-value left 7)))
    (is (= #{7} (seek-value left 700)))
    (is (empty? (seek-value removed 700)))
    (is (= 12 (:rows (s/table-info removed))))
    (is (= 48 (:bytes (s/table-info removed))))
    (is (= [1 2 3 4 9 10 11 12 13 14 15 16] (vec (entity-ids removed))))))

(deftest block-offset-boundaries
  (doseq [[a b width] [[1 256 1] [1 257 2] [1 65536 2] [1 65537 4] [4294901760 4294967295 2]
                       [4294901759 4294967295 4] [1 4294967295 4]]]
    (let [rows [[a 1] [b 2]]
          t (add-all {:type :int} rows)]
      (is (= (* 2 (+ width 4)) (:bytes (s/table-info t))))
      (is (= rows (vec (s/entries t))))
      (is (= [a b] (vec (entity-ids t)) (vec (s/select-ids t '> 0))))
      (is (= 2 (s/lookup-one t b)))
      (is (nil? (s/lookup-one t (dec b))))
      (is (= {2 1} (s/selected-counts t (js/Uint32Array. #js [b]))))))
  (let [initial (add-all {:type :int} [[500 1] [66035 2]])
        wide (s/apply-delta initial {[499 3] 1})
        child (s/apply-delta wide {[499 3] -1})
        moved (s/apply-delta child {[500 1] -1 [63000 7] 1})]
    (is (= [12 24 12 12] (mapv :bytes [initial wide child moved])))
    (is (= [[63000 7] [66035 2]] (vec (s/entries moved))))
    (is (= [[499 3] [500 1] [66035 2]] (vec (s/entries wide))))
    (is (= [[500 1] [66035 2]] (vec (s/entries child)) (vec (s/entries initial)))))
  ;; A duplicate and a gap cancel out when comparing the endpoints.
  (let [t (add-all {:type :int :many? true} [[100 1] [100 2] [102 3]])
        next (s/apply-delta t {[100 2] -1 [100 4] 1})]
    (is (= #{1 4} (s/lookup next 100)))
    (is (= #{} (s/lookup next 101)))
    (is (= [100 102] (vec (s/select-ids next '> 0))))))

(deftest deletion-and-repacking
  (let [base (add-all {:type :int} (mapv #(vector % %) (range 1 1025)))
        gap (s/apply-delta base {[19 19] -1})
        back (s/apply-delta gap {[19 19] 1})
        tail (s/apply-delta base {[512 512] -1})]
    (is (= [4096 5114 4096 4092] (mapv :bytes [base gap back tail])))
    (is (= 1 (shared-blocks base gap) (shared-blocks gap back)))
    (is (= 19 (s/lookup-one base 19) (s/lookup-one back 19)))
    (is (nil? (s/lookup-one gap 19)))
    (is (nil? (s/lookup-one base 100.5)))
    (is (nil? (s/lookup-one tail 512)))
    (is (= 513 (s/lookup-one tail 513))))
  (let [t (add-all {:type :int} [[4294967294 2] [4294967295 3]])]
    (is (= 8 (:bytes t)))
    (is (= [4294967294 4294967295] (vec (s/select-ids t '> 0))))))

(deftest small-edits-match-fresh-packing
  (doseq [[kind values] [[:int [0 -1 7 7 9 0]]
                         [:long [0 1 -9007199254740991 3 4 5]]
                         [:double [0 1.5 -9.25 3 4 5]]
                         [:boolean [true false false true true true]]
                         [:keyword [:a :b :a :b :c :b]]
                         [:string ["Aa" "BB" "Aa" "BB" "hi" "new"]]
                         [:string ["A" "B" "C" "D" "E" "F"]]
                         [:any [[:a] false [:a] {:b 2} "hi" false]]
                         [:ref [1 4294967295 1 4 5 6]]]
          ids [[1 2 3 4 5 6] [1 256 257 65536 65537 4294967295]]]
    (let [spec {:type kind :index? true :block-size 6}
          rows (mapv vector ids values)
          versions (vec (reductions #(s/apply-delta %1 {%2 1}) (s/empty-table spec) rows))
          full (peek versions)
          check (fn [t want]
                  (let [rebuilt (add-all spec want)]
                    (is (= (vec want) (vec (s/entries t))) (name kind))
                    (is (= (s/table-info rebuilt) (s/table-info t)))
                    (is (= (:index rebuilt) (:index t)))))]
      (doseq [[e v :as pair] rows]
        (let [child (s/apply-delta full {pair -1})]
          (check child (remove #{pair} rows))
          (is (= #{} (s/lookup child e)))
          (is (= #{v} (s/lookup full e)))
          (check (s/apply-delta child {pair 1}) rows)))
      (doseq [i (range 7)] (check (versions i) (take i rows))))))

(deftest an-append-can-share-the-full-block
  (let [rows (mapv #(vector % (str %)) (range 1 513))
        full (add-all {:type :string} rows)
        child (s/apply-delta full {[513 "x"] 1})]
    (is (= 1 (shared-blocks full child)))
    (is (= (conj rows [513 "x"]) (vec (s/entries child))))
    (is (= rows (vec (s/entries full)))))
  (let [t (add-all {:type :int :many? true} [[1 1] [1 2] [3 1] [4 1]])
        gap (s/apply-delta t {[4 1] -1})]
    (is (= #{1 2} (s/lookup gap 1)))
    (is (empty? (s/lookup gap 2)))
    (is (= [1 3] (vec (entity-ids gap))))))

(deftest many-valued-boundaries
  (let [targets (range 10 50)
        rows (concat [[7 1]] (map #(vector 9 %) targets) [[4294967295 50]])
        t (add-all {:type :ref :many? true :block-size 3} rows)
        changed (s/apply-delta t {[1 7] 1 [7 1] -1 [8 2] 1 [9 11] -1 [9 99] 1})
        empty-t (s/apply-delta t (zipmap rows (repeat -1)))]
    (is (= (set targets) (s/lookup t 9)))
    (is (= (conj (disj (set targets) 11) 99) (s/lookup changed 9)))
    (is (= [1 8 9 4294967295] (vec (entity-ids changed))))
    (is (= [1 7] (reduce (fn [_ row] (reduced row)) nil (s/entries changed))))
    (is (= #{50} (s/lookup t 4294967295)))
    (is (empty? (s/entries empty-t)))
    (is (= [0 0 0] ((juxt :rows :bytes :blocks) (s/table-info empty-t))))
    (is (= #{99} (s/lookup (s/apply-delta empty-t {[2 99] 1}) 2)))))

(deftest additions-beside-removals-in-other-blocks
  ;; Blocks that only gain rows keep all their old ones, exactly once.
  (doseq [index? [true false]]
    (let [rows (for [e (range 1 33) v [0 1]] [e v])
          t (add-all {:type :int :many? true :block-size 8 :index? index?} rows)
          gains [[2 5] [3 7] [3 8] [9 9] [20 9] [40 1]]
          losses [[20 0] [31 1]]
          child (s/apply-delta t (merge (zipmap gains (repeat 1)) (zipmap losses (repeat -1))))
          expected (reduce disj (into (set rows) gains) losses)
          entries (vec (s/entries child))]
      (is (= 8 (:blocks (s/table-info t))))
      (is (= expected (set entries)))
      (is (= (count expected) (count entries) (:rows (s/table-info child))))
      (is (= (sort (map first expected)) (map first entries)))
      (is (= [#{0 1 5} #{0 1 7 8} #{1 9} #{0}] (mapv #(s/lookup child %) [2 3 20 31])))
      (is (= #{1 3 9 10} (seek-value (s/apply-delta t {[1 7] 1 [3 7] 1 [9 7] 1 [10 7] 1}) 7)))
      (is (= (set rows) (set (s/entries t)))))))

(deftest a-block-keeps-the-other-rows-of-an-entity-that-loses-one
  ;; Only the rows of an entity that loses one are looked up in the delta.
  ;; Its other rows stay, and so does an equal value of another entity.
  (doseq [kind [:int :keyword :any]
          index? [true false]
          :let [value (fn [i] (case kind :int i :keyword (keyword (str "v" i)) :any [i]))
                rows (for [e (range 1 25) i [0 1 2]] [e (value i)])
                t (add-all {:type kind :many? true :block-size 6 :index? index?} rows)
                losses (map (fn [[e i]] [e (value i)]) [[2 1] [3 0] [3 2] [10 0] [10 1] [10 2] [24 2]])
                gains [[3 (value 7)] [11 (value 9)]]
                child (s/apply-delta t (merge (zipmap gains (repeat 1)) (zipmap losses (repeat -1))))
                expected (reduce disj (into (set rows) gains) losses)
                entries (vec (s/entries child))
                values-of (fn [e] (into #{} (keep (fn [[x v]] (when (= x e) v))) expected))]]
    (testing (str kind " " index?)
      (is (= expected (set entries)))
      (is (= (count expected) (count entries) (:rows (s/table-info child))))
      (is (= (sort (map first expected)) (map first entries)))
      (doseq [e [1 2 3 4 10 11 24]]
        (is (= (values-of e) (set (s/lookup child e)))))
      (doseq [i [0 1 2 7 9]]
        (is (= (into #{} (keep (fn [[e v]] (when (= v (value i)) e))) expected)
               (seek-value child (value i)))))
      (is (= (set rows) (set (s/entries t)))))))

(deftest numeric-scans
  (doseq [kind [:int :long :double]]
    (let [rows [[1 -2147483648] [2 -1] [3 0] [4 4] [5 9] [6 2147483647]]
          t (add-all {:type kind :block-size 2} rows)]
      (doseq [[op f] {'= = 'not= not= '< < '> > '<= <= '>= >=}
              k [-2147483649 -1 -0.5 0 9 2147483648]]
        (is (= (filterv #(f (second %) k) rows)
               (vec (s/scan t op k))))))))

(def ^:private comparisons {'= = 'not= not= '< < '<= <= '> > '>= >=})

(def ^:private numbers
  {:int [-2147483648 -7 -1 0 1 7 8 2147483647 7 -1 0]
   :long [-9007199254740991 -2147483649 -1 0 7 8 2147483648 9007199254740991 7 0 -1]
   :double [-1.0E300 -2147483648.5 -0.5 0 0.5 7 7.25 2147483647.5 1.0E300 7 -0.5]
   :ref [1 7 8 255 256 65535 65536 2147483647 2147483648 4294967295 7]})

(def ^:private thresholds
  [-2147483649 -2147483648 -7 -0.5 0 0.5 7 7.25 8 2147483647 2147483648
   4294967295 4294967296 js/Infinity (- js/Infinity) js/NaN])

(defn- numeric-table [kind]
  ;; Eleven rows in blocks of four. No entity 6, so the second block stores
  ;; offsets while the other two count up from their first ID.
  (let [rows (mapv vector (remove #{6} (range 1 13)) (numbers kind))]
    [rows (add-all {:type kind :block-size 4} rows)]))

(deftest every-comparison-on-every-numeric-type
  ;; The oracle is a plain filter over the rows that were stored.
  (doseq [kind (keys numbers)
          :let [[rows t] (numeric-table kind)]]
    (is (= 3 (:blocks (s/table-info t))))
    (is (= rows (vec (s/entries t))))
    (doseq [[op f] comparisons
            k thresholds
            :let [matches (filterv #(f (second %) k) rows)]]
      (testing (str kind " " op " " k)
        (is (= matches (vec (s/scan t op k))))
        (is (= (mapv first matches) (vec (s/select-ids t op k))))
        (is (= matches (s/reduce-matches t op k #(conj %1 [%2 %3]) [])))
        (is (= (count matches) (s/count-matches t op k)))))
    ;; Equality accepts any constant. A number never equals another type.
    (doseq [[op f] (select-keys comparisons ['= 'not=])
            k ["7" :seven true nil [7]]
            :let [matches (filterv #(f (second %) k) rows)]]
      (testing (str kind " " op " " (pr-str k))
        (is (= matches (vec (s/scan t op k))))
        (is (= (mapv first matches) (vec (s/select-ids t op k))))
        ;; No count without a number: the caller lists the IDs instead.
        (is (nil? (s/count-matches t op k)))))))

(defn- check-counts
  "The ID scan is the oracle. A count lists no ID and must still agree."
  [t probes]
  (let [rows (vec (s/entries t))]
    (doseq [k probes
            [op f] {'= = 'not= not=}]
      (testing (str op " " (pr-str k))
        (is (= (count (filter #(f (second %) k) rows))
               (alength (s/select-ids t op k))
               (s/count-matches t op k)))))))

(deftest counts-on-dictionary-codes
  (doseq [index? [false true]]
    (let [t (add-all {:type :string :block-size 4 :index? index?}
                     (mapv vector (range 1 16)
                           ["a" "b" "c" "d"     ; all distinct: the code is the row
                            "a" "a" "b" "a"     ; "a" has code 0
                            "b" "a" "b" "e"     ; "a" has code 1
                            "x" "y" "x"]))      ; no "a" in this dictionary
          probes ["a" "b" "d" "e" "x" "q" "absent" "" :a 1 nil]]
      (is (nil? (:codes (s/string-block t 1))))
      (is (= [0 0 1 0] (:codes (s/string-block t 5))))
      (is (= ["b" "a" "e"] (:strings (s/string-block t 9))))
      (is (= ["x" "y"] (:strings (s/string-block t 13))))
      (check-counts t probes)
      ;; Edits turn the distinct block into a coded one and add a new string.
      (check-counts (s/apply-delta t {[2 "b"] -1 [2 "a"] 1 [6 "a"] -1 [6 "q"] 1 [14 "y"] -1})
                    probes)
      (is (= 15 (s/count-matches t nil nil)))
      (is (nil? (s/count-matches t 'starts-with? "a")))
      (is (nil? (s/count-matches t '< "b"))))
    (check-counts (add-all {:type :keyword :block-size 4 :index? index?}
                           (mapv vector (range 1 14)
                                 [:a :b :a :c :b :b :b :b :c :a :d :a :e]))
                  [:a :b :c :d :e :absent "a" nil])
    ;; A boolean block keeps both codes, even when it holds only false.
    (check-counts (add-all {:type :boolean :block-size 4 :index? index?}
                           (mapv vector (range 1 10)
                                 [true false true true false false false false true]))
                  [true false nil 1 "true"])
    (check-counts (add-all {:type :any :block-size 4 :index? index?}
                           (mapv vector (range 1 13)
                                 [1 "1" :one [1] {:n 1} #{1} [1] 1 false 0 1.5 "1"]))
                  [1 "1" :one [1] {:n 1} #{1} false 0 1.5 true 2 :absent nil])
    ;; Over 256 distinct values in one block: two-byte codes, few rows each.
    (doseq [[kind value] [[:string #(str "v" %)] [:keyword #(keyword (str "v" %))]]]
      (let [t (add-all {:type kind :index? index?}
                       (mapv #(vector % (value (mod % 300))) (range 1 401)))]
        (is (= 800 (:bytes (s/table-info t))))
        (check-counts t (map value [0 1 99 100 101 299 300]))))))

(defn- random-generator [seed]
  (let [state (volatile! seed)]
    (fn [bound]
      (mod (vswap! state #(mod (* 48271 %) 2147483647)) bound))))

(deftest deterministic-differential-check
  ;; A plain set is the oracle. Pick an arbitrary old snapshot at intervals to
  ;; exercise branching, including after removing or splitting blocks.
  (doseq [index? [true false]]
    (let [pick (random-generator 27418)
          initial (s/empty-table {:type :int :block-size 7 :index? index? :many? true})]
      (loop [n 0 history [[initial #{}]]]
        (when (< n 180)
          (let [[base facts] (if (zero? (mod n 17)) (nth history (pick (count history)))
                                 (peek history))
                flips (set (repeatedly (inc (pick 17)) #(vector (inc (pick 40)) (pick 9))))
                delta (into {} (map (fn [p] [p (if (contains? facts p) -1 1)])) flips)
                expected (reduce (fn [s p] ((if (contains? s p) disj conj) s p)) facts flips)
                t (s/apply-delta base delta)
                rows (vec (s/entries t))
                v (pick 10)
                e (inc (pick 41))]
            (is (= (count expected) (count rows) (:rows (s/table-info t))))
            (is (= expected (set rows)))
            (is (= (sort (map first expected)) (map first rows)))
            (is (= (set (for [[id x] expected :when (= id e)] x)) (s/lookup t e)))
            (is (= (set (for [[id x] expected :when (= v x)] id)) (seek-value t v)))
            (is (= (sort (for [[id x] expected :when (= v x)] [id x])) (sort (s/seek-rows t v))))
            (when index?
              ;; The entries depend on the facts alone, not on the edits
              ;; that led to them or on how a fresh table is filled.
              (is (= (expected-index expected) (:index t)))
              (is (= (:index t) (:index (s/load-table initial (to-array expected)))))
              (is (= (count (filter #(= v (second %)) expected)) (s/seek-count t v))))
            (is (= (set (filter #(> (second %) v) expected)) (set (s/scan t '> v))))
            (is (= facts (set (s/entries base))))
            (recur (inc n) (conj history [t expected]))))))))

(deftest an-index-entry-is-a-bare-id-or-a-set
  ;; nil is no entity. Zero is an ID here, though a transaction refuses it.
  (is (= [0 1 1 2 9] (mapv s/entry-count [nil 0 7 #{1 2} (set (range 9))])))
  (is (= [#{} #{0} #{7} #{1 2}] (mapv s/entry-set [nil 0 7 #{1 2}])))
  (is (every? set? (map s/entry-set [nil 0 7 #{1 2}])))
  (is (= [[] [0] [7] [1 2]] (mapv #(sort (s/reduce-entry conj [] %)) [nil 0 7 #{1 2}])))
  (is (= [:init 1 1 3] (mapv #(s/reduce-entry (fn [n _] (if (keyword? n) 1 (inc n))) :init %)
                             [nil 0 7 #{1 2 3}])))
  ;; A reducing function may stop early, as it may over any collection.
  (is (= [:stop :stop] (mapv #(s/reduce-entry (fn [_ _] (reduced :stop)) nil %) [0 #{4 5 6}])))
  (is (= [[] [[0 :v]] [[7 :v]] [[1 :v] [2 :v]]]
         (mapv #(sort (s/entry-rows (fn [e] [e :v]) %)) [nil 0 7 #{1 2}])))
  ;; A negation only asks whether a set has a row, so the rest are not made.
  (let [made (atom 0)
        rows (s/entry-rows #(do (swap! made inc) [%]) (set (range 100)))]
    (is (zero? @made))
    (is (some? (seq rows)))
    (is (< @made 100))
    (is (= 100 (count rows) @made)))
  (let [spec {:type :string :index? true :block-size 2}
        rows [[0 "zero"] [0 "both"] [3 "both"] [4 "four"] [4294967295 "last"]]
        t (add-all spec rows)
        read (fn [t v] [(seek-value t v) (s/seek-count t v) (vec (s/select-ids t '= v))
                        (s/reduce-matches t '= v #(conj %1 [%2 %3]) [])
                        (get (s/value-counts t) v)])
        alone (s/apply-delta t {[3 "both"] -1})
        gone (s/apply-delta alone {[0 "both"] -1 [0 "zero"] -1})]
    (is (= {"zero" 0 "both" #{0 3} "four" 4 "last" 4294967295} (:index t)))
    (is (= (:index t) (:index (load-all spec rows)) (expected-index rows)))
    (is (= [#{0} 1 [0] [[0 "zero"]] 1] (read t "zero")))
    (is (= [[[0 "zero"]] [[0 "both"] [3 "both"]] [[4294967295 "last"]] []]
           (mapv #(sort (s/seek-rows t %)) ["zero" "both" "last" "absent"])))
    (is (= [[[0 "both"]] [] []]
           [(s/seek-rows alone "both") (s/seek-rows gone "both") (s/seek-rows gone "zero")]))
    (is (= [#{0 3} 2 [0 3] :unordered 2] (assoc (read t "both") 3 :unordered)))
    (is (= #{[0 "both"] [3 "both"]} (set (s/reduce-matches t '= "both" #(conj %1 [%2 %3]) []))))
    (is (= [#{4294967295} 1 [4294967295] [[4294967295 "last"]] 1] (read t "last")))
    (is (= [#{} 0 [] [] nil] (read t "absent") (read gone "both") (read gone "zero")))
    ;; The set of two shrinks to the ID zero, which is still an entry.
    (is (= {"zero" 0 "both" 0 "four" 4 "last" 4294967295} (:index alone)))
    (is (= [#{0} 1 [0] [[0 "both"]] 1] (read alone "both")))
    (is (= {"four" 4 "last" 4294967295} (:index gone)))
    ;; The parent still has its set.
    (is (= {"zero" 0 "both" #{0 3} "four" 4 "last" 4294967295} (:index t)))))

(deftest index-entries-follow-the-facts
  ;; One value gains eighteen entities and loses them in another order, past
  ;; the sizes at which a set and the map of entries change their own layout.
  (doseq [kind [:keyword :int :ref :any]
          :let [value (fn [i] (case kind :keyword (keyword (str "v" i)) :any [i] i))
                spec {:type kind :index? true :block-size 4}
                shared (value 1000)
                ids [12 3 4294967295 7 1 30 9 2 18 5 11 6 21 14 8 10 16 13]
                start (into #{[40 (value 40)]} (map #(vector (+ 50 %) (value (mod % 11)))) (range 30))
                step (fn [w] (fn [[t rows] e]
                               (let [pair [e shared]]
                                 [(s/apply-delta t {pair w}) ((if (pos? w) conj disj) rows pair)])))
                grown (vec (reductions (step 1) [(add-all spec start) start] ids))
                shrunk (vec (reductions (step -1) (peek grown) (sort ids)))]]
    (testing (name kind)
      (is (= (concat (range 19) (range 18 -1 -1))
             (map #(s/seek-count (first %) shared) (concat grown shrunk))))
      (is (= [nil 12 #{12 3} 4294967295 nil]
             (mapv #(get (:index (first %)) shared) [(grown 0) (grown 1) (grown 2) (shrunk 17) (shrunk 18)])))
      (doseq [[t rows] (concat grown shrunk)]
        (is (= (expected-index rows) (:index t)))
        (is (= (:index t) (:index (add-all spec rows)) (:index (load-all spec rows))))
        (is (every? #(or (number? %) (and (set? %) (< 1 (count %)))) (vals (:index t))))
        (is (= (into #{} (keep (fn [[e v]] (when (= v shared) e))) rows) (seek-value t shared)))
        (is (= (vec (sort (keep (fn [[e v]] (when (= v shared) e)) rows)))
               (vec (s/select-ids t '= shared))))))))

(deftest a-first-load-builds-the-same-entries-as-later-edits
  ;; Rows arrive sorted by entity, so a value's entities are interleaved
  ;; with those of every other value.
  (doseq [[kind value] [[:string str] [:int identity] [:any vector]]
          size [1 2 3 9 16 17 40 600]
          :let [spec {:type kind :index? true}
                rows (for [e (range 1 601)] [e (value (mod (* e 7) size))])
                loaded (load-all spec rows)]]
    (testing (str kind " with " size " values")
      (is (= (expected-index rows) (:index loaded) (:index (add-all spec rows))))
      (is (= size (count (:index loaded))))
      (is (every? #(if (= size 600) (number? %) (set? %)) (vals (:index loaded))))
      (is (= (vec rows) (vec (s/entries loaded))))
      (let [edited (s/apply-delta loaded {[600 (value (mod 4200 size))] -1 [601 (value 0)] 1})
            after (-> (set rows) (disj [600 (value (mod 4200 size))]) (conj [601 (value 0)]))]
        (is (= (expected-index after) (:index edited) (:index (load-all spec after))))))))

(defn- gathered
  "The column that gather! fills for a request, as a vector. The IDs are
   read as they stand when they ascend, and through an order when they
   do not. A hole is nil, and an array of values comes back as a vector."
  [t many? arrays? request]
  (let [ids (to-array request)
        n (alength ids)
        col (js/Array. n)
        order (when-not (= (vec request) (sort request))
                (js/Uint32Array.from (to-array (sort-by #(aget ids %) (range n)))))]
    (s/gather! t many? ids order col arrays?)
    (mapv #(let [x (aget col %)] (cond (array? x) (vec x) (undefined? x) nil :else x)) (range n))))

(deftest a-column-is-gathered-for-ids-near-and-far
  ;; gather! reads the IDs of a request in ascending order. When it has
  ;; read the IDs that fall in one block, a search finds the block of the
  ;; next ID, so the blocks between two distant IDs are not visited. The
  ;; search must land on the right block whatever lies between. So each
  ;; request below is compared with the rows the table was loaded from:
  ;; IDs in one block, in neighbouring blocks and many blocks apart, IDs
  ;; before the first block and past the last, IDs that no row has, an ID
  ;; given several times, and IDs that do not ascend. The tables have no
  ;; block, one block and more than a thousand, with consecutive IDs and
  ;; with gaps, up to the last ID there is, and one has entities with
  ;; several values, some in a block of their own.
  (let [top 4294967295]
    (doseq [[label spec rows many? blocks?]
            [["no block" {:type :int} [] false zero?]
             ["one block" {:type :int} (for [e (range 10 110)] [e (* 2 e)]) false #(= 1 %)]
             ["consecutive IDs" {:type :int :block-size 2} (for [e (range 1000 7000)] [e (- e)]) false #(= 3000 %)]
             ["IDs with gaps" {:type :string :block-size 3}
              (for [k (range 1 4001)] [(* 37 k) (str "s" (mod k 50))]) false #(< 1000 %)]
             ["the last IDs there are" {:type :int :block-size 2}
              (for [k (range 40)] [(- top (* 3 k)) k]) false #(= 20 %)]
             ["several values an entity" {:type :int :block-size 4}
              (for [k (range 1 1501) i (range (inc (mod k 6)))] [(* 11 k) (+ (* 100 k) i)]) true #(< 1000 %)]]
            :let [t (load-all spec rows)
                  model (reduce (fn [m [e v]] (update m e (fnil conj []) v)) {} rows)
                  have (vec (sort (keys model)))
                  low (or (first have) 500)
                  high (or (peek have) 500)
                  above #(min top (+ % %2))
                  near (vec (take 60 have))
                  apart (vec (take-nth (max 1 (quot (count have) 12)) have))]]
      (testing label
        (is (blocks? (:blocks (s/table-info t))))
        (doseq [request [[] [low] [high] [(dec low)] [(above high 1)] [1] [top]
                         (vec (take 2 have)) near apart [low high]
                         [1 (dec low) low]
                         [high (above high 1) (above high 5000) top]
                         (vec (mapcat (fn [e] [e (above e 1)]) apart))
                         (vec (mapcat (fn [e] [e e e]) (take 5 apart)))
                         (vec (rseq apart)) (vec (rseq near)) [high low] [top high low 1]
                         (vec (sort-by #(mod (* 7919 %) 1009)
                                       (concat apart near (take 5 apart) [1 (dec low) (above high 1) top])))
                         have
                         (vec (mapcat (fn [e] [(dec e) e]) have))]]
          (if many?
            (let [sets (gathered t true false request)
                  arrays (gathered t true true request)]
              (is (= (mapv #(some-> (model %) set) request) sets (mapv #(some-> % set) arrays)))
              (is (every? #(or (nil? %) (set? %)) sets))
              (is (= (mapv #(count (model %)) request) (mapv count arrays))))
            (is (= (mapv #(first (model %)) request) (gathered t false false request)))))))))
