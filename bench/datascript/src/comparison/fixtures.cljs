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

;; Queries that accept any of several values, or either of two clauses.
;; The people are those of the first suite. A second pair of databases
;; indexes the surname in both libraries.
(def indexed-schema (assoc-in schema [:last-name :index?] true))
(def indexed-reference (assoc reference :last-name {:db/index true}))

(def by-names '[:find ?e :in $ [?n ...] :where [?e :name ?n]])
(def by-surnames '[:find ?e ?l :in $ [?l ...] :where [?e :last-name ?l]])
(def by-ids '[:find ?e ?n ?a :in $ [?e ...] :where [?e :name ?n] [?e :age ?a]])
(def either '[:find ?e :where (or [?e :name "Ivan"] [?e :age 35])])

;; Each case is [key query & inputs]. An input that is a function takes the
;; number of people.
(def choices
  [[:in-names-2 by-names ["Ivan" "N3"]]
   [:in-surnames-16 by-surnames (mapv #(str "L" (* 2 %)) (range 16))]
   [:in-names-q4 '[:find ?e ?l ?a :in $ [?n ...]
                   :where [?e :name ?n] [?e :last-name ?l] [?e :age ?a] [?e :sex :male]]
    ["Ivan" "N3"]]
   [:in-ids-40 by-ids (fn [n] (mapv #(inc (mod (* 521 %) n)) (range 40)))]
   [:in-ids-1024 by-ids (fn [n] (mapv #(inc (mod (* 521 %) n)) (range 1024)))]
   [:in-after-lookup '[:find ?e ?s :in $ [?l ...]
                       :where [?e :name "Ivan"] [?e :last-name ?l] [?e :salary ?s]]
    (mapv #(str "L" (* 2 %)) (range 16))]
   [:in-pairs '[:find ?e :in $ [[?n ?a]] :where [?e :name ?n] [?e :age ?a]]
    (mapv (fn [i] [(if (even? i) "Ivan" "N3") (+ 30 i)]) (range 8))]
   [:in-count '[:find ?n (count ?e) :in $ [?n ...] :where [?e :name ?n]] ["Ivan" "N3" "N5"]]
   [:or-two either]
   [:or-count '[:find (count ?e) :where (or [?e :name "Ivan"] [?e :age 35])]]
   [:or-then-join '[:find ?e ?l ?a :where (or [?e :name "Ivan"] [?e :last-name "L7"])
                    [?e :last-name ?l] [?e :age ?a] [?e :sex :male]]]
   [:or-after-join '[:find ?e ?s :where [?e :name "Ivan"] [?e :salary ?s] [?e :age ?a]
                     (or [(< ?a 20)] [(> ?s 90000)])]]
   [:or-join '[:find ?e :where [?e :name "Ivan"]
               (or-join [?e] [?e :age 35] (and [?e :alias ?x] [(= ?x "A3")]))]]])

;; Rules, over the people of the queries. Each query is one of the queries
;; above with its clauses moved into rules, so a rule can be timed beside
;; the clauses it stands for.
(def rules
  '[[(named ?e ?n) [?e :name ?n]]
    [(man ?e) [?e :sex :male]]
    [(ivan-man ?e) (named ?e "Ivan") (man ?e)]
    [(ivan-or-35 ?e) [?e :name "Ivan"]]
    [(ivan-or-35 ?e) [?e :age 35]]
    [(aged-35-or-a3 ?e) [?e :age 35]]
    [(aged-35-or-a3 ?e) [?e :alias ?x] [(= ?x "A3")]]])

(def ruled-q4 '[:find ?e ?l ?a :in $ %
                :where (named ?e "Ivan") [?e :last-name ?l] [?e :age ?a] (man ?e)])
(def ruled-q4-early '[:find ?e ?l ?a :in $ %
                      :where (ivan-man ?e) [?e :last-name ?l] [?e :age ?a]])
(def ruled-either '[:find ?e :in $ % :where (ivan-or-35 ?e)])
(def ruled-or-join '[:find ?e :in $ % :where [?e :name "Ivan"] (aged-35-or-a3 ?e)])
(def written-or-join '[:find ?e :where [?e :name "Ivan"]
                       (or-join [?e] [?e :age 35] (and [?e :alias ?x] [(= ?x "A3")]))])

;; Each case is [key query-with-rules the-same-query-written-out].
(def ruled
  [[:rule-one ruled-q4 q4]
   [:rule-nested ruled-q4-early q4-early]
   [:rule-two ruled-either either]
   [:rule-two-after ruled-or-join written-or-join]])

;; Optional values. The people of the nested pulls, where one in four has
;; no salary. A pattern names :db/id at each depth, since DataScript
;; returns the ID only where the pattern asks for it.
(defn unsalaried [n i]
  (cond-> (member n i) (zero? (mod i 4)) (dissoc :salary)))

(def card [:db/id :name :age :salary])
(def card-with-leader [:db/id :name :age {:leader [:db/id :name :age]}])
(def salary-or-zero '[:find ?e ?s :where [?e :name _] [(get-else $ ?e :salary 0) ?s]])
(def low-paid
  '[:find (count ?e) :where [?e :name _] [(get-else $ ?e :salary 0) ?s] [(< ?s 50000)]])
(def unpaid '[:find ?e :where [?e :name _] [(missing? $ ?e :salary)]])
(def ivan-ids '[:find ?e :where [?e :name "Ivan"]])
(def cards '[:find (pull ?e [:db/id :name :age :salary]) :in $ [?e ...] :where [?e :name _]])
(def nested-cards
  '[:find (pull ?e [:db/id :name :age {:leader [:db/id :name :age]}])
    :in $ [?e ...] :where [?e :name _]])
(def ivan-cards '[:find (pull ?e [:db/id :name :age :salary]) :where [?e :name "Ivan"]])
;; Each Ivan with the people that Ivan leads, read from the other end of
;; the reference.
(def ivan-teams
  '[:find (pull ?e [:db/id :name {:_leader [:db/id :name]}]) :where [?e :name "Ivan"]])
(def ivan-nested-cards
  '[:find (pull ?e [:db/id :name :age {:leader [:db/id :name :age]}]) :where [?e :name "Ivan"]])

;; The other forms of :find, over the people of the optional values.
;; DataScript has each form, so every fresh row here is like for like.
(def ivan-count '[:find (count ?e) . :where [?e :name "Ivan"]])
(def ivan-range '[:find [(count ?e) (min ?a) (max ?a)] :where [?e :name "Ivan"] [?e :age ?a]])
(def ivan-collection '[:find [?e ...] :where [?e :name "Ivan"]])
(def ivan-keyed '[:find ?e ?a :keys id age :where [?e :name "Ivan"] [?e :age ?a]])
(def ivan-card-collection
  '[:find [(pull ?e [:db/id :name :age :salary]) ...] :where [?e :name "Ivan"]])

;; A list in an order. No query sorts, so the caller sorts what it reads.
;; The rows carry the key beside the ID, or beside the map itself.
(def by-age '[:find ?a ?e :where [?e :age ?a]])
(def cards-by-age '[:find ?a (pull ?e [:db/id :name :age :salary]) :where [?e :age ?a]])
(def page-cards
  '[:find [(pull ?e [:db/id :name :age :salary]) ...] :in $ [?e ...] :where [?e :name _]])

;; Order and windows. The people of the queries workload. DataScript has no
;; order, so its side runs the plain query, and the caller sorts the rows
;; with one of the comparators below and takes the window.
(def paid '[:find ?s ?e :where [?e :salary ?s]])
(def best-paid '[:find ?s ?e :where [?e :salary ?s] :order-by [?s :desc] :limit 20])
(def paid-in-order '[:find ?s ?e :where [?e :salary ?s] :order-by [?s :desc]])
(def surnamed '[:find ?l ?e :where [?e :last-name ?l]])
(def first-surnames '[:find ?l ?e :where [?e :last-name ?l] :order-by ?l :limit 20])
(def surnames-in-order '[:find ?l ?e :where [?e :last-name ?l] :order-by ?l])
;; The same window in two other forms of :find: each row as a map, and the
;; first row alone.
(def best-paid-maps
  '[:find ?s ?e :keys pay id :where [?e :salary ?s] :order-by [?s :desc] :limit 20])
(def best-paid-one '[:find [?s ?e] :where [?e :salary ?s] :order-by [?s :desc]])
(def best-paid-card [:db/id :name :age])
(def best-paid-cards
  '[:find ?s (pull ?e [:db/id :name :age]) :where [?e :salary ?s] :order-by [?s :desc] :limit 20])

(defn highest-first [a b]
  (let [c (- (nth b 0) (nth a 0))] (if (zero? c) (- (nth a 1) (nth b 1)) c)))

(defn by-text [a b]
  (let [c (compare (nth a 0) (nth b 0))] (if (zero? c) (- (nth a 1) (nth b 1)) c)))
