(ns evacol.flow-test
  "Equal bindings that leave a step are added together before they are
   counted and handed on. :stage-deltas reports the count, so each test
   pins it for one of the places where a step can make one binding twice.
   The last test adds weights past what a number counts, which is refused."
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]))

(def ^:private schema
  {:name {:type :string} :age {:type :int} :dept {:type :keyword}
   :tags {:type :keyword :many? true}})

(defn- stepped
  "Register query as :v on an empty database and apply each transaction in
   turn. Return, for each, what left every step, the change of the view,
   and whether the view equals the query run fresh."
  [query & txs]
  (loop [db (d/materialise (d/empty-db schema) :v query) txs txs out []]
    (if-let [tx (first txs)]
      (let [report (d/with db tx)
            after (:db-after report)]
        (recur after (next txs)
               (conj out [(get-in report [:work :v :stage-deltas])
                          (get-in report [:view-changes :v] {})
                          (= (d/q query after) (d/view after :v))])))
      out)))

(deftest a-wildcard-reads-two-facts-of-one-entity
  (is (= [[[1 1 1] {[1 "Ann" 30] 1} true]
          ;; One of the two tags goes. The row stays, held by the other.
          [[0 1 1] {} true]
          [[0 1 1] {[1 "Ann" 30] -1} true]]
         (stepped '[:find ?e ?n ?a :where [?e :name ?n] [?e :tags _] [?e :age ?a]]
                  [{:db/id 1 :name "Ann" :age 30 :tags [:red :blue]}]
                  [[:db/retract 1 :tags :red]]
                  [[:db/retract 1 :tags :blue]]))))

(deftest a-wildcard-alone-makes-one-binding-of-two-facts
  ;; In each of the last two transactions one input of the wildcard step
  ;; changes and the other does not, so nothing but the wildcard says that
  ;; the two bindings it makes are equal.
  (is (= [[[1 0 0] {} true]
          ;; Two tags arrive for a binding that the step holds.
          [[0 1 1] {[1 "Ann" 30] 1} true]
          ;; A binding arrives for two tags that are there.
          [[1 1 1] {[2 "Bea" 40] 1} true]]
         (stepped '[:find ?e ?n ?a :where [?e :name ?n] [?e :tags _] [?e :age ?a]]
                  [{:db/id 1 :name "Ann" :age 30} {:db/id 2 :age 40 :tags [:red :blue]}]
                  [{:db/id 1 :tags [:red :blue]}]
                  [{:db/id 2 :name "Bea"}]))))

(deftest a-step-drops-the-variable-that-told-two-bindings-apart
  (is (= [[[1 1] {[1 30] 1} true]
          [[1 1] {} true]
          [[1 1] {[1 30] -1} true]]
         (stepped '[:find ?e ?a :where [?e :tags ?t] [?e :age ?a]]
                  [{:db/id 1 :age 30 :tags [:red :blue]}]
                  [[:db/retract 1 :tags :red]]
                  [[:db/retract 1 :tags :blue]]))))

(deftest both-inputs-of-a-join-change
  ;; The new name joined to the new age and the old name joined to the
  ;; change of age meet: the old name with the new age cancels.
  (is (= [[[1 1] {[1 "Ann" 30] 1} true]
          [[2 2] {[1 "Ann" 30] -1 [1 "Bea" 31] 1} true]]
         (stepped '[:find ?e ?n ?a :where [?e :name ?n] [?e :age ?a]]
                  [{:db/id 1 :name "Ann" :age 30}]
                  [{:db/id 1 :name "Bea" :age 31}]))))

(deftest two-branches-of-an-or-accept-one-binding
  (is (= [[[1 1] {[1 "Ann"] 1} true]
          [[1 1] {} true]
          [[1 1] {[1 "Ann"] -1} true]]
         (stepped '[:find ?e ?n :where (or [?e :dept :eng] [?e :tags :red]) [?e :name ?n]]
                  [{:db/id 1 :name "Ann" :dept :eng :tags [:red]}]
                  [[:db/retract 1 :tags :red]]
                  [[:db/retract 1 :dept :eng]]))))

