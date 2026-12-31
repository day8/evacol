(ns evacol.storage
  "Immutable two-column tables. Only validated, effective deltas enter this layer."
  (:require [evacol.comparison :as cmp]
            [evacol.simd :as simd]))

;; A table finds its blocks through a directory: the first E of each block
;; in ascending order, beside the blocks. The table holds an opaque token
;; and the directory sits behind it here. Keep the writable buffers out of
;; the returned values, even when inspecting a snapshot. The last snapshot
;; to drop a token also releases its payload for collection.
(defonce ^:private buffers (js/WeakMap.))

;; A block gets its number when it is made, and the hash of a block list is
;; made of those numbers. So a hash reads the blocks and writes nothing on
;; them, and every block has the same fields from the start. The numbers
;; count up by one and no two blocks of a session share one below 2^53.
;; Equality never reads them: two lists are equal only when they hold the
;; very same blocks. The hash keeps 32 bits of each number, so numbers that
;; are 2^32 apart only let two unequal lists share a hash.
(deftype ^:private Block [base es vs dictionary id])

(def ^:private made (array 0))

(defn- numbered [base es vs dictionary]
  (Block. base es vs dictionary (aset made 0 (inc (aget made 0)))))

;; Neither array is written once its token exists. A write makes a new
;; directory: it copies the array of blocks, and the first IDs when one moves.
(deftype ^:private Directory [bases blocks ^:mutable code])

(defn- directory [token] (.get buffers token))

;; The token. Two are equal when they lead to the same blocks, so a table
;; that returns to the blocks it had is equal to the table it was.
(deftype ^:private Blocks []
  IEquiv
  (-equiv [this other]
    (and (instance? Blocks other)
         (let [^Directory x (directory this) ^Directory y (directory other)
               a (.-blocks x) b (.-blocks y) n (alength a)]
           (and (== n (alength b))
                (loop [i 0]
                  (or (== i n)
                      (and (identical? (aget a i) (aget b i)) (recur (inc i)))))))))
  IHash
  (-hash [this]
    (let [^Directory d (directory this)]
      (or (.-code d)
          (set! (.-code d)
                (areduce (.-blocks d) i h 1 (bit-or (+ (imul 31 h) (.-id ^Block (aget (.-blocks d) i))) 0)))))))

(defn- seal [bases blocks]
  (let [token (Blocks.)]
    (.set buffers token (Directory. bases blocks nil))
    (js/Object.freeze token)))

(def ^:private no-blocks (seal (array) (array)))

(defn- floor-index
  "The position of the last first ID at or below e, or -1."
  [bases e]
  (loop [lo 0 hi (alength bases)]
    (if (< lo hi)
      (let [mid (unsigned-bit-shift-right (+ lo hi) 1)]
        (if (<= (aget bases mid) e)
          (recur (inc mid) hi)
          (recur lo mid)))
      (dec lo))))

(defn- floor-block
  "The block whose first ID is the greatest at or below e, or nil."
  [token e]
  (let [^Directory d (directory token)
        i (floor-index (.-bases d) e)]
    (when-not (neg? i) (aget (.-blocks d) i))))

(defn- bases-of [token]
  (let [^Directory d (directory token)] (.-bases d)))

(defn- blocks-of [token]
  (let [^Directory d (directory token)] (.-blocks d)))

(defn- position
  "Where the block that starts at base stands in the directory, or -1."
  [token base]
  (let [bases (bases-of token)
        i (floor-index bases base)]
    (if (and (>= i 0) (== base (aget bases i))) i -1)))

(defn- swap-block
  "The directory with b at position i in place of the block there."
  [token i ^Block b]
  (let [^Directory d (directory token)
        bases (.-bases d)
        blocks (.slice (.-blocks d))]
    (aset blocks i b)
    (seal (if (== (.-base b) (aget bases i))
            bases
            (let [out (.slice bases)] (aset out i (.-base b)) out))
          blocks)))

(defn- splice-blocks
  "The directory with `removed` blocks taken out at position i and the
   blocks of `added`, an array in ascending order, in their place."
  [token i removed added]
  (let [^Directory d (directory token)
        fresh (array)]
    (dotimes [j (alength added)]
      (let [^Block b (aget added j)] (.push fresh (.-base b))))
    (seal (.concat (.slice (.-bases d) 0 i) fresh (.slice (.-bases d) (+ i removed)))
          (.concat (.slice (.-blocks d) 0 i) added (.slice (.-blocks d) (+ i removed))))))

(defn- reduce-blocks
  "Fold (f acc block) over the blocks in ascending order. A reduced value stops it."
  [f init token]
  (let [blocks (blocks-of token)
        n (alength blocks)]
    (loop [i 0 acc init]
      (if (== i n)
        acc
        (let [out (f acc (aget blocks i))]
          (if (reduced? out) @out (recur (inc i) out)))))))

(defn- plus [a b] (+ a b))
(defn- length [^Block b] (.-length (or (.-vs b) (.-dictionary b))))
(defn- entity-at [^Block b i]
  (+ (.-base b) (if-some [es (.-es b)] (aget es i) i)))
(defn- block-bytes [^Block b]
  (+ (if-some [es (.-es b)] (.-byteLength es) 0)
     (if-some [vs (.-vs b)] (.-byteLength vs) 0)))
(defn- value-at [^Block b i]
  (let [v (if-some [vs (.-vs b)] (aget vs i) i)]
    (if-some [dict (.-dictionary b)] (aget dict v) v)))

(defn- code-buffer [size n]
  (cond
    (<= size 256) (js/Uint8Array. n)
    (<= size 65536) (js/Uint16Array. n)
    :else (js/Uint32Array. n)))

(defn- string-column [rows start n]
  ;; Native maps have the required equality for strings. Codes follow first
  ;; appearance. With all distinct strings the row offset IS the code.
  (let [dict (array)
        codes (js/Map.)]
    (dotimes [i n]
      (let [s (nth (aget rows (+ start i)) 1)]
        (when-not (.has codes s)
          (.set codes s (dec (.push dict s))))))
    (if (= n (.-length dict))
      [nil dict]
      (let [vs (code-buffer (.-length dict) n)]
        (dotimes [i n]
          (aset vs i (.get codes (nth (aget rows (+ start i)) 1))))
        [vs dict]))))

(defn- dictionary-column [rows start n]
  (let [dict (array)
        codes (loop [i 0 m (transient {})]
                (if (== i n)
                  (persistent! m)
                  (let [v (nth (aget rows (+ start i)) 1)]
                    (recur (inc i)
                           (if (contains? m v)
                             m
                             (assoc! m v (dec (.push dict v))))))))
        vs (code-buffer (.-length dict) n)]
    (dotimes [i n]
      (aset vs i (get codes (nth (aget rows (+ start i)) 1))))
    [vs dict]))

