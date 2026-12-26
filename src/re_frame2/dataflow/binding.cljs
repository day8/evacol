(ns re-frame2.dataflow.binding
  "Projection for bindings whose variables the query compiler has proven present.")

(defn retain
  "Keep vars, which are distinct and all bound. Equal counts then leave
   nothing to drop, and the binding itself is the answer."
  [binding vars]
  (if (== (count binding) (count vars))
    binding
    ;; Every keyword is a legal payload, including :cljs.core/not-found.
    (reduce (fn [out v] (assoc out v (get binding v))) {} vars)))

(defn pick
  "Like mapv over a short vector. Keys and tuples are retained by the
   thousand, and a transient would leave each a private 32-slot root node."
  [f xs]
  (let [n (count xs)
        out (js/Array. n)]
    (dotimes [i n] (aset out i (f (nth xs i))))
    (.fromArray PersistentVector out true)))
