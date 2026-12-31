(ns evacol.simd
  "Opt-in signed 32-bit comparison kernels. Each JS realm owns its scratch space."
  (:require [evacol.comparison :as cmp]
            [evacol.simd-bytes :as bytes]))

(def ^:private operators
  {'= "eq" 'not= "ne" '< "lt" '<= "le" '> "gt" '>= "ge"})

(defonce ^:private backend (volatile! nil))

(defn enabled? []
  (some? @backend))

(defn disable!
  "Release the scratch memory and use the scalar path. Returns false."
  []
  (vreset! backend nil)
  (.fill cmp/kernels nil)
  false)

(defn- instantiate []
  ;; Wasm's byte order must agree with the host's typed arrays.
  (when (and (exists? js/WebAssembly)
             (= 1 (aget (js/Uint8Array. (.-buffer (js/Uint16Array. #js [1]))) 0)))
    (let [binary (js/Uint8Array.from (js/atob bytes/module-base64)
                                     (fn [^string c] (.charCodeAt c 0)))
          module (js/WebAssembly.Module. binary)
          exports (.-exports (js/WebAssembly.Instance. module))
          buffer (.-buffer ^js (aget exports "memory"))
          address ((aget exports "address"))
          capacity ((aget exports "capacity"))]
      {:exports exports
         :codes (js/Uint8Array. buffer ((aget exports "codes")) capacity)
       :input (js/Int32Array. buffer address capacity)
       :output (js/Uint32Array. buffer address capacity)})))

(defn- vectorized [{:keys [input output exports]} op k]
  (let [scan (aget exports op)
        cap (.-length input)]
    (fn [vs]
      (let [n (.-length vs)]
        (if (<= n cap)
          (do
            (.set input vs)
            ;; Copy out before another scan can overwrite the scratch region.
            (.slice output 0 (scan n k 0)))
          (let [offsets (js/Uint32Array. n)]
            (loop [start 0 used 0]
              (if (< start n)
                (let [end (min n (+ start cap))]
                  (.set input (.subarray vs start end))
                  (let [matches (scan (- end start) k start)]
                    (.set offsets (.subarray output 0 matches) used)
                    (recur end (+ used matches))))
                (.subarray offsets 0 used)))))))))

(defn- vector-bound? [k]
  (and (enabled?) (js/Number.isInteger k) (<= -2147483648 k 2147483647)))

(defn selector
  "Resolve one comparison for a whole column, so that no block repeats the
   lookups. Returns a function from one Int32Array block to its ascending
   offsets. The caller vouches for the type of each block."
  [op k]
  (let [export-name (get operators op)]
    (when-not (and export-name (number? k))
      (throw (ex-info "Expected an Int32Array, comparison symbol and number"
                      {:op op :constant k})))
    (if (vector-bound? k)
      (vectorized @backend export-name k)
      (fn [vs] (cmp/select vs op k)))))

(defn counter
  "Resolve one comparison for a whole column. Returns a function of one
   Int32Array block, its aligned labels or nil, and the code to keep or -1.
   The caller vouches for what count-i32 would check in each block."
  [op k]
  (let [export-name (get operators op)
        scalar (fn [vs labels code]
                 (if labels
                   (cmp/tally-coded vs op k labels code)
                   (cmp/tally vs op k)))]
    (when-not (and export-name (number? k))
      (throw (ex-info "Invalid count inputs" {:op op :constant k})))
    (if (vector-bound? k)
      (let [{:keys [input exports codes]} @backend
            f (aget exports (str "count_" export-name))
            cap (alength input)]
        (fn [vs labels code]
          (if (or (nil? labels) (and (instance? js/Uint8Array labels) (< code 256)))
            (let [n (alength vs)]
              (if (<= n cap)
                (do (.set input vs)
                    (when labels (.set codes labels))
                    (f n k code))
                (loop [i 0 total 0]
                  (if (< i n)
                    (let [end (min n (+ i cap))]
                      (.set input (.subarray vs i end))
                      (when labels (.set codes (.subarray labels i end)))
                      (recur end (+ total (f (- end i) k code))))
                    total))))
            (scalar vs labels code))))
      scalar)))

(defn enable!
  "Try synchronous SIMD initialisation. A missing feature or a CSP restriction
   leaves the scalar selector in place. Returns the resulting enabled state.
   Storage finds the selector and the counter where this leaves them."
  []
  (when-not (enabled?)
    (vreset! backend (try (instantiate) (catch :default _ nil))))
  (when (enabled?)
    (aset cmp/kernels 0 selector)
    (aset cmp/kernels 1 counter))
  (enabled?))

(defn count-i32
  "Count in place, optionally restricting rows to an aligned dictionary code."
  ([vs op k] (count-i32 vs op k nil -1))
  ([vs op k labels code]
   (let [n (alength vs)]
     ;; Never let a short label buffer reuse bytes left by an earlier scan.
     (when-not (and (get operators op) (number? k) (instance? js/Int32Array vs)
                    (if (nil? labels)
                      (= code -1)
                      (and (or (instance? js/Uint8Array labels)
                               (instance? js/Uint16Array labels)
                               (instance? js/Uint32Array labels))
                           (= n (alength labels)) (js/Number.isInteger code)
                           (<= 0 code 4294967295))))
       (throw (ex-info "Invalid count inputs" {:op op :constant k})))
     ((counter op k) vs labels code))))

(defn select-i32
  "Return a Uint32Array of ascending offsets in the supplied Int32Array.
   Compare against a number using one of = not= < <= > >=. Thresholds outside
   signed int32 or with a fractional component keep JS number semantics."
  [vs op k]
  (when-not (and (get operators op) (number? k) (instance? js/Int32Array vs))
    (throw (ex-info "Expected an Int32Array, comparison symbol and number"
                    {:op op :constant k})))
  ((selector op k) vs))