(defn- value-column [kind rows start n]
  (case kind
    :string (string-column rows start n)
    (:keyword :any) (dictionary-column rows start n)
    (let [vs (case kind
               :int (js/Int32Array. n)
               :ref (js/Uint32Array. n)
               :boolean (js/Uint8Array. n)
               (:long :double) (js/Float64Array. n))]
      (dotimes [i n]
        (aset vs i (nth (aget rows (+ start i)) 1)))
      [vs (when (= kind :boolean) #js [false true])])))

(defn- consecutive? [rows start n base]
  ;; Endpoint equality alone cannot rule out a duplicate ID and a gap.
  (loop [i 1]
    (or (== i n)
        (and (== (+ base i) (nth (aget rows (+ start i)) 0))
             (recur (inc i))))))

(defn- new-block [kind rows start end]
  (let [n (- end start)
        base (nth (aget rows start) 0)
        span (- (nth (aget rows (dec end)) 0) base)
        es (when-not (and (== span (dec n)) (consecutive? rows start n base))
             (code-buffer (inc span) n))
        [vs dict] (value-column kind rows start n)]
    (when es (dotimes [i n] (aset es i (- (nth (aget rows (+ start i)) 0) base))))
    (numbered base es vs dict)))

(defn- end-of-block
  "Split overflow roughly in half. Keep all values for an E together, even
   if a single high-fanout entity needs a block larger than the target."
  [rows start capacity]
  (let [n (alength rows)
        remaining (- n start)]
    (if (<= remaining capacity)
      n
      (let [cut (+ start (min capacity (js/Math.ceil (/ remaining 2))))
            e (nth (aget rows cut) 0)
            first-e (loop [i cut]
                      (if (and (> i start) (== e (nth (aget rows (dec i)) 0)))
                        (recur (dec i))
                        i))]
        (if (> first-e start)
          first-e
          (loop [i (inc cut)]
            (if (and (< i n) (== e (nth (aget rows i) 0)))
              (recur (inc i))
              i)))))))

(defn- pack
  "Table t with the pairs of rows, a private array, in new blocks that take
   the place of `removed` blocks at position i. The directory is made once,
   however many blocks the rows fill."
  [t rows i removed]
  (.sort rows (fn [x y] (- (nth x 0) (nth y 0))))
  (let [n (alength rows)
        kind (:type t)
        capacity (:block-size t)
        added (array)]
    (loop [start 0 bytes 0]
      (if (< start n)
        (let [end (end-of-block rows start capacity)
              b (new-block kind rows start end)]
          (.push added b)
          (recur end (+ bytes (block-bytes b))))
        (-> t
            (assoc :blocks (splice-blocks (:blocks t) i removed added))
            (update :rows plus n)
            (update :bytes plus bytes))))))

(defn empty-table
  "A persistent table for one attribute. The storage type is fixed for its lifetime."
  [{:keys [type index? block-size] :or {block-size 512}}]
  (when-not (and (js/Number.isSafeInteger block-size) (pos? block-size))
    (throw (ex-info "Expected a positive block size" {:block-size block-size})))
  {:type type :block-size block-size :blocks no-blocks
   :rows 0 :bytes 0 :index (when index? {})})

(defn table-info
  "Typed bytes exclude dictionaries, index entries and the directory."
  [{:keys [type rows blocks block-size bytes index]}]
  {:type type :rows rows :blocks (alength (blocks-of blocks)) :block-size block-size
   :bytes bytes :indexed? (some? index)})

(defn retained-info
  "Count each live typed buffer and dictionary once across these tables.
   Dictionary entries count slots, not the storage of the strings themselves."
  [tables]
  (let [seen (js/WeakSet.)
        fresh? (fn [x]
                 (when (and x (not (.has seen x)))
                   (.add seen x)
                   true))
        add-buffer (fn [m a]
                     (let [buf (.-buffer a)]
                       (if (fresh? buf)
                         (-> m (update :bytes plus (.-byteLength buf)) (update :buffers inc))
                         m)))
        add-block (fn [m ^Block b]
                    (if (fresh? b)
                      (let [dict (.-dictionary b)]
                        (cond-> (update m :blocks inc)
                          (.-es b) (add-buffer (.-es b))
                          (.-vs b) (add-buffer (.-vs b))
                          (fresh? dict) (update :dictionary-entries plus (alength dict))))
                      m))]
    (reduce #(reduce-blocks add-block %1 (:blocks %2))
            {:bytes 0 :buffers 0 :blocks 0 :dictionary-entries 0} tables)))

(defn shared-blocks
  "Count unchanged blocks for diagnostics, without returning mutable buffers."
  [before after]
  (let [blocks (:blocks after)]
    (reduce-blocks (fn [n ^Block b]
                     (let [i (position blocks (.-base b))]
                       (if (and (>= i 0) (identical? b (aget (blocks-of blocks) i))) (inc n) n)))
                   0 (:blocks before))))

(defn- lower-bound [es e]
  (loop [lo 0 hi (alength es)]
    (if (< lo hi)
      (let [mid (+ lo (unsigned-bit-shift-right (- hi lo) 1))]
        (if (< (aget es mid) e)
          (recur (inc mid) hi)
          (recur lo mid)))
      lo)))

(defn- first-row [^Block b e]
  (let [offset (- e (.-base b))
        es (.-es b)]
    (if es
      (let [i (lower-bound es offset)]
        (when (and (< i (alength es)) (== offset (aget es i))) i))
      (when (and (js/Number.isInteger offset) (<= 0 offset) (< offset (length b)))
        offset))))

(defn- single-row [b e]
  (when-some [i (first-row b e)]
    (when (or (= (inc i) (length b)) (not= e (entity-at b (inc i)))) i)))

(defn- run-values [b start e]
  (loop [i start result #{}]
    (let [out (conj result (value-at b i))
          j (inc i)]
      (if (and (< j (length b)) (== (entity-at b j) e))
        (recur j out)
        out))))

(defn lookup
  "Find the block, then use arithmetic or binary search to locate e's run."
  [{:keys [blocks]} e]
  (if-some [b (floor-block blocks e)]
    (if-some [start (first-row b e)]
      (run-values b start e)
      #{})
    #{}))

(defn lookup-one
  "On a single-valued attribute absence is nil. False is a stored value."
  [{:keys [blocks]} e]
  (when-some [b (floor-block blocks e)]
    (when-some [i (first-row b e)] (value-at b i))))

(defn column-reader
  "Private to one projection. Keep the current immutable block across IDs.
   Sparse columns and out-of-order index hits can jump to a different block."
  [{:keys [blocks]}]
  (let [current (volatile! nil)
        ^Directory d (directory blocks)
        bases (.-bases d)
        all (.-blocks d)]
    (fn [e]
      (let [^Block b @current
            b (if (and b (<= (.-base b) e (entity-at b (dec (length b)))))
                b
                (vreset! current (let [i (floor-index bases e)]
                                   (when-not (neg? i) (aget all i)))))]
        (when b
          (when-some [i (first-row b e)] (value-at b i)))))))

(defn- run-array [b start e]
  (let [out (array)]
    (loop [i start]
      (.push out (value-at b i))
      (let [j (inc i)]
        (when (and (< j (length b)) (== (entity-at b j) e)) (recur j))))
    out))

(defn gather!
  "Walk one attribute in entity order. Write each value to the caller's
   private column at its original request position, including duplicates.
   The values of a many-valued attribute are a set, or an array when the
   caller only wants to walk them."
  [{:keys [blocks]} many? ids order col arrays?]
  (let [first-id (aget ids (if order (aget order 0) 0))
        ^Directory d (directory blocks)
        bases (.-bases d)
        all (.-blocks d)
        total (alength all)
        n (alength ids)]
    (loop [i 0 at (max 0 (floor-index bases first-id))]
      (when (and (< at total) (< i n))
        (let [b (aget all at)
              end (if (< (inc at) total) (aget bases (inc at)) 4294967296)
              j (loop [j i]
                  (if (== j n) j
                      (let [ix (if order (aget order j) j)
                            e (aget ids ix)]
                        (if (>= e end) j
                            (do
                              (when-some [r (first-row b e)]
                                (aset col ix (if many?
                                               (if arrays? (run-array b r e) (run-values b r e))
                                               (value-at b r))))
                              (recur (inc j)))))))]
          (recur j (inc at)))))))

(defn string-block
  "Inspect the block containing this entity. Copy into persistent values so
   code and dictionary arrays cannot escape. Direct strings have no codes."
  [{:keys [type blocks]} e]
  (when-not (and (= type :string) (js/Number.isInteger e) (<= 1 e 4294967295))
    (throw (ex-info "Expected a string attribute and a positive uint32 ID" {})))
  (when-some [^Block b (floor-block blocks e)]
    (when (some? (first-row b e))
      {:entities (mapv #(entity-at b %) (range (length b)))
       :strings (vec (array-seq (.-dictionary b)))
       :codes (when-some [vs (.-vs b)] (vec (array-seq vs)))})))

(defn- row-at [^Block b i]
  [(entity-at b i) (value-at b i)])

(defn- block-seq [table rows]
  ;; What is returned keeps its collection where a caller can read it, so
  ;; the collection is the positions of the blocks and never the blocks.
  (let [blocks (blocks-of (:blocks table))]
    (eduction (mapcat #(rows (aget blocks %))) (range (alength blocks)))))

(defn entries
  "Reducible and seqable [e v] rows in ascending entity order."
  [table]
  ;; A sequence over an eduction holds all that one input produced in an
  ;; array, and a block can be long: an entity with many values has one
  ;; of its own. So the inputs here are slices of a block, of 512 rows.
  (eduction cat
            (block-seq table
                       (fn [b]
                         (let [n (length b)]
                           (map (fn [from]
                                  (eduction (map #(row-at b %)) (range from (min n (+ from 512)))))
                                (range 0 n 512)))))))

(defn ids
  "Entity IDs in ascending order, one per entity regardless of cardinality."
  [table]
  (eduction (dedupe)
            (block-seq table
                       (fn [^Block b]
                         (eduction (map #(entity-at b %)) (range (length b)))))))

;; A reverse-index entry is the bare ID while one entity has the value and a
;; set of IDs once two or more have it. A value that no entity has gets no
;; entry, so equal facts give equal indexes however they arrived. Every
;; reader goes through the next four functions and none tests the form.
;; They are public only because the query compiler reads entries too.
(defn entry-count [entry]
  (if (number? entry) 1 (count entry)))

(defn reduce-entry [f init entry]
  (if (number? entry) (unreduced (f init entry)) (reduce f init entry)))

(defn entry-set [entry]
  (cond (number? entry) (conj #{} entry) (nil? entry) #{} :else entry))

(defn entry-rows [f entry]
  ;; The row of a lone ID is made at once. The rows of a set are made
  ;; lazily, because a caller may only ask whether there is one.
  (if (number? entry) (list (f entry)) (map f entry)))

(defn- add-count! [counts v n]
  (assoc! counts v (+ n (get counts v 0))))

(defn- merge-bins! [m dict bins]
  ;; Codes are local to a block. Decode only occupied bins, once per value.
  (loop [i 0 m m]
    (if (== i (alength bins))
      m
      (let [n (aget bins i)]
        (recur (inc i) (if (zero? n) m (add-count! m (aget dict i) n)))))))

(defn- count-block! [m ^Block b]
  (let [dict (.-dictionary b)
        vs (.-vs b)
        n (length b)]
    (if (and dict vs)
      (let [bins (js/Uint32Array. (alength dict))]
        (dotimes [i n]
          (let [code (aget vs i)]
            (aset bins code (inc (aget bins code)))))
        (merge-bins! m dict bins))
      (let [values (or vs dict)]
        (loop [i 0 m m]
          (if (== i n) m
              (recur (inc i) (add-count! m (aget values i) 1))))))))

(defn- native-counts
  "What count-block! makes of every block, added up in a js/Map. Only for
   values that a Map tells apart as = does: strings, booleans and the whole
   numbers of an :int or a :ref column. A keyword is a new object each time
   it is read, and a Map keeps 0 where a column holds -0. The values enter
   the result in the order in which they were first met, as they enter the
   transient, so the result is the same map."
  [blocks]
  (let [seen (js/Map.)
        out (volatile! (transient {}))]
    (reduce-blocks
     (fn [_ ^Block b]
       (let [dict (.-dictionary b)
             vs (.-vs b)
             n (length b)]
         (if (and dict vs)
           (let [bins (js/Uint32Array. (alength dict))]
             (dotimes [i n]
               (let [code (aget vs i)]
                 (aset bins code (inc (aget bins code)))))
             (dotimes [i (alength bins)]
               (let [c (aget bins i)]
                 (when (pos? c)
                   (let [v (aget dict i)]
                     (.set seen v (+ c (or (.get seen v) 0))))))))
           (let [values (or vs dict)]
             (dotimes [i n]
               (let [v (aget values i)]
                 (.set seen v (inc (or (.get seen v) 0)))))))
         nil))
     nil blocks)
    (.forEach seen (fn [n v] (vswap! out assoc! v n)))
    (persistent! @out)))

(defn- coded-alone?
  "Is the table one block, and that block coded? Its bins then hold every
   total, and a Map between them and the result would be one more pass."
  [token]
  (let [blocks (blocks-of token)]
    (and (== 1 (alength blocks))
         (let [^Block b (aget blocks 0)]
           (some? (and (.-dictionary b) (.-vs b)))))))

(defn value-counts
  "How many distinct entities have each value? A reverse index already
   holds those cardinalities. Without one the E column need never be read."
  [{:keys [index blocks] :as table}]
  (cond
    index (persistent! (reduce-kv (fn [m v entry] (assoc! m v (entry-count entry))) (transient {}) index))
    (and (#{:string :int :ref :boolean} (:type table)) (not (coded-alone? blocks))) (native-counts blocks)
    :else (persistent! (reduce-blocks count-block! (transient {}) blocks))))

(defn- count-selected-block! [m ^Block b ids start]
  ;; Hold a matching ID until every value for that entity has contributed.
  (let [vs (.-vs b) dict (.-dictionary b)
        values (or vs dict)
        bins (when (and dict vs) (js/Uint32Array. (alength dict)))
        n (length b) end (alength ids)]
    (loop [i 0 j start m m]
      (if (or (== i n) (== j end))
        [(if bins (merge-bins! m dict bins) m) j]
        (let [e (entity-at b i) id (aget ids j)]
          (cond
            (< e id) (recur (inc i) j m)
            (> e id) (recur i (inc j) m)
            :else
            (let [v (aget values i)]
              (if bins
                (do (aset bins v (inc (aget bins v))) (recur (inc i) j m))
                (recur (inc i) j (add-count! m v 1))))))))))

(defn selected-counts
  "Count values for ascending, distinct IDs. Skip blocks outside the selection."
  [{:keys [blocks]} ids]
  (let [step (fn [[m j :as state] ^Block b]
               (cond
                 (== j (alength ids)) (reduced state)
                 (< (entity-at b (dec (length b))) (aget ids j)) state
                 :else (count-selected-block! m b ids j)))]
    (persistent! (first (reduce-blocks step [(transient {}) 0] blocks)))))

(defn- code-for [dict x]
  ;; JS identity agrees with value equality for strings. Structured values
  ;; (including keywords) still need ClojureScript equality.
  (if (string? x)
    (.indexOf dict x)
    (loop [i 0]
      (cond
        (== i (alength dict)) -1
        (= (aget dict i) x) i
        :else (recur (inc i))))))

(defn- emit! [out j source i]
  ;; No source block means the caller needs row offsets. For membership, emit a
  ;; run's E only once, even when several values satisfy the predicate.
  (let [x (if source (entity-at source i) i)]
    (if (and source (pos? j) (== x (aget out (dec j))))
      j
      (do (aset out j x) (inc j)))))

(defn- emit-code! [out j source vs code]
  (cond
    (neg? code) j
    (nil? vs) (emit! out j source code)
    ;; A byte code can sit in most rows of its block. Reading every row then
    ;; costs less than entering a builtin for each hit.
    (instance? js/Uint8Array vs)
    (let [n (alength vs)]
      (loop [i 0 j j]
        (if (== i n) j
            (recur (inc i) (if (== code (aget vs i)) (emit! out j source i) j)))))
    ;; Wider codes mean over 256 distinct values in the block, so few rows
    ;; hold any one of them. Let the builtin skip to those rows.
    :else (loop [i (.indexOf vs code) j j]
            (if (== -1 i) j
                (recur (.indexOf vs code (inc i)) (emit! out j source i))))))

(defn- text-codes! [mask dict pred k]
  ;; -1 = no matches, -2 = several, nonnegative = the sole matching code.
  ;; Every used slot is overwritten, even when the last block was larger.
  (loop [i 0 match -1]
    (if (== i (alength dict))
      match
      (let [hit? (pred (aget dict i) k)]
        (aset mask i (if hit? 1 0))
        (recur (inc i) (if hit? (if (== -1 match) i -2) match))))))

(defn- emit-dict! [out used ids? ^Block b op pred k scratch]
  (let [source (when ids? b)
        dict (.-dictionary b)
        vs (.-vs b)
        n (length b)]
    (cond
      (= op '=) (emit-code! out used source vs (code-for dict k))

      (= op 'not=)
      (let [code (code-for dict k)]
        (loop [i 0 j used]
          (if (== i n) j
              (recur (inc i) (if (== code (if vs (aget vs i) i))
                               j (emit! out j source i))))))

      ;; In a distinct string block each code is already a row offset.
      (nil? vs)
      (loop [i 0 j used]
        (if (== i n) j
            (recur (inc i) (if (pred (aget dict i) k)
                             (emit! out j source i) j))))

      :else
      (let [mask (if (and scratch (<= (alength dict) (alength scratch)))
                   scratch (js/Uint8Array. (alength dict)))
            code (text-codes! mask dict pred k)]
        (if (== -2 code)
          (loop [i 0 j used]
            (if (== i n) j
                (recur (inc i) (if (== 1 (aget mask (aget vs i)))
                                 (emit! out j source i) j))))
          (emit-code! out used source vs code))))))

(defn- int-selector [table op k]
  ;; Resolve the comparison once. It then serves every block of the column.
  ;; Without SIMD a scan compares the numbers itself, into its own array.
  (when (and op (= :int (:type table)) (number? k) (simd/enabled?))
    (simd/selector op k)))

(defn- matching-offsets [^Block b op k pred select-ints]
  (let [vs (.-vs b)]
    (cond
      select-ints (select-ints vs)
      (.-dictionary b)
      (let [out (array)]
        (emit-dict! out 0 false b op pred k nil)
        out)
      :else (cmp/select vs op k))))

(defn- offsets!
  "Leave the ascending offsets of the rows of one block that pass in slot 0
   of `found`, an array of two slots that one scan keeps, and return how
   many there are. Numbers that the scan compares itself go into the array
   in slot 1, made for the first block and kept for the rest: an array for
   each block costs more to make than its numbers cost to compare. A second
   comparison, as in a range, keeps the rows that pass both."
  [found ^Block b op k pred select-ints pred2 k2]
  (let [vs (.-vs b)
        n (if (or select-ints (.-dictionary b))
            (alength (aset found 0 (matching-offsets b op k pred select-ints)))
            (let [kept (aget found 1)
                  offsets (if (and kept (<= (alength vs) (alength kept)))
                            kept
                            (aset found 1 (js/Uint32Array. (alength vs))))]
              (aset found 0 offsets)
              (cmp/select-into vs op k offsets)))]
    (if pred2
      (let [offsets (aget found 0)]
        (loop [i 0 kept 0]
          (if (== i n)
            kept
            (let [r (aget offsets i)]
              (if (pred2 (value-at b r) k2)
                (do (aset offsets kept r) (recur (inc i) (inc kept)))
                (recur (inc i) kept))))))
      n)))

(defn reduce-matches
  "Pass one [E V] at a time as separate arguments. Only the current
   block's offsets are live. An indexed equality already supplies E and V.
   A second comparison, as in a range, keeps the rows that pass both."
  ([table op k f init] (reduce-matches table op k nil nil f init))
  ([{:keys [blocks index] :as table} op k op2 k2 f init]
   (if (and index (= op '=) (nil? op2))
     (reduce-entry (fn [acc e] (f acc e k)) init (get index k))
     (let [pred (cmp/predicates op)
           pred2 (cmp/predicates op2)
           select-ints (int-selector table op k)
           found (array nil nil)]
       (reduce-blocks
        (fn [acc b]
          (let [n (if op (offsets! found b op k pred select-ints pred2 k2) (length b))
                offsets (when op (aget found 0))]
            (loop [i 0 out acc]
              (if (== i n) out
                  (let [r (if offsets (aget offsets i) i)]
                    (recur (inc i) (f out (entity-at b r) (value-at b r))))))))
        init blocks)))))

(defn extremes!
  "Add a whole :int, :long or :double column to acc, an array that holds a
   count at 0, the least value at 2 and the greatest at 3, in one loop for
   each block and with no call for a value. Of two values that compare
   equal the later is kept, which decides between 0 and -0. Returns the
   first value that is not finite, where it stops, or nil. An Int32Array
   holds none."
  [table acc]
  (reduce-blocks
   (fn [_ ^Block b]
     (let [vs (.-vs b)
           n (alength vs)]
       (aset acc 0 (+ (aget acc 0) n))
       (if (instance? js/Int32Array vs)
         (loop [i 0 low (aget acc 2) high (aget acc 3)]
           (if (< i n)
             (let [x (aget vs i)]
               (recur (inc i) (if (< low x) low x) (if (> high x) high x)))
             (do (aset acc 2 low) (aset acc 3 high) nil)))
         ;; x - x is 0 for a finite number and NaN for any other.
         (loop [i 0 low (aget acc 2) high (aget acc 3) odd 0]
           (if (< i n)
             (let [x (aget vs i)]
               (recur (inc i) (if (< low x) low x) (if (> high x) high x) (+ odd (- x x))))
             (do (aset acc 2 low)
                 (aset acc 3 high)
                 (when-not (== 0 odd)
                   (reduced (loop [i 0]
                              (if (js/Number.isFinite (aget vs i)) (recur (inc i)) (aget vs i)))))))))))
   nil (:blocks table)))

(defn- count-code [^Block b k]
  ;; How many rows of this block hold k? Its code differs from block to block.
  (let [code (code-for (.-dictionary b) k)
        vs (.-vs b)]
    (cond
      (neg? code) 0
      ;; In a distinct string block each code is one row.
      (nil? vs) 1
      ;; As in emit-code!, byte codes are read row by row and wider ones
      ;; are left to the builtin.
      (instance? js/Uint8Array vs)
      (let [n (alength vs)]
        (loop [i 0 total 0]
          (if (== i n) total
              (recur (inc i) (if (== code (aget vs i)) (inc total) total)))))
      :else (loop [i (.indexOf vs code) total 0]
              (if (neg? i) total
                  (recur (.indexOf vs code (inc i)) (inc total)))))))

(defn count-matches
  "Count rows in one single-valued column. Nil asks for the ordinary ID scan."
  [table op k]
  (let [total (fn [f]
                (reduce-blocks (fn [n b] (+ n (f b))) 0 (:blocks table)))]
    (if (nil? op)
      (:rows table)
      (case (:type table)
        ;; An exact value is one code in each block. Every other row differs.
        (:string :keyword :any :boolean)
        (when (or (= op '=) (= op 'not=))
          (let [hits (total #(count-code % k))]
            (if (= op '=) hits (- (:rows table) hits))))
        :int
        (when (number? k)
          (let [count-block (simd/counter op k)]
            (total (fn [^Block b] (count-block (.-vs b) nil -1)))))
        (:long :double :ref)
        (when (number? k)
          (total (fn [^Block b] (cmp/tally (.-vs b) op k))))
        nil))))

(defn count-between
  "Count the rows of one single-valued numeric column that pass two
   comparisons, one a bound from below and one from above: the rows that
   pass the lower bound, less those of them that the upper bound turns
   away. Nil, for any other pair, asks for the ordinary ID scan."
  [table op k op2 k2]
  (let [lower? #{'> '>=}
        [low a up b] (if (lower? op) [op k op2 k2] [op2 k2 op k])
        ;; What an upper bound turns away is bounded from below as well.
        past (case up < '>= <= '> nil)]
    (when (and (lower? low) past (number? a) (number? b)
               (#{:int :long :double :ref} (:type table)))
      ;; Bounds that cross leave nothing, and bounds that meet leave one
      ;; value only when both include it.
      (if (or (> b a) (and (== b a) (= low '>=) (= past '>)))
        (- (count-matches table low a) (count-matches table past b))
        0))))

(defn- aligned-fold
  "Use positions only if both sides prove the same consecutive IDs. Discard
   the partial result on any mismatch, including one in the last block."
  [left right init f]
  (let [as (blocks-of (:blocks left))
        bs (blocks-of (:blocks right))
        n (alength as)]
    (when (== n (alength bs))
      (loop [i 0 acc init]
        (if (== i n)
          acc
          (let [^Block a (aget as i) ^Block b (aget bs i)]
            (when (and (== (.-base a) (.-base b)) (nil? (.-es a)) (nil? (.-es b))
                       (== (length a) (length b)))
              (recur (inc i) (f acc a b)))))))))

(defn paired-count
  "Apply a block-local dictionary code as an additional integer scan mask."
  [numbers op k labels v]
  (when (and op (= :int (:type numbers)) (number? k)
             (not (and (= op '=) (:index numbers)))
             (#{:string :keyword :any :boolean} (:type labels)) (nil? (:index labels)))
    (let [pred (get cmp/predicates op)
          count-block (simd/counter op k)]
      (aligned-fold
       numbers labels 0
       (fn [n ^Block a ^Block b]
         (let [code (code-for (.-dictionary b) v)
               vs (.-vs a) codes (.-vs b)]
           (cond
             (neg? code) n
             ;; Aligned blocks have one label for each number.
             codes (+ n (count-block vs codes code))
             ;; A distinct string block uses the row number as its code.
             (pred (aget vs code) k) (inc n)
             :else n)))))))

(defn grouped-matches
  "Feed one integer predicate into local histogram bins. Codes are block-local."
  [filter-table op k groups]
  (when (and (= :int (:type filter-table)) op (number? k)
             (not (and (= op '=) (:index filter-table))))
    (let [select (simd/selector op k)]
      (some->
       (aligned-fold
        filter-table groups (transient {})
        (fn [out ^Block a ^Block b]
          (let [positions (select (.-vs a))
                n (alength positions) dict (.-dictionary b) vs (.-vs b)]
            (cond
              (zero? n) out
              (and dict vs)
              (let [bins (js/Uint32Array. (alength dict))]
                (dotimes [i n]
                  (let [code (aget vs (aget positions i))]
                    (aset bins code (inc (aget bins code)))))
                (merge-bins! out dict bins))
              :else
              (loop [i 0 m out]
                (if (== i n) m
                    (recur (inc i) (add-count! m (value-at b (aget positions i)) 1))))))))
       persistent!))))

(defn- select-block [b op k pred select-ints]
  (let [offsets (matching-offsets b op k pred select-ints)]
    (when (pos? (alength offsets))
      (eduction (map #(row-at b (aget offsets %))) (range (alength offsets))))))

(defn- emit-positions!
  "Append the IDs of n rows of a block: those at the first n offsets, or
   with no offsets its first n rows."
  [out used ^Block b offsets n]
  (if (.-es b)
    (loop [i 0 j used]
      (if (== i n) j
          (recur (inc i) (emit! out j b (if offsets (aget offsets i) i)))))
    ;; Consecutive IDs cannot repeat. Translate a whole run without
    ;; consulting the previous result or looking up an ID for each row.
    (let [base (.-base b)]
      (if offsets
        (dotimes [i n] (aset out (+ used i) (+ base (aget offsets i))))
        (dotimes [i n] (aset out (+ used i) (+ base i))))
      (+ used n))))

(defn- scan-ids [table op k op2 k2]
  (let [out (js/Uint32Array. (:rows table))
        pred (get cmp/predicates op)
        pred2 (get cmp/predicates op2)
        select-ints (int-selector table op k)
        scratch (when (cmp/text op)
                  (js/Uint8Array. (min (:rows table) (:block-size table))))
        found (array nil nil)
        append
        (fn [used ^Block b]
          (cond
            (nil? op) (emit-positions! out used b nil (length b))
            (and (nil? pred2) (.-dictionary b)) (emit-dict! out used true b op pred k scratch)
            :else (let [n (offsets! found b op k pred select-ints pred2 k2)]
                    (emit-positions! out used b (aget found 0) n))))]
    (.subarray out 0 (reduce-blocks append 0 (:blocks table)))))

(defn select-ids
  "Return a fresh ascending vector of matching IDs. No pair or binding objects
   are needed when a filter's only output is entity membership. A second
   comparison, as in a range, keeps the entities with a value that passes both."
  ([table op k] (select-ids table op k nil nil))
  ([table op k op2 k2]
   (if (and (= '= op) (nil? op2) (:index table))
     (let [entry (get (:index table) k)
           out (js/Uint32Array. (entry-count entry))]
       (reduce-entry (fn [i e] (aset out i e) (inc i)) 0 entry)
       (.sort out))
     (scan-ids table op k op2 k2))))

(defn intersect-ids!
  "Intersect two ordered unique scratch vectors, reusing the left buffer."
  [left right]
  (loop [i 0 j 0 n 0]
    (if (or (== i (alength left)) (== j (alength right)))
      (.subarray left 0 n)
      (let [a (aget left i) b (aget right j)]
        (cond
          (< a b) (recur (inc i) j n)
          (< b a) (recur i (inc j) n)
          :else (do (aset left n a) (recur (inc i) (inc j) (inc n))))))))

(defn scan
  "Ordered matching rows. Callers validate column and bound types."
  [table op k]
  (let [pred (get cmp/predicates op)]
    (when-not pred
      (throw (ex-info "Unknown comparison" {:op op})))
    (let [select-ints (int-selector table op k)]
      (block-seq table #(select-block % op k pred select-ints)))))

(defn seek-value
  "IDs carrying v, via the optional persistent reverse index or a scan.
   Always a set. A caller that counts, reduces or joins has cheaper readers."
  [{:keys [index] :as table} v]
  (if index (entry-set (get index v)) (into #{} (map first) (scan table '= v))))

(defn seek-rows
  "A row [e v] for each entity carrying v, via the reverse index or a scan."
  [{:keys [index] :as table} v]
  (if index (entry-rows #(vector % v) (get index v)) (scan table '= v)))

(defn seek-count
  "How many entities carry v? Only for a table with a reverse index."
  [table v]
  (entry-count (get (:index table) v)))

(defn seek-one
  "One ID carrying v, or nil. Only for a table with a reverse index."
  [table v]
  (let [entry (get (:index table) v)]
    (if (or (nil? entry) (number? entry)) entry (first entry))))

(defn- row-of
  "The row at which block b holds the value v of e, or nil. The search
   starts at the first row of e, and a row past those of e is not a row of
   e. The engine searches an array of numbers or of distinct strings.
   Behind a dictionary the values of e are compared one by one, so that an
   entity with a few rows reads a few entries of a dictionary that other
   entities fill."
  [^Block b e v]
  (when-some [i (first-row b e)]
    (let [vs (.-vs b)
          dict (.-dictionary b)]
      (if (and vs dict)
        (let [n (alength vs)]
          (loop [j i]
            (when (and (< j n) (== e (entity-at b j)))
              (if (= v (aget dict (aget vs j))) j (recur (inc j))))))
        (let [j (.indexOf (or vs dict) v i)]
          (when (and (<= i j) (== e (entity-at b j))) j))))))

(defn lookup-few
  "The values of e as `lookup` gives them, when e has up to eight. When it
   has more, its ninth row is asked for and no value is read. The answer
   is then a number: how many times a transaction may search the rows of
   e for a value before reading them all is the cheaper way. That is
   eight where e has a block to itself, of numbers or of distinct
   strings: a search is then one scan of the values of e alone. It is
   one where the values lie behind a dictionary, since the search
   compares them one by one, and where e shares its block, since a scan
   for a value that e lacks runs on through the rows of the entities
   after it."
  [{:keys [blocks]} e]
  (if-some [^Block b (floor-block blocks e)]
    (let [start (first-row b e)]
      (cond
        (nil? start) #{}
        ;; No row is read past the end of the block.
        (and (< (+ start 8) (length b)) (== e (entity-at b (+ start 8))))
        (if (and (zero? start)
                 (== e (entity-at b (dec (length b))))
                 (not (and (.-vs b) (.-dictionary b))))
          8
          1)
        :else (run-values b start e)))
    #{}))

(defn held
  "The value of e that equals v, as it is stored, or nil. A reverse index
   says in one probe that e has no such value. Otherwise the rows of e
   are searched once."
  [{:keys [blocks index]} e v]
  (when (or (nil? index) (contains? (entry-set (get index v)) e))
    (when-some [b (floor-block blocks e)]
      (when-some [i (row-of b e v)] (value-at b i)))))

;; The next two functions keep an entry in its form. A view keeps its own
;; indexes of rows and of IDs in the same form, so they are public, and an
;; entry is a set only when it is the set that add-id made.
(defn add-id [entry e]
  ;; The second entity turns the bare ID into a set. Two conj calls leave
  ;; the set at its exact size. A set literal is built with spare slots.
  (cond
    (nil? entry) e
    (instance? PersistentHashSet entry) (conj entry e)
    (= entry e) entry
    :else (conj (conj #{} entry) e)))

(defn remove-id [entry e]
  ;; Nil once no entity is left. A set of one goes back to its bare ID.
  (if (instance? PersistentHashSet entry)
    (let [left (disj entry e)]
      (if (== 1 (count left)) (first left) left))
    (when-not (= entry e) entry)))

(defn- amend-index [index [e v] w]
  (let [entry (get index v)
        after (if (pos? w) (add-id entry e) (remove-id entry e))]
    (if (nil? after) (dissoc index v) (assoc index v after))))

(defn- index-rows
  "The reverse index of a table's first rows, a private array of pairs. A
   new value is added persistently, which sizes every node of the map
   exactly. A value that repeats keeps its entry in a private box, so later
   rows grow its set without copying a path of the map. Each box gives way
   to its set at the end. A transient map would also save the copies, and
   would leave spare slots beside every new key for as long as the index
   lives."
  [index rows]
  (let [boxes (array)
        n (alength rows)]
    (loop [i 0 m index]
      (if (< i n)
        (let [row (aget rows i)
              e (nth row 0)
              v (nth row 1)
              entry (get m v)]
          (recur (inc i)
                 (cond
                   (nil? entry) (assoc m v e)
                   (array? entry) (do (aset entry 1 (add-id (aget entry 1) e)) m)
                   :else (let [box (array v (add-id entry e))]
                           (.push boxes box)
                           (assoc m v box)))))
        (areduce boxes j out m
                 (let [box (aget boxes j)]
                   (assoc out (aget box 0) (aget box 1))))))))

(defn load-table
  "Pack distinct additions to an empty table from a private array of pairs."
  [table rows]
  (let [t (pack table rows 0 0)]
    (if-some [index (:index t)]
      (assoc t :index (index-rows index rows))
      t)))

(defn- changed-copy [xs i v]
  (let [out (.slice xs)]
    (aset out i v)
    out))

(defn- replace-value [^Block b i v]
  ;; Stay in this layout only if the dictionary remains exact. Growing or
  ;; shrinking it goes through the normal packer, which chooses a code width.
  (let [es (.-es b)
        vs (.-vs b)
        dict (.-dictionary b)]
    (if-not dict
      (numbered (.-base b) es (changed-copy vs i v) nil)
      (let [code (code-for dict v)
            old (if vs (aget vs i) i)
            sole? (or (nil? vs) (and (= i (.indexOf vs old)) (= -1 (.indexOf vs old (inc i)))))]
        (cond
          (and sole? (= code -1)) (numbered (.-base b) es vs (changed-copy dict old v))
          (and (not sole?) (>= code 0)) (numbered (.-base b) es (changed-copy vs i code) dict))))))

(defn- replacement-site [^Block b delta e]
  ;; An existing entity with a single row, effectively retracted here.
  (when-some [i (single-row b e)]
    (when (= -1 (get delta [e (value-at b i)])) i)))

(defn- replace-batch [^Block b additions delta]
  ;; All additions must replace different retracted rows. Any ambiguity or
  ;; change in dictionary size sends the original batch to the packer.
  (let [es (.-es b)
        vs (.-vs b)
        dict (.-dictionary b)
        codes (when (and dict vs) (zipmap (array-seq dict) (range)))
        seen (js/Set.)
        out (.slice (or vs dict))]
    (loop [j 0]
      (if (< j (alength additions))
        (let [[e v] (aget additions j)
              i (replacement-site b delta e)
              x (if codes (get codes v) v)]
          (when (and (some? i) (some? x) (not (.has seen i)))
            (.add seen i)
            (aset out i x)
            (recur (inc j))))
        ;; Every old code must remain in use. Direct strings must stay
        ;; distinct. These are the same check on the number of values.
        (when (or (nil? dict) (= (alength dict) (.-size (js/Set. out))))
          (if vs (numbered (.-base b) es out dict) (numbered (.-base b) es nil out)))))))

(defn- replacement [b additions removed delta]
  (when (= removed (alength additions))
    (if (= removed 1)
      (let [[e v] (aget additions 0)]
        (when-some [i (replacement-site b delta e)]
          (replace-value b i v)))
      (replace-batch b additions delta))))

(defn- replace-pair [t delta]
  ;; A replacement has two effective weights at the same E. Locate the
  ;; block only once. A multi-valued run still needs the general rewrite.
  (let [[[p w] [q x]] (seq delta)
        e (nth p 0)]
    (when (and (= e (nth q 0)) (= w (- x)))
      (let [^Directory d (directory (:blocks t))
            at (floor-index (.-bases d) e)]
        (when-not (neg? at)
          (let [b (aget (.-blocks d) at)]
            (when-some [i (single-row b e)]
              (when-let [patched (replace-value b i (nth (if (pos? w) p q) 1))]
                (update t :blocks swap-block at patched)))))))))

(defn- resize-values
  "Append at the end or remove row i. Keep codes only while their dictionary
   stays exact. A change of representation goes through the ordinary packer."
  [kind ^Block b i add? v]
  (let [vs (.-vs b) dict (.-dictionary b)
        n (+ (length b) (if add? 1 -1))]
    (cond
      ;; Distinct strings are already the value array.
      (nil? vs)
      (when (or (not add?) (neg? (code-for dict v)))
        (let [out (.slice dict)]
          (if add? (.push out v) (.splice out i 1))
          [nil out]))

      :else
      (let [x (if add? (if dict (code-for dict v) v) (aget vs i))]
        (when (or (nil? dict) (= kind :boolean)
                  (if add?
                    (not (neg? x))
                    (and (or (not= kind :string) (> n (alength dict)))
                         (or (< (.indexOf vs x) i) (>= (.indexOf vs x (inc i)) 0)))))
          (let [out (new (.-constructor vs) n)]
            (if add?
              (do (.set out vs) (aset out i x))
              (do (.set out (.subarray vs 0 i))
                  (.set out (.subarray vs (inc i)) i)))
            [out dict]))))))

(defn- resized-block [kind ^Block b i add? e v]
  (when-let [[vs dict] (resize-values kind b i add? v)]
    (let [n (+ (length b) (if add? 1 -1))
          base (if (zero? i) (entity-at b 1) (.-base b))
          last-id (if add? e (entity-at b (if (= i n) (dec n) n)))
          span (- last-id base)
          es (when (or (.-es b) (not= span (dec n)))
               (let [ids (code-buffer (inc span) n)]
                 ;; The rows of a single entity are all at offset zero,
                 ;; which the new array holds already.
                 (loop [j (if (zero? span) n 0) dense? (or (pos? span) (== n 1))]
                   (if (== j n)
                     (when-not dense? ids)
                     (let [id (cond (< j i) (entity-at b j)
                                    add? e
                                    :else (entity-at b (inc j)))
                           offset (- id base)]
                       (aset ids j offset)
                       (recur (inc j) (and dense? (== j offset))))))))]
      (numbered base es vs dict))))

(defn- resize-one [t delta]
  ;; A net change to one fact cannot move another entity between blocks.
  ;; Keep runs intact. A new ID past a full block starts its own block.
  (let [[pair w] (first delta)
        [e v] pair
        add? (pos? w)]
    (let [^Directory d (directory (:blocks t))
          at (floor-index (.-bases d) e)]
      (when-not (neg? at)
        (let [b (aget (.-blocks d) at) n (length b)
              i (if add?
                  (when (> e (entity-at b (dec n))) n)
                  ;; The row of an entity with one value, or of one value
                  ;; among several.
                  (when (> n 1) (row-of b e v)))]
          (when (some? i)
            (if (and add? (>= n (:block-size t)))
              (pack t (array pair) (inc at) 0)
              (when-let [next-block (resized-block (:type t) b i add? e v)]
                (-> t
                    (update :blocks swap-block at next-block)
                    (update :rows plus w)
                    (update :bytes plus (- (block-bytes next-block) (block-bytes b))))))))))))

(defn- changes-by-block
  "Route against the original boundaries. A deletion may change a block's
   first ID, so routing against a partially updated directory would be
   ambiguous. The key of a group is the first ID of its block as it was."
  [blocks delta]
  (let [bases (bases-of blocks)
        first-key (when (pos? (alength bases)) (aget bases 0))]
    (persistent!
     (reduce-kv
      (fn [m [e :as pair] w]
        (let [k (when first-key (aget bases (max 0 (floor-index bases e))))
              group (get m k)
              bucket (or group #js [(array) 0 nil])]
          (if (pos? w)
            (.push (aget bucket 0) pair)
            ;; Keep the IDs that lose a row, so that the rewrite of this
            ;; block probes delta for those entities alone.
            (do (aset bucket 1 (inc (aget bucket 1)))
                (.add (or (aget bucket 2) (aset bucket 2 (js/Set.))) e)))
          (if group m (assoc! m k bucket))))
      (transient {}) delta))))

(defn- trimmed
  "Table t with block b, at position at, rebuilt without the rows that delta
   takes away, when nothing is added to the block and its layout can stay. The
   rows that stay are copied across in one pass: none is made a pair, and
   nothing is sorted or coded again. Nil sends the block to the packer: when
   it would be left empty, when a code of its dictionary would go unused, or
   when its strings would all be distinct."
  [t at ^Block b losing delta removed]
  (let [n (length b)
        m (- n removed)]
    (when (pos? m)
      (let [vs (.-vs b)
            dict (.-dictionary b)
            kind (:type t)
            source (or vs dict)
            values (if vs (new (.-constructor vs) m) (js/Array. m))
            ids (js/Array. m)
            kept (loop [i 0 j 0]
                   (if (== i n)
                     j
                     (let [e (entity-at b i)]
                       (cond
                         (and (.has losing e) (contains? delta [e (value-at b i)])) (recur (inc i) j)
                         (== j m) (inc m)
                         :else (do (aset values j (aget source i))
                                   (aset ids j e)
                                   (recur (inc i) (inc j)))))))]
        (when (and (== kept m)
                   (or (nil? vs) (nil? dict) (= kind :boolean)
                       (and (or (not= kind :string) (> m (alength dict)))
                            (let [used (js/Uint8Array. (alength dict))]
                              (dotimes [j m] (aset used (aget values j) 1))
                              (neg? (.indexOf used 0))))))
          (let [base (aget ids 0)
                es (code-buffer (inc (- (aget ids (dec m)) base)) m)
                dense? (loop [j 0 dense? true]
                         (if (== j m)
                           dense?
                           (let [offset (- (aget ids j) base)]
                             (aset es j offset)
                             (recur (inc j) (and dense? (== j offset))))))
                ^Block next-block (if vs
                                    (numbered base (when-not dense? es) values dict)
                                    (numbered base (when-not dense? es) nil values))]
            (-> t
                (update :blocks swap-block at next-block)
                (update :rows plus (- removed))
                (update :bytes plus (- (block-bytes next-block) (block-bytes b))))))))))

(defn- alone
  "Block b with the values of the pairs in `added` put before its rows,
   when b holds the values of one entity, every pair is about that entity,
   and the values are numbers or distinct strings. The packer makes this
   block of the same rows: it sorts by entity alone, so the new values
   come first and in their order, and it keeps the values of an entity in
   one block. Here no row becomes a pair and nothing is sorted: the engine
   copies the rows across. The block is a new one with a number of its
   own. Nil leaves the block to the packer."
  [^Block b added]
  (let [e (.-base b)
        vs (.-vs b)
        dict (.-dictionary b)]
    ;; A block of several entities is turned away by its last row, before
    ;; any added pair is read.
    (when (and (== e (entity-at b (dec (length b))))
               ;; Codes behind a dictionary are packed again.
               (not (and vs dict))
               (.every added (fn [pair] (== e (nth pair 0)))))
      (let [k (alength added)
            m (+ k (length b))
            values (.map added (fn [pair] (nth pair 1)))]
        (numbered e (js/Uint8Array. m)
                  (when vs (doto (new (.-constructor vs) m) (.set values) (.set vs k)))
                  (when dict (.concat values dict)))))))

(defn- rewrite [t k bucket delta]
  (let [additions (aget bucket 0)
        ;; Earlier groups may have moved this block, which keeps its first ID
        ;; until its own group is applied.
        at (if (nil? k) -1 (position (:blocks t) k))]
    (if-not (neg? at)
      (let [^Block b (aget (blocks-of (:blocks t)) at)
            losing (aget bucket 2)]
        (or (when-let [patched (replacement b additions (aget bucket 1) delta)]
              (update t :blocks swap-block at patched))
            (when-let [longer (when (zero? (aget bucket 1)) (alone b additions))]
              (-> t
                  (update :blocks swap-block at longer)
                  (update :rows plus (alength additions))
                  (update :bytes plus (- (block-bytes longer) (block-bytes b)))))
            (when (zero? (alength additions))
              (trimmed t at b losing delta (aget bucket 1)))
            ;; Additions are absent facts, so a row can only match a removal.
            ;; Only a row of an entity that loses one is looked up in delta,
            ;; and a block with no removal keeps every row.
            (do
              ;; Only the transaction-local additions array is mutable.
              (dotimes [i (length b)]
                (let [pair (row-at b i)]
                  (when-not (and losing (.has losing (nth pair 0)) (contains? delta pair))
                    (.push additions pair))))
              (pack (-> t
                        (update :rows plus (- (length b)))
                        (update :bytes plus (- (block-bytes b))))
                    additions at 1))))
      (pack t additions 0 0))))

(defn apply-delta
  "Apply a map from [e v] to +1 or -1. The transaction layer guarantees
   effective changes. Retractions refer to present facts and additions to
   absent ones. Only touched blocks and index paths are replaced."
  [table delta]
  (if (empty? delta)
    table
    (let [next-table (or (case (count delta)
                           1 (resize-one table delta)
                           2 (replace-pair table delta)
                           nil)
                         (reduce-kv (fn [t k bucket] (rewrite t k bucket delta))
                                    table (changes-by-block (:blocks table) delta)))]
      (if-some [index (:index table)]
        (assoc next-table :index (reduce-kv amend-index index delta))
        next-table))))
