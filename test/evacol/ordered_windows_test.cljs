(ns evacol.ordered-windows-test
  "What a window owes beside its value. It refuses what the same query
   with no order refuses. A reader keeps the rows and the maps that stay,
   also after the query is built again. A change costs the rows that moved
   and keeps no index of the window. Every row is kept in chunks that
   split and join, and a database made earlier keeps its own."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.core :as d]
            [evacol.live :as live]
            [evacol.ordered :as ordered]))

(defn- random-generator [seed]
  (let [state (volatile! seed)]
    (fn [bound]
      (mod (vswap! state #(mod (* 48271 %) 2147483647)) bound))))

(defn- refusal
  "The message that f is refused with, or nil when it is not refused."
  [f]
  (try (f) nil
       (catch :default e
         (if (instance? ExceptionInfo e) (ex-message e) (str "not an ex-info: " e)))))

;; ---------------------------------------------------------------------------
;; A pulled variable holds entity IDs in every row.

(def ^:private not-an-id #"A pulled variable must be bound to entity IDs")

(def ^:private pulled-forms
  "A query in each form whose window ends before the last row. The
   collection and the scalar form order their rows by the value pulled,
   and a number is before a string."
  {:rows '[:find ?e (pull ?x [:name]) :where [?e :x ?x] :order-by ?e :limit 2]
   :maps '[:find ?e (pull ?x [:name]) :keys id who :where [?e :x ?x] :order-by ?e :limit 2]
   :collection '[:find [(pull ?x [:name]) ...] :where [_ :x ?x] :limit 2]
   :tuple '[:find [?e (pull ?x [:name])] :where [?e :x ?x] :order-by ?e]
   :scalar '[:find (pull ?x [:name]) . :where [_ :x ?x] :offset 1]})

(deftest a-pulled-variable-holds-entity-ids-outside-the-window-too
  ;; Only the rows of a window are pulled. The rule is the query's all the
  ;; same: a fresh query, a build and a transaction refuse a value that is
  ;; not an ID wherever its row stands, as the query with no order does,
  ;; and the transaction that is refused is the one that wrote the value.
  (let [good (d/db-with (d/empty-db {:name {:type :string} :x {:type :any}})
                        [{:db/id 1 :name "one" :x 1} {:db/id 2 :name "two" :x 2}
                         {:db/id 3 :name "three" :x 3}])
        bad (d/db-with good [[:db/add 4 :x "not an id"]])
        plain '[:find ?e (pull ?x [:name]) :where [?e :x ?x]]]
    (testing "the query with no order"
      (is (re-find not-an-id (str (refusal #(d/q plain bad)))))
      (is (re-find not-an-id (str (refusal #(d/materialise bad :plain plain)))))
      (is (re-find not-an-id (str (refusal #(d/with (d/materialise good :plain plain)
                                                    [[:db/add 4 :x "not an id"]]))))))
    (doseq [[form query] pulled-forms]
      (testing (str form)
        (is (some? (d/q query good)))
        (is (re-find not-an-id (str (refusal #(d/q query bad)))) "a fresh query")
        (is (re-find not-an-id (str (refusal #(d/materialise bad :o query)))) "a build")
        (let [db (d/materialise good :o query)]
          (is (= (d/q query good) (d/view db :o)))
          (is (re-find not-an-id (str (refusal #(d/with db [[:db/add 4 :x "not an id"]]))))
              "the transaction that writes the value")
          (is (re-find not-an-id (str (refusal #(d/with db [[:db/add 9 :x :keyword]])))))
          (testing "a transaction that writes none is accepted, whatever it brings into the window"
            (let [after (d/db-with db [[:db/retractEntity 1] [:db/retractEntity 2]])]
              (is (= (d/q query after) (d/view after :o))))
            (let [after (d/db-with db [[:db/add 4 :x 2]])]
              (is (= (d/q query after) (d/view after :o))))))))))

(deftest a-get-else-default-that-feeds-a-pull-is-an-id-under-a-limit-too
  ;; The route by which a value that is no ID reaches a pulled variable:
  ;; the default of get-else, for an entity that lacks the attribute.
  (let [schema {:name {:type :string} :manager {:type :ref}}
        ;; Nobody answers to the first, so removing that entity leaves the others led.
        staffed (d/db-with (d/empty-db schema)
                           [{:db/id 1 :name "Ada" :manager 2} {:db/id 2 :name "Bob" :manager 3}
                            {:db/id 3 :name "Cy" :manager 4} {:db/id 4 :name "Di" :manager 3}])
        unled (d/db-with staffed [[:db/retract 4 :manager 3]])
        with-default (fn [default tail]
                       (into ['?e '(pull ?m [:name])]
                             (concat tail [:where '[?e :name _] [(list 'get-else '$ '?e :manager default) '?m]
                                           :order-by '?e :limit 2])))
        query (into [:find] (with-default 0 []))
        as-maps (into [:find] (with-default 0 [:keys 'id 'boss]))
        plain '[:find ?e (pull ?m [:name]) :where [?e :name _] [(get-else $ ?e :manager 0) ?m]]]
    (is (= [[1 {:db/id 2 :name "Bob"}] [2 {:db/id 3 :name "Cy"}]] (d/q query staffed)))
    (is (= [{:id 1 :boss {:db/id 2 :name "Bob"}} {:id 2 :boss {:db/id 3 :name "Cy"}}] (d/q as-maps staffed)))
    (testing "an entity with no manager, after the window"
      (is (re-find not-an-id (str (refusal #(d/q plain unled)))))
      (doseq [q [query as-maps]]
        (is (re-find not-an-id (str (refusal #(d/q q unled)))))
        (is (re-find not-an-id (str (refusal #(d/materialise unled :o q)))))))
    (testing "a view refuses the transaction that leaves an entity without one"
      (doseq [q [query as-maps]]
        (let [db (d/materialise staffed :o q)]
          (is (re-find not-an-id (str (refusal #(d/with db [[:db/retract 4 :manager 3]])))))
          (is (re-find not-an-id (str (refusal #(d/with db [{:db/id 5 :name "Ed"}])))))
          (let [after (d/db-with db [[:db/retractEntity 1]])]
            (is (= (d/q q after) (d/view after :o)))
            (is (= 2 (count (d/view after :o))))))))
    (testing "a default that is an ID is pulled like any other"
      (let [q (into [:find] (with-default 3 []))]
        (is (= [[1 {:db/id 2 :name "Bob"}] [2 {:db/id 3 :name "Cy"}]] (d/q q unled)))
        (is (= [[4 {:db/id 3 :name "Cy"}]]
               (d/q (conj q :offset 3) unled)
               (d/view (d/materialise unled :o (conj q :offset 3)) :o)))))))

;; ---------------------------------------------------------------------------
;; What a section says when it is given the wrong thing.

(deftest a-section-given-the-wrong-thing-says-what-it-takes
  (let [db (d/db-with (d/empty-db {:salary {:type :long} :dept {:type :ref}})
                      [{:db/id 1 :salary 10 :dept 7} {:db/id 2 :salary 20 :dept 7}])
        refused (fn [query & inputs] (refusal #(apply d/q query db inputs)))]
    (testing "a term followed by a bare direction"
      (is (= "An :order-by term with a direction is written in brackets, as in [?s :desc]"
             (refused '[:find ?s :where [_ :salary ?s] :order-by ?s :desc])
             (refused '[:find ?e ?s :where [?e :salary ?s] :order-by ?e ?s :desc :limit 2])))
      (is (= "An :order-by term with a direction is written in brackets, as in [(count ?e) :asc]"
             (refused '[:find ?d (count ?e) :where [?e :dept ?d] :order-by (count ?e) :asc])))
      (is (= "An :order-by term with a direction is written in brackets, as in [?name :desc]"
             (refused '[:find ?s :where [_ :salary ?s] :order-by :desc])
             (refused '[:find ?s :where [_ :salary ?s] :order-by [?s :asc] :desc]))))
    (testing "a keyword where a term or a number belongs"
      (is (= (str "An :order-by term is an element of :find, or [element :asc] or [element :desc], "
                  "and :pay is not a section of a query")
             (refused '[:find ?s :where [_ :salary ?s] :order-by :pay])))
      (is (= (str ":limit takes a whole number, zero or more, or an :in variable that is given one, "
                  "and :all is not a section of a query")
             (refused '[:find ?s :where [_ :salary ?s] :limit :all])))
      (is (= (str ":offset takes a whole number, zero or more, or an :in variable that is given one, "
                  "and :none is not a section of a query")
             (refused '[:find ?s :where [_ :salary ?s] :order-by ?s :offset :none]))))
    (testing "nil, and a number that is not finite, written in the query"
      (is (= "An :order-by term is an element of :find, or [element :asc] or [element :desc]"
             (refused '[:find ?s :where [_ :salary ?s] :order-by nil])
             (refused '[:find ?s :where [_ :salary ?s] :order-by [nil :desc]])
             (refused '[:find ?s :where [_ :salary ?s] :order-by ?s nil :limit 2])))
      (is (= ":limit takes a whole number, zero or more, or an :in variable that is given one"
             (refused '[:find ?s :where [_ :salary ?s] :limit nil])
             (refused '[:find ?s :where [_ :salary ?s] :order-by ?s :limit ##Inf])
             (refused '[:find ?s :where [_ :salary ?s] :limit ##NaN])))
      (is (= ":offset takes a whole number, zero or more, or an :in variable that is given one"
             (refused '[:find ?s :where [_ :salary ?s] :offset nil])
             (refused '[:find ?s :where [_ :salary ?s] :limit 1 :offset ##Inf]))))
    (testing "the same values given as an input keep the message of every input"
      (is (= "Queries and inputs must use immutable finite values"
             (refused '[:find ?s :in $ ?n :where [_ :salary ?s] :limit ?n] nil)
             (refused '[:find ?s :in $ ?n :where [_ :salary ?s] :limit ?n] ##Inf)
             (refused '[:find ?s :in $ ?n :where [_ :salary ?s] :offset ?n] ##NaN))))
    (testing "what the other sections say is as it was"
      (is (= "Unexpected or duplicate query section"
             (refused '[:find ?s :where [_ :salary ?s] :sort ?s])
             (refused '[:find ?s :where [_ :salary ?s] :order-by ?s :order-by ?s])
             (refused '[:find ?s :where [_ :salary ?s] :limit 1 :limit 2])))
      (is (= "Queries and inputs must use immutable finite values"
             (refused '[:find ?s :where [_ :salary nil] :limit nil])))
      (is (= ":keys takes a symbol for each :find element, as in :keys name age, and :pay is not a section of a query"
             (refused '[:find ?s :keys :pay :where [_ :salary ?s]]))))
    (testing "the forms that are right still answer"
      (is (= [[20] [10]] (d/q '[:find ?s :where [_ :salary ?s] :order-by [?s :desc]] db)))
      (is (= [[10]] (d/q '[:find ?s :where [_ :salary ?s] :order-by ?s :limit 1] db))))))

;; ---------------------------------------------------------------------------
;; Live queries: the rows and the maps that stay, after a build.

(def ^:private pay-schema
  {:name {:type :string} :salary {:type :long}})

(defn- reaction [compute]
  (let [close (volatile! nil)
        adapter (live/adapter {:make-derived-value (fn [_ f] (fn [x] (f x)))
                               :add-on-dispose! (fn [_ f] (vreset! close f))
                               :dispose! (fn [_] (@close))})]
    [((:make-derived-value adapter) [:state] compute) #(@close)]))

(defn- kept
  "Of the members of a vector that were in the one before: how many are
   the object that was there, and how many there are."
  [was now]
  (let [before (zipmap was was)
        staying (filter #(contains? before %) now)]
    [(count (filter #(identical? (get before %) %) staying)) (count staying)]))

(def ^:private windows-of-rows
  [["rows" '[:find ?e ?s :where [?e :salary ?s] :order-by [?s :desc] :limit 5] 4]
   ["rows as maps" '[:find ?e ?s :keys id pay :where [?e :salary ?s] :order-by [?s :desc] :limit 5] 4]
   ["rows with pulled maps" '[:find ?s (pull ?e [:name]) :where [?e :salary ?s] :order-by [?s :desc] :limit 5] 4]
   ["pulled maps under :strs" '[:find ?s (pull ?e [:name]) :strs pay who :where [?e :salary ?s]
                                :order-by [?s :desc] :limit 5] 4]
   ["every row" '[:find ?e ?s :where [?e :salary ?s] :order-by [?s :desc]] 39]
   ["every row as maps" '[:find ?e ?s :syms id pay :where [?e :salary ?s] :order-by [?s :desc]] 39]
   ["a page" '[:find ?e ?s :where [?e :salary ?s] :order-by ?s :limit 6 :offset 3] 5]])

(deftest a-live-query-built-again-keeps-the-rows-that-stay
  ;; A restore or an undo builds a live query again. A build that finds
  ;; the result that was there shows the value that was there. The change
  ;; after it moves the window, and a row that stays must still be the
  ;; object that a reader holds, in rows as in maps, as it is for a live
  ;; query with no order.
  (let [db (d/db-with (d/empty-db pay-schema)
                      (for [e (range 1 41)] {:db/id e :name (str "n" e) :salary (* 100 e)}))]
    (doseq [[label query staying] windows-of-rows]
      (testing label
        (let [handler (live/query [] query)
              [read! close!] (reaction #(handler % [:rows]))
              shown (read! db)
              rebuilt (d/restore (d/snapshot db))
              again (read! rebuilt)]
          (is (identical? shown again) "the value stays through the build")
          (is (= 2 (:builds (live/status read!))))
          ;; One salary rises past every other: a row enters at one end
          ;; and a row leaves, and the rest stay.
          (let [changed (d/db-with rebuilt [[:db/add 1 :salary 5000]])
                now (read! changed)]
            (is (= (d/q query changed) now))
            (is (= [staying staying] (kept shown now)) "the first change after the build")
            (let [later (d/db-with changed [[:db/add 2 :salary 6000]])
                  then (read! later)]
              (is (= (d/q query later) then))
              (is (= (kept now then) [(second (kept now then)) (second (kept now then))]) "the change after it")
              (is (pos? (second (kept now then))))
              (testing "an undo to a database that was read before builds again, and keeps the rows as well"
                (let [back (read! changed)
                      on (d/db-with changed [[:db/add 3 :salary 7000]])
                      after (read! on)]
                  (is (= now back))
                  (is (= (d/q query on) after))
                  (is (= (kept back after) [(second (kept back after)) (second (kept back after))]))))))
          (is (= 3 (:builds (live/status read!))) "each change was carried, not built")
          (close!))))
    (testing "the same holds with no order"
      (let [query '[:find ?e ?s :where [?e :salary ?s]]
            handler (live/query [] query)
            [read! close!] (reaction #(handler % [:rows]))
            shown (read! db)
            rebuilt (d/restore (d/snapshot db))
            _ (read! rebuilt)
            now (read! (d/db-with rebuilt [[:db/add 1 :salary 5000]]))]
        (is (= [39 39] (kept (vec shown) (vec now))))
        (close!)))))

;; ---------------------------------------------------------------------------
;; What a view keeps for a window, and what a change costs.

(defn- plan-of [db k] (get-in db [:plans k]))

(deftest a-window-in-a-form-keeps-its-rows-and-their-maps-and-no-index-of-them
  ;; The maps of a window stand beside its rows, each at the place of its
  ;; row, and a change pairs the window with the one before by place. So
  ;; nothing is kept for a row but the row and its map, and nothing is
  ;; kept for a row that left.
  (let [pick (random-generator 4242)
        queries {:maps '[:find ?e ?s :keys id pay :where [?e :salary ?s] :order-by [?s :desc] :limit 20]
                 :cards '[:find ?s (pull ?e [:name]) :where [?e :salary ?s] :order-by [?s :desc] :limit 20]
                 :card-maps '[:find ?s (pull ?e [:name]) :keys pay who :where [?e :salary ?s]
                              :order-by [?s :desc] :limit 20 :offset 5]}
        start (reduce-kv d/materialise
                         (d/db-with (d/empty-db pay-schema)
                                    (for [e (range 1 201)] {:db/id e :name (str "n" e) :salary (pick 100000)}))
                         queries)
        db (reduce (fn [db i]
                     (let [next (d/db-with db (case (pick 4)
                                                0 [[:db/add (inc (pick 200)) :name (str "m" i)]]
                                                1 [[:db/retractEntity (inc (pick 200))]]
                                                [[:db/add (inc (pick 200)) :salary (pick 100000)]
                                                 [:db/add (inc (pick 200)) :name (str "k" i)]]))]
                       (when (zero? (mod i 50))
                         (doseq [[k q] queries] (is (= (d/q q next) (d/view next k)) (str k " at " i))))
                       next))
                   start (range 600))]
    (doseq [[k q] queries]
      (is (= (d/q q db) (d/view db k)) (str k))
      (is (= 20 (count (d/view db k))) (str k)))
    (testing "rows as maps: the maps and the rows they were made of, and no index"
      (let [plan (plan-of db :maps)]
        (is (identical? (:shown plan) (d/view db :maps)))
        (is (identical? (:shown-of plan) (get-in plan [:projection :result])))
        (is (= 20 (count (:shown plan)) (count (:shown-of plan))))
        (is (= (:shown plan) (mapv (fn [[e s]] {:id e :pay s}) (:shown-of plan))))
        (is (not-any? #(contains? plan %) [:shown-faces :faces]))
        (is (empty? (filter (fn [[_ v]] (and (map? v) (vector? (first (keys v))))) plan))
            "no key of the plan holds a map from rows")))
    (testing "rows with pulled maps: the window twice, and the entities of the window"
      (doseq [k [:cards :card-maps]]
        (let [plan (plan-of db k)
              stage (:projection plan)]
          (is (= #{:pulled :bases :result} (set (keys stage))) (str k))
          (is (identical? (:bases stage) (:result (:window plan))) (str k))
          (is (= 20 (count (:bases stage)) (count (:result stage))) (str k))
          (is (= (mapv first (:bases stage)) (mapv first (:result stage))) (str k))
          (is (= (mapv second (:bases stage)) (mapv (comp :db/id second) (:result stage))) (str k))
          (is (= 20 (count (:result (:pulled stage)))) (str k))
          (is (= 20 (get-in (d/explain db k) [:pulls 0 :entities])) (str k)))))))
