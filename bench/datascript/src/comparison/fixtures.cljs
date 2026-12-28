(ns comparison.fixtures
  "Shared by correctness checks and timings. Query and graph shapes follow
   DataScript 1.8.1 bench/datascript/bench/{datascript,bench}.cljc.
   The data is deterministic and all IDs survive transaction boundaries."
  (:require [datascript.core :as ds]
            [evacol.core :as d]))

(def schema {:name {:type :string} :last-name {:type :string}
             :age {:type :int} :sex {:type :keyword} :salary {:type :int}
             :alias {:type :string :many? true}})
(def reference {:alias {:db/cardinality :db.cardinality/many}})

(defn person [i]
  ;; Every size has a match for the five-clause query as well as a miss.
  (let [r (take 6 (rest (iterate #(mod (* 16807 %) 2147483647) (+ i 703))))
        [a b c e f g] r]
    {:db/id i
     :name (if (or (= i 1) (zero? (mod a 8))) "Ivan" (str "N" (mod a 8)))
     :last-name (str "L" (mod b 31))
     :age (if (= i 1) 35 (mod c 100))
     :sex (if (or (= i 1) (odd? e)) :male :female)
     :salary (mod f 100000)
     :alias (mapv #(str "A" (mod (+ b %) 17)) (range (if (= i 1) 2 (mod g 10))))}))

(def q4 '[:find ?e ?l ?a :where [?e :name "Ivan"] [?e :last-name ?l]
          [?e :age ?a] [?e :sex :male]])
(def q4-early '[:find ?e ?l ?a :where [?e :name "Ivan"] [?e :sex :male]
                [?e :last-name ?l] [?e :age ?a]])
(def q5 '[:find ?e ?n ?l ?a ?s ?al :in $ ?n ?a
          :where [?e :name ?n] [?e :age ?a] [?e :last-name ?l] [?e :sex ?s] [?e :alias ?al]])

;; Each case is [key query & scalar inputs]. The positive control changes
;; only one input, leaving the age, clauses and projection identical.
(def queries
  [[:q1 '[:find ?e :where [?e :name "Ivan"]]]
   [:q2 '[:find ?e ?a :where [?e :name "Ivan"] [?e :age ?a]]]
   [:q3 '[:find ?e ?a :where [?e :name "Ivan"] [?e :age ?a] [?e :sex :male]]]
   [:q4 q4]
   [:q4-early q4-early]
   [:q5-miss q5 "Anastasia" 35]
   [:q5-hit q5 "Ivan" 35]
   [:qpred1 '[:find ?e ?s :where [?e :salary ?s] [(> ?s 50000)]]]
   [:qpred2 '[:find ?e ?s :in $ ?min :where [?e :salary ?s] [(> ?s ?min)]] 50000]])

(def salary-count '[:find (count ?e) :where [?e :salary ?s] [(> ?s 50000)]])
(def salary-controls
  [[:salary-count salary-count]
   [:salary-ids '[:find ?e :where [?e :salary ?s] [(> ?s 50000)]]]])

;; DataScript's benchmark has no plain join between entities. Its schema
;; does give people a many-valued `:follows` reference, which wide-db
;; arranges as a tree for the recursive `follows` rule. This is that tree
;; over consecutive IDs, cut off at n people. Each person follows the next
;; three whom nobody follows yet, so everyone but the first has exactly
;; one follower.
(def follow-schema (assoc schema :follows {:type :ref :many? true}))
(def follow-reference
  (assoc reference :follows {:db/valueType :db.type/ref
                             :db/cardinality :db.cardinality/many}))

;; The same people, each also known by an email. The address is unique,
;; and a map that carries one is about the person who holds it.
(def keyed-schema (assoc follow-schema :email {:type :string :unique? true :upsert? true}))
(def keyed-reference (assoc follow-reference :email {:db/unique :db.unique/identity}))

(defn follower [n i]
  (assoc (person i) :follows
         (filterv #(<= % n) (range (dec (* 3 i)) (+ 2 (* 3 i))))))

(def both-ends '[:find ?e ?f :where [?e :name "Ivan"] [?e :follows ?f] [?f :sex :male]])
(def both-ends-reversed
  '[:find ?e ?f :where [?f :sex :male] [?e :follows ?f] [?e :name "Ivan"]])

;; The first two steps of that rule as plain joins behind q1's filter,
;; then two joins on a value that is not a reference. Salaries are unique
;; in this fixture, so the value joins use surname and age.
(def joins
  [[:follows '[:find ?e ?f :where [?e :name "Ivan"] [?e :follows ?f]]]
   [:follows-age '[:find ?e ?f ?a :where [?e :name "Ivan"] [?e :follows ?f] [?f :age ?a]]]
   [:followers '[:find ?e ?f :where [?f :name "Ivan"] [?e :follows ?f]]]
   [:two-steps '[:find ?e ?g :where [?e :name "Ivan"] [?e :follows ?f] [?f :follows ?g]]]
   [:both-ends both-ends]
   [:both-ends-reversed both-ends-reversed]
   [:all-follows '[:find ?e ?f ?a :where [?e :follows ?f] [?f :age ?a]]]
   [:same-surname '[:find ?y :where [1 :last-name ?l] [?y :last-name ?l]]]
   [:same-age '[:find ?x ?y :where [?x :name "Ivan"] [?x :age ?a]
                [?y :age ?a] [?y :name "Ivan"] [(< ?x ?y)]]]])

;; The same tree with its edges also stored the other way round. Each
;; person's one follower is their single-valued `:leader`, so a pull can go
;; up to one leader, down to three people, or along either reference to
;; its end. DataScript returns :db/id only where the pattern names it.
(def org-schema (assoc follow-schema :leader {:type :ref}))
(def org-reference (assoc follow-reference :leader {:db/valueType :db.type/ref}))

(defn member [n i]
  (cond-> (follower n i) (< 1 i) (assoc :leader (quot (inc i) 3))))

(def with-leader [:db/id :name {:leader [:db/id :name]}])
(def with-follows [:db/id :name {:follows [:db/id :name]}])
(def with-led [:db/id :name {:_leader [:db/id :name]}])
(def with-leaders '[:db/id :name {:leader ...}])
(def with-tree '[:db/id :name {:follows ...}])

(def graph-shapes
  [[:wide 3 3] [:wide 5 3] [:wide 7 3] [:wide 4 6]
   [:long 10 3] [:long 30 3] [:long 30 5]])

(defn edges [[kind depth width]]
  (letfn [(tree [e remaining]
            (when (pos? remaining)
              (mapcat (fn [c] (cons [e c] (tree c (dec remaining))))
                      (range (* e width) (* (inc e) width)))))]
    (mapv (fn [[x y]] [:db/add x :link y])
          (if (= kind :wide)
            (tree 1 depth)
            (for [c (range width) t (range depth)
                  :let [x (+ 1 (* c (inc depth)) t)]]
              [x (inc x)])))))

(defn graph [tx]
  [(d/db-with (d/empty-db {:link {:type :ref :many? true}}) tx)
   (ds/db-with (ds/empty-db {:link {:db/valueType :db.type/ref
                                    :db/cardinality :db.cardinality/many}}) tx)])

(defn reachable [ref]
  (ds/q '[:find ?x ?y :in $ % :where (path ?x ?y)] ref
        '[[(path ?x ?y) [?x :link ?y]]
          [(path ?x ?y) [?x :link ?z] (path ?z ?y)]]))
