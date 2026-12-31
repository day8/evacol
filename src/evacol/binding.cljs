(ns evacol.binding
  "Projection for bindings whose variables the query compiler has proven
   present, and the helpers that the compiler and the stages of a view share."
  (:require [clojure.string :as str]))

(defn fail [reason form]
  (throw (ex-info reason {:form form})))

(defn variable? [term]
  (and (symbol? term) (str/starts-with? (name term) "?")))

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

(defn exact
  "n, the weight of k, which a double holds exactly or the change is refused."
  [n k]
  (when-not (js/Number.isSafeInteger n)
    (throw (ex-info "Weight overflow" {:tuple k})))
  n)

(defn add-weight
  "Add w to the weight of k in a map of weights, which holds no zero."
  [weights k w]
  (let [n (exact (+ (get weights k 0) w) k)]
    (if (zero? n) (dissoc weights k) (assoc weights k n))))

(defn add-weight!
  "add-weight on a transient map."
  [weights k w]
  (let [n (exact (+ (get weights k 0) w) k)]
    (if (zero? n) (dissoc! weights k) (assoc! weights k n))))

(defn adjust
  "A set of rows after a change, in which a row that enters has a weight
   above zero and a row that leaves has one below."
  [rows delta]
  (persistent! (reduce-kv (fn [s row w] (if (pos? w) (conj! s row) (disj! s row)))
                          (transient rows) delta)))
