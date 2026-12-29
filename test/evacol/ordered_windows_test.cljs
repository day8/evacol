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
;; A map nested too deep is examined when its row enters the window.

(def ^:private too-deep #"A pulled map nests too deep for a row")

(def ^:private deep-forms
  "A query in each form whose window holds the second of three ranked
   entities and ends before the third. The collection and the scalar form
   order their rows by entity ID."
  {:rows '[:find ?r (pull ?e [:name {:leader ...}]) :where [?e :rank ?r] :order-by ?r :limit 2]
   :maps '[:find ?r (pull ?e [:name {:leader ...}]) :keys rank who :where [?e :rank ?r] :order-by ?r :limit 2]
   :collection '[:find [(pull ?e [:name {:leader ...}]) ...] :where [?e :rank _] :limit 2]
   :tuple '[:find [?r (pull ?e [:name {:leader ...}])] :where [?e :rank ?r] :order-by ?r :offset 1]
   :scalar '[:find (pull ?e [:name {:leader ...}]) . :where [?e :rank _] :offset 1]})

(defn- levels
  "How deep the map of a recursive pattern nests, counted without the call stack."
  [m]
  (loop [m m k 0] (if (map? m) (recur (:leader m) (inc k)) k)))

(defn- deepest
  "The deepest map in the value of any form."
  [value]
  (let [maps (fn maps [x]
               (cond (and (map? x) (contains? x :leader)) [x]
                     (and (map? x) (contains? x :db/id)) [x]
                     (map? x) (mapcat maps (vals x))
                     (vector? x) (mapcat maps x)
                     :else nil))]
    (reduce max 0 (map levels (maps value)))))

(deftest a-map-nested-too-deep-is-refused-when-its-row-enters-the-window
  ;; A map is examined by pulling it, and only the rows of a window are
  ;; pulled. So a row whose map would nest too deep to hash is no trouble
  ;; while it is after the window, and the transaction that brings it in
  ;; is refused by name, even one that only removes a row before it.
  (let [n 20000
        deep (+ 100 n)
        db (d/db-with (d/empty-db {:name {:type :string} :leader {:type :ref} :rank {:type :int}})
                      (concat [{:db/id 1 :name "s1" :rank 1} {:db/id 2 :name "s2" :rank 2}]
                              (map (fn [i] (cond-> {:db/id i :name (str "p" i)}
                                             (> i 101) (assoc :leader (dec i))
                                             (== i deep) (assoc :rank 3)))
                                   (range 101 (inc deep)))))]
    (doseq [[form query] deep-forms]
      (testing (str form)
        (let [built (d/materialise db :w query)]
          (is (= (d/q query db) (d/view built :w)) "the view builds while the deep row is after the window")
          (is (= 1 (deepest (d/view built :w))))
          (testing "a change to the deep entity, after the window, is accepted and pulls nothing"
            (let [report (d/with built [[:db/add deep :name "renamed"]])]
              (is (identical? (d/view built :w) (d/view (:db-after report) :w)))
              (is (= 0 (get-in report [:work :w :entities-pulled] 0)))))
          (testing "removing a row before the deep one brings it into the window"
            (is (re-find too-deep (str (refusal #(d/with built [[:db/retractEntity 1]]))))))
          (testing "a link that deepens a map of the window"
            (is (re-find too-deep (str (refusal #(d/with built [[:db/add 2 :leader deep]]))))))
          (testing "the view reads and goes on after each refusal"
            (is (= (d/q query db) (d/view built :w)))
            (let [after (d/db-with built [[:db/add 2 :name "second"]])]
              (is (= (d/q query after) (d/view after :w)))
              (is (not= (d/view built :w) (d/view after :w)))))
          (testing "a fresh window hashes no row, so it shows the deep map"
            (let [shown (d/q query (d/db-with db [[:db/retractEntity 1]]))]
              (is (= n (deepest shown))))))))))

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

(deftest a-change-that-moves-no-row-keeps-the-plan
  ;; A transaction that writes an attribute the view reads, and changes
  ;; none of its rows, leaves the plan as the object it was.
  (let [schema {:name {:type :string} :salary {:type :long} :active {:type :boolean}}
        queries {:rows '[:find ?e ?s :where [?e :active true] [?e :salary ?s] :order-by [?s :desc] :limit 2]
                 :maps '[:find ?e ?s :keys id pay :where [?e :active true] [?e :salary ?s]
                         :order-by [?s :desc] :limit 2]
                 :cards '[:find ?s (pull ?e [:name]) :where [?e :active true] [?e :salary ?s]
                          :order-by [?s :desc] :limit 2]
                 :all '[:find ?e ?s :where [?e :active true] [?e :salary ?s] :order-by ?s]
                 :plain '[:find ?e ?s :where [?e :active true] [?e :salary ?s]]}
        db (reduce-kv d/materialise
                      (d/db-with (d/empty-db schema)
                                 [{:db/id 1 :name "a" :salary 10 :active true}
                                  {:db/id 2 :name "b" :salary 20 :active true}
                                  {:db/id 3 :name "c" :salary 30 :active true}
                                  {:db/id 4 :name "d" :salary 40 :active false}])
                      queries)
        after (d/db-with db [[:db/add 4 :salary 45]])]
    (doseq [k (keys queries)]
      (is (identical? (plan-of db k) (plan-of after k)) (str k))
      (is (identical? (d/view db k) (d/view after k)) (str k)))
    (testing "a change after a full window keeps the window and moves the rows in order"
      (let [below (d/db-with db [[:db/add 1 :salary 5]])]
        (is (identical? (d/view db :rows) (d/view below :rows)))
        (is (identical? (d/view db :maps) (d/view below :maps)))
        (is (identical? (d/view db :cards) (d/view below :cards)))
        (is (not (identical? (plan-of db :rows) (plan-of below :rows))))
        (is (= [[1 5] [2 20] [3 30]] (d/view below :all)))))))

;; ---------------------------------------------------------------------------
;; A window with room, and a window that is full.

(deftest a-window-with-room-takes-the-row-after-its-last
  ;; A change after the last row of a full window cannot reach it, and is
  ;; not looked at. A window with fewer rows than its limit has no such
  ;; last row: the row after it belongs in the window.
  (let [queries {:five '[:find ?e ?v :where [?e :v ?v] :order-by ?v :limit 5]
                 :page '[:find ?e ?v :keys id v :where [?e :v ?v] :order-by ?v :limit 5 :offset 2]
                 :cards '[:find ?v (pull ?e [:v]) :where [?e :v ?v] :order-by ?v :limit 5]
                 :values '[:find [?v ...] :where [_ :v ?v] :order-by ?v :limit 5]}
        none (reduce-kv d/materialise (d/empty-db {:v {:type :long}}) queries)
        agrees (fn [db label] (doseq [[k q] queries] (is (= (d/q q db) (d/view db k)) (str k " " label))))
        one (d/db-with none [[:db/add 1 :v 10]])
        three (d/db-with one [[:db/add 2 :v 20] [:db/add 3 :v 30]])
        four (d/db-with three [[:db/add 4 :v 40]])
        five (d/db-with four [[:db/add 5 :v 50]])
        six (d/db-with five [[:db/add 6 :v 60]])
        room (d/db-with six [[:db/retractEntity 2]])
        seven (d/db-with room [[:db/add 7 :v 70]])]
    (is (= [] (d/view none :five) (d/view none :page) (d/view none :cards) (d/view none :values)))
    (testing "an empty window takes the first row"
      (is (= [[1 10]] (d/view one :five)))
      (is (= [10] (d/view one :values)))
      (is (= [] (d/view one :page))))
    (testing "a window of three takes a fourth, after its last"
      (is (= [[1 10] [2 20] [3 30] [4 40]] (d/view four :five)))
      (is (= [{:id 3 :v 30} {:id 4 :v 40}] (d/view four :page)))
      (is (= [[10 {:db/id 1 :v 10}] [20 {:db/id 2 :v 20}] [30 {:db/id 3 :v 30}] [40 {:db/id 4 :v 40}]]
             (d/view four :cards)))
      (is (= [10 20 30 40] (d/view four :values))))
    (testing "a full window does not take the row after its last"
      (is (= 5 (count (d/view five :five))))
      (is (identical? (d/view five :five) (d/view six :five)))
      (is (identical? (d/view five :cards) (d/view six :cards)))
      (is (= [{:id 3 :v 30} {:id 4 :v 40} {:id 5 :v 50} {:id 6 :v 60}] (d/view six :page))))
    (testing "a row that leaves a full window makes room for the row that waited"
      (is (= [[1 10] [3 30] [4 40] [5 50] [6 60]] (d/view room :five)))
      (is (= [{:id 4 :v 40} {:id 5 :v 50} {:id 6 :v 60}] (d/view room :page)))
      (is (= [{:id 4 :v 40} {:id 5 :v 50} {:id 6 :v 60} {:id 7 :v 70}] (d/view seven :page))))
    (doseq [[db label] [[one "one"] [three "three"] [four "four"] [five "five"] [six "six"] [room "room"]
                        [seven "seven"]]]
      (agrees db label))))

;; ---------------------------------------------------------------------------
;; Every row in chunks.

(defn- chunks
  "The chunks that a view keeps its rows in, as vectors."
  [db k]
  (let [plan (plan-of db k)
        state (if (:pulls plan) (:window plan) (:projection plan))
        ^ordered/Rows rows (:rows state)]
    (mapv vec (array-seq (.-chunks rows)))))

(defn- sound
  "What is wrong with the chunks of a view, or nil: none is empty, none
   holds more than 256 rows, every row is before the next one through all
   the chunks, and together they hold the rows that the view counts."
  [db k]
  (let [plan (plan-of db k)
        before? (fn [a b] (neg? ((:compare (:ordered plan)) a b)))
        parts (chunks db k)
        rows (into [] cat parts)]
    (cond
      (some empty? parts) "an empty chunk"
      (some #(< 256 (count %)) parts) (str "a chunk of " (apply max (map count parts)) " rows")
      (not (every? true? (map before? rows (rest rows)))) "rows out of order"
      (not= (count rows) (get-in (d/explain db k) [:order :rows-in-order])) "a count that is off"
      :else nil)))

(def ^:private chunked
  {:all '[:find ?e ?v :where [?e :v ?v] :order-by ?v]
   :top '[:find ?e ?v :where [?e :v ?v] :order-by [?v :desc] :limit 20]
   :page '[:find ?e ?v :keys id v :where [?e :v ?v] :order-by ?v ?e :limit 25 :offset 700]
   :cards '[:find ?v (pull ?e [:v]) :where [?e :v ?v] :order-by [?v :desc] :limit 10 :offset 300]})

(defn- by-hand
  "The rows of :all sorted here: by value, then by entity."
  [db]
  (vec (sort-by (juxt second first) (d/q '[:find ?e ?v :where [?e :v ?v]] db))))

(deftest a-view-keeps-its-rows-in-chunks-that-split-and-join
  ;; A view of a few dozen rows keeps them in one chunk. Here a view grows
  ;; a row at a time to 1,500 rows, so chunks fill and split, and declines
  ;; a row at a time to 150, so they empty and join. Each transaction is
  ;; small beside the rows, so it is edited into the chunks it lands in.
  (let [pick (random-generator 99)
        n 1500
        check (fn [db label]
                (doseq [[k q] chunked]
                  (is (= (d/q q db) (d/view db k)) (str k " " label))
                  (is (nil? (sound db k)) (str k " " label)))
                (is (= (by-hand db) (d/view db :all)) label))
        none (reduce-kv d/materialise (d/empty-db {:v {:type :long}}) chunked)
        grown (reduce (fn [db e]
                        (let [next (d/db-with db [[:db/add e :v (pick 100000)]])]
                          (when (zero? (mod e 125)) (check next (str "grown to " e)))
                          next))
                      none (range 1 (inc n)))]
    (testing "growth splits chunks: none is left above 256 rows, and none below half of that"
      (is (= n (count (d/view grown :all))))
      (doseq [k (keys chunked)]
        (let [sizes (map count (chunks grown k))]
          (is (<= 6 (count sizes) 12) (str k " " (pr-str sizes)))
          (is (every? #(<= 128 % 256) sizes) (str k " " (pr-str sizes))))))
    (let [churned (reduce (fn [db i]
                            (let [next (d/db-with db [[:db/add (inc (pick n)) :v (pick 100000)]])]
                              (when (zero? (mod i 100)) (check next (str "changed " i)))
                              next))
                          grown (range 1 401))
          ;; Entities leave in an order that takes them evenly from every chunk.
          leaving (map first (sort-by second (map (fn [e] [e (pick 1000000)]) (range 1 (inc n)))))
          declined (reduce (fn [db [i e]]
                             (let [next (d/db-with db [[:db/retractEntity e]])]
                               (when (zero? (mod i 150)) (check next (str "declined by " i)))
                               next))
                           churned (map-indexed vector (take (- n 150) leaving)))]
      (check churned "changed")
      (testing "decline joins chunks: 150 rows are not left in a dozen chunks"
        (is (= 150 (count (d/view declined :all))))
        (check declined "declined")
        (doseq [k (keys chunked)]
          (let [sizes (map count (chunks declined k))]
            (is (<= (count sizes) 3) (str k " " (pr-str sizes))))))
      (testing "and the rows grow again from there"
        (let [again (reduce (fn [db e] (d/db-with db [[:db/add e :v (pick 100000)]]))
                            declined (range (inc n) (+ n 601)))]
          (check again "grown again")
          (is (= 750 (count (d/view again :all))))
          (is (every? #(<= % 256) (map count (chunks again :all)))))))))

(deftest an-earlier-database-keeps-its-rows-after-a-later-one-edits-a-chunk
  ;; A database is a value, and two databases made from one are each read
  ;; and carried on. A change copies the chunk that it edits, so the chunk
  ;; of the database before is as it was for the next change made from it.
  (let [pick (random-generator 7)
        n 600
        base (reduce-kv d/materialise
                        (d/db-with (d/empty-db {:v {:type :long}})
                                   (for [e (range 1 (inc n))] [:db/add e :v (pick 100000)]))
                        chunked)
        agrees (fn [db label]
                 (doseq [[k q] chunked]
                   (is (= (d/q q db) (d/view db k)) (str k " " label))
                   (is (nil? (sound db k)) (str k " " label))))
        shown (into {} (map (fn [k] [k (d/view base k)])) (keys chunked))
        held (chunks base :all)]
    (agrees base "the database itself")
    (testing "many databases made from one, each by a change to the same few entities"
      (doseq [i (range 60)]
        (let [e (inc (mod i 5))
              fork (d/db-with base (case (mod i 3)
                                     0 [[:db/add e :v (pick 100000)]]
                                     1 [[:db/retractEntity e]]
                                     [[:db/add e :v (- i)] [:db/add (+ n 1 i) :v (pick 100000)]]))]
          (agrees fork (str "fork " i))
          ;; Each is carried on, so the chunks it shares are edited again.
          (agrees (d/db-with fork [[:db/add (+ 10 e) :v (pick 100000)]]) (str "fork " i " carried on")))))
    (testing "the database they were made from is as it was"
      (is (= held (chunks base :all)))
      (doseq [k (keys chunked)]
        (is (identical? (shown k) (d/view base k)) (str k)))
      (agrees base "after the forks")
      (agrees (d/db-with base [[:db/add 1 :v 123456]]) "carried on after the forks"))))
