(ns evacol.trim-test
  "A transaction that takes rows out of a block and adds none to it. The
   rows that stay are copied across, and the new block keeps the dictionary
   of the old one while every entry is still in use."
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.set :as set]
            [evacol.core :as d]))

(defn- db-of [schema rows]
  (d/db-with (d/empty-db schema) (vec rows)))

(defn- without [db attr ids]
  (d/db-with db (mapv (fn [e] [:db/retract e attr]) ids)))

(deftest a-shorter-block-shares-the-dictionary-while-every-entry-is-used
  (let [db (db-of {:dept {:type :keyword}}
                  (map (fn [i] {:db/id i :dept (if (odd? i) :a :b)}) (range 1 7)))
        fewer (without db :dept [1 2 3])
        one-dept (without db :dept [1 3 5])]
    (is (= [[4 :b] [5 :a] [6 :b]] (vec (d/datoms fewer :dept))))
    (is (= {:bytes 9 :buffers 2 :blocks 2 :dictionary-entries 2}
           (d/retained-info [db fewer] :dept)))
    ;; No row keeps :a, so the block is packed again with a dictionary of one.
    (is (= [[2 :b] [4 :b] [6 :b]] (vec (d/datoms one-dept :dept))))
    (is (= {:bytes 12 :buffers 3 :blocks 2 :dictionary-entries 3}
           (d/retained-info [db one-dept] :dept)))
    (is (= [[1 :a] [2 :b] [3 :a] [4 :b] [5 :a] [6 :b]] (vec (d/datoms db :dept))))
    (is (= #{[5]} (d/q '[:find ?e :where [?e :dept :a]] fewer)))))

(deftest strings-keep-their-dictionary-only-while-one-repeats
  (let [db (db-of {:office {:type :string}}
                  (map (fn [i] {:db/id i :office (if (odd? i) "Sydney" "Perth")}) (range 1 7)))
        three (without db :office [1 2 3])
        two (without db :office [1 2 3 4])]
    (is (= {:entities [4 5 6] :strings ["Sydney" "Perth"] :codes [1 0 1]}
           (d/string-block three :office 4)))
    (is (= 2 (:dictionary-entries (d/retained-info [db three] :office))))
    ;; Two rows with two strings: all distinct, so they are stored directly.
    (is (= {:entities [5 6] :strings ["Sydney" "Perth"] :codes nil}
           (d/string-block two :office 5)))
    (is (= [[5 "Sydney"] [6 "Perth"]] (vec (d/datoms two :office))))))

(deftest numbers-many-values-and-a-new-first-entity
  (let [db (db-of {:n {:type :int} :tags {:type :keyword :many? true :index? true}
                   :score {:type :double} :on {:type :boolean}}
                  (map (fn [i] {:db/id i :n (* i -7) :tags [:x (keyword (str "t" (mod i 3)))]
                                :score (/ i 4) :on (odd? i)})
                       (range 1 11)))
        after (d/db-with db [[:db/retract 1 :n] [:db/retract 4 :n] [:db/retract 9 :n]
                             [:db/retract 1 :tags :x] [:db/retract 2 :tags :t2] [:db/retract 7 :tags]
                             [:db/retract 1 :score] [:db/retract 2 :score] [:db/retract 10 :score]
                             [:db/retract 3 :on] [:db/retract 4 :on] [:db/retract 5 :on]])]
    (is (= [[2 -14] [3 -21] [5 -35] [6 -42] [7 -49] [8 -56] [10 -70]] (vec (d/datoms after :n))))
    (is (= {:type :int :rows 7 :blocks 1 :block-size 512 :bytes 35 :indexed? false}
           (d/table-info after :n)))
    (is (= (set/difference (set (d/datoms db :tags)) #{[1 :x] [2 :t2] [7 :x] [7 :t1]})
           (set (d/datoms after :tags))))
    (is (= #{[2] [3] [4] [5] [6] [8] [9] [10]} (d/q '[:find ?e :where [?e :tags :x]] after)))
    (is (= [[3 0.75] [4 1] [5 1.25] [6 1.5] [7 1.75] [8 2] [9 2.25]] (vec (d/datoms after :score))))
    (is (= [[1 true] [2 false] [6 false] [7 true] [8 false] [9 true] [10 false]] (vec (d/datoms after :on))))
    (is (= 10 (count (d/datoms db :n)) (count (d/datoms db :score)) (count (d/datoms db :on))))
    ;; Every row of a block goes: the block goes with them.
    (let [none (without db :n (range 1 11))]
      (is (= [] (vec (d/datoms none :n))))
      (is (= 0 (:blocks (d/table-info none :n)))))))

(defn- rng [seed]
  (let [s (volatile! (inc (mod seed 2147483646)))]
    (fn [n]
      (vswap! s #(mod (* 48271 %) 2147483647))
      (mod (quot @s 7) n))))

(deftest generated-retractions-agree-with-a-set-of-facts
  ;; Blocks of four, eight and 512 rows lose rows a few at a time. After
  ;; every transaction the table holds the facts of a plain set, a query by
  ;; value finds them, and the value before still holds what it held.
  (doseq [[seed block-size] [[3 4] [11 8] [29 512]]]
    (let [r (rng seed)
          o {:block-size block-size}
          schema {:k (merge {:type :keyword :index? true} o)
                  :s (merge {:type :string} o)
                  :ks (merge {:type :keyword :many? true} o)
                  :i (merge {:type :int} o)}
          rows (mapv (fn [i] {:db/id i :k (keyword (str "k" (r 4))) :s (str "s" (r 6))
                              :ks (vec (distinct [(keyword (str "m" (r 3))) (keyword (str "m" (r 3)))]))
                              :i (- (r 100) 50)})
                     (range 1 61))
          attrs [:k :s :ks :i]
          facts (fn [db] (into {} (map (fn [a] [a (set (d/datoms db a))])) attrs))]
      (loop [step 0 db (db-of schema rows) model (facts (db-of schema rows))]
        (when (and (< step 40) (some seq (vals model)))
          (let [live (filterv #(seq (get model %)) attrs)
                a (nth live (r (count live)))
                pool (vec (sort-by pr-str (get model a)))
                gone (into #{} (map (fn [_] (nth pool (r (count pool))))) (range (inc (r 5))))
                next-db (d/db-with db (mapv (fn [[e v]] [:db/retract e a v]) gone))
                next-model (update model a set/difference gone)]
            (is (= next-model (facts next-db)) (str "seed " seed " step " step))
            (is (= model (facts db)) (str "seed " seed " step " step " before"))
            (is (= (count (get next-model a)) (:rows (d/table-info next-db a))))
            (is (= (into #{} (keep (fn [[e v]] (when (= v :k1) [e]))) (:k next-model))
                   (d/q '[:find ?e :where [?e :k :k1]] next-db)))
            (recur (inc step) next-db next-model)))))))
