(ns re-frame2.dataflow.comparison
  "Compile-time half of the comparison vocabulary."
  (:require [clojure.walk :as walk]))

(defmacro each-comparison
  "Expand `body` once for each of = not= < <= > >= and choose one copy by `op`
   when the scan starts. In each copy `(hit? x y)` is that comparison written
   inline, so no row pays for a call. Use it in tail position: anywhere else
   the compiler wraps the copies in a function."
  [op hit? body]
  (let [copy (fn [test]
               (walk/postwalk
                #(if (and (seq? %) (= hit? (first %))) (apply test (rest %)) %)
                body))]
    `(case (name ~op)
       "=" ~(copy (fn [x y] `(== ~x ~y)))
       "not=" ~(copy (fn [x y] `(not (== ~x ~y))))
       "<" ~(copy (fn [x y] `(< ~x ~y)))
       "<=" ~(copy (fn [x y] `(<= ~x ~y)))
       ">" ~(copy (fn [x y] `(> ~x ~y)))
       ">=" ~(copy (fn [x y] `(>= ~x ~y))))))
