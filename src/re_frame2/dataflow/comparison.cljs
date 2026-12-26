(ns re-frame2.dataflow.comparison
  "One comparison vocabulary for row expressions and typed scans."
  (:require-macros [re-frame2.dataflow.comparison :refer [each-comparison]]))

(def text
  {'starts-with? (fn [s part] (.startsWith s part))
   'ends-with? (fn [s part] (.endsWith s part))
   'includes? (fn [s part] (.includes s part))})

(def predicates
  (merge {'= = 'not= (fn [a b] (not= a b)) '< (fn [a b] (< a b)) '<= (fn [a b] (<= a b))
          '> (fn [a b] (> a b)) '>= (fn [a b] (>= a b))}
         text))

(defn scannable? [kind op k]
  (and (contains? predicates op)
       (cond
         (#{'= 'not=} op) true
         (text op) (and (= kind :string) (string? k))
         :else (and (#{:int :long :double :ref} kind) (number? k)))))

;; The loops below read a numeric typed array, where = is JavaScript's ===.
;; Pass them only Int32Array, Float64Array and Uint32Array values. A read that
;; has seen more than four kinds of array stops being compiled as a plain load.

(defn select
  "Ascending offsets of the numbers that pass, as a Uint32Array."
  [vs op k]
  (let [n (alength vs)
        offsets (js/Uint32Array. n)]
    (each-comparison op hit?
      (loop [i 0 used 0]
        (cond
          (== i n) (.subarray offsets 0 used)
          (hit? (aget vs i) k) (do (aset offsets used i)
                                   (recur (inc i) (inc used)))
          :else (recur (inc i) used))))))

(defn tally
  "How many numbers pass?"
  [vs op k]
  (let [n (alength vs)]
    (each-comparison op hit?
      (loop [i 0 total 0]
        (if (== i n) total
            (recur (inc i) (if (hit? (aget vs i) k) (inc total) total)))))))

(defn tally-coded
  "How many numbers pass in the rows whose label is `code`?"
  [vs op k labels code]
  (if (instance? js/Uint8Array labels)
    (let [n (alength vs)]
      (each-comparison op hit?
        (loop [i 0 total 0]
          (if (== i n) total
              (recur (inc i) (if (and (== code (aget labels i)) (hit? (aget vs i) k))
                               (inc total) total))))))
    ;; Wider codes mean over 256 labels in the block, so few rows carry any
    ;; one of them. Let the builtin skip to those rows.
    (let [pred (predicates op)]
      (loop [i (.indexOf labels code) total 0]
        (if (neg? i) total
            (recur (.indexOf labels code (inc i))
                   (if (pred (aget vs i) k) (inc total) total)))))))
