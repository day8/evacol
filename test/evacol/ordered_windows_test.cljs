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
