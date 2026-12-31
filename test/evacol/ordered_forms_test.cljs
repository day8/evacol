(ns evacol.ordered-forms-test
  "The forms of :find with :order-by, :limit and :offset. Rows in an order
   are a vector, and a form shows that vector: maps in order under :keys,
   :strs or :syms, values in order for the collection form, and the first
   row for the tuple and the scalar form. A fresh query, a view and a live
   query must each agree with the plain rows sorted and cut by hand."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.core :as d]
            [evacol.live :as live]
            [evacol.maintained :as maintained]
            [evacol.transition :as transition]))

(def ^:private schema
  {:name {:type :string} :age {:type :int} :salary {:type :long} :dept {:type :ref}
   :title {:type :string}})

(defn- random-generator [seed]
  (let [state (volatile! seed)]
    (fn [bound]
      (mod (vswap! state #(mod (* 48271 %) 2147483647)) bound))))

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

(def ^:private rules
  '[[(paid ?e ?s) [?e :salary ?s] [(>= ?s 10000)]]])

(def ^:private cases
  "Each query with the plain rows that it orders, the order written a
   second time as positions, and what its form makes of the window."
  [{:k :pay-maps
    :query '[:find ?e ?s :keys id pay :where [?e :salary ?s] :order-by [?s :desc] :limit 5]
    :rows '[:find ?e ?s :where [?e :salary ?s]]
    :order [[1 :desc]] :limit 5
    :show (fn [rows] (mapv (fn [[e s]] {:id e :pay s}) rows))}
   {:k :by-age-strs
    :query '[:find ?n ?a :strs name age :where [?e :name ?n] [?e :age ?a]
             :order-by ?a [?n :desc] :limit 4 :offset 3]
    :rows '[:find ?n ?a :where [?e :name ?n] [?e :age ?a]]
    :order [[1 :asc] [0 :desc]] :limit 4 :offset 3
    :show (fn [rows] (mapv (fn [[n a]] {"name" n "age" a}) rows))}
   {:k :headcount-syms
    :query '[:find ?a (count ?e) :syms age heads :where [?e :age ?a] :order-by [(count ?e) :desc] ?a]
    :rows '[:find ?a (count ?e) :where [?e :age ?a]]
    :order [[1 :desc] [0 :asc]]
    :show (fn [rows] (mapv (fn [[a n]] {'age a 'heads n}) rows))}
   {:k :top-salaries
    :query '[:find [?s ...] :where [_ :salary ?s] :order-by [?s :desc] :limit 4]
    :rows '[:find ?s :where [_ :salary ?s]]
    :order [[0 :desc]] :limit 4
    :show (fn [rows] (mapv first rows))}
   {:k :names
    :query '[:find [?n ...] :where [_ :name ?n] :order-by ?n]
    :rows '[:find ?n :where [_ :name ?n]]
    :order [[0 :asc]]
    :show (fn [rows] (mapv first rows))}
   {:k :some-ids
    :query '[:find [?e ...] :where [?e :name _] :limit 6 :offset 2]
    :rows '[:find ?e :where [?e :name _]]
    :order [] :limit 6 :offset 2
    :show (fn [rows] (mapv first rows))}
   {:k :best-paid
    :query '[:find [?e ?s] :where [?e :salary ?s] :order-by [?s :desc]]
    :rows '[:find ?e ?s :where [?e :salary ?s]]
    :order [[1 :desc]] :single? true
    :show first}
   {:k :third-paid
    :query '[:find [?e ?s] :keys id pay :where [?e :salary ?s] :order-by [?s :desc] :offset 2]
    :rows '[:find ?e ?s :where [?e :salary ?s]]
    :order [[1 :desc]] :offset 2 :single? true
    :show (fn [rows] (when-some [[e s] (first rows)] {:id e :pay s}))}
   {:k :highest
    :query '[:find ?s . :where [_ :salary ?s] :order-by [?s :desc]]
    :rows '[:find ?s :where [_ :salary ?s]]
    :order [[0 :desc]] :single? true
    :show ffirst}
   {:k :second-lowest
    :query '[:find ?s . :where [_ :salary ?s] :order-by ?s :offset 1 :limit 3]
    :rows '[:find ?s :where [_ :salary ?s]]
    :order [[0 :asc]] :offset 1 :single? true
    :show ffirst}
   {:k :none
    :query '[:find ?s . :where [_ :salary ?s] :order-by ?s :limit 0]
    :rows '[:find ?s :where [_ :salary ?s]]
    :order [[0 :asc]] :limit 0 :single? true
    :show ffirst}
   {:k :cards
    :query '[:find ?s (pull ?e [:name {:dept [:title]}]) :keys pay who
             :where [?e :salary ?s] :order-by [?s :desc] :limit 3]
    :rows '[:find ?s (pull ?e [:name {:dept [:title]}]) :where [?e :salary ?s]]
    :order [[0 :desc]] :limit 3
    :show (fn [rows] (mapv (fn [[s m]] {:pay s :who m}) rows))}
   {:k :top-card
    :query '[:find [?s (pull ?e [:name])] :where [?e :salary ?s] :order-by [?s :desc]]
    :rows '[:find ?s (pull ?e [:name]) :where [?e :salary ?s]]
    :order [[0 :desc]] :single? true
    :show first}
   {:k :first-cards
    :query '[:find [(pull ?e [:name :age]) ...] :where [?e :age _] :limit 4]
    :rows '[:find (pull ?e [:name :age]) :where [?e :age _]]
    :order [] :limit 4
    :show (fn [rows] (mapv first rows))}
   {:k :second-card
    :query '[:find (pull ?e [:name]) . :where [?e :age _] :offset 1]
    :rows '[:find (pull ?e [:name]) :where [?e :age _]]
    :order [] :offset 1 :single? true
    :show ffirst}
   {:k :well-paid
    :query '[:find ?e ?s :in $ % :keys id pay :where (paid ?e ?s) :order-by [?s :desc] ?e :limit 5]
    :inputs [rules]
    :rows '[:find ?e ?s :where [?e :salary ?s] [(>= ?s 10000)]]
    :order [[1 :desc] [0 :asc]] :limit 5
    :show (fn [rows] (mapv (fn [[e s]] {:id e :pay s}) rows))}
   {:k :a-page
    :query '[:find ?e ?s :in $ ?n ?o :keys id pay :where [?e :salary ?s]
             :order-by [?s :desc] :limit ?n :offset ?o]
    :inputs [3 2]
    :rows '[:find ?e ?s :where [?e :salary ?s]]
    :order [[1 :desc]] :limit 3 :offset 2
    :show (fn [rows] (mapv (fn [[e s]] {:id e :pay s}) rows))}])

(defn- window
  "The rows that a case keeps in its window. The tuple and the scalar form
   keep the first row."
  [{:keys [rows order limit offset single?]} db]
  (cut (d/q rows db) order (if single? (min 1 (or limit 1)) limit) offset))

(defn- expected [{:keys [show] :as case} db]
  (show (window case db)))

(defn- register [db]
  (reduce (fn [db {:keys [k query inputs]}] (apply d/materialise db k query inputs)) db cases))

(defn- people [pick]
  (vec (concat
        (for [d (range 101 105)] {:db/id d :title (str "Dept " d)})
        (for [e (range 1 31)]
          {:db/id e :name (str "n" (pick 24)) :age (+ 25 (pick 6))
           :salary (* 1000 (pick 40)) :dept (+ 101 (pick 4))}))))

(defn- random-tx [pick]
  (vec (repeatedly
        (inc (pick 3))
        (fn []
          (let [e (inc (pick 34))]
            (case (pick 8)
              0 [:db/add e :salary (* 1000 (pick 40))]
              1 [:db/add e :salary (* 1000 (pick 40))]
              2 [:db/add e :age (+ 25 (pick 6))]
              3 [:db/add e :name (str "n" (pick 24))]
              4 [:db/add e :dept (+ 101 (pick 4))]
              5 [:db/retractEntity e]
              6 [:db/add (+ 101 (pick 4)) :title (str "Dept " (pick 6))]
              7 [:db/add e :name (str "n" (pick 24))]))))))

(defn- staying
  "Check that each map of a vector of maps that was there before is the
   object that was there."
  [was now label]
  (when (and (vector? was) (vector? now) (map? (first now)))
    (let [before (zipmap was was)]
      (doseq [m now]
        (when-some [old (get before m)]
          (is (identical? old m) label))))))

(defn- follow
  "Apply n random transactions. After each, every view must show what its
   form makes of the window sorted and cut by hand, and so must the query
   run fresh. The reported change is the difference of the two windows of
   rows, a value that did not change is the object that was there, and a
   map that stays in a vector of maps is the map that was there."
  [db pick n]
  (reduce
   (fn [db _]
     (let [tx (random-tx pick)
           report (d/with db tx)
           after (:db-after report)]
       (doseq [{:keys [k query inputs] :as case} cases]
         (let [was (d/view db k)
               now (d/view after k)
               want (expected case after)]
           (is (= want now) (str k " view after " (pr-str tx)))
           (is (= want (apply d/q query after inputs)) (str k " fresh after " (pr-str tx)))
           (is (= (maintained/difference (set (window case db)) (set (window case after)))
                  (get-in report [:view-changes k] {}))
               (str k " changes after " (pr-str tx)))
           (when (and (= was now) (some? now))
             (is (identical? was now) (str k " keeps its value after " (pr-str tx))))
           (staying was now (str k " keeps its maps after " (pr-str tx)))))
       ;; The mark on the map of views follows the plans.
       (is (= (into #{} (comp (filter #(some? (get-in after [:plans (:k %) :shape]))) (map :k)) cases)
              (:shaped (meta (:views after)))))
       after))
   db (range n)))

(deftest views-agree-with-fresh-queries-and-the-rows-sorted-by-hand
  (testing "views registered before the data"
    (let [pick (random-generator 1234)
          db (d/db-with (register (d/empty-db schema)) (people pick))]
      (doseq [{:keys [k query inputs] :as case} cases]
        (is (= (expected case db) (d/view db k) (apply d/q query db inputs)) (str k)))
      (follow db pick 200)))
  (testing "views registered after the data"
    (let [pick (random-generator 77)
          db (register (d/db-with (d/empty-db schema) (people pick)))]
      (doseq [{:keys [k query inputs] :as case} cases]
        (is (= (expected case db) (d/view db k) (apply d/q query db inputs)) (str k)))
      (follow db pick 200))))

(deftest the-forms-are-what-they-say
  (let [pick (random-generator 1234)
        db (register (d/db-with (d/empty-db schema) (people pick)))]
    (is (vector? (d/view db :pay-maps)))
    (is (= 5 (count (d/view db :pay-maps))))
    (is (every? #(= #{:id :pay} (set (keys %))) (d/view db :pay-maps)))
    (is (apply >= (map :pay (d/view db :pay-maps))))
    (is (every? #(= #{"name" "age"} (set (keys %))) (d/view db :by-age-strs)))
    (is (= 4 (count (d/view db :top-salaries))))
    (is (apply > (d/view db :top-salaries)))
    (is (= (sort (d/view db :names)) (d/view db :names)))
    (is (< 10 (count (d/view db :names))))
    (is (= (first (d/view db :top-salaries)) (d/view db :highest) (second (d/view db :best-paid))))
    (is (map? (d/view db :third-paid)))
    (is (nil? (d/view db :none)))
    (is (map? (:who (first (d/view db :cards)))))
    (is (number? (first (d/view db :top-card))))
    (is (map? (second (d/view db :top-card))))
    (is (= 4 (count (d/view db :first-cards))))
    (is (every? map? (d/view db :first-cards)))
    (is (map? (d/view db :second-card)))
    (is (seq (d/view db :well-paid)))
    (testing "an empty database gives the form's value for no rows"
      (let [none (register (d/empty-db schema))]
        (is (= [] (d/view none :pay-maps) (d/view none :top-salaries) (d/view none :first-cards)))
        (is (vector? (d/view none :pay-maps)))
        (is (nil? (d/view none :best-paid)))
        (is (nil? (d/view none :highest)))
        (is (nil? (d/view none :second-card)))))))

(deftest the-rows-of-a-window-are-not-handed-on
  ;; A transaction hands the rows that changed to the readers of its
  ;; database, as sources that a clause may read. No clause reads a view
  ;; with an order, so its rows are reported and not handed on.
  (let [db (-> (d/empty-db schema)
               (d/db-with [{:db/id 1 :salary 10} {:db/id 2 :salary 20} {:db/id 3 :salary 30}])
               (d/materialise :plain '[:find ?e ?s :where [?e :salary ?s]])
               (d/materialise :top '[:find ?e ?s :keys id pay :where [?e :salary ?s]
                                     :order-by [?s :desc] :limit 2]))]
    (transition/observe! db)
    (let [report (d/with db [[:db/add 1 :salary 40]])]
      (is (= {[1 40] 1 [2 20] -1} (get-in report [:view-changes :top])))
      (is (= #{:salary :plain}
             (set (keys (transition/changes (transition/handoff db (:db-after report))))))))
    (transition/release! db)))

(deftest a-window-of-maps-nested-too-deep
  ;; A fresh window is a vector, which hashes nothing, so its maps may nest
  ;; as deep as d/pull allows. A view compares the rows it keeps, and it
  ;; refuses such a map by name as the row enters, whatever the limit.
  (let [n 20000
        db (d/db-with (d/empty-db {:name {:type :string} :leader {:type :ref}})
                      (mapv (fn [i] (cond-> {:db/id i :name (str "p" i)} (< i n) (assoc :leader (inc i))))
                            (range 1 (inc n))))
        levels (fn [m] (loop [m m k 0] (if (map? m) (recur (:leader m) (inc k)) k)))
        query '[:find ?e (pull ?e [:name {:leader ...}]) :where [?e :name _] :order-by ?e :limit 2]
        rows (d/q query db)]
    (is (= [[1 20000] [2 19999]] (mapv (fn [[e m]] [e (levels m)]) rows)))
    (is (= 19998 (levels (d/q '[:find (pull ?e [:name {:leader ...}]) . :where [?e :name _] :offset 2] db))))
    (is (re-find #"A pulled map nests too deep for a row"
                 (str (try (d/materialise db :deep query) nil (catch :default e (ex-message e))))))
    (is (= [[19999 2] [20000 1]]
           (mapv (fn [[e m]] [e (levels m)])
                 (d/view (d/materialise db :shallow
                                        '[:find ?e (pull ?e [:name {:leader ...}]) :where [?e :name _]
                                          :order-by ?e :offset 19998])
                         :shallow))))))

(deftest snapshots-and-plans
  (let [pick (random-generator 5)
        db (register (d/db-with (d/empty-db schema) (people pick)))
        restored (d/restore (d/snapshot db))]
    (testing "a restored database shows the same values and goes on keeping them"
      (doseq [{:keys [k]} cases]
        (is (= (d/view db k) (d/view restored k)) (str k)))
      (follow restored pick 30))
    (testing "explain names the form, the names and the order"
      (let [plan (d/explain db :pay-maps)]
        (is (= :relation (:form plan)))
        (is (= [:id :pay] (:names plan)))
        (is (= {:by '[[?s :desc]] :limit 5 :offset 0} (dissoc (:order plan) :rows-in-order)))
        (is (= 5 (:rows plan))))
      (is (= :collection (:form (d/explain db :names))))
      (testing "the tuple and the scalar form keep a window of one row"
        (is (= {:by '[[?s :desc]] :limit 1 :offset 0}
               (dissoc (:order (d/explain db :highest)) :rows-in-order)))
        (is (= 1 (:rows (d/explain db :best-paid))))
        (is (= 1 (get-in (d/explain db :second-lowest) [:order :limit])))
        (is (= 0 (get-in (d/explain db :none) [:order :limit])))))
    (testing "a view in a form is dropped and its mark with it"
      (let [less (reduce d/drop-view db (map :k cases))]
        (is (nil? (meta (:views less))))
        (is (thrown? ExceptionInfo (d/view less :pay-maps)))))))

(deftest what-is-refused
  (let [db (d/db-with (d/empty-db schema) (people (random-generator 3)))
        refused (fn [query & inputs]
                  (try (apply d/q query db inputs) nil
                       (catch :default e (when (instance? ExceptionInfo e) (ex-message e)))))]
    (testing "an order term is an element of :find, not the name that :keys gives it"
      (is (= "An :order-by term must be an element of :find. Add it to :find to order by it"
             (refused '[:find ?e ?s :keys id pay :where [?e :salary ?s] :order-by pay])
             (refused '[:find [?e ...] :where [?e :salary ?s] :order-by ?s])
             (refused '[:find ?e . :where [?e :salary ?s] :order-by ?s]))))
    (testing "a pulled map has no order in any form"
      (is (= "A pulled column has no order. Order by a variable of :find"
             (refused '[:find [(pull ?e [:name]) ...] :where [?e :salary _] :order-by (pull ?e [:name])])
             (refused '[:find (pull ?e [:name]) . :where [?e :salary _] :order-by [(pull ?e [:name]) :desc]]))))
    (testing "a derived attribute takes neither an order nor a form"
      (is (thrown? ExceptionInfo
                   (d/derive db :best {:type :long}
                             '[:find ?e ?s :keys id pay :where [?e :salary ?s] :order-by ?s :limit 2]))))
    (testing "no view clause reads a view with an order, in a form or not"
      (let [db (d/materialise db :top '[:find [?s ...] :where [_ :salary ?s] :order-by [?s :desc] :limit 2])]
        (is (thrown-with-msg? ExceptionInfo #"cannot be read by a view clause"
                              (d/q '[:find ?s :where [(:view :top) ?s]] db)))))))

;; ---------------------------------------------------------------------------
;; Live queries.

(defn- reaction [compute]
  (let [close (volatile! nil)
        adapter (live/adapter {:make-derived-value (fn [_ f] (fn [x] (f x)))
                               :add-on-dispose! (fn [_ f] (vreset! close f))
                               :dispose! (fn [_] (@close))})]
    [((:make-derived-value adapter) [:state] compute) #(@close)]))

(deftest a-live-query-shows-each-form-in-order
  (doseq [{:keys [k query inputs single?] :as case} cases]
    (let [pick (random-generator 42)
          handler (live/query [] query)
          [read! close!] (reaction #(handler % (into [:rows] inputs)))]
      ;; Each transaction follows the read of the database before it, as
      ;; in an application, so the query is advanced and not built again.
      (loop [db (d/db-with (d/empty-db schema) (people pick)) was nil i 0]
        (let [now (read! db)]
          (is (= (expected case db) now) (str k))
          (when (and (= was now) (some? now))
            (is (identical? was now) (str k " keeps its value")))
          (staying was now (str k " keeps its maps"))
          (when (< i 60)
            (recur (d/db-with db (random-tx pick)) now (inc i)))))
      (is (= 1 (:builds (live/status read!))) (str k))
      (testing "no database answers with the form's value for no rows"
        (if single?
          (is (nil? (read! nil)) (str k))
          (do (is (= [] (read! nil)) (str k))
              (is (vector? (read! nil)) (str k)))))
      (close!))))

(deftest a-live-query-asked-for-another-page-keeps-no-window-for-it
  ;; A live query keeps the window of the arguments that it was first read
  ;; with. Read with other arguments inside the same reaction, it answers
  ;; with a fresh query, or with the build option live-only with a view that
  ;; it builds and drops. Either keeps nothing for them, so this checks
  ;; values only. An application subscribes to each page, and each
  ;; subscription is a reaction of its own that keeps its window, as the
  ;; test above does.
  (let [pick (random-generator 8)
        db (d/db-with (d/empty-db schema) (people pick))
        query '[:find ?e ?s :in $ ?n ?o :keys id pay :where [?e :salary ?s]
                :order-by [?s :desc] ?e :limit ?n :offset ?o]
        whole (d/q '[:find ?e ?s :keys id pay :where [?e :salary ?s] :order-by [?s :desc] ?e] db)
        page (volatile! [5 0])
        handler (live/query [] query)
        [read! close!] (reaction #(handler % (into [:page] @page)))]
    (is (= (subvec whole 0 5) (read! db)))
    (vreset! page [5 5])
    (is (= (subvec whole 5 10) (read! db)))
    (vreset! page [3 1])
    (is (= (subvec whole 1 4) (read! db)))
    (let [edited (d/db-with db [[:db/add (:id (nth whole 2)) :salary 999000]])
          again (d/q '[:find ?e ?s :keys id pay :where [?e :salary ?s] :order-by [?s :desc] ?e] edited)]
      (is (= (subvec again 1 4) (read! edited)))
      (vreset! page [2 0])
      (is (= (subvec again 0 2) (read! edited)))
      (is (= 999000 (:pay (first (read! edited)))))
      (testing "the window that is kept is still the first one, and was built once"
        (is (= 1 (:builds (live/status read!))))
        (vreset! page [5 0])
        (is (= (subvec again 0 5) (read! edited)))
        (is (= 1 (:builds (live/status read!))))))
    (close!)))

(deftest a-restored-live-query-keeps-its-value
  ;; A rebuild that finds the rows that were there shows the value that was there.
  (let [pick (random-generator 21)
        db (d/db-with (d/empty-db schema) (people pick))]
    (doseq [{:keys [k query inputs] :as case} cases]
      (let [handler (live/query [] query)
            [read! close!] (reaction #(handler % (into [:rows] inputs)))
            first-value (read! db)
            again (read! (d/restore (d/snapshot db)))]
        (is (= (expected case db) first-value again) (str k))
        (when (some? first-value)
          (is (identical? first-value again) (str k " keeps its value through a rebuild")))
        (close!)))))
