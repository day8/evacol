(ns evacol.flow-test
  "Equal bindings that leave a step are added together before they are
   counted and handed on. :stage-deltas reports the count, so each test
   pins it for one of the places where a step can make one binding twice."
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

(deftest the-last-step-leaves-the-adding-to-the-projection
  (is (= [[[1] {["Ann"] 1} true]
          [[1] {} true]
          [[2] {["Ann"] -1 ["Bea"] 1} true]]
         (stepped '[:find ?n :where [?e :name ?n]]
                  [{:db/id 1 :name "Ann"} {:db/id 2 :name "Ann"}]
                  [[:db/retract 1 :name "Ann"]]
                  [[:db/add 2 :name "Bea"]]))))
