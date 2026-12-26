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
