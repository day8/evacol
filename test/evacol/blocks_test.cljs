(ns evacol.blocks-test
  "A table finds its blocks through a directory that sits behind an opaque
   token, and storage answers questions about a whole column from the
   blocks. The first test runs generated transactions over every stored
   type and three block sizes, and after each one asks every reader of
   storage for its answer and compares it with one worked out from a plain
   map of the facts. At the end it asks every earlier database again. The
   others say when two tables are equal, and that no buffer can be reached
   from a database or from the rows it hands out. None reads a clock."
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.comparison :as cmp]
            [evacol.core :as d]
            [evacol.simd :as simd]
            [evacol.storage :as s]))

(defn- rng [seed]
  (let [s (volatile! (inc (mod seed 2147483646)))]
    (fn [n]
      (vswap! s #(mod (* 48271 %) 2147483647))
      (mod (quot @s 7) n))))

(def ^:private attrs
  "Each attribute with its schema entry and a function that draws a value
   for an entity. The pools are small, so values repeat, except for :u."
  {:i [{:type :int} (fn [r _] (- (r 200) 100))]
   ;; Both zeros are stored, and an aggregate has to give back the right one.
   :l [{:type :long} (fn [r _] (let [x (r 43)] (if (> x 39) (js/parseFloat "-0") (* 1000000007 (- x 20)))))]
   :d [{:type :double} (fn [r _] (let [x (r 85)] (if (> x 80) (js/parseFloat "-0") (/ (- x 40) 8))))]
   :s [{:type :string} (fn [r _] (str "s" (r 12)))]
   :u [{:type :string} (fn [r e] (str "u" e "." (r 3)))]
   :k [{:type :keyword :index? true} (fn [r _] (keyword (str "k" (r 5))))]
   :b [{:type :boolean} (fn [r _] (odd? (r 2)))]
   :r [{:type :ref} (fn [r _] (inc (r 3000)))]
   :x [{:type :any} (fn [r _] (nth [1 "1" :one [1 2] {:a 1} false 2.5] (r 7)))]
   :is [{:type :int :many? true} (fn [r _] (r 9))]
   :ks [{:type :keyword :many? true :index? true} (fn [r _] (keyword (str "m" (r 4))))]})

(def ^:private names (vec (sort (keys attrs))))
(defn- many? [a] (get-in attrs [a 0 :many?]))
(defn- draw [r a e] ((get-in attrs [a 1]) r e))

;; The model is a map from attribute to entity to the set of its values. A
;; transaction touches an entity's attribute once, or one value of a
;; many-valued attribute once, so that the order of its parts means nothing.
(defn- touch [a e v] (if (many? a) [e a v] [e a]))

(defn- add [state a e v]
  (let [old (get-in state [:model a e])]
    (if (or (contains? old v) (contains? (:touched state) (touch a e v)))
      state
      (-> state
          (update :tx conj [:db/add e a v])
          (update :touched conj (touch a e v))
          (assoc-in [:model a e] (if (many? a) (conj (or old #{}) v) #{v}))))))

(defn- retract [state a e v]
  (let [old (get-in state [:model a e])]
    (if (or (not (contains? old v)) (contains? (:touched state) (touch a e v)))
      state
      (-> state
          (update :tx conj [:db/retract e a v])
          (update :touched conj (touch a e v))
          (update-in [:model a] #(if (= #{v} old) (dissoc % e) (assoc % e (disj old v))))))))

(defn- entity [r state e]
  (reduce (fn [state a]
            (if (zero? (r 6))
              state
              (reduce (fn [state _] (add state a e (draw r a e))) state (range (if (many? a) (inc (r 3)) 1)))))
          state names))

(defn- transaction
  "A transaction of one of eight kinds, with the model as it leaves it."
  [r model top]
  (let [state {:tx [] :model model :touched #{}}
        attr (fn [] (nth names (r (count names))))
        pick (fn [state a] (let [es (vec (sort (keys (get-in state [:model a]))))]
                             (when (seq es) (nth es (r (count es))))))
        edit (fn [state _] (let [a (attr)] (if-some [e (pick state a)] (add state a e (draw r a e)) state)))
        lose (fn [state _] (let [a (attr)]
                             (if-some [e (pick state a)]
                               (let [vs (vec (sort-by pr-str (get-in state [:model a e])))]
                                 (retract state a e (nth vs (r (count vs)))))
                               state)))]
    (case (r 8)
      0 (edit state nil)
      1 (lose state nil)
      2 (reduce edit state (range (inc (r 12))))
      3 (reduce lose state (range (inc (r 12))))
      ;; New entities after the last, which fill the last block and start others.
      4 (reduce #(entity r %1 %2) state (range (inc top) (+ top 2 (r 40))))
      ;; Entities at scattered IDs: before the first block, between blocks, in them.
      5 (reduce #(entity r %1 %2) state (repeatedly (inc (r 6)) #(inc (r (+ top 3000)))))
      ;; One attribute loses a run of entities, which empties whole blocks.
      6 (let [a (attr)
              es (vec (sort (keys (get model a))))]
          (if (empty? es)
            state
            (let [from (r (count es))]
              (reduce (fn [state e] (reduce #(retract %1 a e %2) state (get-in model [a e])))
                      state (subvec es from (min (count es) (+ from 1 (r 30))))))))
      7 (reduce lose (reduce edit (entity r state (inc top)) (range (r 6))) (range (r 6))))))

(defn- questions
  "The comparisons to ask of a column, with a value it holds if it has one."
  [kind values r]
  (let [v (when (seq values) (nth values (r (count values))))]
    (concat [[nil nil] ['= ::absent] ['not= ::absent]]
            (when (some? v) [['= v] ['not= v]])
            (when (and (some? v) (#{:int :long :double :ref} kind)) (map #(vector % v) '[< <= > >=]))
            (when (= kind :string) [['starts-with? "s1"] ['ends-with? "0"] ['includes? "1"]]))))

;; Of two numbers that compare equal an aggregate keeps the later one, so
;; the least of 0 and then -0 is -0. Rows are read in entity order.
(defn- least [xs] (reduce (fn [a x] (if (< a x) a x)) js/Infinity xs))
(defn- greatest [xs] (reduce (fn [a x] (if (> a x) a x)) (- js/Infinity) xs))

(defn- same-numbers?
  "Equal results in which each number is the same number, zero for zero."
  [expected actual]
  (and (= expected actual)
       (every? true? (map #(js/Object.is %1 %2) (first expected) (first actual)))))

(defn- asks
  "Queries that one column answers, against answers worked out from the
   rows that d/datoms gives. Those with two comparisons are many, and are
   asked when ranges? is set."
  [label db ranges?]
  (let [truthy (into #{} (keep (fn [[e v]] (when v e))) (d/datoms db :b))]
    (doseq [a [:i :l :d :is]]
      (let [label (str label ", " a)
            rows (vec (d/datoms db a))
            xs (mapv second rows)
            one (fn [& vs] (if (seq rows) #{(vec vs)} #{}))
            k (if (seq xs) (nth (sort xs) (quot (count xs) 2)) 0)
            above (filterv #(> % k) xs)
            chosen (into [] (keep (fn [[e v]] (when (truthy e) v))) rows)]
        ;; The whole column, with no call for each value.
        (is (same-numbers? (one (greatest xs)) (d/q [:find '(max ?v) :where ['_ a '?v]] db)) label)
        (is (same-numbers? (one (least xs) (greatest xs))
                           (d/q [:find '(min ?v) '(max ?v) :where ['?e a '?v]] db))
            label)
        (is (same-numbers? (one (count rows) (least xs) (greatest xs))
                           (d/q [:find '(count ?e) '(min ?v) '(max ?v) :where ['?e a '?v]] db))
            label)
        (is (same-numbers? (one (count rows) (greatest xs))
                           (d/q [:find '(count ?v) '(max ?v) :with '?e :where ['?e a '?v]] db))
            label)
        ;; A sum beside them is added exactly, one value at a time.
        (is (same-numbers? (one (reduce + 0 xs) (least xs) (greatest xs))
                           (d/q [:find '(sum ?v) '(min ?v) '(max ?v) :with '?e :where ['?e a '?v]] db))
            label)
        ;; A comparison beside the aggregate, and entities chosen by another column.
        (is (= (if (seq above) #{[(least above) (greatest above)]} #{})
               (d/q [:find '(min ?v) '(max ?v) :where ['?e a '?v] [(list '> '?v k)]] db))
            label)
        (when-not (= a :is)
          (is (= (if (seq chosen) #{[(count chosen) (least chosen) (greatest chosen)]} #{})
                 (d/q [:find '(count ?e) '(min ?v) '(max ?v) :where ['?e :b true] ['?e a '?v]] db))
              label))))
    ;; Two comparisons of one value, and a third, which a column leaves to
    ;; the clause. Each is asked for rows, for entities and for a count.
    (doseq [[a tests]
            (when ranges?
              (concat
               (for [a [:i :l :d :is :r]
                     :let [xs (vec (sort (map second (d/datoms db a))))]
                     :when (seq xs)
                     :let [lo (nth xs (quot (count xs) 4))
                           hi (nth xs (quot (* 3 (count xs)) 4))]
                     tests [[['>= lo] ['< hi]] [['> lo] ['<= hi]] [['< hi] ['>= lo]] [['<= hi] ['> lo]]
                            [['>= hi] ['<= lo]] [['>= lo] ['<= lo]] [['> lo] ['< lo]] [['> lo] ['>= hi]]
                            [['not= lo] ['<= hi]] [['= hi] ['> lo]] [['>= lo] ['< hi] ['not= hi]]]]
                 [a tests])
               [[:s [['not= "s1"] ['not= "s2"]]] [:s [['starts-with? "s1"] ['ends-with? "0"]]]
                [:s [['includes? "1"] ['not= "s10"]]] [:u [['starts-with? "u10"] ['ends-with? ".1"]]]
                [:k [['not= :k1] ['not= :k2]]] [:k [['= :k1] ['not= :k2]]] [:ks [['not= :m1] ['not= :m2]]]
                ;; A reverse index answers the first of these and knows nothing of the second.
                [:k [['= :k1] ['not= :k1]]] [:ks [['= :m1] ['not= :m1]]]
                [:x [['not= 1] ['not= "1"]]] [:b [['= true] ['not= false]]]]))]
      (let [label (str label ", " a " " (pr-str tests))
            hits (filterv (fn [[_ v]] (every? (fn [[op k]] ((cmp/predicates op) v k)) tests)) (d/datoms db a))
            asked (fn [find] (d/q (into (conj find :where ['?e a '?v]) (map (fn [[op k]] [(list op '?v k)])) tests) db))
            n (count (distinct (map first hits)))]
        (is (= (set hits) (asked '[:find ?e ?v])) label)
        (is (= (into #{} (map (comp vector first)) hits) (asked '[:find ?e])) label)
        (is (= (if (pos? n) #{[n]} #{}) (asked '[:find (count ?e)])) label)))
    ;; A range beside other columns, with its bounds as inputs.
    (let [text (into {} (d/datoms db :s))
          ds (into {} (d/datoms db :d))
          within (filterv (fn [[_ v]] (and (>= v -40) (< v 30))) (d/datoms db :i))]
      (is (= (into #{} (keep (fn [[e v]] (when-some [s (text e)] [e v s]))) within)
             (d/q '[:find ?e ?v ?s :in $ ?lo ?hi :where [?e :s ?s] [?e :i ?v] [(>= ?v ?lo)] [(< ?v ?hi)]] db -40 30))
          label)
      (is (= (into #{} (keep (fn [[e v]] (when-some [w (ds e)] (when (and (> w -2) (<= w 3)) [e v w])))) within)
             (d/q '[:find ?e ?v ?w :where [?e :i ?v] [(>= ?v -40)] [(< ?v 30)] [?e :d ?w] [(> ?w -2)] [(<= ?w 3)]] db))
          label)
      (is (= (frequencies (keep (fn [[e]] (text e)) within))
             (into {} (d/q '[:find ?s (count ?e) :where [?e :i ?v] [(>= ?v -40)] [(< ?v 30)] [?e :s ?s]] db)))
          label))
    ;; A column whose values are not all numbers is refused as it always was.
    (when (some #(not (number? (second %))) (d/datoms db :x))
      (is (thrown-with-msg? js/Error #"Expected a finite aggregate number"
                            (d/q '[:find (max ?v) :where [_ :x ?v]] db))
          label))))

(defn- shared-blocks
  "How many blocks two tables have in common. retained-info counts a block
   once, however many of the tables hold it."
  [a b]
  (- (+ (:blocks (s/table-info a)) (:blocks (s/table-info b)))
     (:blocks (s/retained-info [a b]))))

(defn- agrees
  "Every reader of storage against the model, for each attribute. The
   readers that take a comparison are asked only when deep? is set, and
   for two comparisons together only when it is true."
  [label r schema db model deep?]
  (doseq [a names]
    (let [label (str label ", " a)
          t (get-in db [:tables a])
          kind (get-in schema [a :type])
          by-e (get model a)
          rows (vec (s/entries t))
          info (s/table-info t)
          held (s/retained-info [t])
          ids (vec (sort (keys by-e)))
          ;; IDs that are there, IDs that are not, and the ends.
          sample (vec (distinct (concat (take 3 ids) (take-last 3 ids) [1 4294967295]
                                        (repeatedly 24 #(inc (r (+ 3000 (or (peek ids) 0))))))))
          value-of (fn [e] (when-some [vs (get by-e e)] (if (many? a) vs (first vs))))
          gathered (fn [given order arrays?]
                     (let [col (js/Array. (count given))]
                       (when (seq given)
                         (s/gather! t (many? a) (to-array given) order col arrays?))
                       (mapv #(let [x (aget col %)] (if (array? x) (set x) x)) (range (count given)))))]
      ;; The rows themselves: the facts of the model, in entity order.
      (is (= (into #{} (mapcat (fn [[e vs]] (map #(vector e %) vs))) by-e) (set rows)) label)
      (is (= (reduce + (map count (vals by-e))) (count rows) (:rows info)) label)
      (is (= (sort (map first rows)) (map first rows)) label)
      (is (= rows (vec (d/datoms db a)) (vec (seq (s/entries t)))) label)
      (is (= ids (vec (s/select-ids t nil nil))) label)
      (is (= (:bytes info) (:bytes held)) label)
      (is (= (:blocks info) (:blocks held) (shared-blocks t t)) label)
      ;; One entity.
      (is (= (mapv #(get by-e % #{}) sample) (mapv #(s/lookup t %) sample)) label)
      (when-not (many? a)
        (is (= (mapv value-of sample) (mapv #(s/lookup-one t %) sample)) label)
        (is (= (mapv value-of sample) (mapv (s/column-reader t) sample)) label)
        (is (= (mapv value-of (sort sample)) (let [read (s/column-reader t)] (mapv read (sort sample)))) label))
      (is (= (mapv value-of (sort sample)) (gathered (sort sample) nil false)) label)
      (is (= (mapv value-of sample)
             (gathered sample (to-array (sort-by #(nth sample %) (range (count sample)))) true))
          label)
      ;; Counts by value, of the whole column and of chosen entities.
      (is (= (frequencies (map second rows)) (s/value-counts t)) label)
      ;; A column of numbers meets its values in the order of its rows, and
      ;; the map of counts is filled in that order with each value as it is
      ;; stored, so that -0 is not given back as 0.
      (when (#{:int :long :double :ref} kind)
        (let [plain (persistent! (reduce (fn [m [_ v]] (assoc! m v (inc (get m v 0)))) (transient {}) rows))
              counts (s/value-counts t)]
          (is (= (vec plain) (vec counts)) label)
          (is (every? true? (map #(js/Object.is %1 %2) (keys plain) (keys counts))) label)))
      (let [chosen (vec (sort (filter #(< % 4294967295) sample)))]
        (is (= (frequencies (mapcat #(get by-e %) chosen))
               (s/selected-counts t (js/Uint32Array.from (to-array chosen))))
            label))
      ;; The count, the least and the greatest of a numeric column.
      (when (#{:int :long :double} kind)
        (let [acc #js [0 0 js/Infinity (- js/Infinity)]]
          (is (nil? (s/extremes! t acc)) label)
          (is (= (count rows) (aget acc 0)) label)
          (is (js/Object.is (least (map second rows)) (aget acc 2)) label)
          (is (js/Object.is (greatest (map second rows)) (aget acc 3)) label)))
      ;; One comparison over the column.
      (doseq [:let [asked (when deep? (vec (questions kind (mapv second rows) r)))
                    ;; One of them is asked again with each of several others.
                    twice (when (true? deep?) (nth asked (+ 2 (r (- (count asked) 2)))))]
              [op k :as question] asked]
        (let [label (str label " " (pr-str [op k]))
              hit? (if op #((cmp/predicates op) (second %) k) (constantly true))
              hits (filterv hit? rows)]
          (is (= (frequencies hits) (frequencies (s/reduce-matches t op k (fn [out e v] (conj out [e v])) []))) label)
          (is (= (vec (dedupe (map first hits))) (vec (s/select-ids t op k))) label)
          (when op
            (is (= hits (vec (s/scan t op k))) label)
            (when (= op '=)
              (is (= (set hits) (set (s/seek-rows t k))) label)))
          (when-not (many? a)
            (when-some [n (s/count-matches t op k)]
              (is (= (count hits) n) label)))
          ;; Two comparisons of one value. Those against the same number
          ;; meet where a range closes on one value or on none.
          (when (= question twice)
            (doseq [[op2 k2] (concat (take-last 4 (questions kind (mapv second rows) r))
                                     (when (number? k) (map #(vector % k) '[< <= > >=])))
                    :when op2]
              (let [label (str label " and " (pr-str [op2 k2]))
                    both (filterv #((cmp/predicates op2) (second %) k2) hits)]
                (is (= (frequencies both)
                       (frequencies (s/reduce-matches t op k op2 k2 (fn [out e v] (conj out [e v])) [])))
                    label)
                (is (= (vec (dedupe (map first both))) (vec (s/select-ids t op k op2 k2))) label)
                (when-not (many? a)
                  (when-some [n (s/count-between t op k op2 k2)]
                    (is (= (count both) n) label))))))
          ;; The comparison beside a value of another column: a count for
          ;; each value from the IDs that pass, and a count for one value
          ;; where both columns hold the same entities in the same blocks.
          (when (and (= a :i) op (number? k))
            (doseq [other [:s :k :b :x]]
              (let [labels (get-in db [:tables other])
                    of (get model other)
                    passing (keep (fn [[e]] (when-some [vs (get of e)] (first vs))) hits)]
                (is (= (frequencies passing) (s/selected-counts labels (s/select-ids t op k)))
                    (str label " grouped by " other))
                (when (seq passing)
                  (when-some [n (s/paired-count t op k labels (first passing))]
                    (is (= (count (filter #(= (first passing) %) passing)) n)
                        (str label " beside " other))))))))))))

(def ^:private counts-order
  "For each seed below, a hash of the counts by value of the three columns
   with a dictionary and no reverse index, after every transaction, each as
   a vector in the order of the map."
  {5 215050505 17 -931537657 23 443035418 41 -236279970 43 1970101467 47 775711117})

(deftest every-reader-agrees-with-the-facts-after-each-transaction
  ;; The last two run with the SIMD kernels, where the engine has them.
  (doseq [[seed block-size people steps kernels?] [[5 8 70 40] [17 512 700 12] [23 4096 2600 4] [41 512 30 30]
                                                   [43 8 60 16 true] [47 512 600 5 true]]]
    (try
      (when kernels? (simd/enable!))
      (let [r (rng seed)
            schema (update-vals attrs #(assoc (first %) :block-size block-size))
            first-id 1001
            start (reduce #(entity r %1 %2) {:tx [] :model {} :touched #{}}
                          (range first-id (+ first-id people)))
            loaded (d/db-with (d/empty-db schema) (:tx start))]
        (agrees (str "seed " seed " loaded") r schema loaded (:model start) true)
        (loop [step 0 db loaded model (:model start) chain [[loaded (:model start)]] order 0]
          (if (< step steps)
            (let [top (reduce max first-id (mapcat keys (vals model)))
                  {:keys [tx] next-model :model} (transaction r model top)
                  next-db (d/db-with db tx)
                  ;; A column with a dictionary meets its values block by block in
                  ;; the order of each dictionary, which no reader shows. The order
                  ;; of its counts is held to a number recorded from this test.
                  order (hash [order (mapv #(vec (s/value-counts (get-in next-db [:tables %]))) [:s :u :b])])]
              (when (= (inc step) steps)
                (is (= (counts-order seed) order) (str "seed " seed " the order of the counts of :s, :u and :b")))
              (agrees (str "seed " seed " step " step) r schema next-db next-model true)
              (asks (str "seed " seed " step " step) next-db (zero? (mod step 3)))
              ;; A table that no part of the transaction names is the table it was.
              (doseq [a names :when (not-any? #(= a (nth % 2)) tx)]
                (is (identical? (get-in db [:tables a]) (get-in next-db [:tables a]))
                    (str "seed " seed " step " step " " a)))
              (recur (inc step) next-db next-model (conj chain [next-db next-model]) order))
            ;; Every earlier database still answers as it did when it was made.
            (doseq [[i [db model]] (map-indexed vector chain)]
              ;; An earlier value is asked one comparison at a time.
              (agrees (str "seed " seed " value " i " read at the end") r schema db model (when (zero? (mod i 6)) :once))))))
      (finally (simd/disable!)))))

(deftest a-range-beside-another-column-keeps-both-of-its-comparisons
  ;; Every entity has both attributes, so the two tables line up block for
  ;; block. A count of one comparison beside the other column is then made
  ;; in one pass over the pair, and that pass takes one comparison only.
  (doseq [kernels? [false true]]
    (try
      (when kernels? (simd/enable!))
      (let [db (d/db-with (d/empty-db {:n {:type :int :block-size 16} :tag {:type :keyword :block-size 16}})
                          (mapv (fn [i] {:db/id (+ 100 i) :n (mod (* 7 i) 50) :tag (nth [:a :b :c] (mod i 3))})
                                (range 90)))
            tag (into {} (d/datoms db :tag))
            within (filterv (fn [[_ v]] (and (>= v 10) (< v 30))) (d/datoms db :n))
            tagged (count (filter #(= :a (tag (first %))) within))]
        (is (< 0 tagged (count within) 90))
        (is (= #{[tagged]}
               (d/q '[:find (count ?e) :where [?e :n ?v] [(>= ?v 10)] [(< ?v 30)] [?e :tag :a]] db)
               (d/q '[:find (count ?e) :where [?e :tag :a] [?e :n ?v] [(>= ?v 10)] [(< ?v 30)]] db))
            (str "kernels " kernels?))
        (is (= (frequencies (map #(tag (first %)) within))
               (into {} (d/q '[:find ?t (count ?e) :where [?e :n ?v] [(>= ?v 10)] [(< ?v 30)] [?e :tag ?t]] db)))
            (str "kernels " kernels?)))
      (finally (simd/disable!)))))

(deftest a-count-for-each-value-beside-two-comparisons-comes-in-the-order-it-has-beside-one
  ;; A result of up to eight rows keeps the order in which it was filled, and
  ;; the tuple form and the first map of :keys show its first row. Beside
  ;; one comparison the counts come from the column, block by block. Beside
  ;; two they come the same way, so where both select the same entities
  ;; they give the same rows in the same order.
  (doseq [kernels? [false true] block-size [8 512]]
    (try
      (when kernels? (simd/enable!))
      (let [note (str "kernels " kernels? ", block size " block-size)
            db (d/db-with (d/empty-db {:v {:type :int :block-size block-size} :w {:type :keyword :block-size block-size}})
                          (mapv (fn [i] {:db/id (+ 10 i) :v (mod (* 7 i) 50) :w (nth [:c :a :b :a :c :b :b] (mod i 7))})
                                (range 60)))
            one '[:find ?w (count ?e) :in $ ?lo :where [?e :v ?x] [(>= ?x ?lo)] [?e :w ?w]]
            two '[:find ?w (count ?e) :in $ ?lo ?hi :where [?e :v ?x] [(>= ?x ?lo)] [(< ?x ?hi)] [?e :w ?w]]
            row '[:find [?w (count ?e)] :in $ ?lo ?hi :where [?e :v ?x] [(>= ?x ?lo)] [(< ?x ?hi)] [?e :w ?w]]
            named '[:find ?w (count ?e) :keys w n :in $ ?lo ?hi :where [?e :v ?x] [(>= ?x ?lo)] [(< ?x ?hi)] [?e :w ?w]]]
        ;; No value reaches 50, so the upper bound turns nothing away.
        (is (= [[:c 16] [:a 10] [:b 21]] (vec (d/q one db 10)) (vec (d/q two db 10 50))) note)
        (is (= [[:c 8] [:a 9] [:b 7]] (vec (d/q two db 10 30))) note)
        (is (= [:c 8] (d/q row db 10 30)) note)
        (is (= {:w :c :n 8} (first (d/q named db 10 30))) note))
      ;; A column of doubles beside one of strings, the bounds in the query.
      (let [note (str "doubles, kernels " kernels? ", block size " block-size)
            db (d/db-with (d/empty-db {:x {:type :double :block-size block-size} :g {:type :string :block-size block-size}})
                          (mapv (fn [i] {:db/id i :x (* 0.5 (mod (* 13 i) 40)) :g (str "g" (mod (* 3 i) 5))})
                                (range 1 46)))
            one '[:find ?g (count ?e) :where [?e :x ?x] [(> ?x 2.5)] [?e :g ?g]]
            two '[:find ?g (count ?e) :where [?e :x ?x] [(> ?x 2.5)] [(<= ?x 100.0)] [?e :g ?g]]
            part '[:find ?g (count ?e) :where [?e :x ?x] [(> ?x 2.5)] [(<= ?x 12.0)] [?e :g ?g]]
            row '[:find [?g (count ?e)] :where [?e :x ?x] [(> ?x 2.5)] [(<= ?x 12.0)] [?e :g ?g]]]
        (is (= 5 (count (d/q one db)) (count (d/q part db))) note)
        (is (= (vec (d/q one db)) (vec (d/q two db))) note)
        (is (= (first (vec (d/q part db))) (d/q row db)) note))
      (finally (simd/disable!)))))

(deftest of-two-zeros-an-aggregate-keeps-the-later
  ;; 0 and -0 compare equal, and the least and the greatest of equal values
  ;; is the later one, within a block and from one block to the next.
  (let [nz (js/parseFloat "-0")]
    (doseq [kind [:long :double]
            [values low high] [[[0 nz 3] nz 3] [[nz 0 3] 0 3] [[-3 0 nz] -3 nz] [[-3 nz 0] -3 0]
                               [[5 5 5 0 nz] nz 5] [[5 5 5 nz 0] 0 5] [[-5 -5 -5 0 nz] -5 nz] [[-5 -5 -5 nz 0] -5 0]]]
      (let [label (str kind " " (mapv #(if (js/Object.is % nz) "-0" %) values))
            db (d/db-with (d/empty-db {:v {:type kind :block-size 4}})
                          (map-indexed (fn [i v] {:db/id (inc i) :v v}) values))
            [[least greatest]] (seq (d/q '[:find (min ?v) (max ?v) :where [_ :v ?v]] db))]
        (is (js/Object.is low least) label)
        (is (js/Object.is high greatest) label)))))

;; Held here, so that every call below finds the plan of the call before it.
(def ^:private count-between '[:find (count ?e) :in $ ?lo ?hi :where [?e :n ?v] [(>= ?v ?lo)] [(< ?v ?hi)]])
(def ^:private rows-between '[:find ?e ?v :in $ ?lo ?hi :where [?e :n ?v] [(>= ?v ?lo)] [(< ?v ?hi)]])
(def ^:private ids-below '[:find ?e :in $ ?hi :where [?e :w ?v] [(> ?v 2)] [(<= ?v ?hi)]])

(deftest a-range-with-bounds-from-inputs-answers-for-the-bounds-of-each-call
  ;; A query keeps its plan from one call to the next, and the bounds of a
  ;; range are values of that call. Each query is asked with several pairs
  ;; of bounds in turn, held in a var and written in the call.
  (doseq [kernels? [false true]]
    (try
      (when kernels? (simd/enable!))
      (let [db (d/db-with (d/empty-db {:n {:type :int :block-size 16} :w {:type :double :block-size 16}})
                          (mapv (fn [i] {:db/id (+ 100 i) :n (mod (* 7 i) 50) :w (/ (mod (* 11 i) 40) 4)})
                                (range 90)))
            one (fn [n] (if (pos? n) #{[n]} #{}))]
        (doseq [[lo hi] [[10 30] [0 5] [20 45] [30 10] [10 30] [49 50] [7 7] [-5 100]]]
          (let [label (str "kernels " kernels? ", " lo " to " hi)
                hits (filterv (fn [[_ v]] (and (>= v lo) (< v hi))) (d/datoms db :n))
                light (into #{} (keep (fn [[e v]] (when (and (> v 2) (<= v (/ hi 5))) [e]))) (d/datoms db :w))]
            (is (= (one (count hits))
                   (d/q count-between db lo hi)
                   (d/q '[:find (count ?e) :in $ ?lo ?hi :where [?e :n ?v] [(>= ?v ?lo)] [(< ?v ?hi)]] db lo hi))
                label)
            (is (= (set hits)
                   (d/q rows-between db lo hi)
                   (d/q '[:find ?e ?v :in $ ?lo ?hi :where [?e :n ?v] [(>= ?v ?lo)] [(< ?v ?hi)]] db lo hi))
                label)
            ;; One bound is written in the query and the other is an input.
            (is (= light
                   (d/q ids-below db (/ hi 5))
                   (d/q '[:find ?e :in $ ?hi :where [?e :w ?v] [(> ?v 2)] [(<= ?v ?hi)]] db (/ hi 5)))
                label))))
      (finally (simd/disable!)))))

(defn- table [spec rows]
  (s/load-table (s/empty-table spec) (to-array rows)))

(deftest a-sum-refuses-the-first-number-that-is-not-finite
  ;; No transaction stores such a number. A table loaded by hand can hold
  ;; one, and a sum, which reads each value, names the first in entity
  ;; order. A count, a least and a greatest alone read the column in one
  ;; loop that looks for no such number.
  (let [db (d/db-with (d/empty-db {:d {:type :double :block-size 4} :n {:type :int :block-size 4}})
                      (mapv (fn [i] {:db/id i :d (/ i 2) :n i}) (range 1 12)))
        holding (fn [& pairs]
                  (assoc-in db [:tables :d]
                            (table {:type :double :block-size 4}
                                   (into (mapv #(vector % (/ % 2)) (range 1 12)) (map vec (partition 2 pairs))))))
        q '[:find (sum ?v) (max ?v) :with ?e :where [?e :d ?v]]
        refused (fn [db]
                  (try (d/q q db) nil
                       (catch :default e [(ex-message e) (:value (ex-data e))])))]
    (is (= #{[0.5 5.5]} (d/q '[:find (min ?v) (max ?v) :where [_ :d ?v]] db)))
    (is (= #{[1 11]} (d/q '[:find (min ?v) (max ?v) :where [_ :n ?v]] db)))
    (let [[message value] (refused (holding 20 ##NaN))]
      (is (= "Expected a finite aggregate number" message))
      (is (js/Number.isNaN value)))
    (is (= ["Expected a finite aggregate number" ##Inf] (refused (holding 20 ##Inf 21 ##NaN))))
    (is (= ["Expected a finite aggregate number" ##-Inf] (refused (holding 13 ##-Inf 14 ##Inf))))))

(deftest two-tables-are-equal-when-they-hold-the-same-blocks
  (let [spec {:type :int :block-size 4}
        rows (mapv #(vector % (* 3 %)) (range 1 9))
        base (table spec rows)
        twin (table spec rows)
        ;; Entity 50 gets a block of its own, and losing it takes the block away.
        grown (s/apply-delta base {[50 7] 1})
        back (s/apply-delta grown {[50 7] -1})
        ;; An edit and its opposite write the block twice.
        edited (s/apply-delta (s/apply-delta base {[3 9] -1 [3 10] 1}) {[3 10] -1 [3 9] 1})
        emptied (s/apply-delta base (into {} (map #(vector % -1)) rows))]
    (is (= 2 (:blocks (s/table-info base)) (:blocks (s/table-info back))))
    (is (= 3 (:blocks (s/table-info grown))))
    (is (= base base))
    (is (= (hash base) (hash base)))
    ;; The same blocks, reached through a directory made later.
    (is (not (identical? (:blocks base) (:blocks back))))
    (is (= base back))
    (is (= (hash base) (hash back)))
    (is (= (:blocks base) (:blocks back)))
    (is (not= base grown))
    (is (not= (:blocks base) (:blocks grown)))
    ;; The same facts in blocks of their own are another table.
    (is (= rows (vec (s/entries twin)) (vec (s/entries edited))))
    (is (not= base twin))
    (is (not= base edited))
    (is (not= (:blocks base) nil))
    (is (not= (:blocks base) {}))
    ;; A table with no blocks is the empty table, however it came to have none.
    (is (= (s/empty-table spec) emptied (s/empty-table spec)))
    (is (= (hash (s/empty-table spec)) (hash emptied)))
    (is (= 0 (:blocks (s/table-info emptied)) (:rows (s/table-info emptied))))))

(deftest two-databases-are-equal-when-they-share-their-blocks
  (let [schema {:n {:type :int :block-size 4} :s {:type :string :block-size 4}}
        tx (mapv (fn [i] {:db/id i :n i :s (str "s" (mod i 3))}) (range 1 10))
        db (d/db-with (d/empty-db schema) tx)
        twin (d/db-with (d/empty-db schema) tx)
        next-db (d/db-with db [[:db/add 2 :n 20]])
        restored (d/restore (d/snapshot db))]
    (is (= db db))
    (is (= (hash db) (hash db)))
    (is (= (d/empty-db schema) (d/empty-db schema)))
    ;; A successor shares the tables it did not write.
    (is (not= db next-db))
    (is (identical? (get-in db [:tables :s]) (get-in next-db [:tables :s])))
    (is (not= (get-in db [:tables :n]) (get-in next-db [:tables :n])))
    (is (= 2 (shared-blocks (get-in db [:tables :n]) (get-in next-db [:tables :n]))))
    ;; The same facts loaded twice, or saved and loaded, are in other blocks.
    (is (= (d/snapshot db) (d/snapshot twin) (d/snapshot restored)))
    (is (not= db twin))
    (is (not= db restored))
    (is (not= (get-in db [:tables :n]) (get-in restored [:tables :n])))
    (is (= [[2 2]] (filterv #(= 2 (first %)) (d/datoms db :n))))))

(deftest a-table-that-was-hashed-and-then-changed-has-a-hash-of-its-own
  ;; A block list keeps its hash once it has been asked for. Each list made
  ;; from it works out its own, and taking a hash writes nothing on a block.
  (let [schema {:n {:type :int :block-size 4} :s {:type :string :block-size 4}}
        db (d/db-with (d/empty-db schema)
                      (into [{:db/id 90 :s "far"}] (map (fn [i] {:db/id i :n (* 3 i)})) (range 1 9)))
        of #(get-in % [:tables :n])
        blocks-of @#'s/blocks-of
        own (fn [db] (mapv #(vec (js/Object.getOwnPropertyNames %)) (blocks-of (:blocks (of db)))))
        before (own db)
        hashes [(hash db) (hash (of db)) (hash (:blocks (of db)))]
        ;; The same blocks reached another way: entity 90 gets a block of its
        ;; own in :n, past a last block that is full, and loses it again.
        again #(d/db-with (d/db-with % [[:db/add 90 :n 1]]) [[:db/retract 90 :n 1]])]
    (is (= 2 (count before) (:blocks (s/table-info (of db)))))
    (is (= before (own db)) "a hash writes nothing on a block")
    (is (= hashes [(hash db) (hash (of db)) (hash (:blocks (of db)))]))
    (is (not (identical? (:blocks (of db)) (:blocks (of (again db))))))
    (is (= (of db) (of (again db))))
    (is (= (hash (of db)) (hash (of (again db)))))
    (doseq [[what tx blocks] [["an edit in place" [[:db/add 3 :n 10]] 2]
                              ["an append that adds a block" (mapv #(vector :db/add % :n 7) (range 50 54)) 3]
                              ["a retraction that removes a block" (mapv #(vector :db/retract % :n) (range 5 9)) 1]
                              ;; In the first block, so that the last stays full.
                              ["a retraction within a block" [[:db/retract 2 :n]] 2]]]
      (let [after (d/db-with db tx)
            same (again after)]
        (is (= blocks (:blocks (s/table-info (of after)))) what)
        ;; Other facts: another table, another database, and another hash.
        (is (not= (of db) (of after)) what)
        (is (not= (hash (:blocks (of db))) (hash (:blocks (of after)))) what)
        (is (not= (hash (of db)) (hash (of after))) what)
        (is (not= (hash db) (hash after)) what)
        ;; The same blocks: equal, and so the same hash.
        (is (= (of after) (of same)) what)
        (is (= (hash (:blocks (of after))) (hash (:blocks (of same)))) what)
        (is (= (hash (of after)) (hash (of same))) what)))
    ;; An edit and its opposite leave the facts as they were, in a block made anew.
    (let [undone (d/db-with (d/db-with db [[:db/add 3 :n 10]]) [[:db/add 3 :n 9]])]
      (is (= (vec (d/datoms db :n)) (vec (d/datoms undone :n))))
      (is (not= (of db) (of undone)))
      (is (not= (hash (of db)) (hash (of undone))))
      (is (= (of undone) (of (again undone))))
      (is (= (hash (of undone)) (hash (of (again undone))))))))

(defn- buffers-within
  "How many typed arrays and array buffers can be reached from x by reading
   properties, the way any code that holds x could."
  [x]
  (let [seen (js/Set.)
        stack (array x)
        found (volatile! 0)]
    (while (pos? (alength stack))
      (let [o (.pop stack)]
        (when (and (some? o) (#{"object" "array" "function"} (goog/typeOf o)) (not (.has seen o)))
          (.add seen o)
          (if (or (js/ArrayBuffer.isView o) (instance? js/ArrayBuffer o))
            (vswap! found inc)
            (doseq [k (concat (js/Object.getOwnPropertyNames o) (js/Object.getOwnPropertySymbols o))]
              (when-some [v (try (unchecked-get o k) (catch :default _ nil))]
                (.push stack v)))))))
    @found))

(deftest no-buffer-can-be-reached-from-a-database-or-from-its-rows
  (let [schema {:n {:type :int :block-size 4} :s {:type :string :block-size 4}
                :tags {:type :keyword :many? true :index? true :block-size 4}}
        db (d/db-with (d/empty-db schema)
                      (mapv (fn [i] {:db/id (* 3 i) :n i :s (str "s" (mod i 3)) :tags [:a (keyword (str "t" (mod i 4)))]})
                            (range 1 30)))
        after (d/db-with db [[:db/add 6 :n 60] [:db/retract 9 :s] [:db/add 500 :n 1]])
        n (get-in after [:tables :n])]
    ;; The walk does find a buffer where there is one to find.
    (is (= 1 (buffers-within {:a [1 #js {:b (js/Int32Array. 2)}]})))
    (doseq [[label x] [["a database" db]
                       ["its successor" after]
                       ["a table" n]
                       ["d/datoms" (d/datoms after :n)]
                       ["d/datoms as a sequence" (doall (seq (d/datoms after :tags)))]
                       ["the rows of a table" (s/entries n)]
                       ["a scan" (s/scan n '> 3)]
                       ["a scan as a sequence" (doall (seq (s/scan n '> 3)))]
                       ["a reader of one column" (s/column-reader n)]
                       ["what a table reports" [(s/table-info n) (s/retained-info [n]) (d/string-block after :s 6)]]]]
      (is (zero? (buffers-within x)) label))))
