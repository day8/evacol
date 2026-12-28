(ns evacol.maintained
  "Checks shared by the tests of maintained views."
  (:require [cljs.test :refer-macros [is]]
            [clojure.set :as set]
            [evacol.core :as d]))

(defn difference
  "The change that turns one result into another, as a view reports it."
  [was now]
  (merge (zipmap (set/difference now was) (repeat 1))
         (zipmap (set/difference was now) (repeat -1))))

(defn register
  "Materialise each [name query input …] in order."
  [db views]
  (reduce (fn [db [k query & inputs]] (apply d/materialise db k query inputs)) db views))

(defn follow
  "Apply each transaction. After each one, every view must equal its query
   run fresh, and the reported change must be exactly the difference from
   the result before. Returns the last database."
  [db views txs]
  (reduce
   (fn [db tx]
     (let [report (d/with db tx)
           after (:db-after report)]
       (doseq [[k query & inputs] views]
         (let [was (d/view db k)
               now (d/view after k)]
           (is (= (apply d/q query after inputs) now) (str k " after " (pr-str tx)))
           (is (= (difference was now) (get-in report [:view-changes k] {}))
               (str k " changes after " (pr-str tx)))))
       after))
   db txs))
