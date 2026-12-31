(ns evacol.simd-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.comparison :as cmp]
            [evacol.core :as d]
            [evacol.simd :as simd]
            [evacol.simd-bytes :as bytes]
            [evacol.storage :as storage]))

(defn- exercise [f]
  (let [initial (simd/enabled?)]
    (try
      (simd/disable!)
      (testing "scalar" (f))
      (let [available (simd/enable!)]
        ;; The Node job must execute the actual module, including on CI.
        ;; Browsers can legitimately prohibit Wasm compilation through CSP.
        (when (and (exists? js/process) (some-> js/process .-versions .-node))
          (is available "Expected Node to load the SIMD module"))
        (when available
          (is (simd/enable!) "Re-enabling is idempotent")
          (testing "Wasm enabled" (f))))
      (finally
        (if initial (simd/enable!) (simd/disable!))))))

(def ^:private comparisons {'= = 'not= not= '< < '<= <= '> > '>= >=})

(defn- correct?
  "Check every offset in order without building a second array of matches."
  ([vs op pred k]
   (correct? vs pred k #(simd/select-i32 % op k) #(simd/count-i32 % op k)))
  ([vs pred k select tally]
   (let [offsets (select vs)]
     (and (instance? js/Uint32Array offsets)
          (= (alength offsets) (tally vs))
          (loop [i 0 used 0]
            (cond
              (= i (alength vs)) (= used (alength offsets))
              (not (pred (aget vs i) k)) (recur (inc i) used)
              (not= i (aget offsets used)) false
              :else (recur (inc i) (inc used))))))))

(defn- sample [n]
  (let [backing (js/Int32Array. (+ n 9))
        pattern #js [-2147483648 -1 0 1 2147483647 0 -1000 1000]]
    (dotimes [i (alength backing)]
      (aset backing i (aget pattern (mod i 8))))
    (.subarray backing 3 (+ 3 n))))

(deftest dictionary-mask
  (exercise
   (fn []
     (doseq [n [0 1 3 4 17 512 8192 8193 16387]
             :let [vs (sample n)
                   codes (js/Uint8Array. n)
                   _ (dotimes [i n] (aset codes i (if (zero? (mod i 3)) 255 0)))]
             [op pred] comparisons k [-2147483648 -0.5 0 2147483647]]
       (is (= (count (filter #(pred (aget vs %) k) (range 0 n 3)))
              (simd/count-i32 vs op k codes 255)))))))

(deftest labels-of-every-width
  ;; Only single-byte codes reach the module. Wider ones are counted in
  ;; JavaScript under both settings, as is a threshold the module cannot hold.
  (exercise
   (fn []
     (doseq [n [0 1 5 512 8193]
             [labels code] [[(js/Uint8Array. n) 7] [(js/Uint16Array. n) 7]
                            [(js/Uint16Array. n) 300] [(js/Uint32Array. n) 70000]]
             :let [vs (sample n)
                   _ (dotimes [i n] (aset labels i (if (zero? (mod i 3)) code (mod i 3))))]
             [op pred] comparisons
             k [-2147483649 -1 -0.5 0 0.5 2147483648 js/NaN]]
       (is (= (count (filter #(pred (aget vs %) k) (range 0 n 3)))
              (simd/count-i32 vs op k labels code))
           (str n " rows " op " " k " code " code))))))

(deftest one-resolution-serves-every-block
  ;; A scan resolves its comparison once, then meets blocks of any length.
  (exercise
   (fn []
     (doseq [[op pred] comparisons
             k [-2147483649 -2147483648 -1 -0.5 0 2147483647 2147483648 js/NaN]
             :let [select (simd/selector op k)
                   tally (simd/counter op k)]
             n [8193 0 3 512 4 8192 1 16387]
             :let [vs (sample n)
                   narrow (js/Uint8Array. n)
                   wide (js/Uint16Array. n)]]
       (dotimes [i n]
         (aset narrow i (mod i 5))
         (aset wide i (+ 300 (mod i 5))))
       (is (correct? vs pred k select #(tally % nil -1)) (str n " rows " op " " k))
       (is (= (simd/count-i32 vs op k narrow 2) (tally vs narrow 2)))
       (is (= (simd/count-i32 vs op k wide 302) (tally vs wide 302)))))))

(deftest thresholds-and-tails
  (exercise
   (fn []
     (doseq [n [0 1 2 3 4 5 6 7 8 9 128]
             :let [vs (sample n)]
             [op pred] comparisons
             k [-2147483649 -2147483648 -1 -0.5 0 0.5 2147483647 2147483648
                js/Infinity js/NaN]]
       (is (correct? vs op pred k) (str n " lanes " op " " k))))))

(deftest chunk-boundaries
  (exercise
   (fn []
     (doseq [n [8191 8192 8193 16387]
             :let [vs (sample n)]
             [op pred] comparisons]
       (is (correct? vs op pred 0) (str "chunked " n " " op))))))

(deftest scratch-never-escapes
  (exercise
   (fn []
     (let [vs (js/Int32Array. #js [1 2 3 4 5 6 7])
           original (simd/select-i32 vs '> 3)]
       (is (= 0 (alength (simd/select-i32 vs '< -1))))
       (is (= 7 (alength (simd/select-i32 vs '>= 1))))
       (is (= [3 4 5 6] (vec (js/Array.from original))))
       (is (= [1 2 3 4 5 6 7] (vec (js/Array.from vs))))))))

(deftest unavailable-backend
  (let [initial (simd/enabled?)]
    (try
      (simd/disable!)
      (with-redefs [bytes/module-base64 "AA=="]
        (is (false? (simd/enable!))))
      (is (false? (simd/enabled?)))
      (is (correct? (sample 16) '> > 0))
      (finally (when initial (simd/enable!))))))

(deftest a-scan-runs-in-the-module-only-while-it-is-loaded
  ;; Storage never asks this namespace. It finds the module's loops where
  ;; enable! leaves them. Once the module is dropped each read below
  ;; enters a JavaScript loop over the numbers of the column, and while it
  ;; is loaded none does. The reads are a count, a count beside a label, a
  ;; count for each label, the IDs, the rows, and the rows from storage.
  (let [initial (simd/enabled?)
        db (d/db-with (d/empty-db {:n {:type :int :block-size 16} :s {:type :string :block-size 16}})
                      (mapv (fn [i] {:db/id i :n (- i 15) :s (str (mod i 3))}) (range 1 57)))
        reads (conj (mapv (fn [[q expected]] [(fn [] (d/q q db)) expected])
                          '[[[:find (count ?e) :where [?e :n ?n] [(>= ?n 0)]] #{[42]}]
                            [[:find (count ?e) :where [?e :s "1"] [?e :n ?n] [(>= ?n 0)]] #{[14]}]
                            [[:find ?s (count ?e) :where [?e :n ?n] [(>= ?n 0)] [?e :s ?s]]
                             #{["0" 14] ["1" 14] ["2" 14]}]
                            [[:find ?e :where [?e :n ?n] [(>= ?n 40)]] #{[55] [56]}]
                            [[:find ?e ?n :where [?e :n ?n] [(>= ?n 40)]] #{[55 40] [56 41]}]])
                    [(fn [] (set (storage/scan (get-in db [:tables :n]) '>= 40))) #{[55 40] [56 41]}])
        in-javascript (fn [& _] (throw (js/Error. "A JavaScript loop")))
        all-in-javascript (fn [note]
                            (doseq [[i [read]] (map-indexed vector reads)]
                              (is (thrown-with-msg? js/Error #"A JavaScript loop" (read)) (str note ", read " i))))]
    (try
      (simd/disable!)
      (doseq [[i [read expected]] (map-indexed vector reads)]
        (is (= expected (read)) (str "read " i)))
      (with-redefs [cmp/select in-javascript cmp/select-into in-javascript
                    cmp/tally in-javascript cmp/tally-coded in-javascript]
        (all-in-javascript "never loaded")
        (when (simd/enable!)
          (doseq [[i [read expected]] (map-indexed vector reads)]
            (is (= expected (read)) (str "loaded, read " i)))
          (simd/disable!)
          (is (every? nil? cmp/kernels) "disable! leaves nothing where storage looks")
          (all-in-javascript "dropped")))
      (finally
        (if initial (simd/enable!) (simd/disable!))))))

(defn- failure [f]
  (try (f) nil (catch :default e [(ex-message e) (ex-data e)])))

(deftest invalid-arguments
  (is (thrown? js/Error (simd/count-i32 (sample 4) '= 0 (js/Uint8Array. 3) 1)))
  (is (thrown? js/Error (simd/count-i32 (sample 4) '= 0 nil 1)))
  (is (thrown? js/Error (simd/select-i32 (sample 0) 'contains 1)))
  (is (thrown? js/Error (simd/select-i32 (sample 1) '= nil)))
  (is (thrown? js/Error (simd/select-i32 (js/Float64Array. 1) '> 0)))
  (exercise
   (fn []
     (doseq [f [#(simd/count-i32 (sample 4) 'contains 1)
                #(simd/count-i32 (js/Float64Array. 4) 'contains 1)
                #(simd/count-i32 (sample 4) 'contains 1 (js/Uint16Array. 4) 1)
                #(simd/counter 'contains 1)]]
       (is (= ["Invalid count inputs" {:op 'contains :constant 1}] (failure f))))
     (doseq [f [#(simd/count-i32 (sample 4) '= "1")
                #(simd/counter '= "1")]]
       (is (= ["Invalid count inputs" {:op '= :constant "1"}] (failure f))))
     (doseq [f [#(simd/count-i32 (js/Float64Array. 4) '= 1)
                #(simd/count-i32 (sample 4) '= 1 (js/Uint8Array. 3) 1)
                #(simd/count-i32 (sample 4) '= 1 (js/Uint8Array. 4) -1)
                #(simd/count-i32 (sample 4) '= 1 (js/Uint8Array. 4) 0.5)
                #(simd/count-i32 (sample 4) '= 1 (js/Int8Array. 4) 1)
                #(simd/count-i32 (sample 4) '= 1 nil 1)]]
       (is (= ["Invalid count inputs" {:op '= :constant 1}] (failure f))))
     (doseq [[f op k] [[#(simd/select-i32 (sample 4) 'contains 1) 'contains 1]
                       [#(simd/selector 'contains 1) 'contains 1]
                       [#(simd/select-i32 (sample 4) '= nil) '= nil]
                       [#(simd/selector '= nil) '= nil]
                       [#(simd/select-i32 (js/Float64Array. 4) '> 0) '> 0]
                       [#(simd/select-i32 (js/Array. 4) '> 0) '> 0]]]
       (is (= ["Expected an Int32Array, comparison symbol and number" {:op op :constant k}]
              (failure f)))))))
