(ns evacol.inputs-test
  "Collection, tuple and relation inputs, in a fresh query and in a view."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.set :as set]
            [evacol.core :as d]
            [evacol.maintained :as m]))

(def ^:private schema
  {:name  {:type :string}
   :dept  {:type :keyword :index? true}
   :city  {:type :string}
   :level {:type :int}
   :boss  {:type :ref}
   :tags  {:type :keyword :many? true}})

(def ^:private people
  [{:db/id 1 :name "Ann" :dept :eng :city "Oslo" :level 3}
   {:db/id 2 :name "Bob" :dept :eng :city "Rome" :level 5 :boss 1}
   {:db/id 3 :name "Cy" :dept :ops :city "Oslo" :level 5 :boss 1}
   {:db/id 4 :name "Di" :dept :sales :city "Lima" :level 1 :boss 3}
   {:db/id 5 :name "Ed" :dept :sales :city "Rome" :level 3 :boss 3}
   [:db/add 1 :tags :a] [:db/add 1 :tags :b] [:db/add 2 :tags :b] [:db/add 4 :tags :c]])

(def ^:private db (d/db-with (d/empty-db schema) people))

(defn- message [f]
  (try (f) nil (catch :default error (ex-message error))))

(def ^:private in-depts
  '[:find ?name :in $ [?dept ...] :where [?e :dept ?dept] [?e :name ?name]])

(deftest a-collection-binds-each-element-in-turn
  (testing "the value of a pattern, through a reverse index"
    (is (= #{["Ann"] ["Bob"] ["Cy"]} (d/q in-depts db [:eng :ops])))
    (is (= #{["Cy"]} (d/q in-depts db [:ops])))
    (is (= #{} (d/q in-depts db [:legal]))))
  (testing "the value of a pattern on an attribute with no index"
    (let [q '[:find ?name :in $ [?city ...] :where [?e :city ?city] [?e :name ?name]]]
      (is (= #{["Ann"] ["Cy"] ["Di"]} (d/q q db ["Oslo" "Lima"])))
      (is (= #{["Di"]} (d/q q db ["Lima"])))
      (is (= #{} (d/q q db ["Bergen" "Pisa"])))))
  (testing "the entity of a pattern"
    (let [q '[:find ?name :in $ [?e ...] :where [?e :name ?name]]]
      (is (= #{["Ann"] ["Cy"]} (d/q q db [1 3 99])))
      (is (= #{["Ann"] ["Cy"]} (d/q q db [1 3 "x" :k 2.5 -1])))))
  (testing "a value of a multi-valued attribute"
    (is (= #{[1] [4]}
           (d/q '[:find ?e :in $ [?tag ...] :where [?e :tags ?tag]] db [:a :c]))))
  (testing "an operand of a predicate"
    (is (= #{["Bob" 4] ["Cy" 4] ["Ann" 2] ["Bob" 2] ["Cy" 2] ["Ed" 2]}
           (d/q '[:find ?name ?least :in $ [?least ...]
                  :where [?e :level ?l] [(> ?l ?least)] [?e :name ?name]]
                db [4 2 9]))))
  (testing "an operand of an arithmetic expression"
    (is (= #{[13] [23]}
           (d/q '[:find ?x :in $ [?n ...] :where [1 :level ?l] [(+ ?l ?n) ?x]] db [10 20]))))
  (testing "a negated pattern"
    (is (= #{["Cy" :eng] ["Cy" :sales] ["Ann" :sales] ["Ann" :ops]}
           (d/q '[:find ?name ?dept :in $ [?dept ...] [?e ...]
                  :where [?e :name ?name] (not [?e :dept ?dept])]
                db [:eng :ops :sales] [1 3]))))
  (testing "a text predicate"
    (is (= #{["Ann"] ["Bob"]}
           (d/q '[:find ?name :in $ [?start ...]
                  :where [?e :name ?name] [(starts-with? ?name ?start)]]
                db ["A" "B" "Z"]))))
  (testing "a variable that only :find names"
    (is (= #{["Ann" 7] ["Ann" 8]}
           (d/q '[:find ?name ?x :in $ [?x ...] :where [1 :name ?name]] db [7 8]))))
  (testing "a variable that nothing names"
    (is (= #{["Ann"]} (d/q '[:find ?name :in $ [?x ...] :where [1 :name ?name]] db [7 8])))
    ;; It adds no step, and the one clause is still answered from value counts.
    (let [q '[:find ?dept (count ?e) :in $ [?x ...] :where [?e :dept ?dept]]
          v (d/materialise db :v q [7 8])]
      (is (= #{[:eng 2] [:ops 1] [:sales 2]} (d/q q db [7 8]) (d/view v :v)))
      (is (= {:attribute :dept :groups 3} (:value-counts (d/explain v :v))))
      (is (= #{} (d/q q db []) (d/view (d/materialise db :v q []) :v)))))
  (testing "a variable that only an aggregate names"
    (is (= #{[2 3]}
           (d/q '[:find (count ?x) (sum ?x) :in $ [?x ...] :where [1 :name _]] db [1 2 2])))
    (is (= #{["Ann" 2] ["Bob" 2]}
           (d/q '[:find ?name (count ?x) :in $ [?x ...] :where [?e :dept :eng] [?e :name ?name]]
                db [1 2]))))
  (testing "a value of a multi-valued attribute, after the entity is known"
    (is (= #{["Ann" :a] ["Di" :c]}
           (d/q '[:find ?name ?tag :in $ [?tag ...] :where [?e :name ?name] [?e :tags ?tag]]
                db [:a :c :z]))))
  (testing "a set, a list and the entries of a map"
    (is (= #{["Ann"] ["Bob"] ["Cy"]} (d/q in-depts db #{:eng :ops})))
    (is (= #{["Ann"] ["Bob"] ["Cy"]} (d/q in-depts db '(:eng :ops))))
    (is (= #{[[:eng 1]]} (d/q '[:find ?x :in $ [?x ...] :where [1 :name _]] db {:eng 1})))))

(deftest an-input-that-find-shows
  ;; These answers come from columns or from counts, with the input as a
  ;; constant in each row, whether the input is one value or one of several.
  (let [indexed db
        plain (d/db-with (d/empty-db (assoc-in schema [:dept :index?] false)) people)]
    (doseq [db [indexed plain]]
      (is (= #{[1 :eng] [2 :eng]} (d/q '[:find ?e ?d :in $ ?d :where [?e :dept ?d]] db :eng)))
      (is (= #{[:eng 1] [:eng 2]} (d/q '[:find ?d ?e :in $ ?d :where [?e :dept ?d]] db :eng)))
      (is (= #{[:eng]} (d/q '[:find ?d :in $ ?d :where [?e :dept ?d]] db :eng)))
      (is (= #{} (d/q '[:find ?d :in $ ?d :where [?e :dept ?d]] db :hr)))
      (is (= #{} (d/q '[:find ?e ?d :in $ ?d :where [?e :dept ?d]] db :hr)))
      (is (= #{[:eng 2]} (d/q '[:find ?d (count ?e) :in $ ?d :where [?e :dept ?d]] db :eng)))
      (is (= #{[2 :eng 2]} (d/q '[:find (count-distinct ?e) ?d (count ?e) :in $ ?d
                                 :where [?e :dept ?d]] db :eng)))
      (is (= #{} (d/q '[:find ?d (count ?e) :in $ ?d :where [?e :dept ?d]] db :hr)))
      (is (= #{[:sales 3 1]} (d/q '[:find ?d ?l (count ?e) :in $ ?d ?l
                                  :where [?e :dept ?d] [?e :level ?l]] db :sales 3)))
      (is (= #{[:eng 9 2]} (d/q '[:find ?d ?x (count ?e) :in $ ?d ?x :where [?e :dept ?d]] db :eng 9)))
      (is (= #{[1 :b] [2 :b]} (d/q '[:find ?e ?t :in $ ?t :where [?e :tags ?t]] db :b)))
      (is (= #{[:b 2]} (d/q '[:find ?t (count ?e) :in $ ?t :where [?e :tags ?t]] db :b)))
      (is (= #{[1 :eng] [2 :eng] [3 :ops]}
             (d/q '[:find ?e ?d :in $ [?d ...] :where [?e :dept ?d]] db [:eng :ops :hr])))
      (is (= #{[:eng 2] [:ops 1]}
             (d/q '[:find ?d (count ?e) :in $ [?d ...] :where [?e :dept ?d]] db [:eng :ops :hr :eng])))
      (is (= #{[1 :eng 3] [3 :ops 5]}
             (d/q '[:find ?e ?d ?l :in $ [[?d ?l]] :where [?e :dept ?d] [?e :level ?l]]
                  db [[:eng 3] [:ops 5] [:sales 9]])))
      (is (= #{[:eng 3 1] [:ops 5 1] [:sales 3 1]}
             (d/q '[:find ?d ?l (count ?e) :in $ [[?d ?l]] :where [?e :dept ?d] [?e :level ?l]]
                  db [[:eng 3] [:ops 5] [:sales 9] [:sales 3]]))))))

(deftest a-collection-tested-after-an-entity-lookup
  ;; The pattern can read the department by entity, so the collection is
  ;; a test on the value it found.
  (let [q '[:find ?name :in $ [?dept ...]
            :where [?e :level 5] [?e :dept ?dept] [?e :name ?name]]
        steps (:steps (d/explain (d/materialise db :v q [:eng :sales]) :v))]
    (is (= #{["Bob"]} (d/q q db [:eng :sales])))
    (is (= #{["Bob"] ["Cy"]} (d/q q db [:eng :ops])))
    (is (= #{} (d/q q db [:sales])))
    (is (= [:pattern :pattern :input :pattern] (mapv :kind steps)))
    (is (= {:kind :input :access :given :cols [0] :variables '[?dept] :elements 2 :left-keys 0}
           (dissoc (steps 2) :retain)))
    (is (= :entity (:access (steps 1))))))

(deftest an-empty-collection-gives-no-rows
  (doseq [[q & inputs]
          [[in-depts []]
           [in-depts #{}]
           ['[:find ?name :in $ [?e ...] :where [?e :name ?name]] []]
           ['[:find ?name :in $ [?x ...] :where [?e :name ?name]] []]
           ['[:find ?name (count ?e) :in $ [?x ...] :where [?e :name ?name]] []]
           ['[:find (count ?e) :in $ [?dept ...] :where [?e :dept ?dept]] []]
           ['[:find ?e :in $ [?a ...] [?b ...] :where [?e :dept ?a]] [:eng] []]
           ['[:find ?e :in $ [[?a ?b]] :where [?e :dept ?a]] []]
           ['[:find ?name :in $ [?dept ...] :where [?e :name ?name] (not [?e :dept ?dept])] []]]]
    (is (= #{} (apply d/q q db inputs)) (pr-str q))
    (let [with-view (apply d/materialise db :v q inputs)]
      (is (= #{} (d/view with-view :v)))
      (is (= #{} (d/view (d/db-with with-view [{:db/id 9 :name "Zed" :dept :eng}]) :v))))))

(deftest a-repeated-element-counts-once
  (is (= (d/q in-depts db [:eng]) (d/q in-depts db [:eng :eng :eng])))
  (doseq [q ['[:find (count ?e) :in $ [?dept ...] :where [?e :dept ?dept]]
             '[:find (sum ?l) :in $ [?dept ...] :where [?e :dept ?dept] [?e :level ?l]]
             '[:find (sum ?l) :with ?e :in $ [?dept ...] :where [?e :dept ?dept] [?e :level ?l]]
             '[:find ?dept (count ?e) :in $ [?dept ...] :where [?e :dept ?dept]]]]
    (is (= (d/q q db [:eng :sales]) (d/q q db [:eng :sales :eng :sales :sales])) (pr-str q))
    (is (= (d/q q db [:eng :sales])
           (d/view (d/materialise db :v q [:sales :eng :eng]) :v)) (pr-str q)))
  (is (= #{[4]} (d/q '[:find (count ?e) :in $ [?dept ...] :where [?e :dept ?dept]]
                     db [:eng :sales :eng])))
  ;; Level 3 twice, level 5 and level 1: the sum of distinct values and of each person.
  (is (= #{[9]} (d/q '[:find (sum ?l) :in $ [?dept ...] :where [?e :dept ?dept] [?e :level ?l]]
                     db [:eng :sales :eng])))
  (is (= #{[12]} (d/q '[:find (sum ?l) :with ?e :in $ [?dept ...]
                        :where [?e :dept ?dept] [?e :level ?l]]
                      db [:eng :sales :eng]))))

(deftest two-collections-give-every-combination
  (let [q '[:find ?name :in $ [?dept ...] [?level ...]
            :where [?e :dept ?dept] [?e :level ?level] [?e :name ?name]]]
    (is (= #{["Ann"] ["Ed"]} (d/q q db [:eng :sales] [3])))
    (is (= #{["Ann"] ["Bob"] ["Ed"]} (d/q q db [:eng :sales] [3 5])))
    (is (= #{} (d/q q db [:ops] [3 1]))))
  (is (= #{[:a 1] [:a 2] [:b 1] [:b 2]}
         (d/q '[:find ?x ?y :in $ [?x ...] [?y ...] :where [1 :name _]] db [:a :b] [1 2])))
  (is (= #{["Ann" 10] ["Cy" 10]}
         (d/q '[:find ?name ?n :in $ [?e ...] ?n [?city ...]
                :where [?e :city ?city] [?e :name ?name]]
              db [1 2 3] 10 ["Oslo"]))))

(deftest a-tuple-binds-one-value-to-each-variable
  (let [q '[:find ?name :in $ [?dept ?level]
            :where [?e :dept ?dept] [?e :level ?level] [?e :name ?name]]]
    (is (= #{["Bob"]} (d/q q db [:eng 5])))
    (is (= #{["Bob"]} (d/q q db '(:eng 5))))
    (is (= #{["Bob"]} (d/q q db [:eng 5 :ignored])))
    (is (= #{} (d/q q db [:ops 3]))))
  (is (= #{["Bob"]}
         (d/q '[:find ?name :in $ [?dept _ ?level]
                :where [?e :dept ?dept] [?e :level ?level] [?e :name ?name]]
              db [:eng :skipped 5])))
  ;; A tuple is part of the seed, like a scalar, so the first pattern is planned alike.
  (let [steps #(mapv :access (:steps (d/explain (apply d/materialise db :v %&) :v)))]
    (is (= (steps '[:find ?e :in $ ?city ?level :where [?e :city ?city] [?e :level ?level]] "Oslo" 5)
           (steps '[:find ?e :in $ [?city ?level] :where [?e :city ?city] [?e :level ?level]]
                  ["Oslo" 5])))))

(deftest a-relation-binds-each-row
  (let [q '[:find ?name :in $ [[?dept ?level]]
            :where [?e :dept ?dept] [?e :level ?level] [?e :name ?name]]]
    (is (= #{["Bob"] ["Di"]} (d/q q db [[:eng 5] [:sales 1] [:ops 1]])))
    (is (= #{["Bob"] ["Di"]} (d/q q db #{[:eng 5] [:sales 1]})))
    (is (= #{["Bob"] ["Di"]} (d/q q db {:eng 5 :sales 1})))
    (is (= #{["Bob"]} (d/q q db [[:eng 5 :more] '(:eng 5)]))))
  (testing "a row is looked up on the variables already bound"
    (let [q '[:find ?name ?label :in $ [[?level ?label]]
              :where [?e :dept :eng] [?e :level ?level] [?e :name ?name]]
          steps (:steps (d/explain (d/materialise db :v q [[3 "mid"]]) :v))]
      (is (= #{["Ann" "mid"] ["Bob" "top"] ["Bob" "senior"]}
             (d/q q db [[3 "mid"] [5 "top"] [5 "senior"] [1 "new"]])))
      (is (= [0] (:cols (steps 2))))))
  (testing "an ignored position"
    (is (= #{[:eng] [:ops]}
           (d/q '[:find ?dept :in $ [[_ ?dept]] :where [_ :dept ?dept]]
                db [[1 :eng] [2 :ops] [3 :legal]])))))

(def ^:private not-a-collection
  "A collection input must be a collection or a sequence, such as a vector, a set or the result of map")

(def ^:private not-a-tuple
  "A tuple input must be a vector, a list or a sequence with a value for each position")

(deftest any-collection-or-sequence-is-an-argument
  ;; The argument is copied into a vector when the query is compiled, so a
  ;; view and its snapshot hold a value that cannot change.
  (let [stored (fn [db] (first (:definitions (d/snapshot db))))
        check (fn [label q expected arg copy]
                (is (= expected (d/q q db arg)) label)
                (let [v (d/materialise db :v q arg)]
                  (is (= expected (d/view v :v)) label)
                  (is (= [:materialise :v q [copy]] (stored v)) label)
                  (is (vector? (get-in (stored v) [3 0])) label)
                  (is (every? vector? (filter coll? (get-in (stored v) [3 0]))) label)
                  (is (= expected (d/view (d/restore (d/snapshot v)) :v)) label)
                  (is (= expected (d/view (d/db-with v [{:db/id 9 :name "Zed"}]) :v)) label)))]
    (testing "a collection binding"
      (doseq [[label arg] [["map" (map identity [:eng :ops])]
                           ["keys" (keys {:eng 1 :ops 2})]
                           ["vals" (vals {1 :eng 2 :ops})]
                           ["seq" (seq [:eng :ops])]
                           ["sort" (sort [:ops :eng])]
                           ["reverse" (reverse [:ops :eng])]
                           ["take" (take 2 (cycle [:eng :ops]))]
                           ["concat" (concat [:eng] [:ops])]
                           ["distinct" (distinct [:eng :eng :ops])]
                           ["rest" (rest [:x :eng :ops])]
                           ["cons" (cons :eng [:ops])]
                           ["subvec" (subvec [:x :eng :ops] 1)]
                           ["queue" (conj cljs.core/PersistentQueue.EMPTY :eng :ops)]
                           ["list" (list :eng :ops)]
                           ["set" #{:eng :ops}]]]
        (check label in-depts #{["Ann"] ["Bob"] ["Cy"]} arg (vec arg)))
      (check "range" (quote [:find ?e ?name :in $ [?e ...] :where [?e :name ?name]])
             #{[1 "Ann"] [2 "Bob"]} (range 1 3) [1 2])
      (check "an empty sequence" in-depts #{} (filter nil? [:eng]) []))
    (testing "a tuple binding"
      (let [q (quote [:find ?e :in $ [?d ?l] :where [?e :dept ?d] [?e :level ?l]])]
        (doseq [arg [(list :eng 5) (map identity [:eng 5]) (concat [:eng] [5 :spare]) (seq [:eng 5])]]
          (check (pr-str arg) q #{[2]} arg (vec arg)))))
    (testing "a relation binding, whose tuples are sequences too"
      (let [q (quote [:find ?e :in $ [[?d ?l]] :where [?e :dept ?d] [?e :level ?l]])]
        (doseq [arg [(map vector [:eng :ops] [5 5])
                     (for [d [:eng :ops]] (list d 5))
                     (map (fn [d] (map identity [d 5])) [:eng :ops])
                     (seq {:eng 5 :ops 5})
                     #{[:eng 5] (list :ops 5)}]]
          (check (pr-str arg) q #{[2] [3]} arg (mapv vec arg)))))))

(deftest inputs-that-are-refused
  (doseq [[expected q & inputs]
          [[not-a-collection in-depts :eng]
           [not-a-collection in-depts "eng"]
           [not-a-collection in-depts 7]
           ["Queries and inputs must use immutable finite values" in-depts [:eng nil]]
           [not-a-collection in-depts nil]
           [not-a-collection in-depts #js [:eng]]
           [not-a-collection in-depts #js {:eng 1}]
           ;; An element is a value, as a scalar input is. A sequence is not one.
           ["Queries and inputs must use immutable finite values" in-depts [(map identity [:eng])]]
           ["Queries and inputs must use immutable finite values" in-depts (map identity [:eng nil])]
           ["Queries and inputs must use immutable finite values"
            (quote [:find ?e :in $ ?d :where [?e :dept ?d]]) (map identity [:eng])]
           [not-a-tuple (quote [:find ?e :in $ [?d ?l] :where [?e :dept ?d] [?e :level ?l]]) nil]
           [not-a-tuple (quote [:find ?e :in $ [?d ?l] :where [?e :dept ?d] [?e :level ?l]]) #js [:eng 5]]
           [not-a-tuple (quote [:find ?e :in $ [[?d ?l]] :where [?e :dept ?d] [?e :level ?l]]) [#js [:eng 5]]]
           ["Queries and inputs must use immutable finite values" in-depts [js/NaN]]
           ["Expected :find, :where and one argument for each :in binding" in-depts]
           ["Expected :find, :where and one argument for each :in binding" in-depts [:eng] [:ops]]
           ["An :in variable is bound twice"
            '[:find ?e :in $ [?d ...] ?d :where [?e :dept ?d]] [:eng] :ops]
           ["An :in variable is bound twice"
            '[:find ?e :in $ [?d ?d] :where [?e :dept ?d]] [:eng :eng]]
           ["An :in variable is bound twice"
            '[:find ?e :in $ [[?d ?x]] [?x ...] :where [?e :dept ?d]] [] []]
           [not-a-tuple
            '[:find ?e :in $ [?d ?l] :where [?e :dept ?d] [?e :level ?l]] [:eng]]
           [not-a-tuple
            '[:find ?e :in $ [?d ?l] :where [?e :dept ?d] [?e :level ?l]] #{:eng 5}]
           [not-a-tuple
            '[:find ?e :in $ [?d ?l] :where [?e :dept ?d] [?e :level ?l]] :eng]
           [not-a-tuple
            '[:find ?e :in $ [[?d ?l]] :where [?e :dept ?d] [?e :level ?l]] [[:eng 5] [:ops]]]
           [not-a-tuple
            '[:find ?e :in $ [[?d ?l]] :where [?e :dept ?d] [?e :level ?l]] [:eng 5]]
           ["Queries and inputs must use immutable finite values"
            '[:find ?e :in $ [?d ?l] :where [?e :dept ?d] [?e :level ?l]] [:eng nil]]
           ["Queries and inputs must use immutable finite values"
            '[:find ?e :in $ [[?d ?l]] :where [?e :dept ?d] [?e :level ?l]] [[:eng 5] [nil 5]]]
           ["Queries and inputs must use immutable finite values"
            '[:find ?e :in $ [?d _] :where [?e :dept ?d]] [:eng nil]]
           [not-a-collection
            '[:find ?e :in $ [[?d ?l]] :where [?e :dept ?d] [?e :level ?l]] :eng]
           ["Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]"
            '[:find ?e :in $ [?d ... ?x] :where [?e :dept ?d]] [:eng]]
           ["Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]"
            '[:find ?e :in $ [[?d ?l] ...] :where [?e :dept ?d]] [[:eng 5]]]
           ["Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]"
            '[:find ?e :in $ [[?d ...]] :where [?e :dept ?d]] [[:eng]]]
           ["Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]"
            '[:find ?e :in $ [_ _] :where [?e :dept :eng]] [1 2]]
           ["Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]"
            '[:find ?e :in $ [] :where [?e :dept :eng]] []]
           ["Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]"
            '[:find ?e :in $ [:dept ...] :where [?e :dept :eng]] [:eng]]
           ["Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]"
            '[:find ?e :in $ _ :where [?e :dept :eng]] 1]
           ["Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]"
            '[:find ?e :in $ $other :where [?e :dept :eng]] []]]]
    (is (= expected (message #(apply d/q q db inputs))) (pr-str q inputs))
    (is (= expected (message #(apply d/materialise db :v q inputs))) (pr-str q inputs))))

(def ^:private views
  [[:by-dept in-depts [:eng :ops]]
   [:by-city '[:find ?name :in $ [?city ...] :where [?e :city ?city] [?e :name ?name]]
    ["Oslo" "Lima"]]
   [:by-id '[:find ?e ?name ?l :in $ [?e ...] :where [?e :name ?name] [?e :level ?l]] [1 3 7 9]]
   [:late '[:find ?name :in $ [?dept ...] :where [?e :level 5] [?e :dept ?dept] [?e :name ?name]]
    [:eng :sales]]
   [:headcount '[:find ?dept (count ?e) (sum ?l) :in $ [?dept ...]
                 :where [?e :dept ?dept] [?e :level ?l]]
    [:eng :sales :hr :eng]]
   [:total '[:find (count ?e) :in $ [?dept ...] :where [?e :dept ?dept]] [:eng :sales]]
   [:above '[:find ?name ?least :in $ [?least ...]
             :where [?e :level ?l] [(> ?l ?least)] [?e :name ?name]]
    [2 4]]
   [:outside '[:find ?name ?dept :in $ [?dept ...] :where [?e :name ?name] (not [?e :dept ?dept])]
    [:eng :ops]]
   [:pairs '[:find ?name :in $ [[?dept ?level]]
             :where [?e :dept ?dept] [?e :level ?level] [?e :name ?name]]
    [[:eng 5] [:sales 1] [:hr 2]]]
   [:labels '[:find ?name ?label :in $ [[?level ?label]]
              :where [?e :dept :eng] [?e :level ?level] [?e :name ?name]]
    [[3 "mid"] [5 "top"] [5 "senior"]]]
   [:tuple '[:find ?name :in $ [?dept ?level]
             :where [?e :dept ?dept] [?e :level ?level] [?e :name ?name]]
    [:eng 5]]
   [:product '[:find ?name ?x :in $ [?x ...] [?tag ...] :where [?e :tags ?tag] [?e :name ?name]]
    [1 2] [:a :c]]
   [:reports '[:find ?name :in $ [?boss ...] :where [?e :boss ?boss] [?e :name ?name]] [1 3]]
   [:tagged '[:find ?name ?tag :in $ [?tag ...] :where [?e :name ?name] [?e :tags ?tag]] [:a :c :z]]
   [:unseen '[:find ?dept (count ?e) :in $ [?x ...] :where [?e :dept ?dept]] [7 8]]
   [:unseen-pairs '[:find ?name :in $ [?x ...] [[?a ?b]] :where [?e :dept :eng] [?e :name ?name]]
    [7 8] [[1 2]]]
   [:shown '[:find ?name (count ?x) :in $ [?x ...] :where [?e :dept :eng] [?e :name ?name]] [1 2]]
   [:nobody-unseen '[:find ?dept (count ?e) :in $ [?x ...] :where [?e :dept ?dept]] []]
   ;; A view on a view, and one that passes its own collection on.
   [:busy '[:find ?dept :in $ [?n ...] :where [(:view :headcount) ?dept ?n _]] [1 2 3]]
   [:nobody in-depts []]])

(def ^:private edits
  [[[:db/add 4 :dept :eng]]
   [[:db/add 4 :dept :ops] [:db/add 1 :city "Pisa"]]
   [[:db/retract 2 :dept :eng] [:db/add 5 :level 5]]
   [{:db/id 6 :name "Flo" :dept :eng :city "Lima" :level 5 :boss 3}]
   [[:db/add 6 :tags :c] [:db/add 6 :tags :a] [:db/retract 1 :tags :a]]
   [[:db/retractEntity 3]]
   [{:db/id 7 :name "Gus" :dept :hr :city "Oslo" :level 2 :boss 1}
    {:db/id 9 :name "Hal" :dept :hr :city "Oslo" :level 2 :boss 7}]
   [[:db/add 7 :dept :sales] [:db/add 7 :level 1] [:db/add 2 :dept :eng]]
   [[:db/retractEntity 1] [:db/retractEntity 2] [:db/retractEntity 6]]
   [[:db/retractEntity 4] [:db/retractEntity 5] [:db/retractEntity 7] [:db/retractEntity 9]]
   [{:db/id 1 :name "Ann" :dept :eng :city "Oslo" :level 5}]])

(deftest views-with-inputs-follow-every-transaction
  (let [start (m/register db views)]
    (doseq [[k query & inputs] views]
      (is (= (apply d/q query start inputs) (d/view start k)) (str k)))
    (is (= #{["Ann"] ["Bob"] ["Cy"]} (d/view start :by-dept)))
    (let [end (m/follow start views edits)]
      (is (= #{["Ann"]} (d/view end :by-dept)))
      (is (= #{} (d/view end :nobody)))
      (testing "the inputs are stored and restored with the view"
        (let [back (d/restore (d/snapshot end))]
          (doseq [[k] views]
            (is (= (d/view end k) (d/view back k)) (str k)))
          (is (= #{["Ann"] ["Ivy"]}
                 (d/view (d/db-with back [{:db/id 12 :name "Ivy" :dept :ops}]) :by-dept))))))))

(deftest a-derived-attribute-takes-a-collection
  (let [db (d/derive db :watched {:type :boolean}
                     '[:find ?e ?flag :in $ [?dept ...] ?flag :where [?e :dept ?dept]]
                     [:eng :ops] true)
        q '[:find ?name :where [?e :watched true] [?e :name ?name]]
        later (d/db-with db [[:db/add 4 :dept :ops] [:db/add 1 :dept :sales]])]
    (is (= #{["Ann"] ["Bob"] ["Cy"]} (d/q q db)))
    (is (= #{["Bob"] ["Cy"] ["Di"]} (d/q q later)))
    (is (= {:db/id 4 :watched true} (d/pull later [:watched] 4)))
    (is (= #{["Bob"] ["Cy"] ["Di"]} (d/q q (d/restore (d/snapshot later)))))))

(deftest a-collection-is-the-union-of-its-elements
  ;; The same query with a scalar input, once for each element, is an
  ;; independent answer for a query with no aggregate.
  (let [scalar '[:find ?e ?name :in $ ?dept ?least
                 :where [?e :dept ?dept] [?e :level ?l] [(>= ?l ?least)] [?e :name ?name]]
        both '[:find ?e ?name :in $ [?dept ...] [?least ...]
               :where [?e :dept ?dept] [?e :level ?l] [(>= ?l ?least)] [?e :name ?name]]
        depts [:eng :ops :sales :hr]
        state (volatile! 7)
        roll (fn [n] (mod (vswap! state #(mod (+ (* % 1103515245) 12345) 2147483648)) n))
        pick (fn [xs] (nth xs (roll (count xs))))]
    (reduce
     (fn [db i]
       (let [e (inc (roll 12))
             tx (case (roll 4)
                  0 [[:db/retractEntity e]]
                  1 [[:db/add e :dept (pick depts)]]
                  2 [[:db/add e :level (roll 6)]]
                  [{:db/id e :name (str "p" e) :dept (pick depts) :level (roll 6)}])
             db (d/db-with db tx)
             chosen (vec (take (roll 4) (shuffle depts)))
             least (vec (take (roll 3) [(roll 6) (roll 6)]))]
         (is (= (apply set/union #{} (for [d chosen l least] (d/q scalar db d l)))
                (d/q both db chosen least)
                (d/view (d/materialise db :v both chosen least) :v))
             (str i " " chosen " " least))
         db))
     (d/empty-db schema) (range 300))))

(deftest a-join-on-an-unindexed-value-reads-the-column-once
  ;; Several bindings ask a column that has no index for a value. A fresh
  ;; query notes what they ask for and reads the column once.
  (let [pairs '[:find ?e ?f :where [?e :city ?c] [?f :city ?c]]
        v (d/materialise db :v pairs)]
    (is (= [:scan :arranged] (mapv :access (:steps (d/explain v :v)))))
    (is (= #{[1 1] [1 3] [3 1] [3 3] [2 2] [2 5] [5 2] [5 5] [4 4]} (d/q pairs db) (d/view v :v)))
    (is (= #{[9]} (d/q '[:find (count ?f) :with ?e :where [?e :city ?c] [?f :city ?c]] db)))
    (is (= #{[5]} (d/q '[:find (count ?f) :where [?e :city ?c] [?f :city ?c]] db)))
    (testing "a wildcard entity binds nothing, and a value nobody holds matches nothing"
      (is (= #{[1] [2] [3] [4] [5]} (d/q '[:find ?e :where [?e :city ?c] [_ :city ?c]] db)))
      (is (= #{} (d/q '[:find ?e :where [?e :name ?c] [_ :city ?c]] db))))
    (testing "a column that holds several values for an entity"
      (is (= #{[1 1] [1 2] [2 1] [2 2] [4 4]} (d/q '[:find ?e ?f :where [?e :tags ?t] [?f :tags ?t]] db))))
    (testing "a join far larger than the column"
      (let [n 400
            big (d/db-with (d/empty-db {:group {:type :int}})
                           (vec (for [e (range 1 (inc n))] {:db/id e :group (mod e 7)})))
            sizes (vals (frequencies (map #(mod % 7) (range 1 (inc n)))))]
        (is (= #{[n]} (d/q '[:find (count ?x) :where [?e :group ?g] [?x :group ?g]] big)))
        (is (= #{[(reduce + (map #(* % %) sizes))]}
               (d/q '[:find (count ?x) :with ?e :where [?e :group ?g] [?x :group ?g]] big)))))))

(deftest a-collection-of-any-size-is-the-union-of-its-elements
  ;; A fresh query answers a small collection with one run for each element
  ;; and a larger one in a single pass. Where it changes over depends on the
  ;; column and on what :find asks for, so each size on either side of every
  ;; limit must give the rows that the elements give one at a time.
  (let [n 300
        wide (d/db-with (d/empty-db {:code {:type :int} :label {:type :string} :kind {:type :keyword}
                                     :team {:type :string :index? true} :age {:type :int}
                                     :rank {:type :int :index? true}})
                        (vec (for [e (range 1 (inc n))]
                               (cond-> {:db/id e :code (mod (* e 7) 90) :label (str "l" (mod (* e 11) 80))
                                        :kind (keyword (str "k" (mod e 70))) :team (str "t" (mod e 75))
                                        :age (+ 20 (mod e 9))}
                                 (odd? e) (assoc :rank (mod e 5))))))
        element {:code #(* 2 %) :label #(str "l" (* 2 %)) :kind #(keyword (str "k" (* 2 %))) :team #(str "t" (* 2 %))}]
    (doseq [a [:code :label :kind :team]
            [find tail] [['[?e ?x] []]
                         ['[?x (count ?e)] []]
                         ['[?e ?x ?age] '[[?e :age ?age]]]
                         ['[?e] '[[?e :age 24]]]
                         ['[?x (sum ?age)] '[[?e :age ?age]]]
                         ['[?x (count ?e)] '[[?e :age 24]]]
                         ;; A reverse index answers an equality alone, so a run
                         ;; scans an indexed column for any other test of it.
                         ['[?e] '[[?e :rank _]]]
                         ['[?e] '[[?e :rank ?r] [(> ?r 1)]]]
                         ['[?x (count ?e)] '[[?e :rank ?r] [(> ?r 1)]]]
                         ['[?e ?x ?r] '[[?e :rank ?r] [(> ?r 1)]]]]
            k [1 2 3 4 5 8 9 15 16 17 31 32 33 63 64 65 130]]
      (let [many (-> [:find] (into find) (into '[:in $ [?x ...] :where]) (conj ['?e a '?x]) (into tail))
            one (-> [:find] (into find) (into '[:in $ ?x :where]) (conj ['?e a '?x]) (into tail))
            xs (mapv (element a) (range k))]
        (is (= (into #{} (mapcat #(d/q one wide %)) xs) (d/q many wide xs)) (pr-str many k))))))

