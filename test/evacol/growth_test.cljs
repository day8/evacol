(ns evacol.growth-test
  "A fresh query costs in proportion to the rows it reads. It stops doing
   so when a step collects the rows of the step before it in an array and
   takes them off the front one at a time: V8 moves a large array for
   every item taken, so the cost grows with the square of the rows. A
   sequence over an eduction does exactly that with everything one input
   produces. The first test counts such arrays, which no clock can
   disturb. The second compares the time of two sizes."
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]))

(defn- company
  "n people in 31 groups and two kinds, each with an amount, two tags, a
   title of its own, the title of another person and a reference to the
   next person. Only the attributes of the schema are stored."
  [n schema]
  (let [attrs (conj (vec (keys schema)) :db/id)]
    (d/db-with (d/empty-db schema)
               (mapv (fn [i] (select-keys {:db/id i :group (str "g" (mod i 31)) :amount (mod (* i 7919) 1000)
                                           :kind (if (odd? i) :odd :even) :label (if (odd? i) :odd :even)
                                           :tags [(str "t" (mod i 5)) (str "u" (mod i 3))]
                                           :title (str "T" i) :other (str "T" (inc (mod (* 7 i) n)))
                                           :next (inc (mod i n))}
                                          attrs))
                     (range 1 (inc n))))))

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
   ["a many-valued attribute" '[:find ?g (count ?t) :where [?e :group ?g] [?e :tags ?t]]]
   ;; Two tags for each person, so this step has twice the rows of the others.
   ["a many-valued attribute before a column" '[:find ?e ?t ?a :where [?e :tags ?t] [?e :amount ?a]]]
   ["a column joined to another column on its value" '[:find ?e ?f :where [?e :title ?t] [?f :other ?t]]]
   ;; The third clause is the one with many rows: half the people have the label.
   ["a later clause that reads a reverse index"
    '[:find ?e ?a :in $ ?t :where [?x :title ?t] [?x :label ?k] [?e :label ?k] [?e :amount ?a]] "T1"]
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
        ;; The same people with each column in one block, so that a column
        ;; read as a sequence would wait in one array.
        wide (company 3000 (update-vals schema #(assoc % :block-size 4096)))]
    (doseq [[blocks db] [["blocks of 512 rows" db] ["one block for each column" wide]]
            [label query & inputs] queries]
      (let [rows (volatile! nil)
            n (shifts #(vreset! rows (apply d/q query db inputs)))]
        (is (seq @rows) label)
        (is (zero? n) (str label ", " blocks ": " n " items were taken off the front of an array of more than 1,024"))))
    ;; The rows of a column, walked as a sequence, wait one block at a time.
    (let [rows (volatile! 0)
          n (shifts #(vreset! rows (count (map first (d/datoms db :amount)))))]
      (is (= 3000 @rows))
      (is (zero? n) "d/datoms as a sequence"))))

(defn- best
  "The shortest of n timings of f, in milliseconds."
  [n f]
  (apply min (repeatedly n #(let [start (js/performance.now)]
                             (f)
                             (- (js/performance.now) start)))))

(deftest a-fresh-query-grows-with-its-rows
  ;; Seventeen times the rows take 20 to 30 times as long, a little over
  ;; their share because the collector has more to do. With an array taken
  ;; from the front they take several hundred times as long. A bound of a
  ;; hundred is far from both, on a machine of any speed.
  (let [columns (select-keys schema [:group :amount :next])
        small (company 6000 columns)
        large (company 100000 columns)]
    (doseq [[label query] (take 2 queries)]
      (let [run (fn [db] (count (d/q query db)))
            _ (run small)
            fast (best 7 #(run small))
            slow (best 2 #(run large))]
        (is (< (/ slow fast) 100)
            (str label ": " (.toFixed fast 1) " ms for 6,000 people and " (.toFixed slow 1) " ms for 100,000"))))))
