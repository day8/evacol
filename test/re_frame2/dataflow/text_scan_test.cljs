(ns re-frame2.dataflow.text-scan-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [re-frame2.dataflow.storage :as storage]))

(defn- check-filter [table rows op pred k]
  (testing (str op " " (pr-str k))
    (let [matches (filterv #(pred (second %) k) rows)
          ids (vec (dedupe (map first matches)))
          observed (storage/select-ids table op k)]
      (is (= matches (vec (storage/scan table op k))))
      (is (= ids (vec (array-seq observed))))
      (is (instance? js/Uint32Array observed)))))

(deftest mixed-direct-and-coded-strings
  ;; In one scan, the number of matching dictionary entries can go from
  ;; several, to zero, to one. The code for a given string can also change.
  (let [rows [[1 "ab"] [1 "abc"] [2 "ab"] [3 "xyz"]
              [4 "x"] [5 "y"] [6 "x"] [7 "y"]
              [8 "xyz"] [9 "ab"] [10 "ab"] [11 "ab"]
              [12 "orange"] [13 "東京"] [14 "ab"] [15 ""]
              [16 "ab"] [17 "ab"] [18 "ab"] [19 "ab"]]
        deltas (zipmap rows (repeat 1))]
    (doseq [index? [false true]]
      (let [base (storage/empty-table {:type :string :many? true
                                       :index? index? :block-size 4})
            t (storage/apply-delta base deltas)
            changed (storage/apply-delta t {[13 "東京"] -1 [13 "ab"] 1
                                            [6 "x"] -1 [6 "abc"] 1})]
        (doseq [table [changed t]
                [op pred] {'= = 'not= not=
                           'starts-with? #(.startsWith %1 %2)
                           'includes? #(.includes %1 %2)
                           'ends-with? #(.endsWith %1 %2)}
                k ["" "ab" "b" "東京" "京" "missing" "x"]]
          (check-filter table (vec (storage/entries table)) op pred k))))))

(deftest same-entity-multiple-matches
  (let [pairs [[1 "aba"] [1 "ab"] [1 "abb"] [2 "abb"] [2 "aaa"]
               [3 "abc"] [4 "z"] [4 "zebra"]]
        table (storage/apply-delta
               (storage/empty-table {:type :string :many? true :block-size 2})
               (zipmap pairs (repeat 1)))]
    (is (= [1 2 3] (vec (array-seq (storage/select-ids table 'starts-with? "a")))))
    (is (= [1 2 3 4] (vec (array-seq (storage/select-ids table 'includes? "")))))
    (is (empty? (storage/scan table 'includes? "absent")))))

(deftest exact-codes-of-every-width
  ;; Up to 256 distinct values give a block byte codes, and more give it wider
  ;; ones. An exact match reads the two differently. Small blocks add
  ;; dictionaries of their own and, for strings, blocks with no codes at all.
  (doseq [[kind value] [[:string #(str "name-" %)]
                        [:keyword #(keyword (str "k" %))]
                        [:any #(vector % "x")]]
          distinct-values [2 16 256 257 300]
          many? [false true]
          block-size [64 1024]
          :let [ids (remove #(zero? (mod % 7)) (range 1 601))
                rows (cond-> (mapv #(vector % (value (mod (* % 31) distinct-values))) ids)
                       many? (into (map #(vector % (value (mod (inc (* % 31)) distinct-values))))
                                   (take-nth 5 ids)))
                table (storage/apply-delta
                       (storage/empty-table {:type kind :many? many? :block-size block-size})
                       (zipmap rows (repeat 1)))
                stored (vec (storage/entries table))]]
    (testing (str kind ", " distinct-values " values, many " many? ", blocks of " block-size)
      (is (= (count rows) (count stored)))
      (when (= 1024 block-size)
        ;; One block: two bytes for each ID offset, then one or two for a code.
        (is (= (* (count rows) (if (<= distinct-values 256) 3 4))
               (:bytes (storage/table-info table)))))
      (doseq [k (map value [0 1 (dec distinct-values) distinct-values])
              [op pred] {'= = 'not= not=}]
        (check-filter table stored op pred k))))
  ;; Every boolean block has both codes, even one that holds only false.
  (let [rows (mapv #(vector % (and (< % 20) (zero? (mod % 3)))) (remove #{7 8} (range 1 40)))
        table (storage/apply-delta (storage/empty-table {:type :boolean :block-size 8})
                                   (zipmap rows (repeat 1)))]
    (doseq [k [true false nil 1 "true"]
            [op pred] {'= = 'not= not=}]
      (check-filter table rows op pred k))))
