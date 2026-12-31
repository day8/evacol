(ns evacol.project-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.set :as set]
            [evacol.core :as d]
            [evacol.binding :as binding]
            [evacol.project :as p]))

(defn- plan [terms extra]
  (p/compile-find terms extra '#{?e ?d ?x ?tag}))

(defn- row [e d x tag]
  {'?e e '?d d '?x x '?tag tag})

(defn- advance
  "Advance a projection by a map from binding to weight. The projection
   takes the changes as an array of bindings and weights in turn."
  [state changes]
  (let [batch (array)]
    (reduce-kv (fn [_ binding weight] (.push batch binding weight) nil) nil changes)
    (subvec (p/advance state batch) 0 2)))

(def ^:private a (row 1 :east 10 :red))
(def ^:private b (row 2 :east 10 :blue))
(def ^:private c (row 3 :east 25 :blue))

(deftest retain-copies-only-to-drop
  (is (identical? a (binding/retain a (quote [?tag ?x ?d ?e]))))
  (is (= {(quote ?d) :east (quote ?e) 1} (binding/retain a (quote [?d ?e])))))

(deftest support-is-distinct-from-membership
  (let [initial (plan '[?d ?x] [])
        [one plus] (advance initial {a 3 b 1})
        [two same] (advance one {a -3})
        [three minus] (advance two {b -1})]
    (is (= {[:east 10] 1} plus))
    (is (= {} same))
    (is (identical? (:result one) (:result two)))
    (is (= {[:east 10] -1} minus))
    (is (= initial three))
    (is (thrown? js/Error (advance two {b -2})))
    (is (= #{[:east 10]} (:result two)))))

(deftest basis-before-grouping
  (let [also-a (assoc a '?tag :blue)
        rows [a also-a b c]
        terms '[?d (count ?x) (count-distinct ?x) (sum ?x) (avg ?x) (min ?x) (max ?x)]]
    (doseq [[extra expected] [[[] [:east 2 2 35 17.5 10 25]]
                              ['[?e] [:east 3 2 45 15 10 25]]
                              ['[?e ?tag] [:east 4 2 55 13.75 10 25]]]]
      (let [initial (plan terms extra)
            [after delta] (advance initial (frequencies rows))]
        (is (= #{expected} (p/batch initial rows)))
        (is (= #{expected} (:result after)))
        (is (= {expected 1} delta))))))

(deftest grouping-and-branching
  (let [initial (plan '[(min ?x) ?d (max ?x) (count ?e) (sum ?x)] [])
        other (row 4 :west 4 :red)
        [before] (advance initial {a 1 b 1 c 2 other 1})
        [left delta] (advance before {a -1 b -1})
        [right] (advance before {c -2 other -1})
        [same changes] (advance before {a -1 (assoc a '?e 8) 1})]
    (is (= {[10 :east 25 3 45] -1 [25 :east 25 1 25] 1} delta))
    (is (= #{[25 :east 25 1 25] [4 :west 4 1 4]} (:result left)))
    (is (= #{[10 :east 10 2 20]} (:result right)))
    (is (= {} changes))
    (is (identical? (:result before) (:result same)))
    (is (= (p/batch initial [a b c other]) (:result before)))
    (is (= initial (first (advance same {(assoc a '?e 8) -1 b -1 c -2 other -1}))))))

(deftest global-aggregates
  (let [initial (plan '[(count ?e) (count-distinct ?tag)] [])
        [after] (advance initial {a 1 b 1 c 1})]
    (is (= #{} (p/batch initial [])))
    (is (= #{[3 2]} (:result after)))
    (is (= [initial {[3 2] -1}] (advance after {a -1 b -1 c -1}))))
  (testing "No ordering is required for arbitrary distinct values"
    (let [rows [(assoc a '?x false) (assoc b '?x :tea) (assoc c '?x [:tea])]
          initial (plan '[(count-distinct ?x)] [])]
      (is (= #{[3]} (:result (first (advance initial (frequencies rows)))))))))

(deftest stable-floating-reductions
  (let [initial (plan '[(sum ?x) (avg ?x)] '[?e])
        data (mapv #(row %1 :east %2 :red) (range 1 7) [1e16 1 -1e16 0.1 0.2 0.1])
        expected (p/batch initial data)
        built (reduce #(first (advance %1 {%2 1})) initial (reverse data))
        [kept] (advance built (zipmap (drop 3 data) (repeat -1)))]
    (is (= expected (:result built)))
    (is (= expected (:result (first (advance initial (frequencies data))))))
    (is (= #{[1 (/ 1 3)]} (:result kept)))
    (is (= #{[1 (/ 1 3)]} (p/batch initial (take 3 data))))))

(defn- sums [terms xs expected]
  (let [initial (plan terms '[?e])
        data (mapv #(row %1 :east %2 :red) (range 1 (inc (count xs))) xs)
        [state delta] (advance initial (frequencies data))]
    (is (= #{expected} (p/batch initial data)))
    (is (= #{expected} (:result state)))
    (is (= {expected 1} delta))
    (is (= initial (first (advance state (zipmap data (repeat -1))))))))

(deftest round-once
  ;; Independent expected decimal results were computed by converting each
  ;; input to a rational with Python Fraction, then rounding the result.
  (sums '[(sum ?x) (avg ?x)] [0.1 0.2 0.3] [0.6 0.2])
  (sums '[(sum ?x) (avg ?x)] [0.1 0.1 0.1 -0.3]
        [2.7755575615628914e-17 6.938893903907228e-18])
  (let [u js/Number.EPSILON
        tiny js/Number.MIN_VALUE
        normal (js/Math.pow 2 -1022)
        large js/Number.MAX_VALUE]
    (testing "Halfway rounds to the even significand"
      (sums '[(sum ?x)] [1 (/ u 2)] [1])
      (sums '[(sum ?x)] [(- (+ 1 u)) (- (/ u 2))] [(- (+ 1 (* 2 u)))])
      (sums '[(avg ?x)] [0 tiny] [0])
      (sums '[(avg ?x)] [tiny (* 2 tiny)] [(* 2 tiny)])
      (sums '[(avg ?x)] [normal (- normal tiny)] [normal]))
    (testing "Subnormal and normal boundary"
      (sums '[(sum ?x)] [normal (- tiny)] [(- normal tiny)])
      (sums '[(sum ?x)] [(- normal tiny) tiny] [normal]))
    (testing "Only overflow of the requested answer fails"
      (sums '[(sum ?x)] [large large (- large)] [large])
      (sums '[(avg ?x)] [large large] [large])
      (let [r (row 1 :north large :red)
            s (row 2 :north large :red)
            initial (plan '[(sum ?x)] '[?e])]
        (is (thrown? js/Error (p/batch initial [r s])))
        (is (thrown? js/Error (advance initial {r 1 s 1})))))))

(deftest exact-retractions-and-compact-state
  (let [initial (plan '[(sum ?x) (avg ?x) (count ?e)] [])
        rows (mapv #(row % :east % :red) (range 1 1025))
        [before] (advance initial (frequencies rows))
        fractional (row 2000 :east 0.25 :red)
        [during] (advance before {fractional 1})
        [replayed] (advance initial (frequencies (cons fractional rows)))
        [after] (advance during {fractional -1})]
    (is (= during replayed))
    (is (= (hash during) (hash replayed)))
    (is (= before after))
    (is (number? (get-in after [:groups {} '?x])))
    (is (empty? (:indexes initial)))
    (is (nil? (get-in during [:groups {} :freq])))))

(deftest all-keywords-are-data
  (let [initial (plan '[?d ?d (count-distinct ?tag)] [])
        rows [(row 1 :cljs.core/not-found 1 :cljs.core/not-found)
              (row 2 :cljs.core/not-found 1 :blue)]
        tuples #{[:cljs.core/not-found :cljs.core/not-found 2]}]
    (is (= tuples (p/batch initial rows)))
    (is (= tuples (:result (first (advance initial (frequencies rows))))))))

(deftest invalid-projections
  (doseq [terms ['[?missing] '[(median ?x)] '[(sum ?other)]
                 '[(count)] '[(sum ?x ?e)] '[:bad]]]
    (is (thrown? js/Error (plan terms []))))
  ;; The query compiler refuses a :find with no term before it reads one.
  (is (thrown-with-msg? js/Error #"^Expected :find, :where and one argument for each :in binding$"
                        (d/q '[:find :where [?e :x ?x]] (d/empty-db {:x {:type :int}}))))
  (is (thrown? js/Error (plan '[?x] '[?bad])))
  (doseq [x ["hello" js/Infinity js/NaN]]
    (let [initial (plan '[(sum ?x)] [])
          bad (assoc a '?x x)]
      (is (thrown? js/Error (p/batch initial [bad])))
      (is (thrown? js/Error (advance initial {bad 1}))))))

(defn- tuple-delta [before after]
  (merge (zipmap (set/difference before after) (repeat -1))
         (zipmap (set/difference after before) (repeat 1))))

(deftest replay-every-branch
  ;; Fact combinations include hidden duplicates and identical aggregate
  ;; values. Moving between all pairs of small snapshots exercises simultaneous
  ;; removal, insertion, regrouping and many different transaction orders.
  (let [initial (plan '[?d (sum ?x) (count ?e) (min ?x) (max ?x) (count-distinct ?x)] [])
        rows [a (assoc a '?tag :blue) b c (assoc a '?d :west '?x -5)]
        snapshots (for [mask (range 32)]
                    (let [inputs (into #{} (keep-indexed #(when (bit-test mask %1) %2)) rows)]
                      [inputs (p/batch initial inputs)]))]
    (doseq [[inputs before] snapshots
            :let [[base] (advance initial (frequencies inputs))]
            [new-inputs after] snapshots
            :let [[branch delta] (advance base (tuple-delta inputs new-inputs))]]
      (is (= (tuple-delta before after) delta))
      (is (= after (:result branch)))
      (when (= before after)
        (is (identical? (:result base) (:result branch)))))))

;; A fresh aggregate over one numeric column is folded from the column.
;; The expected answers below never run a query. They apply the documented
;; semantics to the plain [e v] pairs that d/datoms returns.

(def ^:private company-schema
  {:pay   {:type :int :block-size 3}
   :big   {:type :long :block-size 2}
   :ratio {:type :double :block-size 4}
   :score {:type :int :many? true :block-size 3}
   :dept  {:type :keyword}
   :age   {:type :int :block-size 5}
   :boss  {:type :ref}
   :name  {:type :string}})

(defn- company []
  ;; Repeated and negative values, gaps in the IDs and several blocks per
  ;; column. Every sum stays exact in ordinary arithmetic, in any order.
  (d/db-with
   (d/empty-db company-schema)
   [{:db/id 1 :pay 100 :big 1099511627776 :ratio 0.5 :score [5 7] :dept :eng :age 30 :name "Ada"}
    {:db/id 2 :pay 100 :big 1099511627776 :ratio 0.5 :score [5] :dept :eng :age 41 :boss 1 :name "Bo"}
    {:db/id 3 :pay -7 :big -3 :ratio -0.25 :score [-3 5 9] :dept :ops :age 30 :boss 1}
    {:db/id 5 :pay 250 :ratio 2.75 :dept :eng :age 29 :boss 2}
    {:db/id 8 :pay -7 :big 4503599627370496 :score [7] :dept :ops :boss 2}
    {:db/id 9 :pay 0 :big -3 :ratio 1.5 :score [9 -1] :dept :eng :age 55}
    {:db/id 10 :pay 2147483647 :ratio 0.5 :score [0 -3] :age 30}
    {:db/id 400 :pay -2147483648 :big 7 :dept :eng :age 64 :boss 9}
    {:db/id 4294967295 :pay 100 :big 7 :ratio -8 :score [9] :dept :eng :age 18}]))

(defn- section [query k]
  (take-while (complement keyword?) (rest (drop-while #(not= k %) query))))

(defn- model
  "Cut each pair down to the basis, keep the distinct rows, then reduce
   them with ordinary arithmetic."
  [query pairs]
  (let [find (section query :find)
        basis (concat (map second find) (section query :with))
        rows (distinct (map (fn [[e x]] (select-keys {'?e e '?x x} basis)) pairs))
        n (count rows)
        value (fn [[op v]]
                (let [xs (map #(get % v) rows)]
                  (case op
                    count n
                    count-distinct (count (distinct xs))
                    sum (reduce + xs)
                    avg (/ (reduce + xs) n)
                    min (reduce min xs)
                    max (reduce max xs))))]
    (if (zero? n) #{} #{(mapv value find)})))

(defn- answer
  "The result, and whether any binding reached the row-at-a-time projection."
  [db query & inputs]
  (let [batch p/batch
        bindings? (volatile! false)]
    (with-redefs [p/batch (fn [plan bindings] (vreset! bindings? true) (batch plan bindings))]
      [(apply d/q query db inputs) @bindings?])))

(def ^:private shapes
  ;; [find with folded?] With the entity in the basis each stored pair is one
  ;; row. Without it the rows are the distinct values, which only min and max
  ;; can ignore.
  '[[[(sum ?x)] [?e] true]
    [[(avg ?x)] [?e] true]
    [[(min ?x)] [?e] true]
    [[(max ?x)] [?e] true]
    [[(count ?x)] [?e] true]
    [[(count ?e)] [?x] true]
    [[(max ?x) (count ?e) (sum ?x) (avg ?x) (min ?x) (count ?x) (sum ?x)] [] true]
    [[(min ?x) (max ?x)] [] true]
    [[(sum ?x)] [] false]
    [[(avg ?x) (max ?x)] [] false]
    [[(count ?x)] [] false]
    [[(sum ?x) (count-distinct ?x)] [?e] false]
    [[(max ?e)] [?x] false]])

(defn- query [find with where]
  (into [] cat [[:find] find (when (seq with) (cons :with with)) [:where] where]))

(deftest column-folds-reduce-the-distinct-basis-rows
  (let [db (company)
        child (d/db-with db [[:db/retract 3 :pay -7] [:db/add 1 :ratio 4.25]
                             [:db/retract 3 :score 5] [:db/retractEntity 9]
                             {:db/id 11 :pay 100 :big 7 :dept :ops :score [1 2 3 4]}])]
    (doseq [version [db child (d/empty-db company-schema)]
            a [:pay :big :ratio :score]
            [find with folded?] shapes]
      (let [q (query find with [['?e a '?x]])
            expected (model q (d/datoms version a))]
        (is (= [expected (not folded?)] (answer version q)) (str a q))
        (is (= expected (d/view (d/materialise version :check q) :check)) (str a q))))))

(deftest column-folds-read-the-entities-a-prefix-selects
  (let [db (company)
        having (fn [a pred] (into #{} (keep (fn [[e v]] (when (pred v) e))) (d/datoms db a)))
        eng (having :dept #{:eng})]
    (doseq [[where a ids prefix?]
            [['[[?e :dept :eng] [?e :pay ?x]] :pay eng true]
             ['[[?e :dept :legal] [?e :pay ?x]] :pay #{} true]
             ['[[?e :score _] [?e :big ?x]] :big (having :score some?) true]
             ['[[?e :age ?a] [(>= ?a 30)] [?e :ratio ?x]] :ratio (having :age #(>= % 30)) true]
             ['[[?e :dept :eng] [?e :age ?a] [(< ?a 40)] [?e :pay ?x]] :pay
              (set/intersection eng (having :age #(< % 40))) true]
             ;; One entity can hold several scores, and a pattern written
             ;; before the test is not a prefix.
             ['[[?e :dept :eng] [?e :score ?x]] :score eng false]
             ['[[?e :pay ?x] [?e :dept :eng]] :pay eng false]]
            [find with folded?] shapes]
      (let [q (query find with where)
            expected (model q (filter (comp ids first) (d/datoms db a)))]
        (is (= [expected (not (and prefix? folded?))] (answer db q)) (str q))))))

(deftest column-folds-need-one-free-value-pattern
  (let [db (d/materialise (company) :paid '[:find ?e ?x :where [?e :pay ?x]])
        pay (d/datoms db :pay)
        placed (into #{} (map first) (d/datoms db :dept))]
    (doseq [[q inputs pairs folded?]
            [['[:find (sum ?x) (count ?e) :where [?e :pay ?x] [(> ?x 0)]] []
              (filter #(pos? (second %)) pay)]
             ['[:find (sum ?x) (count ?e) :where [?e :pay ?p] [(- ?p 1) ?x]] []
              (map (fn [[e x]] [e (dec x)]) pay)]
             ['[:find (sum ?x) (count ?e) :in $ ?x :where [?e :pay ?x]] [100]
              (filter #(= 100 (second %)) pay)]
             ['[:find (sum ?e) (count ?e) :where [?e :pay 100]] []
              (filter #(= 100 (second %)) pay)]
             ['[:find (sum ?x) (count ?e) :in $ ?e :where [?e :pay ?x]] [3]
              (filter #(= 3 (first %)) pay)]
             ['[:find (sum ?x) (count ?e) :where [?e :pay ?x] (not [?e :dept _])] []
              (remove (comp placed first) pay)]
             ;; The value belongs to another entity than the one tested.
             ['[:find (max ?x) (count ?k) :in $ ?k :where [?e :dept :ops] [?k :pay ?x]] [1]
              [[1 100]]]
             ;; Only entity 400 is in engineering without a ratio, and three
             ;; engineers are not paid 100.
             ['[:find (count ?e) :where [?e :dept :eng] (not [?e :ratio _])] [] [[400 0]]]
             ['[:find (count ?e) :in $ ?x :with ?x :where [?e :dept :eng] (not [?e :pay ?x])]
              [100] [[5 100] [9 100] [400 100]]]
             ['[:find (sum ?x) (count ?e) :where [(:view :paid) ?e ?x]] [] pay]
             ['[:find (max ?e) :where [?e :score ?e]] []
              (filter #(= (first %) (second %)) (d/datoms db :score))]
             ['[:find (max ?x) (count ?e) :where [?e :boss ?x]] [] (d/datoms db :boss)]
             ['[:find (count ?e) :with ?x :where [?e :name ?x]] [] (d/datoms db :name)]
             ['[:find (count ?x) :where [_ :pay ?x]] [] pay]
             ;; A wildcard entity and an input in the prefix change nothing.
             ['[:find (min ?x) (max ?x) :where [_ :pay ?x]] [] pay true]
             ['[:find (sum ?x) (count ?d) :in $ ?d :with ?e :where [?e :dept ?d] [?e :pay ?x]]
              [:ops] [[3 -7] [8 -7]] true]]]
      (is (= [(model q pairs) (not folded?)] (apply answer db q inputs)) (str q)))
    (is (= [(set pay) true] (answer db '[:find ?e (sum ?x) :where [?e :pay ?x]])))
    (is (thrown-with-msg? js/Error #"Expected a finite aggregate number"
                          (d/q '[:find (max ?x) :where [?e :name ?x]] db)))))

(deftest column-folds-round-once-in-any-row-order
  (let [u js/Number.EPSILON
        large js/Number.MAX_VALUE
        safe js/Number.MAX_SAFE_INTEGER
        q '[:find (sum ?x) (avg ?x) :with ?e :where [?e :x ?x]]
        plan (p/compile-find '[(sum ?x) (avg ?x)] '[?e] '#{?e ?x})
        table (fn [kind xs]
                (d/db-with (d/empty-db {:x {:type kind :block-size 2}})
                           (map-indexed (fn [i x] [:db/add (inc i) :x x]) xs)))]
    (doseq [[kind xs expected]
            [[:double [0.1 0.2 0.3] [0.6 0.2]]
             [:double [0.1 0.1 0.1 -0.3] [2.7755575615628914e-17 6.938893903907228e-18]]
             [:double [1e16 1 -1e16 0.1 0.2 0.1] nil]
             [:double [1 (/ u 2)] [1 0.5]]
             [:double [large large (- large)] [large (/ large 3)]]
             [:long [safe safe 3] [18014398509481984 6004799503160662]]
             [:long [safe safe (- safe) (- safe) 1 2] [3 0.5]]
             [:int [2147483647 2147483647 -2147483648] [2147483646 715827882]]]
            order [identity reverse]]
      (let [db (table kind (order xs))
            ;; The projection that bindings reach, fed the same pairs.
            old (p/batch plan (map (fn [[e x]] {'?e e '?x x}) (d/datoms db :x)))]
        (is (= [old false] (answer db q)) (str xs))
        (when expected (is (= #{expected} old) (str xs)))))
    (testing "Only overflow of the requested answer fails, with the same error"
      (let [db (table :double [large large])]
        (is (= [#{[large large]} false]
               (answer db '[:find (avg ?x) (max ?x) :with ?e :where [?e :x ?x]])))
        (is (= "Expected a finite aggregate number"
               (try (with-redefs [p/batch (fn [& _] (throw (js/Error. "Built row bindings")))]
                      (d/q q db))
                    (catch :default error (ex-message error)))))))
    (testing "No numeric column can hold a value that is not finite"
      (doseq [kind [:int :long :double] x [js/Infinity js/NaN]]
        (is (thrown? js/Error (table kind [x])))))))

(deftest no-write-stores-a-number-that-is-not-finite
  ;; The least and the greatest of a numeric column are read in a loop that
  ;; looks for no such number, so every way a number reaches a column has to
  ;; refuse one. The first load is above. Here: a transaction on a database
  ;; that holds facts, a many-valued attribute, a snapshot that is restored,
  ;; and a derived attribute whose query divides by zero, when it is derived
  ;; and by a later transaction.
  (let [message (fn [f] (try (f) nil (catch :default e (ex-message e))))
        mismatch "Value does not match the attribute type"
        ratio '[:find ?e ?r :where [?e :x ?x] [?e :y ?y] [(/ ?x ?y) ?r]]]
    (doseq [x [##NaN ##Inf ##-Inf]
            :let [refusals (fn [write]
                             (mapv (fn [kind]
                                     (let [db (d/db-with (d/empty-db {:x {:type kind} :xs {:type kind :many? true}})
                                                         [{:db/id 1 :x 1 :xs [1 2]}])]
                                       (message (fn [] (write db)))))
                                   [:int :long :double]))]]
      (is (= [mismatch mismatch mismatch] (refusals #(d/with % [[:db/add 2 :x x]])))
          (str "a transaction, " x))
      (is (= [mismatch mismatch mismatch] (refusals #(d/with % [[:db/add 1 :xs x]])))
          (str "a many-valued attribute, " x))
      (is (= [mismatch mismatch mismatch]
             (refusals #(d/restore (assoc-in (d/snapshot %) [:facts :x] #{[1 x]}))))
          (str "a snapshot, " x)))
    ;; 1/0, 0/0 and -1/0.
    (doseq [x [1 0 -1]
            :let [db (d/db-with (d/empty-db {:x {:type :double} :y {:type :double}}) [{:db/id 1 :x x :y 2}])]]
      (is (= "Non-finite arithmetic result"
             (message #(d/derive (d/db-with db [[:db/add 1 :y 0]]) :r {:type :double} ratio)))
          (str "derived, " x "/0"))
      (is (= "Updating view :r failed. Non-finite arithmetic result"
             (message #(d/db-with (d/derive db :r {:type :double} ratio) [[:db/add 1 :y 0]])))
          (str "a later transaction, " x "/0")))))
