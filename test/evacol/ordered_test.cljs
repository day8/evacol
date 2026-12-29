(ns evacol.ordered-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.set :as set]
            [evacol.ordered :as ordered]))

(defn- random-generator [seed]
  (let [state (volatile! seed)]
    (fn [bound]
      (mod (vswap! state #(mod (* 48271 %) 2147483647)) bound))))

(defn- sign [n] (cond (neg? n) -1 (pos? n) 1 :else 0))

(defn- naive
  "The window by the plain route: sort every row, then cut."
  [{:keys [compare limit offset]} rows]
  (let [sorted (vec (sort compare rows))
        from (min offset (count sorted))
        to (if (nil? limit) (count sorted) (min (count sorted) (+ offset limit)))]
    (subvec sorted from (max from to))))

(defn- difference [was now]
  (let [was (set was)
        now (set now)]
    (merge (zipmap (set/difference now was) (repeat 1))
           (zipmap (set/difference was now) (repeat -1)))))

;; ---------------------------------------------------------------------------
;; The order of values.

(def ^:private samples
  "Values of every type that a database holds, least first in the order."
  [nil false true -7.5 -1 0 1 2.5 1000000 "" "A" "B" "a" "ab" "b" "é"
   :a :a/b :b 'a 'b
   #uuid "00000000-0000-0000-0000-000000000001" #uuid "00000000-0000-0000-0000-000000000002"
   [] [1] [1 1] [1 2] [2] ["a"] [[1]]
   #{} #{1} #{1 2} #{1 3} #{2}
   {} {:a 1} {:a 1 :b 1} {:a 2} {:b 1}])

(deftest values-of-every-type-have-one-order
  (testing "each sample is before every later one, and the comparison turns round"
    (doseq [i (range (count samples))
            j (range (count samples))]
      (let [a (samples i)
            b (samples j)]
        (is (= (sign (compare i j)) (sign (ordered/compare-values a b))) (pr-str a b))
        (is (= (- (sign (ordered/compare-values a b))) (sign (ordered/compare-values b a)))
            (pr-str a b)))))
  (testing "values that are = compare as equal, whatever they are built from"
    (is (zero? (ordered/compare-values [1 2] '(1 2))))
    (is (zero? (ordered/compare-values #{1 2 3} #{3 2 1})))
    (is (zero? (ordered/compare-values {:a 1 :b 2} (array-map :b 2 :a 1))))
    (is (zero? (ordered/compare-values (sorted-map 2 :x 1 :y) {1 :y 2 :x})))
    (is (zero? (ordered/compare-values 1 1.0)))
    (is (zero? (ordered/compare-values 0 -0)))
    (is (zero? (ordered/compare-values (keyword "a" "b") :a/b))))
  (testing "values that are not = never compare as equal"
    (is (not (zero? (ordered/compare-values "1" 1))))
    (is (not (zero? (ordered/compare-values :a 'a))))
    (is (not (zero? (ordered/compare-values [1] #{1}))))
    (is (not (zero? (ordered/compare-values {:a 1} [[:a 1]]))))
    (is (not (zero? (ordered/compare-values {:a [1 #{2}]} {:a [1 #{3}]}))))))

(deftest the-order-of-values-is-transitive
  (let [pick (random-generator 1729)
        leaf #(nth [nil true false 0 1 2 -3 1.5 "a" "b" "" :k :j 'k] (pick 14))
        value (fn value [depth]
                (case (if (zero? depth) 0 (pick 5))
                  1 (vec (repeatedly (pick 3) #(value (dec depth))))
                  2 (set (repeatedly (pick 3) #(value (dec depth))))
                  3 (into {} (repeatedly (pick 3) #(vector (leaf) (value (dec depth)))))
                  (leaf)))
        values (vec (repeatedly 60 #(value 2)))
        sorted (vec (sort ordered/compare-values values))]
    (doseq [i (range (count sorted))
            j (range i (count sorted))]
      (is (not (pos? (ordered/compare-values (sorted i) (sorted j))))
          (pr-str (sorted i) (sorted j))))
    (doseq [a values b values]
      (is (= (= a b) (zero? (ordered/compare-values a b))) (pr-str a b)))))

;; ---------------------------------------------------------------------------
;; What a specification holds. The query that asks for an order checks the
;; terms, the limit and the offset, and says what is wrong with them: the
;; tests of views give it each wrong form. The stage takes what it is given.

(deftest a-specification-holds-the-order-and-the-window
  (let [spec (ordered/compile [[1 :desc] [0 :asc]] 3 20 40)]
    (is (= [[1 :desc] [0 :asc]] (:terms spec)))
    (is (= 20 (:limit spec)))
    (is (= 40 (:offset spec)))
    (is (= 1 (:lead spec)))
    (is (true? (:falling? spec)))
    (is (neg? ((:compare spec) [1 9 :x] [1 8 :x])) "the first term falls")
    (is (neg? ((:compare spec) [1 9 :x] [2 9 :x])) "the second rises")
    (is (neg? ((:compare spec) [1 9 :a] [1 9 :b])) "the position that no term names breaks the tie")
    (is (zero? ((:compare spec) [1 9 :a] [1 9 :a]))))
  (testing "no limit is every row, and no offset is none before the window"
    (let [spec (ordered/compile [] 2 nil nil)]
      (is (nil? (:limit spec)))
      (is (= 0 (:offset spec)))
      (is (= 0 (:lead spec)))
      (is (false? (:falling? spec)))
      (is (= [[1 :b] [2 :a]] (ordered/top spec #{[2 :a] [1 :b]}))))
    (is (= 0 (:offset (ordered/compile [] 2 5 nil))))
    (is (= 7 (:offset (ordered/compile [] 2 5 7))))))

;; ---------------------------------------------------------------------------
;; Rows in an order.

(deftest order-terms-decide-first-and-the-rest-of-the-row-breaks-ties
  (let [rows #{[1 "b" :x] [2 "a" :x] [3 "a" :y] [4 "b" :y] [5 "a" :x]}]
    (is (= [[1 "b" :x] [2 "a" :x] [3 "a" :y] [4 "b" :y] [5 "a" :x]]
           (ordered/top (ordered/compile [] 3 nil 0) rows)))
    (is (= [[5 "a" :x] [4 "b" :y] [3 "a" :y] [2 "a" :x] [1 "b" :x]]
           (ordered/top (ordered/compile [[0 :desc]] 3 nil 0) rows)))
    (testing "level rows are placed by their other positions from the left, ascending"
      (is (= [[2 "a" :x] [3 "a" :y] [5 "a" :x] [1 "b" :x] [4 "b" :y]]
             (ordered/top (ordered/compile [[1 :asc]] 3 nil 0) rows)))
      (is (= [[1 "b" :x] [4 "b" :y] [2 "a" :x] [3 "a" :y] [5 "a" :x]]
             (ordered/top (ordered/compile [[1 :desc]] 3 nil 0) rows))))
    (testing "several terms, each in its direction"
      (is (= [[5 "a" :x] [2 "a" :x] [1 "b" :x] [4 "b" :y] [3 "a" :y]]
             (ordered/top (ordered/compile [[2 :asc] [0 :desc]] 3 nil 0) rows)))
      (is (= [[3 "a" :y] [4 "b" :y] [2 "a" :x] [5 "a" :x] [1 "b" :x]]
             (ordered/top (ordered/compile [[2 :desc] [1 :asc] [0 :asc]] 3 nil 0) rows))))
    (testing "a column of several types is in the order of the types"
      (is (= [[true] [1] [2] ["1"] [:a] [[0]]]
             (ordered/top (ordered/compile [[0 :asc]] 1 nil 0) #{[:a] [2] ["1"] [[0]] [1] [true]}))))))

(deftest a-fresh-window-is-cut-from-the-order
  (let [rows (set (for [i (range 50)] [(mod (* 7 i) 50) (str "n" i)]))
        whole (ordered/top (ordered/compile [[0 :asc]] 2 nil 0) rows)]
    (is (= (range 50) (map first whole)))
    (doseq [[limit offset] [[0 0] [1 0] [5 0] [5 3] [5 45] [5 48] [5 50] [5 60] [50 0] [80 0]
                            [nil 0] [nil 10] [nil 50] [nil 70] [2 1] [12 0] [13 0] [12 1]]]
      (let [spec (ordered/compile [[0 :asc]] 2 limit offset)
            found (ordered/top spec rows)]
        (is (vector? found))
        (is (= (naive spec rows) found) (str "limit " limit " offset " offset))))
    (is (= [] (ordered/top (ordered/compile [[0 :asc]] 2 5 0) #{})))
    (is (= [[1 "a"]] (ordered/top (ordered/compile [[0 :asc]] 2 nil 0) [[1 "a"]])))))

(deftest a-fresh-window-agrees-with-a-sort-at-every-size
  (let [pick (random-generator 99)
        row #(vector (pick 40) (nth [:a :b :c] (pick 3)) (pick 100000))]
    (doseq [n [0 1 2 3 7 31 32 33 100 257 1000]
            terms [[] [[0 :asc]] [[0 :desc] [1 :asc]] [[1 :desc] [0 :desc]]]
            [limit offset] [[1 0] [3 0] [10 0] [10 5] [40 0] [nil 0] [nil 3] [1 999] [300 20] [0 0]]]
      (let [rows (set (repeatedly n row))
            spec (ordered/compile terms 3 limit offset)]
        (is (= (naive spec rows) (ordered/top spec rows))
            (str n " rows, terms " terms ", limit " limit ", offset " offset))))))

;; ---------------------------------------------------------------------------
;; A view.

(defn- follow
  "Carry each change into the stage. After each, the window must be the
   naive one and the reported rows the difference of the two windows. A
   window with no change must be the vector that was there, and a row that
   stays must be the object that was there. Returns the last state and rows."
  [spec state rows changes]
  (reduce
   (fn [[state rows] delta]
     (let [[next-state out] (ordered/advance spec state delta)
           next-rows (reduce-kv (fn [s row w] (if (pos? w) (conj s row) (disj s row))) rows delta)
           was (:result state)
           now (:result next-state)]
       (is (vector? now))
       (is (= (naive spec next-rows) now) (str "window after " (count delta) " changes"))
       (is (= (difference was now) out) "the rows that entered and left")
       (is (= (count next-rows) (ordered/total next-state)))
       (when (empty? out)
         (is (identical? was now) "a window with no change keeps its vector"))
       (when (and (empty? delta))
         (is (identical? state next-state)))
       (let [held (into {} (map (fn [row] [row row])) was)]
         (is (every? #(or (not (contains? held %)) (identical? % (get held %))) now)
             "a row that stays keeps its identity"))
       [next-state next-rows]))
   [state rows] changes))

(defn- random-changes
  "A lazy sequence of changes to a set of rows. Each change moves up to
   `most` rows: some leave, some enter, and some change their key, which is
   a row leaving and another entering. Keys are few, so ties are common."
  [seed start most]
  (let [pick (random-generator seed)
        fresh (volatile! 100000)
        make #(vector (pick 12) (nth ["x" "y" "z"] (pick 3)) (vswap! fresh inc))]
    ((fn step [rows]
       (lazy-seq
        (let [present (vec rows)
              n (inc (pick most))
              delta (loop [i 0 delta {} live rows]
                      (if (== i n)
                        delta
                        (let [kind (pick 10)
                              row (when (seq present) (nth present (pick (count present))))]
                          (cond
                            (and row (contains? live row) (not (contains? delta row)) (< kind 3))
                            (recur (inc i) (assoc delta row -1) (disj live row))
                            (and row (contains? live row) (not (contains? delta row)) (< kind 7))
                            (let [moved (assoc row 0 (pick 12))]
                              (if (or (contains? live moved) (contains? delta moved))
                                (recur (inc i) delta live)
                                (recur (inc i) (assoc delta row -1 moved 1) (conj (disj live row) moved))))
                            :else
                            (let [row (make)]
                              (recur (inc i) (assoc delta row 1) (conj live row)))))))
              next-rows (reduce-kv (fn [s row w] (if (pos? w) (conj s row) (disj s row))) rows delta)]
          (cons delta (step next-rows)))))
     start)))

(deftest random-changes-keep-the-window-equal-to-a-sort
  ;; From no rows, nearly every change is sorted in as a whole. From many
  ;; rows, a change of a few is edited into the chunks that hold them.
  (doseq [held [0 900]
          [terms limit offset seed steps most]
          [[[[0 :asc]] 5 0 11 700 3]
           [[[0 :desc]] 5 0 12 700 3]
           [[[0 :asc] [1 :desc]] 8 3 13 700 4]
           [[[1 :desc] [0 :asc]] 4 10 14 700 4]
           [[] 6 0 15 500 3]
           [[[2 :desc]] 3 2 16 500 2]
           [[[0 :asc]] nil 0 17 400 3]
           [[[0 :desc]] nil 7 18 400 3]
           [[[0 :asc]] 0 0 19 200 3]
           [[[0 :asc]] 1000 0 20 400 3]
           [[[0 :asc]] 5 1000 21 300 3]
           [[[0 :asc]] 1 0 22 500 1]
           [[[1 :asc] [0 :desc]] 20 0 23 300 40]
           [[[0 :asc]] 20 450 24 500 3]
           [[[0 :desc] [1 :asc]] 30 880 25 500 5]]]
    (testing (str held " rows, terms " terms ", limit " limit ", offset " offset)
      (let [spec (ordered/compile terms 3 limit offset)
            pick (random-generator (+ seed held))
            start (set (for [i (range held)] [(pick 12) (nth ["x" "y" "z"] (pick 3)) i]))
            changes (take steps (random-changes seed start most))]
        (follow spec ordered/start #{} (cons (zipmap start (repeat 1)) changes))))))

(deftest rows-are-kept-in-order-through-growth-and-decline
  ;; Enough rows to split chunks many times, then to join them again, with
  ;; windows at the start, across the first chunk boundaries and far in.
  (doseq [[limit offset] [[20 0] [20 250] [20 1500] [nil 0] [300 100]]]
    (let [pick (random-generator (+ 5 offset))
          spec (ordered/compile [[0 :asc]] 2 limit offset)
          rows (vec (for [i (range 3000)] [(pick 1000000) i]))
          grow (for [part (partition-all 37 rows)] (zipmap part (repeat 1)))
          [state held] (follow spec ordered/start #{} grow)
          shrink (for [part (partition-all 41 (sort-by #(mod (* 7919 (second %)) 3001) rows))]
                   (zipmap part (repeat -1)))
          [state held] (follow spec state held shrink)]
      (is (empty? held))
      (is (= [] (:result state)))
      (is (zero? (ordered/total state))))))

(deftest one-change-of-many-rows
  (let [pick (random-generator 31)
        spec (ordered/compile [[0 :desc]] 2 10 5)
        rows (vec (for [i (range 2000)] [(pick 5000) i]))
        [state held] (follow spec ordered/start #{} [(zipmap rows (repeat 1))])
        ;; A tenth of the rows change their key at once.
        moved (take 200 rows)
        [state held] (follow spec state held
                             [(merge (zipmap moved (repeat -1))
                                     (zipmap (map (fn [[k i]] [(+ 5000 k) i]) moved) (repeat 1)))])
        ;; More rows enter than there are, which sorts every row afresh.
        more (for [i (range 2000 7000)] [(pick 5000) i])
        [state held] (follow spec state held [(zipmap more (repeat 1))])
        ;; Every row leaves in one change.
        [state held] (follow spec state held [(zipmap held (repeat -1))])]
    (is (= [] (:result state)))
    (is (zero? (ordered/total state)))))

(deftest the-edges-of-a-window
  (let [spec (fn [limit offset] (ordered/compile [[0 :asc]] 2 limit offset))
        enter (fn [& rows] (zipmap rows (repeat 1)))
        leave (fn [& rows] (zipmap rows (repeat -1)))
        run (fn [spec & changes] (first (follow spec ordered/start #{} changes)))]
    (testing "a limit of zero shows no row and still keeps the rows"
      (let [state (run (spec 0 0) (enter [1 :a] [2 :b]) (leave [1 :a]))]
        (is (= [] (:result state)))
        (is (= 1 (ordered/total state)))))
    (testing "a limit larger than the result shows every row"
      (is (= [[1 :a] [2 :b]] (:result (run (spec 10 0) (enter [2 :b] [1 :a]))))))
    (testing "an offset past the end shows no row until rows reach it"
      (let [s (spec 2 3)
            [state rows] (follow s ordered/start #{} [(enter [1 :a] [2 :b] [3 :c])])]
        (is (= [] (:result state)))
        (let [[state] (follow s state rows [(enter [0 :z])])]
          (is (= [[3 :c]] (:result state))))))
    (testing "no limit shows the whole result in order"
      (is (= [[1 :a] [2 :b] [3 :c]]
             (:result (run (spec nil 0) (enter [3 :c]) (enter [1 :a]) (enter [2 :b]))))))
    (testing "a row leaves and a row with an equal key enters in one change"
      (let [state (run (spec 2 0) (enter [1 :a] [2 :b] [3 :c])
                       (merge (leave [1 :a]) (enter [1 :b])))]
        (is (= [[1 :b] [2 :b]] (:result state)))))
    (testing "a row whose key changes moves within the window"
      (let [s (spec 3 0)
            [state rows] (follow s ordered/start #{} [(enter [1 :a] [2 :b] [3 :c] [9 :z])])
            b (second (:result state))
            [state] (follow s state rows [(merge (leave [1 :a]) (enter [2.5 :a]))])]
        (is (= [[2 :b] [2.5 :a] [3 :c]] (:result state)))
        (is (identical? b (first (:result state))))))
    (testing "the next row moves in when a row of the window leaves"
      (let [state (run (spec 2 0) (enter [1 :a] [2 :b] [3 :c] [4 :d]) (leave [1 :a]))]
        (is (= [[2 :b] [3 :c]] (:result state)))))
    (testing "every row leaves"
      (let [state (run (spec 2 0) (enter [1 :a] [2 :b] [3 :c]) (leave [1 :a] [2 :b] [3 :c]))]
        (is (= [] (:result state)))
        (is (zero? (ordered/total state)))))))

(deftest a-change-outside-the-window-keeps-the-window
  (let [spec (ordered/compile [[0 :asc]] 2 3 0)
        [state] (ordered/advance spec ordered/start (zipmap (for [i (range 100)] [i :r]) (repeat 1)))
        window (:result state)]
    (is (= [[0 :r] [1 :r] [2 :r]] window))
    (testing "rows after the window enter, leave and change"
      (let [[next out] (ordered/advance spec state {[50 :r] -1 [50.5 :r] 1 [200 :r] 1 [99 :r] -1})]
        (is (= {} out))
        (is (identical? window (:result next)))
        (is (= 100 (ordered/total next)))
        (is (not (identical? state next)))))
    (testing "no change at all keeps the state"
      (let [[next out] (ordered/advance spec state {})]
        (is (= {} out))
        (is (identical? state next))))
    (testing "a change inside the window reports the rows that moved"
      (let [[next out] (ordered/advance spec state {[1 :r] -1})]
        (is (= {[1 :r] -1 [3 :r] 1} out))
        (is (= [[0 :r] [2 :r] [3 :r]] (:result next)))
        (is (identical? (nth window 0) (nth (:result next) 0)))
        (is (identical? (nth window 2) (nth (:result next) 1)))))))

(defn- counting
  "A window that counts the rows read from it by place. The stage asks a
   window for its size and its last row, and reads the others by place."
  [window reads]
  (reify
    ICounted
    (-count [_] (count window))
    IStack
    (-peek [_] (peek window))
    (-pop [_] (pop window))
    IIndexed
    (-nth [_ i] (vswap! reads inc) (nth window i))
    (-nth [_ i not-found] (vswap! reads inc) (nth window i not-found))))

(deftest a-change-after-a-full-window-does-not-read-the-window
  ;; The window is the same whether or not the stage walks it, so its
  ;; value cannot show the saving. Counted here: the rows read from the
  ;; window, and the comparisons made, by a change after a full window of
  ;; 1,000 rows among 5,000.
  (let [compared (volatile! 0)
        reads (volatile! 0)
        base (ordered/compile [[0 :asc]] 2 1000 0)
        spec (update base :compare (fn [order] (fn [a b] (vswap! compared inc) (order a b))))
        [built] (ordered/advance base ordered/start (zipmap (for [i (range 5000)] [(* 2 i) :r]) (repeat 1)))
        window (:result built)
        state (assoc built :result (counting window reads))
        run (fn [delta]
              (vreset! compared 0)
              (vreset! reads 0)
              (let [[next out] (ordered/advance spec state delta)]
                {:next next :out out :reads @reads :compared @compared}))]
    (is (= 1000 (count window)))
    (doseq [[label delta] [["a row enters after the window" {[7001 :r] 1}]
                           ["a row leaves after the window" {[7000 :r] -1}]
                           ["a row after the window changes" {[4000 :r] -1 [4001 :r] 1}]
                           ["the row next after the window leaves" {[2000 :r] -1}]
                           ["a row enters at the very end" {[99999 :r] 1}]]]
      (testing label
        (let [{:keys [next out reads compared]} (run delta)]
          (is (= {} out))
          (is (identical? (:result state) (:result next)) "the window is the object that was there")
          (is (zero? reads) "no row of the window is read")
          ;; A search of the chunks, a search of one chunk and a look at
          ;; the last row of the window, for each row that changed.
          (is (< compared (* 30 (count delta))) (str compared " comparisons"))
          (is (= (+ 5000 (reduce + (vals delta))) (ordered/total next))))))
    (testing "a change inside the window reads it, so the count above is a count"
      (let [{:keys [next out reads]} (run {[1001 :r] 1})]
        (is (= {[1001 :r] 1 [1998 :r] -1} out))
        (is (<= 1000 reads))
        (is (= [1000 :r] (nth (:result next) 500)))
        (is (= [1001 :r] (nth (:result next) 501)))))
    (testing "a window with room is read, since the row belongs in it"
      (let [wide (assoc spec :limit 6000)
            roomy (assoc built :result (counting (vec (for [i (range 5000)] [(* 2 i) :r])) reads))]
        (vreset! reads 0)
        (let [[next out] (ordered/advance wide roomy {[99999 :r] 1})]
          (is (= {[99999 :r] 1} out))
          (is (<= 5000 @reads))
          (is (= 5001 (count (:result next)))))))))

(deftest an-earlier-state-keeps-its-rows
  ;; A database value stays usable after later transactions, so a state
  ;; must not change under the states made from it.
  (let [pick (random-generator 8)
        spec (ordered/compile [[0 :asc]] 2 nil 0)
        rows (set (for [i (range 1500)] [(pick 100000) i]))
        [base] (ordered/advance spec ordered/start (zipmap rows (repeat 1)))
        before (:result base)
        gone (take 400 rows)
        [one] (ordered/advance spec base (zipmap gone (repeat -1)))
        [two] (ordered/advance spec base (zipmap (for [i (range 300)] [(pick 100000) (+ 5000 i)]) (repeat 1)))
        ;; Go on from each, so chunks that base shares are edited again.
        [one-more] (ordered/advance spec one {(first (:result one)) -1})
        [two-more] (ordered/advance spec two {[-5 :first] 1})]
    (is (= (naive spec rows) (:result base)))
    (is (identical? before (:result base)))
    (is (= 1500 (ordered/total base)))
    (is (= 1100 (ordered/total one)))
    (is (= 1800 (ordered/total two)))
    (is (= 1099 (count (:result one-more))))
    (is (= [-5 :first] (first (:result two-more))))
    ;; Many states made from one by a small change each: every one edits
    ;; copies of the chunks, and the one they share is as it was.
    (doseq [row (take-nth 40 before)]
      (let [[less] (ordered/advance spec base {row -1})]
        (is (= 1499 (count (:result less))))))
    (doseq [i (range 40)]
      (let [row [(- (* i 2500) 0.5) :between]
            [more] (ordered/advance spec base {row 1})]
        (is (= 1501 (count (:result more))))
        (is (= (naive spec (conj rows row)) (:result more)))))
    (let [[check] (ordered/advance spec base {[-99 :check] 1})]
      (is (= (into [[-99 :check]] before) (:result check))))
    ;; Each state still answers from its own rows.
    (let [[again out] (ordered/advance spec base {(first before) -1})]
      (is (= {(first before) -1} out))
      (is (= (subvec before 1) (:result again))))
    (let [[again] (ordered/advance spec one {[-1 :new] 1})]
      (is (= (naive spec (conj (apply disj rows gone) [-1 :new])) (:result again))))))

(deftest a-change-that-cannot-hold-is-refused
  ;; A row that leaves must be there. A few rows are edited into their
  ;; chunks, where a row that enters is also checked, and many are sorted in.
  (let [spec (ordered/compile [[0 :asc]] 2 2 0)
        [state] (ordered/advance spec ordered/start (zipmap (for [i (range 100)] [i :r]) (repeat 1)))
        refused (fn [delta]
                  (try (ordered/advance spec state delta) nil
                       (catch :default e (when (instance? ExceptionInfo e) (ex-message e)))))]
    (is (= "Cannot remove a row that is absent" (refused {[700 :x] -1})))
    (is (= "Cannot remove a row that is absent" (refused {[-1 :x] -1})))
    (is (= "Cannot remove a row that is absent" (refused {[50 :x] -1})))
    (is (= "Cannot add a row that is present" (refused {[50 :r] 1})))
    (is (= "Cannot remove a row that is absent"
           (refused (assoc (zipmap (for [i (range 40)] [i :r]) (repeat -1)) [700 :x] -1))))
    (is (= "Cannot remove a row that is absent"
           (try (ordered/advance spec ordered/start {[1 :a] -1}) nil
                (catch :default e (ex-message e)))))))
