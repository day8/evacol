(ns re-frame2.dataflow.membership-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [re-frame2.dataflow :as d]
            [re-frame2.dataflow.simd :as simd]
            [re-frame2.dataflow.storage :as storage]))

(def schema
  {:value {:type :int :many? true :block-size 7}
   :class {:type :keyword :many? true :block-size 3}
   :size {:type :int :block-size 5}
   :ok {:type :boolean}})

(defn fixture []
  (d/db-with (d/empty-db schema)
             (for [i (range 1 59)]
               (cond-> {:db/id i :value [(dec i) i (inc i)] :size i :ok (odd? i)}
                 (odd? i) (assoc :class (if (= 1 (mod i 4)) [:x :y] [:y]))))))

(deftest terminal-index-lookups-do-not-sort-ids
  (let [db (d/db-with (d/empty-db {:class {:type :keyword :many? true :index? true}})
                      [{:db/id 1 :class [:a :b]} {:db/id 4294967295 :class [:a]}])
        ids '[:find ?e :in $ ?k :where [?e :class ?k]]
        n '[:find (count ?e) (count-distinct ?e) :in $ ?k :where [?e :class ?k]]]
    (with-redefs [storage/select-ids (fn [& _] (throw (js/Error. "Sorted index IDs")))]
      (is (= #{[1] [4294967295]} (d/q ids db :a)))
      (is (= #{[2 2]} (d/q n db :a)))
      (is (= #{} (d/q ids db :absent) (d/q n db :absent)))
      (let [child (d/db-with db [[:db/retract 1 :class :a]])]
        (is (= #{[1 1]} (d/q n child :a)))
        (is (= #{[2 2]} (d/q n db :a)))))))

(deftest membership-and-residual-joins
  (let [a (fixture)
        cases [['[:find ?e :where [?e :class :x] [?e :value ?v] [(> ?v 44)]]
                #{[45] [49] [53] [57]}]
               ['[:find ?e :where [?e :class _] [?e :ok false]] #{}]
               ['[:find ?e ?v :where [?e :value ?v] [(>= ?v 58)]]
                #{[57 58] [58 58] [58 59]}]
               ['[:find ?e :where [?e :value ?v] [(> ?v 57)] [?e :size ?v]]
                #{[58]}]
               ['[:find ?e ?x :where [?e :class :x] [?e :size ?x] [(> ?x 50)]]
                #{[53 53] [57 57]}]
               ['[:find ?e :where [?e :class :missing] [?e :size _]] #{}]
               ['[:find (count ?e) :where [?e :class _] [?e :value _]] #{[29]}]
               ['[:find ?e :where [?e :class ?c] [(not= ?c :y)] [?e :value ?e]
                 [?e :size ?n] [(>= ?n 52)]] #{[53] [57]}]
               ['[:find ?n :where [?e :class :y] [?e :value ?v] [(>= ?v 56)]
                 [?e :size ?s] [(+ ?s 100) ?n]]
                #{[155] [157]}]]]
    (try
      (doseq [backend [simd/disable! simd/enable!]]
        (backend)
        (doseq [[q expected] cases]
          (is (= expected (d/q q a) (d/view (d/materialise a :test q) :test)) (str q)))
        (let [q '[:find ?e :in $ ?k ?min :where [?e :class ?k] [?e :value ?x] [(>= ?x ?min)]]]
          (is (= #{[53] [57]} (d/q q a :x 54)))
          (is (= #{[55] [57]} (d/q q a :y 55.5)))
          (is (= #{} (d/q q a :y 2147483648)))))
      (finally (simd/disable!)))))

(deftest ev-scans-with-unsigned-ids-and-false
  (let [a (d/db-with (d/empty-db schema)
                     [{:db/id 7 :ok false :class [:x]}
                      {:db/id 4294967295 :ok false :class [:x :y]}])]
    (is (= #{[7] [4294967295]}
           (d/q '[:find ?e :where [?e :ok false] [?e :class :x]] a)))
    (is (= #{[4294967295]}
           (d/q '[:find ?e :where [?e :ok ?f] [(= ?f false)] [?e :class :y]] a)))))

(def ^:private comparisons {'= = 'not= not= '< < '<= <= '> > '>= >=})

(def ^:private numeric-schema
  {:int {:type :int :block-size 4} :long {:type :long :block-size 4}
   :double {:type :double :block-size 4} :ref {:type :ref :block-size 4}
   :tag {:type :keyword :block-size 4}})

(def ^:private numeric-rows
  ;; No entity 6: the second block of every attribute stores ID offsets.
  (mapv (fn [e i l x r] {:db/id e :int i :long l :double x :ref r
                         :tag (nth [:a :b :c] (mod e 3))})
        (remove #{6} (range 1 13))
        [-2147483648 -7 -1 0 1 7 8 2147483647 7 -1 0]
        [-9007199254740991 -2147483649 -1 0 7 8 2147483648 9007199254740991 7 0 -1]
        [-1.0E300 -2147483648.5 -0.5 0 0.5 7 7.25 2147483647.5 1.0E300 7 -0.5]
        [1 7 8 255 256 65535 65536 2147483647 2147483648 4294967295 7]))

(defn- counted [rows]
  (if (seq rows) #{[(count rows)]} #{}))

(deftest numeric-filters-match-a-naive-filter-over-datoms
  ;; Every operator meets every numeric type and constants that are
  ;; fractional, negative and outside int32. A query accepts only finite
  ;; numbers, so the storage tests cover NaN and the infinities.
  (let [db (d/db-with (d/empty-db numeric-schema) numeric-rows)
        tag (into {} (d/datoms db :tag))
        constants [-9007199254740991 -2147483649 -2147483648 -7 -0.5 0 0.5 7 7.25 8
                   2147483647 2147483647.5 2147483648 4294967295 4294967296 1.0E300]]
    (doseq [k [js/NaN js/Infinity]]
      (is (thrown? js/Error (d/q '[:find ?e :in $ ?k :where [?e :int ?v] [(< ?v ?k)]] db k))))
    (try
      (doseq [backend [simd/disable! simd/enable!]]
        (backend)
        (doseq [a [:int :long :double :ref]
                [op f] comparisons
                k constants
                :let [hits (into [] (keep (fn [[e v]] (when (f v k) e))) (d/datoms db a))
                      where [['?e a '?v] [(list op '?v '?k)]]
                      ask (fn [head & more] (d/q (-> head (into where) (into more)) db k))]]
          (testing (str a " " op " " k)
            (is (= (set (map vector hits)) (ask '[:find ?e :in $ ?k :where])))
            (is (= (counted hits) (ask '[:find (count ?e) :in $ ?k :where])))
            (is (= (counted (filter #(= :a (tag %)) hits))
                   (ask '[:find (count ?e) :in $ ?k :where [?e :tag :a]])))
            (is (= (set (map vec (frequencies (map tag hits))))
                   (ask '[:find ?t (count ?e) :in $ ?k :where] '[?e :tag ?t])))))
        ;; An exact constant of another type matches no number.
        (doseq [a [:int :long :double]
                k ["7" :seven]]
          (is (= #{} (d/q [:find '?e :in '$ '?k :where ['?e a '?k]] db k)))
          (is (= #{[11]} (d/q [:find '(count ?e) :in '$ '?k
                               :where ['?e a '?v] '[(not= ?v ?k)]] db k)))))
      (finally (simd/disable!)))))

(def ^:private coded-schema
  {:name {:type :string :block-size 4} :kind {:type :keyword :block-size 4}
   :ok {:type :boolean :block-size 4} :misc {:type :any :block-size 4}
   :at {:type :long :block-size 4}
   :tags {:type :keyword :many? true :block-size 4}
   :sizes {:type :long :many? true :block-size 4}})

(def ^:private coded-rows
  ;; Blocks of four: all distinct, two with their own codes for "a", one without it.
  (map-indexed (fn [i s]
                 (let [e (inc i)]
                   {:db/id e :name s :kind (keyword s) :ok (= "a" s)
                    :misc (nth [1 "1" :one [1] {:n 1}] (mod e 5)) :at (* 10 e)
                    :tags [(keyword s) :all] :sizes [e (* 2 e) (* 3 e)]}))
               ["a" "b" "c" "d" "a" "a" "b" "a" "b" "a" "b" "e" "x" "y" "x"]))

(deftest counts-on-codes-match-the-id-scan
  (let [db (d/db-with (d/empty-db coded-schema) coded-rows)
        edited (d/db-with db [[:db/retract 5 :name "a"] [:db/add 2 :name "a"]
                              [:db/add 16 :kind :a] [:db/add 9 :ok true]
                              [:db/add 3 :misc [1]]])
        ask (fn [db k find a & tests]
              (d/q (into [:find find :in '$ '?k :where] (cons ['?e a '?v] tests)) db k))]
    (doseq [db [db edited]
            [a probes] {:name ["a" "b" "d" "e" "x" "absent" ""]
                        :kind [:a :b :d :absent]
                        :ok [true false]
                        :misc [1 "1" :one [1] {:n 1} :absent]}
            k probes
            :let [values (map second (d/datoms db a))
                  hits (count (filter #(= k %) values))
                  rest (- (count values) hits)]]
      (testing (str a " " (pr-str k))
        (is (= (if (pos? hits) #{[hits]} #{})
               (d/q [:find '(count ?e) :in '$ '?k :where ['?e a '?k]] db k)
               (ask db k '(count ?e) a '[(= ?v ?k)])
               (counted (ask db k '?e a '[(= ?v ?k)]))))
        (is (= (if (pos? rest) #{[rest]} #{})
               (ask db k '(count ?e) a '[(not= ?v ?k)])
               (counted (ask db k '?e a '[(not= ?v ?k)]))))))
    ;; On a single-valued attribute the count reads codes or numbers alone.
    (with-redefs [storage/select-ids (fn [& _] (throw (js/Error. "Listed IDs for a count")))]
      (doseq [[n where] [[5 '[[?e :name "a"]]]
                         [10 '[[?e :name ?v] [(not= ?v "a")]]]
                         [4 '[[?e :kind :b]]]
                         [11 '[[?e :kind ?v] [(not= ?v :b)]]]
                         [10 '[[?e :ok false]]]
                         [3 '[[?e :misc [1]]]]
                         [6 '[[?e :at ?v] [(>= ?v 100)]]]
                         [14 '[[?e :at ?v] [(not= ?v 70)]]]]]
        (is (= #{[n]} (d/q (into '[:find (count ?e) :where] where) db)) (pr-str where)))
      (is (= #{} (d/q '[:find (count ?e) :where [?e :name "absent"]] db))))
    ;; A count is a number of entities. Rows stand for entities only on a
    ;; single-valued attribute, so a many-valued one still lists its IDs.
    (let [seen (atom [])
          count-rows storage/count-matches]
      (with-redefs [storage/count-matches (fn [table op k]
                                            (swap! seen conj op)
                                            (count-rows table op k))]
        (is (= #{[5]} (d/q '[:find (count ?e) :where [?e :kind :a]] db)))
        (is (= ['=] @seen))
        (is (= #{[5]} (d/q '[:find (count ?e) :where [?e :tags :a]] db)))
        (is (= #{[15]}
               (d/q '[:find (count ?e) :where [?e :tags ?t] [(not= ?t :none)]] db)
               (d/q '[:find (count ?e) :where [?e :sizes ?s] [(> ?s 0)]] db)
               (d/q '[:find (count ?e) :where [?e :sizes ?s] [(not= ?s 1)]] db)))
        (is (= #{[8]} (d/q '[:find (count ?e) :where [?e :sizes ?s] [(>= ?s 24)]] db)))
        (is (= ['=] @seen))))))

;; A reverse-index entry is a bare ID for one entity and a set for several.
;; Each reader below is checked against a plain filter over d/datoms while a
;; value gains and loses entities.

(def ^:private entry-schema
  {:label {:type :string :index? true :block-size 4}
   :code {:type :string :unique? true :block-size 4}
   :tags {:type :keyword :many? true :index? true :block-size 4}
   :boss {:type :ref :block-size 4}
   :friends {:type :ref :many? true :block-size 4}
   :flag {:type :boolean}
   ;; Unindexed values of each type, on entities of their own. A join binds
   ;; a value here and enters the indexed attribute through :reverse.
   :alias {:type :string} :kind {:type :keyword} :probe {:type :int}})

(def ^:private probe-of
  {:label :alias :code :alias :tags :kind :boss :probe :friends :probe :reach :probe})

(def ^:private entry-rows
  ;; "x", :t and the references to 5 each start with one entity, number 3.
  [{:db/id 1 :label "a" :code "c1" :tags [:all] :boss 2 :friends [2 6]}
   {:db/id 2 :label "a" :code "c2" :tags [:all :u] :flag true}
   {:db/id 3 :label "x" :code "c3" :tags [:all :t] :boss 5 :friends [5]}
   {:db/id 5 :label "b" :code "c5" :boss 2 :flag true}
   {:db/id 6 :label "c" :tags [:all] :flag false}
   {:db/id 7 :label "d" :boss 6}
   {:db/id 9 :flag true}
   {:db/id 4294967295 :label "e" :tags [:all] :friends [2]}
   {:db/id 1001 :alias "x" :kind :t :probe 5}
   {:db/id 1002 :alias "a" :kind :all :probe 2}
   {:db/id 1003 :alias "absent" :kind :absent :probe 9}
   {:db/id 1004 :alias "c1" :kind :u :probe 6}
   {:db/id 1005 :alias "x" :kind :t :probe 5}])

(def ^:private entry-views
  {:holders '[:find ?e :where [?e :label "x"]]
   :tagged '[:find (count ?e) :where [?e :tags :t]]
   :by-label '[:find ?v (count ?e) :where [?e :label ?v]]
   :by-tag '[:find ?v (count ?e) :where [?e :tags ?v]]
   :joined '[:find ?x ?e :where [?x :alias ?v] [?e :label ?v]]
   :reports '[:find ?p ?e :where [?p :flag true] [?e :boss ?p]]
   :report-count '[:find (count ?e) :where [?p :flag true] [?e :boss ?p]]
   :unheld '[:find ?x :where [?x :alias ?v] (not [_ :label ?v])]
   :coded '[:find ?x ?e :where [?x :alias ?v] [?e :code ?v]]})

(defn- holders
  "The naive answer: every stored pair of the attribute, filtered by value."
  [db a v]
  (into (sorted-set) (keep (fn [[e x]] (when (= x v) e))) (d/datoms db a)))

(defn- expected-index
  "One entity is a bare ID, several are a set, and none leaves no entry."
  [db a]
  (reduce-kv (fn [m v es] (assoc m v (if (= 1 (count es)) (first es) es)))
             {}
             (reduce (fn [m [e v]] (update m v (fnil conj #{}) e)) {} (d/datoms db a))))

(defn- reachable [db a]
  ;; Positive-length paths, by repeated joins over the stored pairs.
  (let [edges (set (d/datoms db a))]
    (loop [pairs edges]
      (let [more (into pairs (for [[x y] pairs [y2 z] edges :when (= y y2)] [x z]))]
        (if (= more pairs) pairs (recur more))))))

(defn- check-entries
  "Every reader of one attribute's reverse index, for values held by no
   entity, by one and by several."
  [db a probes]
  (let [table (get-in db [:tables a])
        pairs (vec (d/datoms db a))
        labels (into {} (d/datoms db :label))
        probe (probe-of a)
        single? (not (get-in db [:schema a :many?]))]
    (is (true? (:indexed? (d/table-info db a))))
    (is (= (expected-index db a) (:index table)) (str a " index"))
    (is (= (frequencies (map second pairs)) (storage/value-counts table)))
    (is (= (set (map vec (frequencies (map second pairs))))
           (d/q [:find '?v '(count ?e) :where ['?e a '?v]] db)))
    ;; The join reaches the index with a value bound by an earlier pattern.
    (is (= (set (for [[x v] (d/datoms db probe) [e w] pairs :when (= v w)] [x e]))
           (d/q [:find '?x '?e :where ['?x probe '?v] ['?e a '?v]] db)))
    (is (= (set (for [[x v] (d/datoms db probe) :when (empty? (holders db a v))] [x]))
           (d/q [:find '?x :where ['?x probe '?v] (list 'not ['_ a '?v])] db)))
    (doseq [v probes
            :let [ids (holders db a v)
                  rows (set (map vector ids))
                  ask (fn [find & more]
                        [(d/q (into [:find] (concat find [:where ['?e a v]] more)) db)
                         (d/q (into [:find] (concat find [:in '$ '?v :where ['?e a '?v]] more)) db v)])]]
      (testing (str a " " (pr-str v) " held by " (count ids))
        (is (= ids (storage/seek-value table v)))
        (is (set? (storage/seek-value table v)))
        (is (= (count ids) (storage/seek-count table v)))
        (is (= (vec ids) (vec (storage/select-ids table '= v))))
        (is (= (mapv #(vector % v) ids)
               (sort (storage/reduce-matches table '= v #(conj %1 [%2 %3]) []))))
        (is (= [rows rows] (ask ['?e])))
        (is (= (repeat 2 (counted ids)) (ask ['(count ?e)])))
        (is (= (repeat 2 (if (seq ids) #{[(count ids) (count ids)]} #{}))
               (ask ['(count ?e) '(count-distinct ?e)])))
        ;; A second membership sorts the IDs and intersects them.
        (is (= (repeat 2 (set (for [e ids :when (contains? labels e)] [e])))
               (ask ['?e] '[?e :label _])))
        (is (= (repeat 2 (counted (filter labels ids)))
               (ask ['(count ?e)] '[?e :label _])))
        ;; A projection reduces over the entry and reads another column.
        (is (= (repeat 2 (set (for [e ids :when (contains? labels e)] [e (labels e)])))
               (ask ['?e '?l] '[?e :label ?l])))
        (when single?
          (is (= (repeat 2 (set (for [e ids] [e v]))) (ask ['?e '?w] ['?e a '?w]))))))))

(deftest index-entries-for-one-entity-several-and-none
  (let [base (reduce-kv (fn [db k q] (d/materialise db k q))
                        (d/closure (d/db-with (d/empty-db entry-schema) entry-rows) :reach :boss)
                        entry-views)
        last-id 4294967295
        txs [;; A second entity, then a third.
             [[:db/add 7 :label "x"] [:db/add 7 :tags :t] [:db/add 7 :boss 5] [:db/add 7 :friends 5]]
             [{:db/id last-id :label "x" :tags [:t] :boss 5 :friends [5]}]
             ;; The first holder leaves: by replacement, and by retraction.
             [[:db/add 3 :label "y"] [:db/retract 3 :tags :t] [:db/add 3 :boss 9]
              [:db/retract 3 :friends 5]]
             ;; One entity again, and not the one the value started with.
             [[:db/retract 7 :label "x"] [:db/retract 7 :tags :t] [:db/retract 7 :boss]
              [:db/retract 7 :friends 5]]
             [[:db/retract last-id :label] [:db/retract last-id :tags :t]
              [:db/retract last-id :boss 5] [:db/retract last-id :friends 5]]
             ;; Held again after having no entry at all.
             [[:db/add 6 :label "x"] [:db/add 6 :tags :t] [:db/add 6 :boss 5] [:db/add 6 :friends 5]]
             ;; Two unique values change hands in one transaction.
             [[:db/add 1 :code "c2"] [:db/add 2 :code "c1"]]
             [[:db/add 1 :code "c3"] [:db/add 2 :code "c2"] [:db/add 3 :code "c1"]]
             [[:db/add 1 :friends 5]]
             [[:db/retractEntity 9]]
             [[:db/retractEntity 5]]
             [[:db/retractEntity 2] [:db/retractEntity 1001]]
             [[:db/add 7 :boss 6] [:db/add 3 :boss 6] [:db/retractEntity 6]]]
        stages (vec (reductions d/db-with base txs))
        held (fn [a v] (mapv #(count (holders % a v)) (take 7 stages)))]
    ;; One, two, three, two, one, none and one again.
    (is (= [1 2 3 2 1 0 1] (held :label "x") (held :tags :t) (held :boss 5) (held :friends 5)))
    (is (= [[3] [3 7] [3 7 last-id] [7 last-id] [last-id] [] [6]]
           (mapv #(vec (holders % :label "x")) (take 7 stages))))
    (is (= [[1 2 3] [2 1 3] [3 2 1]]
           (mapv (fn [db] (mapv #(first (holders db :code %)) ["c1" "c2" "c3"]))
                 [(stages 6) (stages 7) (stages 8)])))
    ;; The entities retracted below are referred to by none, one and two others.
    (is (= [[1 5] [6] [3] []] (mapv #(vec (holders (stages 9) :boss %)) [2 5 9 6])))
    (is (= [[1 last-id] [1 6] [] [1]] (mapv #(vec (holders (stages 9) :friends %)) [2 5 9 6])))
    ;; Later stages are built before any is read. Each keeps its own index.
    (doseq [[i db] (map-indexed vector stages)
            :let [restored (d/restore (d/snapshot db))
                  fresh (d/db-with (d/empty-db entry-schema)
                                   (for [a (keys entry-schema) [e v] (d/datoms db a)] [:db/add e a v]))]]
      (testing (str "stage " i)
        (check-entries db :label ["x" "a" "b" "c" "y" "absent" ""])
        (check-entries db :code ["c1" "c2" "c3" "c5" "absent"])
        (check-entries db :tags [:t :all :u :absent])
        (check-entries db :boss [5 2 6 9 3 1 4294967295 4000])
        (check-entries db :friends [5 2 6 9 4000])
        (check-entries db :reach [5 2 6 9 3 4000])
        (is (= (reachable db :boss) (d/view db :reach) (set (d/datoms db :reach))))
        (doseq [[k q] entry-views]
          (is (= (d/q q db) (d/view db k) (d/view restored k)) (str k)))
        (is (= (set (for [[e p] (d/datoms db :boss) [p2 f] (d/datoms db :flag)
                          :when (and (= p p2) f)] [p e]))
               (d/view db :reports)))
        (is (= (counted (d/view db :reports)) (d/view db :report-count)))
        (doseq [a (conj (keys entry-schema) :reach)]
          (is (= (get-in db [:tables a :index]) (get-in restored [:tables a :index])) (str a)))
        (doseq [a (keys entry-schema)]
          (is (= (get-in db [:tables a :index]) (get-in fresh [:tables a :index])) (str a)))))
    ;; A retracted entity leaves no fact and no reference behind, whether
    ;; one entity referred to it or several did.
    (doseq [[i gone] [[10 [9]] [11 [9 5]] [12 [9 5 2 1001]] [13 [9 5 2 1001 6]]]
            e gone
            :let [db (stages i)]]
      (is (nil? (d/pull db '[*] e)))
      (doseq [a [:boss :friends :reach]]
        (is (empty? (holders db a e)))
        (is (not (contains? (get-in db [:tables a :index]) e)))
        (is (= #{} (d/q [:find '?x :where ['?x a e]] db)))))
    ;; A unique value is refused while one entity has it, and a refused
    ;; transaction leaves the parent's entries as they were.
    (let [db (stages 8)
          before (get-in db [:tables :code :index])]
      (is (= {"c1" 3 "c2" 2 "c3" 1 "c5" 5} before))
      (doseq [tx [[[:db/add 6 :code "c1"]]
                  [[:db/add 1 :code "c2"]]
                  [[:db/add 1 :code "c2"] [:db/add 2 :code "c3"] [:db/add 6 :code "c3"]]]]
        (is (thrown-with-msg? js/Error #"Unique value already in use" (d/db-with db tx))))
      (is (identical? before (get-in db [:tables :code :index])))
      (is (= {"c1" 3 "c2" 1 "c3" 2 "c5" 5}
             (get-in (d/db-with db [[:db/add 1 :code "c2"] [:db/add 2 :code "c3"]])
                     [:tables :code :index]))))))
