(ns evacol.ordered-views-test
  "Queries and views with :order-by, :limit and :offset. A fresh query, a
   view and a plain sort of the unordered result must agree after every
   transaction."
  (:require ["datascript" :as ref]
            [cljs.test :refer-macros [deftest is testing]]
            [clojure.walk :as walk]
            [evacol.core :as d]
            [evacol.live :as live]
            [evacol.maintained :as maintained]))

(def ^:private schema
  {:name {:type :string} :age {:type :int} :salary {:type :long} :dept {:type :ref}
   :nick {:type :string} :tags {:type :keyword :many? true} :title {:type :string}})

(defn- random-generator [seed]
  (let [state (volatile! seed)]
    (fn [bound]
      (mod (vswap! state #(mod (* 48271 %) 2147483647)) bound))))

(defn- unordered
  "A query without its :order-by, :limit and :offset sections."
  [query]
  (loop [out [] xs (seq query) skip? false]
    (if-not xs
      out
      (let [x (first xs)]
        (cond
          (#{:order-by :limit :offset} x) (recur out (next xs) true)
          (keyword? x) (recur (conj out x) (next xs) false)
          skip? (recur out (next xs) true)
          :else (recur (conj out x) (next xs) false))))))

(defn- cut
  "Rows sorted the plain way and cut to a window. order holds a [position
   direction] for each order term. A map stands in the order as its ID.
   The rest of the row breaks ties, left to right, ascending."
  [rows order limit offset]
  (let [sort-key (fn [row] (mapv #(if (map? %) (:db/id %) %) row))
        before (fn [a b]
                 (let [ka (sort-key a)
                       kb (sort-key b)]
                   (or (first (remove zero?
                                      (concat (map (fn [[p dir]]
                                                     (let [c (compare (ka p) (kb p))]
                                                       (if (= dir :desc) (- c) c)))
                                                   order)
                                              (map compare ka kb))))
                       0)))
        sorted (vec (sort before rows))
        from (min (or offset 0) (count sorted))
        to (if limit (min (count sorted) (+ from limit)) (count sorted))]
    (subvec sorted from to)))

(defn- expected [{:keys [query inputs order limit offset]} db]
  (cut (apply d/q (unordered query) db inputs) order limit offset))

(def ^:private cases
  "Each query with the order, limit and offset that it asks for, written
   a second time as positions for the plain sort."
  [{:k :top-paid
    :query '[:find ?e ?s :where [?e :salary ?s] :order-by [?s :desc] :limit 5]
    :order [[1 :desc]] :limit 5}
   {:k :by-age-then-name
    :query '[:find ?n ?a :where [?e :name ?n] [?e :age ?a] :order-by ?a [?n :desc] :limit 4 :offset 3]
    :order [[1 :asc] [0 :desc]] :limit 4 :offset 3}
   {:k :largest-departments
    :query '[:find ?d (count ?e) :where [?e :dept ?d] :order-by [(count ?e) :desc] :limit 2]
    :order [[1 :desc]] :limit 2}
   {:k :payroll-by-age
    :query '[:find ?a (sum ?s) (count ?e) :where [?e :age ?a] [?e :salary ?s] :order-by [(sum ?s) :desc] ?a]
    :order [[1 :desc] [0 :asc]]}
   {:k :ages-by-headcount
    :query '[:find ?a (count ?e) :where [?e :age ?a] :order-by [(count ?e) :desc] ?a :limit 3]
    :order [[1 :desc] [0 :asc]] :limit 3}
   {:k :top-cards
    :query '[:find ?s (pull ?e [:name {:dept [:title]}]) :where [?e :salary ?s] :order-by [?s :desc] :limit 3]
    :order [[0 :desc]] :limit 3}
   {:k :cards-page
    :query '[:find (pull ?e [:name :age :tags]) ?a (pull ?d [:title]) :where [?e :age ?a] [?e :dept ?d]
             :order-by [?a :desc] :limit 4 :offset 2]
    :order [[1 :desc]] :limit 4 :offset 2}
   {:k :either
    :query '[:find ?e ?a :where (or [?e :age 30] [?e :tags :vip]) [?e :age ?a] :order-by ?a ?e :limit 6]
    :order [[1 :asc] [0 :asc]] :limit 6}
   {:k :of-these-ages
    :query '[:find ?e ?s :in $ [?a ...] :where [?e :age ?a] [?e :salary ?s] :order-by ?s :limit 5]
    :inputs [[30 31 32]]
    :order [[1 :asc]] :limit 5}
   {:k :by-nick
    :query '[:find ?e ?k :where [?e :name _] [(get-else $ ?e :nick "zz") ?k] :order-by ?k ?e :limit 5 :offset 2]
    :order [[1 :asc] [0 :asc]] :limit 5 :offset 2}
   {:k :a-page
    :query '[:find ?e ?s :in $ ?n ?o :where [?e :salary ?s] :order-by [?s :desc] :limit ?n :offset ?o]
    :inputs [3 2]
    :order [[1 :desc]] :limit 3 :offset 2}
   {:k :first-seven
    :query '[:find ?e ?a :where [?e :age ?a] :limit 7]
    :order [] :limit 7}
   {:k :all-but-five
    :query '[:find ?n :where [_ :name ?n] :offset 5]
    :order [] :offset 5}
   {:k :everyone
    :query '[:find ?n ?a :where [?e :name ?n] [?e :age ?a] :order-by [?a :desc]]
    :order [[1 :desc]]}
   {:k :no-row
    :query '[:find ?e ?s :where [?e :salary ?s] :order-by ?s :limit 0]
    :order [[1 :asc]] :limit 0}])

(defn- register [db]
  (reduce (fn [db {:keys [k query inputs]}] (apply d/materialise db k query inputs)) db cases))

(defn- people [pick]
  (vec (concat
        (for [d (range 101 105)] {:db/id d :title (str "Dept " d)})
        (for [e (range 1 41)]
          (cond-> {:db/id e :name (str "n" (pick 30)) :age (+ 25 (pick 8))
                   :salary (* 1000 (pick 50)) :dept (+ 101 (pick 4))}
            (zero? (pick 3)) (assoc :nick (str "k" (pick 9)))
            (zero? (pick 4)) (assoc :tags #{:vip}))))))

(defn- random-tx [pick db]
  (vec (repeatedly
        (inc (pick 3))
        (fn []
          (let [e (inc (pick 46))]
            (case (pick 11)
              0 [:db/add e :salary (* 1000 (pick 50))]
              1 [:db/add e :salary (* 1000 (pick 50))]
              2 [:db/add e :age (+ 25 (pick 8))]
              3 [:db/add e :name (str "n" (pick 30))]
              4 [:db/add e :dept (+ 101 (pick 4))]
              5 [:db/add e :nick (str "k" (pick 9))]
              6 (if-let [nick (:nick (d/pull db [:nick] e))]
                  [:db/retract e :nick nick]
                  [:db/add e :age 30])
              7 [:db/add e :tags :vip]
              8 [:db/retract e :tags :vip]
              9 [:db/retractEntity e]
              10 [:db/add (+ 101 (pick 4)) :title (str "Dept " (pick 6))]))))))

(defn- follow
  "Apply n random transactions. After each, every view must be a vector
   equal to its query run fresh and to the plain sort, the reported change
   must be the difference of the two windows, and a window with the same
   rows must be the vector that was there."
  [db pick n]
  (reduce
   (fn [db _]
     (let [tx (random-tx pick db)
           report (d/with db tx)
           after (:db-after report)]
       (doseq [{:keys [k query inputs] :as case} cases]
         (let [was (d/view db k)
               now (d/view after k)
               want (expected case after)]
           (is (vector? now) (str k))
           (is (= want now) (str k " view after " (pr-str tx)))
           (is (= want (apply d/q query after inputs)) (str k " fresh after " (pr-str tx)))
           (is (= (maintained/difference (set was) (set now)) (get-in report [:view-changes k] {}))
               (str k " changes after " (pr-str tx)))
           (when (= was now)
             (is (identical? was now) (str k " keeps its vector after " (pr-str tx))))))
       after))
   db (range n)))

(deftest views-agree-with-fresh-queries-and-a-plain-sort
  (testing "views registered before the data"
    (let [pick (random-generator 2027)
          db (register (d/empty-db schema))
          db (d/db-with db (people pick))]
      (doseq [{:keys [k query inputs] :as case} cases]
        (is (= (expected case db) (d/view db k) (apply d/q query db inputs)) (str k)))
      (follow db pick 220)))
  (testing "views registered after the data"
    (let [pick (random-generator 7)
          db (register (d/db-with (d/empty-db schema) (people pick)))]
      (doseq [{:keys [k query inputs] :as case} cases]
        (is (= (expected case db) (d/view db k) (apply d/q query db inputs)) (str k)))
      (follow db pick 220)))
  (testing "views registered midway"
    (let [pick (random-generator 99)
          db (d/db-with (d/empty-db schema) (people pick))
          db (reduce (fn [db _] (d/db-with db (random-tx pick db))) db (range 40))
          db (register db)]
      (follow db pick 160))))

(deftest the-window-is-not-empty-in-these-tests
  ;; The comparison above means little if the windows hold no rows.
  (let [pick (random-generator 2027)
        db (register (d/db-with (d/empty-db schema) (people pick)))]
    (doseq [{:keys [k limit]} cases]
      (if (= 0 limit)
        (is (= [] (d/view db k)))
        (is (<= 2 (count (d/view db k))) (str k))))
    (is (= 5 (count (d/view db :top-paid))))
    (is (map? (second (first (d/view db :top-cards)))))
    (is (apply >= (map first (d/view db :top-cards))))))

;; ---------------------------------------------------------------------------
;; A window of pulled maps.

(def ^:private staff
  [{:db/id 101 :title "Research"} {:db/id 102 :title "Sales"}
   {:db/id 1 :name "Ada" :salary 10 :dept 101}
   {:db/id 2 :name "Bob" :salary 20 :dept 102}
   {:db/id 3 :name "Cy" :salary 30 :dept 101}
   {:db/id 4 :name "Di" :salary 40 :dept 102}
   {:db/id 5 :name "Ed" :salary 50 :dept 101}
   {:db/id 6 :name "Flo" :salary 60 :dept 102}])

(def ^:private top-cards
  '[:find ?s (pull ?e [:name {:dept [:title]}]) :where [?e :salary ?s] :order-by [?s :desc] :limit 3])

(deftest a-window-of-maps-pulls-and-keeps-only-its-own-entities
  (let [db (-> (d/empty-db schema) (d/db-with staff) (d/materialise :top top-cards))
        card (fn [e name dept title] {:db/id e :name name :dept {:db/id dept :title title}})
        kept #(get-in (d/explain % :top) [:pulls 0 :entities])
        pulled #(get-in % [:work :top :entities-pulled])]
    (is (= [[60 (card 6 "Flo" 102 "Sales")] [50 (card 5 "Ed" 101 "Research")] [40 (card 4 "Di" 102 "Sales")]]
           (d/view db :top) (d/q top-cards db)))
    (is (= 3 (kept db)))
    (is (= {:by '[[?s :desc]] :limit 3 :offset 0 :rows-in-order 6} (:order (d/explain db :top))))
    (testing "a map inside the window changes: that row is replaced and the others are kept"
      (let [report (d/with db [[:db/add 5 :name "Edith"]])
            was (d/view db :top)
            now (d/view (:db-after report) :top)]
        (is (= [[60 (card 6 "Flo" 102 "Sales")] [50 (card 5 "Edith" 101 "Research")] [40 (card 4 "Di" 102 "Sales")]]
               now))
        (is (identical? (nth was 0) (nth now 0)))
        (is (identical? (nth was 2) (nth now 2)))
        (is (= 1 (pulled report)))
        (is (= {[50 (card 5 "Ed" 101 "Research")] -1 [50 (card 5 "Edith" 101 "Research")] 1}
               (get-in report [:view-changes :top])))))
    (testing "an entity outside the window changes: the vector is the one that was there"
      (let [report (d/with db [[:db/add 1 :name "Adele"] [:db/add 2 :salary 25]])]
        (is (identical? (d/view db :top) (d/view (:db-after report) :top)))
        (is (not (contains? (:view-changes report) :top)))
        (is (= 0 (pulled report)) "no entity is pulled for a row outside the window")
        (is (= 3 (kept (:db-after report))))))
    (testing "an entity that a map of the window reads changes"
      (let [report (d/with db [[:db/add 102 :title "Selling"]])
            after (:db-after report)
            was (d/view db :top)
            now (d/view after :top)]
        (is (= [[60 (card 6 "Flo" 102 "Selling")] [50 (card 5 "Ed" 101 "Research")] [40 (card 4 "Di" 102 "Selling")]]
               now))
        (is (= 2 (pulled report)))
        (is (identical? (nth was 1) (nth now 1)))))
    (testing "a row enters the window and the last one leaves, with its entity"
      (let [report (d/with db [[:db/add 1 :salary 55]])
            after (:db-after report)]
        (is (= [[60 (card 6 "Flo" 102 "Sales")] [55 (card 1 "Ada" 101 "Research")] [50 (card 5 "Ed" 101 "Research")]]
               (d/view after :top) (d/q top-cards after)))
        (is (= 1 (pulled report)) "the entity that entered is pulled, and no other")
        (is (identical? (nth (d/view db :top) 0) (nth (d/view after :top) 0)))
        (is (= 3 (kept after)))
        (is (= 6 (get-in (d/explain after :top) [:order :rows-in-order])))
        (testing "and a change to the entity that left no longer touches the view"
          (let [report (d/with after [[:db/add 4 :name "Diana"]])]
            (is (= 0 (pulled report)))
            (is (identical? (d/view after :top) (d/view (:db-after report) :top)))))))
    (testing "the first row leaves and the next row moves in"
      (let [report (d/with db [[:db/retractEntity 6]])
            after (:db-after report)]
        (is (= [[50 (card 5 "Ed" 101 "Research")] [40 (card 4 "Di" 102 "Sales")] [30 (card 3 "Cy" 101 "Research")]]
               (d/view after :top) (d/q top-cards after)))
        (is (= 1 (pulled report)))
        (is (= 3 (kept after)))
        (is (= 5 (get-in (d/explain after :top) [:order :rows-in-order])))))
    (testing "a pulled variable that is not an ID is refused when it reaches the window"
      (is (thrown-with-msg? ExceptionInfo #"A pulled variable must be bound to entity IDs"
                            (d/q '[:find (pull ?s [:name]) ?e :where [?e :name ?s] :order-by ?e :limit 2] db))))))

(deftest a-pattern-that-reads-every-attribute-follows-a-derived-attribute
  (let [query '[:find ?s (pull ?e [*]) :where [?e :salary ?s] :order-by [?s :desc] :limit 2]
        db (-> (d/empty-db schema) (d/db-with staff) (d/materialise :top query))
        with-bonus (d/derive db :bonus {:type :long} '[:find ?e ?b :where [?e :salary ?s] [(* ?s 2) ?b]])
        without (d/drop-view with-bonus :bonus)]
    (is (= [[60 {:db/id 6 :name "Flo" :salary 60 :dept 102}] [50 {:db/id 5 :name "Ed" :salary 50 :dept 101}]]
           (d/view db :top)))
    (is (= [[60 {:db/id 6 :name "Flo" :salary 60 :dept 102 :bonus 120}]
            [50 {:db/id 5 :name "Ed" :salary 50 :dept 101 :bonus 100}]]
           (d/view with-bonus :top) (d/q query with-bonus)))
    (is (= (d/view db :top) (d/view without :top) (d/q query without)))
    (let [after (d/db-with with-bonus [[:db/add 4 :salary 70]])]
      (is (= [[70 {:db/id 4 :name "Di" :salary 70 :dept 102 :bonus 140}]
              [60 {:db/id 6 :name "Flo" :salary 60 :dept 102 :bonus 120}]]
             (d/view after :top) (d/q query after))))))

;; ---------------------------------------------------------------------------
;; The forms.

(deftest the-order-of-rows
  (let [db (d/db-with (d/empty-db schema) staff)]
    (testing "a bare element is ascending, and a pair gives the direction"
      (is (= [[10] [20] [30]] (d/q '[:find ?s :where [_ :salary ?s] :order-by ?s :limit 3] db)))
      (is (= [[10] [20] [30]] (d/q '[:find ?s :where [_ :salary ?s] :order-by [?s :asc] :limit 3] db)))
      (is (= [[60] [50] [40]] (d/q '[:find ?s :where [_ :salary ?s] :order-by [?s :desc] :limit 3] db))))
    (testing "several terms, and the rest of the row for rows that they leave level"
      (is (= [[101 "Ada"] [101 "Cy"] [101 "Ed"] [102 "Bob"] [102 "Di"] [102 "Flo"]]
             (d/q '[:find ?d ?n :where [?e :dept ?d] [?e :name ?n] :order-by ?d ?n] db)))
      (is (= [[102 "Bob"] [102 "Di"] [102 "Flo"] [101 "Ada"] [101 "Cy"] [101 "Ed"]]
             (d/q '[:find ?d ?n :where [?e :dept ?d] [?e :name ?n] :order-by [?d :desc]] db)))
      (is (= [[102 "Flo"] [102 "Di"] [102 "Bob"] [101 "Ed"] [101 "Cy"] [101 "Ada"]]
             (d/q '[:find ?d ?n :where [?e :dept ?d] [?e :name ?n] :order-by [?d :desc] [?n :desc]] db))))
    (testing "an aggregate, written as it is in :find"
      (is (= [[101 90 3] [102 120 3]]
             (d/q '[:find ?d (sum ?s) (count ?e) :where [?e :dept ?d] [?e :salary ?s] :order-by (sum ?s)] db)))
      (is (= [[102 120]] (d/q '[:find ?d (sum ?s) :where [?e :dept ?d] [?e :salary ?s]
                                :order-by [(sum ?s) :desc] :limit 1] db))))
    (testing "a limit or an offset alone orders by the whole row"
      (is (= [[1 "Ada"] [2 "Bob"]] (d/q '[:find ?e ?n :where [?e :name ?n] :limit 2] db)))
      (is (= [[5 "Ed"] [6 "Flo"]] (d/q '[:find ?e ?n :where [?e :name ?n] :offset 4] db)))
      (is (= [[3 "Cy"] [4 "Di"]] (d/q '[:find ?e ?n :where [?e :name ?n] :limit 2 :offset 2] db))))
    (testing "the edges of a window"
      (is (= [] (d/q '[:find ?e :where [?e :name _] :order-by ?e :limit 0] db)))
      (is (= [] (d/q '[:find ?e :where [?e :name _] :order-by ?e :offset 6] db)))
      (is (= [] (d/q '[:find ?e :where [?e :name "Nobody"] :order-by ?e :limit 3] db)))
      (is (= [[6]] (d/q '[:find ?e :where [?e :name _] :order-by ?e :limit 10 :offset 5] db)))
      (is (= 6 (count (d/q '[:find ?e :where [?e :name _] :order-by ?e :limit 100] db)))))
    (testing "a limit and an offset given as inputs: one query, many pages"
      (let [page '[:find ?n :in $ ?size ?from :where [_ :name ?n] :order-by ?n :limit ?size :offset ?from]]
        (is (= [["Ada"] ["Bob"]] (d/q page db 2 0)))
        (is (= [["Cy"] ["Di"]] (d/q page db 2 2)))
        (is (= [["Ed"] ["Flo"]] (d/q page db 2 4)))
        (is (= [["Bob"] ["Cy"] ["Di"] ["Ed"]] (d/q page db 4 1)))))
    (testing "a query with none of the three is a set, as before"
      (is (= #{[10] [20] [30] [40] [50] [60]} (d/q '[:find ?s :where [_ :salary ?s]] db))))))

(deftest values-of-several-types-in-one-column
  (let [db (d/db-with (d/empty-db {:x {:type :any}})
                      (map-indexed (fn [i x] [:db/add (inc i) :x x])
                                   ["b" 3 :k true [1 2] "B" 2.5 false :a/k {:a 1} #{1}]))
        query '[:find ?x :where [_ :x ?x] :order-by ?x]
        want [[false] [true] [2.5] [3] ["B"] ["b"] [:a/k] [:k] [[1 2]] [#{1}] [{:a 1}]]]
    (is (= want (d/q query db)))
    (is (= want (d/view (d/materialise db :all query) :all)))
    (is (= (vec (reverse want)) (d/q '[:find ?x :where [_ :x ?x] :order-by [?x :desc]] db)))))

(deftest what-is-refused
  (let [db (-> (d/empty-db schema) (d/db-with staff)
               (d/materialise :top '[:find ?e ?s :where [?e :salary ?s] :order-by [?s :desc] :limit 2]))
        refused (fn [query & inputs]
                  (try (apply d/q query db inputs) nil
                       (catch :default e (when (instance? ExceptionInfo e) (ex-message e)))))]
    (is (= "An :order-by term must be an element of :find. Add it to :find to order by it"
           (refused '[:find ?e :where [?e :salary ?s] :order-by ?s])
           (refused '[:find ?e :where [?e :salary ?s] :order-by [?s :desc]])
           (refused '[:find ?d (count ?e) :where [?e :dept ?d] :order-by (sum ?e)])
           (refused '[:find ?e :where [?e :salary _] :order-by 1])))
    (is (= "An :order-by term is an element of :find, or [element :asc] or [element :desc]"
           (refused '[:find ?s :where [_ :salary ?s] :order-by [?s :up]])
           (refused '[:find ?s :where [_ :salary ?s] :order-by [?s]])
           (refused '[:find ?s :where [_ :salary ?s] :order-by [?s :asc :desc]])))
    (is (= "A pulled column has no order. Order by a variable of :find"
           (refused '[:find (pull ?e [:name]) :where [?e :salary _] :order-by (pull ?e [:name])])))
    (is (= "Expected at least one term after :order-by"
           (refused '[:find ?s :where [_ :salary ?s] :order-by :limit 3])))
    (is (= "An :order-by names each element once"
           (refused '[:find ?s :where [_ :salary ?s] :order-by ?s [?s :desc]])))
    (is (= ":limit takes a whole number, zero or more, or an :in variable that is given one"
           (refused '[:find ?s :where [_ :salary ?s] :limit -1])
           (refused '[:find ?s :where [_ :salary ?s] :limit 1.5])
           (refused '[:find ?s :where [_ :salary ?s] :limit "3"])
           (refused '[:find ?s :where [_ :salary ?s] :limit 1 2])
           (refused '[:find ?s :where [_ :salary ?s] :order-by ?s :limit])
           (refused '[:find ?s :where [_ :salary ?s] :limit ?n])
           (refused '[:find ?s :in $ ?n :where [_ :salary ?s] :limit ?n] "3")
           (refused '[:find ?s :in $ [?n ...] :where [_ :salary ?s] :limit ?n] [3])))
    (is (= ":offset takes a whole number, zero or more, or an :in variable that is given one"
           (refused '[:find ?s :where [_ :salary ?s] :offset -2])
           (refused '[:find ?s :in $ ?o :where [_ :salary ?s] :offset ?o] 0.5)))
    (is (= "Unexpected or duplicate query section"
           (refused '[:find ?s :where [_ :salary ?s] :limit 1 :limit 2])))
    (testing "an ordered result is not a derived attribute, and no view clause reads one"
      (is (thrown-with-msg? ExceptionInfo #"A derived attribute cannot have an order, a limit or an offset"
                            (d/derive db :best {:type :long}
                                      '[:find ?e ?s :where [?e :salary ?s] :order-by [?s :desc] :limit 2])))
      (is (= "A view with an order, a limit or an offset cannot be read by a view clause"
             (refused '[:find ?e :where [(:view :top) ?e ?s]])))
      (is (thrown-with-msg? ExceptionInfo #"cannot be read by a view clause"
                            (d/materialise db :again '[:find ?e :where [(:view :top) ?e _]]))))
    (testing "the database is as it was after each refusal"
      (is (= [[6 60] [5 50]] (d/view db :top))))))

(deftest snapshots-names-and-plans
  (let [pick (random-generator 5)
        db (register (d/db-with (d/empty-db schema) (people pick)))
        restored (d/restore (d/snapshot db))]
    (testing "a restored database has the same windows and goes on keeping them"
      (doseq [{:keys [k]} cases]
        (is (= (d/view db k) (d/view restored k)) (str k)))
      (follow restored pick 30))
    (testing "a view is dropped like any other"
      (let [less (d/drop-view db :top-cards)]
        (is (thrown? ExceptionInfo (d/view less :top-cards)))
        (is (= (d/view db :top-paid) (d/view less :top-paid)))))
    (testing "one query object answers each page that it is asked for"
      (let [page '[:find ?e ?s :in $ ?n ?o :where [?e :salary ?s] :order-by [?s :desc] ?e :limit ?n :offset ?o]
            whole (d/q '[:find ?e ?s :where [?e :salary ?s] :order-by [?s :desc] ?e] db)]
        (is (= (subvec whole 0 4) (d/q page db 4 0)))
        (is (= (subvec whole 4 8) (d/q page db 4 4)))
        (is (= (subvec whole 0 4) (d/q page db 4 0)))
        (is (= (subvec whole 1 3) (d/q page db 2 1)))))
    (testing "explain names the order and counts the rows kept in order"
      (is (= {:by '[[?a :asc] [?n :desc]] :limit 4 :offset 3}
             (dissoc (:order (d/explain db :by-age-then-name)) :rows-in-order)))
      (is (= (count (d/q '[:find ?n ?a :where [?e :name ?n] [?e :age ?a]] db))
             (get-in (d/explain db :by-age-then-name) [:order :rows-in-order])))
      (is (= {:by [] :offset 5} (dissoc (:order (d/explain db :all-but-five)) :rows-in-order)))
      (is (nil? (:order (d/explain (d/materialise db :plain '[:find ?e :where [?e :name _]]) :plain)))))))

;; ---------------------------------------------------------------------------
;; Live queries.

(defn- reaction [compute]
  (let [close (volatile! nil)
        adapter (live/adapter {:make-derived-value (fn [_ f] (fn [x] (f x)))
                               :add-on-dispose! (fn [_ f] (vreset! close f))
                               :dispose! (fn [_] (@close))})]
    [((:make-derived-value adapter) [:state] compute) #(@close)]))

(deftest a-live-query-keeps-a-window
  (let [db (d/db-with (d/empty-db schema) staff)]
    (doseq [[query inputs] [['[:find ?e ?s :in $ ?n :where [?e :salary ?s] :order-by [?s :desc] :limit ?n] [3]]
                            ['[:find ?s (pull ?e [:name {:dept [:title]}]) :in $ ?n ?o
                               :where [?e :salary ?s] :order-by [?s :desc] :limit ?n :offset ?o] [2 1]]
                            ['[:find ?d (count ?e) :where [?e :dept ?d] :order-by [(count ?e) :desc] ?d] []]]]
      (let [handler (live/query [] query)
            [read! close!] (reaction #(handler % (into [:rows] inputs)))
            fresh #(apply d/q query % inputs)
            initial (read! db)
            skipped (d/db-with db [[:db/add 1 :nick "a"]])]
        (is (vector? initial))
        (is (= (fresh db) initial))
        (testing "a change that no clause or pattern reads does no work"
          (is (identical? initial (read! skipped)))
          (is (= 1 (:skips (live/status read!)))))
        (let [last-db (reduce (fn [before tx]
                                (let [was (read! before)
                                      child (d/db-with before tx)
                                      now (read! child)]
                                  (is (= (fresh child) now) (pr-str tx))
                                  (when (= was now) (is (identical? was now) (pr-str tx)))
                                  child))
                              skipped
                              [[[:db/add 1 :salary 15]]
                               [[:db/add 1 :salary 65]]
                               [[:db/add 5 :name "Edith"]]
                               [[:db/add 102 :title "Selling"]]
                               [[:db/retractEntity 6]]
                               [[:db/add 2 :dept 101] [:db/add 3 :salary 5]]
                               [{:db/id 7 :name "Gus" :salary 45 :dept 102}]])]
          (is (= (fresh last-db) (read! last-db)))
          (is (= 1 (:builds (live/status read!))))
          (testing "no database answers with no rows, as a vector"
            (is (= [] (read! nil)))
            (is (vector? (read! nil))))
          (close!)
          (is (nil? (live/status read!))))))))

;; ---------------------------------------------------------------------------
;; DataScript has no order or limit. Its unordered result, sorted here,
;; is a second opinion on the rows.

(def ^:private ref-schema
  {:team {:type :string} :pay {:type :int} :mentor {:type :ref}})

(defn- ref-rows [query ref-db]
  (let [q (walk/postwalk (fn [x] (if (contains? ref-schema x) (name x) x)) (unordered query))]
    (into #{} (map vec) (array-seq (ref/q (pr-str q) ref-db)))))

(deftest datascript-rows-sorted-here-agree
  (let [pick (random-generator 314)
        tx (vec (mapcat (fn [e] [[:db/add e :team (nth ["Eng" "Ops" "Sales"] (pick 3))]
                                 [:db/add e :pay (* 10 (pick 12))]
                                 [:db/add e :mentor (inc (pick 30))]])
                        (range 1 31)))
        db (d/db-with (d/empty-db ref-schema) tx)
        ref-db (ref/db_with (ref/empty_db #js {"mentor" #js {":db/valueType" ":db.type/ref"}})
                            (into-array (map (fn [[op e a v]] (array (str op) e (name a) v)) tx)))]
    (doseq [[query order limit offset]
            [['[:find ?e ?p :where [?e :pay ?p] :order-by [?p :desc] :limit 5] [[1 :desc]] 5 nil]
             ['[:find ?e ?p :where [?e :pay ?p] :order-by ?p ?e :limit 7 :offset 4] [[1 :asc] [0 :asc]] 7 4]
             ['[:find ?team (sum ?pay) (count ?e) :where [?e :team ?team] [?e :pay ?pay]
                :order-by [(sum ?pay) :desc]] [[1 :desc]] nil nil]
             ['[:find ?e ?team :where [?e :mentor ?m] [?m :team ?team] :order-by ?team [?e :desc] :limit 6 :offset 3]
              [[1 :asc] [0 :desc]] 6 3]
             ['[:find ?p (count ?e) :where [?e :pay ?p] :order-by [(count ?e) :desc] [?p :desc] :limit 4]
              [[1 :desc] [0 :desc]] 4 nil]
             ['[:find ?e ?team :where [?e :team ?team] (not [?e :pay 0]) :limit 9] [] 9 nil]]]
      (let [want (cut (ref-rows query ref-db) order limit offset)]
        (is (seq want) (pr-str query))
        (is (= want (d/q query db)) (pr-str query))
        (is (= want (d/view (d/materialise db :v query) :v)) (pr-str query))))))
