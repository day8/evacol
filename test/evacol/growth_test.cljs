(ns evacol.growth-test
  "A fresh query costs in proportion to the rows it reads. It stops doing
   so when a step collects the rows of the step before it in an array and
   takes them off the front one at a time: V8 moves a large array for
   every item taken, so the cost grows with the square of the rows. A
   sequence over an eduction does exactly that with everything one input
   produces. The first test counts such arrays, while a query runs and
   while a caller walks the rows of a column. The second counts the rows
   that a negation compares. Neither reads a clock."
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]
            [evacol.query :as query]))

(defn- company
  "n people in 31 groups and two kinds, each with an amount, two tags, a
   title of its own, the title of another person and a reference to the
   next person. Only the attributes of the schema are stored. A view
   holds the group of each person."
  [n schema]
  (let [attrs (conj (vec (keys schema)) :db/id)]
    (-> (d/db-with (d/empty-db schema)
                   (mapv (fn [i] (select-keys {:db/id i :group (str "g" (mod i 31)) :amount (mod (* i 7919) 1000)
                                               :kind (if (odd? i) :odd :even) :label (if (odd? i) :odd :even)
                                               :tags [(str "t" (mod i 5)) (str "u" (mod i 3))]
                                               :title (str "T" i) :other (str "T" (inc (mod (* 7 i) n)))
                                               :next (inc (mod i n))}
                                              attrs))
                         (range 1 (inc n))))
        (d/materialise :grouped '[:find ?e ?g :where [?e :group ?g]]))))

(def ^:private schema
  {:group {:type :string} :amount {:type :int} :kind {:type :keyword}
   :label {:type :keyword :index? true} :tags {:type :string :many? true}
   :title {:type :string} :other {:type :string} :next {:type :ref}})

(defn- shifts
  "How many times f takes the first item off an array of more than 1,024."
  [f]
  (let [proto (.-prototype js/Array)
        shift (.-shift proto)
        n (volatile! 0)]
    (set! (.-shift proto)
          (fn []
            (this-as this
              (when (< 1024 (.-length this)) (vswap! n inc))
              (.call shift this))))
    (try (f) (finally (set! (.-shift proto) shift)))
    @n))

(def ^:private queries
  "Each sends the many rows of one step into a step of another kind."
  [["an aggregate over two columns" '[:find ?g (count ?e) (sum ?a) :where [?e :group ?g] [?e :amount ?a]]]
   ["a join through a reference" '[:find ?e ?f ?a :where [?e :next ?f] [?f :amount ?a]]]
   ["an expression" '[:find ?e ?d :where [?e :amount ?a] [(* ?a 2) ?d]]]
   ["a negation" '[:find ?e ?g :where [?e :group ?g] (not [?e :kind :odd])]]
   ["get-else" '[:find ?e ?g ?a :where [?e :group ?g] [(get-else $ ?e :amount 0) ?a]]]
   ;; The entity of this get-else comes from a join, so no column answers
   ;; it, and it runs as a step.
   ["get-else on a joined entity"
    '[:find ?e ?f ?a :where [?e :next ?f] [?f :group ?g] [(get-else $ ?f :amount 0) ?a]]]
   ["a many-valued attribute" '[:find ?g (count ?t) :where [?e :group ?g] [?e :tags ?t]]]
   ;; Two tags for each person, so this step has twice the rows of the others.
   ["a many-valued attribute before a column" '[:find ?e ?t ?a :where [?e :tags ?t] [?e :amount ?a]]]
   ["a column joined to another column on its value" '[:find ?e ?f :where [?e :title ?t] [?f :other ?t]]]
   ;; The third clause is the one with many rows: half the people have the label.
   ["a later clause that reads a reverse index"
    '[:find ?e ?a :in $ ?t :where [?x :title ?t] [?x :label ?k] [?e :label ?k] [?e :amount ?a]] "T1"]
   ;; A view has no column, so its rows are joined through an arrangement.
   ["a view joined on a value" '[:find ?e ?f :where [?e :amount 7] [?e :group ?g] [(:view :grouped) ?f ?g]]]
   ["an or of two columns" '[:find ?e ?v :where (or [?e :group ?v] [?e :kind ?v])]]
   ["an or of two values" '[:find ?e :where (or [?e :kind :odd] [?e :amount 7])]]
   ["an or after a column" '[:find ?e ?g :where [?e :group ?g] (or [?e :kind :odd] [?e :amount 7])]]
   ["an or-join with a variable of its own"
    '[:find ?g :where (or-join [?g] (and [?e :group ?g] [?e :amount ?a] [(>= ?a 0)]))]]
   ["an or-join after a column"
    '[:find ?e ?g :where [?e :group ?g] (or-join [?e] [?e :kind :odd] (and [?e :next ?f] [?f :amount 7]))]]
   ["a value joined to a column with no index"
    '[:find (count ?e) (sum ?a) :in $ [?k ...] :where [?e :kind ?k] [?e :amount ?a]] [:odd :even]]
   ["a value joined through a reverse index"
    '[:find (count ?e) (sum ?a) :in $ [?k ...] :where [?e :label ?k] [?e :amount ?a]] [:odd :even]]])

(deftest no-step-takes-its-rows-off-the-front-of-a-large-array
  (let [db (company 3000 schema)
        ;; The same people in blocks of 4,096 rows. A column with one value
        ;; for each person is then a single block, so that read as a
        ;; sequence it would wait in one array.
        wide (company 3000 (update-vals schema #(assoc % :block-size 4096)))
        ;; An entity with more values than a block holds gets a block of
        ;; its own, as long as its values are many.
        crowd (d/db-with (d/empty-db {:tags {:type :int :many? true}}) [{:db/id 1 :tags (vec (range 30000))}])]
    (doseq [[blocks db] [["blocks of 512 rows" db] ["blocks of 4,096 rows" wide]]
            [label query & inputs] queries]
      (let [rows (volatile! nil)
            n (shifts #(vreset! rows (apply d/q query db inputs)))]
        (is (seq @rows) label)
        (is (zero? n) (str label ", " blocks ": " n " items were taken off the front of an array of more than 1,024"))))
    ;; A caller may walk the rows of a column as a sequence. However long
    ;; a block is, they wait a slice of it at a time.
    (doseq [[label db attr expected] [["blocks of 512 rows" db :amount 3000]
                                      ["a column in one block" wide :amount 3000]
                                      ["one entity with 30,000 values" crowd :tags 30000]]]
      (let [rows (volatile! 0)
            n (shifts #(vreset! rows (count (map first (d/datoms db attr)))))]
        (is (= expected @rows) label)
        (is (zero? n) (str "d/datoms as a sequence, " label ": " n
                           " items were taken off the front of an array of more than 1,024"))))))

(defn- comparisons
  "How many rows f compares with a binding. The function that compares
   them is replaced by one that counts, for as long as f runs."
  [f]
  (let [unify query/unify
        n (volatile! 0)]
    (set! query/unify (fn [terms binding row] (vswap! n inc) (unify terms binding row)))
    (try (f) (finally (set! query/unify unify)))
    @n))

(deftest a-negation-stops-at-the-first-row-that-fits
  ;; 400 people in ten groups. A binding that a negation removes has 40
  ;; rows that fit, and one of them settles it.
  (let [people 400
        db (d/db-with (d/empty-db {:grp {:type :int} :other {:type :int}
                                   :lab {:type :keyword :index? true} :lab2 {:type :keyword :index? true}
                                   :vals {:type :int :many? true}})
                      (mapv (fn [i] (cond-> {:db/id i :grp (mod i 10) :other (+ 5 (mod i 10))
                                             :lab (keyword (str "k" (mod i 10)))
                                             :lab2 (keyword (str "k" (+ 5 (mod i 10))))}
                                      (even? i) (assoc :vals (vec (range 40)))))
                            (range 1 (inc people))))]
    (doseq [[label query expected]
            [["a value that another column has" '[:find ?e :where [?e :grp ?g] (not [_ :other ?g])] 200]
             ["a value that an indexed column has" '[:find ?e :where [?e :lab ?g] (not [_ :lab2 ?g])] 200]
             ["a constant that a column has" '[:find ?e :where [?e :grp ?g] (not [_ :other 7])] 0]
             ["any value of a many-valued attribute" '[:find ?e ?g :where [?e :grp ?g] (not [?e :vals _])] 200]
             ["missing? on a many-valued attribute" '[:find ?e ?g :where [?e :grp ?g] [(missing? $ ?e :vals)]] 200]]]
      (let [rows (volatile! nil)
            n (comparisons #(vreset! rows (d/q query db)))]
        (is (= expected (count @rows)) label)
        ;; One comparison for each binding is enough. A negation that read
        ;; on would compare 33 rows for a binding.
        (is (<= 1 n (* 2 people)) (str label ": " n " rows were compared for " people " bindings"))))))