(deftest a-view-of-one-pattern-counts-its-values
  (is (= [[[1] {["Ann"] 1} true]
          [[1] {} true]
          [[2] {["Ann"] -1 ["Bea"] 1} true]]
         (stepped '[:find ?n :where [?e :name ?n]]
                  [{:db/id 1 :name "Ann"} {:db/id 2 :name "Ann"}]
                  [[:db/retract 1 :name "Ann"]]
                  [[:db/add 2 :name "Bea"]]))))

(deftest the-last-step-leaves-the-adding-to-the-projection
  ;; The last step passes on ?d alone, which is all that :find shows, so the
  ;; projection adds the equal rows and the count of the step is the
  ;; projection's: one for two people who join a department, none when two
  ;; people change places.
  (is (= [[[2 1] {[:eng] 1} true]
          [[0 2] {[:eng] -1 [:ops] 1} true]
          [[0 2] {[:eng] 1} true]
          [[0 0] {} true]]
         (stepped '[:find ?d :where [?e :name ?n] [?e :dept ?d]]
                  [{:db/id 1 :name "Ann" :dept :eng} {:db/id 2 :name "Bea" :dept :eng}]
                  [{:db/id 1 :dept :ops} {:db/id 2 :dept :ops}]
                  [{:db/id 1 :dept :eng}]
                  [{:db/id 1 :dept :ops} {:db/id 2 :dept :eng}]))))

(deftest a-with-variable-keeps-the-adding-in-the-last-step
  ;; :with carries ?e to the end, so the last step passes on ?e and ?n where
  ;; :find shows ?n alone. The step adds for itself and counts its own two
  ;; bindings, which the projection would count as one row.
  (is (= [[[2 2] {["Ann"] 1} true]
          ;; A new age for each is the old binding out and the same one in.
          [[0 0] {} true]
          [[0 2] {["Ann"] -1} true]]
         (stepped '[:find ?n :with ?e :where [?e :name ?n] [?e :age ?a]]
                  [{:db/id 1 :name "Ann" :age 30} {:db/id 2 :name "Ann" :age 40}]
                  [{:db/id 1 :age 31} {:db/id 2 :age 41}]
                  [[:db/retract 1 :age] [:db/retract 2 :age]]))))

(deftest a-row-derived-more-ways-than-a-number-counts-is-refused
  ;; A pattern whose entity no other clause reads multiplies the weight of
  ;; a binding by the number of entities that have the value. Five such
  ;; patterns over a value that n entities share derive the one row n^5
  ;; ways, and 2^53 is above 1,552^5 and below 1,553^5.
  (let [five '[:find ?x :where [?a :k ?x] [?b :k ?x] [?c :k ?x] [?d :k ?x] [?e :k ?x]]
        crowd (fn [n]
                (d/db-with (d/empty-db {:k {:type :keyword :index? true}})
                           (mapv (fn [i] {:db/id i :k :x}) (range 1 (inc n)))))
        refused (fn [f]
                  (try (f) nil
                       (catch cljs.core/ExceptionInfo e [(ex-message e) (ex-data e)])))
        held (d/materialise (crowd 1552) :v five)]
    (is (= ["Weight overflow" {:tuple [:x]}]
           (refused #(d/materialise (crowd 1553) :v five))))
    (is (= ["Updating view :v failed. Weight overflow" {:tuple [:x] :view :v}]
           (refused #(d/db-with held [{:db/id 1553 :k :x}]))))
    ;; The database that was refused is as it was, and takes another change.
    (is (= #{[:x]} (d/view held :v)))
    (is (= #{[:x]} (d/view (d/db-with held [[:db/retractEntity 1]]) :v)))))
