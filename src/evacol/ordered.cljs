(ns evacol.ordered
  "Rows in an order, and a window of them: :order-by, :limit and :offset.
   The stage takes the rows that a query finds. A fresh query sorts them, or
   selects the first of them, once. A view keeps every row in order, so the
   rows after the window are there to move in when one of its rows leaves,
   and carries each change of rows into the window."
  (:refer-clojure :exclude [compile])
  (:require [goog.array :as garray]))

;; One order over every value that a row can hold. Values of one type are
;; in the order of that type, and the types are in the order below. Two
;; values compare as equal only when = holds, so no two rows of a result
;; share a place.

(declare compare-values)

(defn- kind [x]
  (cond
    (nil? x) 0
    (boolean? x) 1
    (number? x) 2
    (string? x) 3
    (keyword? x) 4
    (symbol? x) 5
    (uuid? x) 6
    (sequential? x) 7
    (set? x) 8
    :else 9))

(defn- compare-in-turn
  "Element by element. Of two that begin alike, the shorter is first."
  [xs ys]
  (loop [xs (seq xs) ys (seq ys)]
    (cond
      (nil? xs) (if (nil? ys) 0 -1)
      (nil? ys) 1
      :else (let [c (compare-values (first xs) (first ys))]
              (if (zero? c) (recur (next xs) (next ys)) c)))))

(defn- in-order [coll]
  (.sort (into-array coll) compare-values))

(defn compare-values
  "Negative, zero or positive as a is before, equal to or after b. Numbers
   are in numeric order and strings in the order of their UTF-16 code
   units, which no locale changes. A keyword or symbol is placed by its
   full name, a vector or list by its elements in turn, a set by its
   elements in order, and a map by its entries in the order of their keys."
  [a b]
  (cond
    (identical? a b) 0
    (and (number? a) (number? b)) (if (< a b) -1 1)
    (and (string? a) (string? b)) (garray/defaultCompare a b)
    :else
    (let [ka (kind a)
          kb (kind b)]
      (if-not (== ka kb)
        (- ka kb)
        (case ka
          4 (garray/defaultCompare (.-fqn ^Keyword a) (.-fqn ^Keyword b))
          5 (garray/defaultCompare (.-str ^Symbol a) (.-str ^Symbol b))
          6 (garray/defaultCompare (.-uuid ^UUID a) (.-uuid ^UUID b))
          7 (compare-in-turn a b)
          8 (compare-in-turn (in-order a) (in-order b))
          9 (compare-in-turn (in-order a) (in-order b))
          (garray/defaultCompare a b))))))

(defn- fail [reason data]
  (throw (ex-info reason data)))

(defn- row-order
  "A comparator of rows. The order terms decide first, each in its
   direction. Rows that they leave level are placed by their other
   positions from the left, ascending, so the order is total."
  [terms width]
  (let [named (mapv first terms)
        others (remove (set named) (range width))
        positions (into-array (concat named others))
        falling (into-array (concat (map #(= :desc (second %)) terms) (map (constantly false) others)))
        n (alength positions)]
    (fn [a b]
      (if (identical? a b)
        0
        (loop [i 0]
          (if (== i n)
            0
            (let [p (aget positions i)
                  c (compare-values (-nth a p) (-nth b p))]
              (cond
                (zero? c) (recur (inc i))
                (aget falling i) (- c)
                :else c))))))))

(defn compile
  "An order and a window. terms holds a [position direction] for each
   order term: the position of an element of :find, and :asc or :desc.
   width is the number of elements in :find. limit is the size of the
   window, or nil for every row from the offset on, and offset the number
   of rows before it, or nil for none. The query that asks for an order
   has checked each of them."
  [terms width limit offset]
  {:terms (vec terms) :compare (row-order terms width) :limit limit :offset (or offset 0)
   ;; The position compared first, and whether it falls.
   :lead (if (seq terms) (ffirst terms) 0)
   :falling? (= :desc (second (first terms)))})

(defn- arrange
  "The rows of an array in order, as an array. A sort compares the same
   rows many times. When the values compared first are all numbers or all
   strings, they are read once into an array of their own and compared
   there, and two rows are read again only when those values are equal."
  [{:keys [compare lead falling?]} rows]
  (let [n (alength rows)
        firsts (js/Array. n)
        plain? (and (> n 32)
                    (let [numbers? (number? (-nth (aget rows 0) lead))]
                      (loop [i 0]
                        (or (== i n)
                            (let [x (-nth (aget rows i) lead)]
                              (and (if numbers? (number? x) (string? x))
                                   (do (aset firsts i x) (recur (inc i)))))))))]
    (if-not plain?
      (.sort rows compare)
      (let [index (js/Array. n)
            before (if falling? 1 -1)
            out (js/Array. n)]
        (dotimes [i n] (aset index i i))
        (.sort index (fn [i j]
                       (let [a (aget firsts i)
                             b (aget firsts j)]
                         (cond
                           (< a b) before
                           (> a b) (- before)
                           :else (compare (aget rows i) (aget rows j))))))
        (dotimes [i n] (aset out i (aget rows (aget index i))))
        out))))

;; ---------------------------------------------------------------------------
;; A fresh query.

(defn- least
  "The first `end` rows of the order as a sorted array, without sorting
   the rest. heap holds the least rows met so far with the last of them on
   top, so most rows cost one comparison."
  [order end rows]
  (let [heap (array)
        rise (fn [at]
               (loop [i at]
                 (when (pos? i)
                   (let [parent (unsigned-bit-shift-right (dec i) 1)
                         x (aget heap i)
                         y (aget heap parent)]
                     (when (pos? (order x y))
                       (aset heap i y)
                       (aset heap parent x)
                       (recur parent))))))
        sink (fn []
               (let [n (alength heap)]
                 (loop [i 0]
                   (let [l (inc (* 2 i))
                         r (inc l)
                         m (if (and (< l n) (pos? (order (aget heap l) (aget heap i)))) l i)
                         m (if (and (< r n) (pos? (order (aget heap r) (aget heap m)))) r m)]
                     (when-not (== m i)
                       (let [x (aget heap i)]
                         (aset heap i (aget heap m))
                         (aset heap m x)
                         (recur m)))))))]
    (reduce (fn [_ row]
              (cond
                (< (alength heap) end) (do (.push heap row) (rise (dec (alength heap))))
                (neg? (order row (aget heap 0))) (do (aset heap 0 row) (sink)))
              nil)
            nil rows)
    (.sort heap order)))

;; Rows up to the end of a window are selected when the result is this
;; many times larger, and cut from a sort of every row otherwise. A sort
;; that reads plain first values is about three times as fast, so it wins
;; sooner. Measured at 2,000 to 200,000 rows.
(def ^:private select-plain 32)
(def ^:private select-other 4)

(defn top
  "The window of some rows as a vector in order, for a fresh query."
  [{:keys [compare limit offset lead] :as spec} rows]
  (let [n (count rows)
        end (if (nil? limit) n (min n (+ offset limit)))]
    (cond
      (<= end offset) []
      (< (* end (let [x (-nth (first rows) lead)]
                  (if (or (number? x) (string? x)) select-plain select-other)))
         n)
      (vec (.slice (least compare end rows) offset))
      :else (vec (.slice (arrange spec (into-array rows)) offset end)))))

;; ---------------------------------------------------------------------------
;; A view. Every row is kept in order in chunks: sorted arrays, none empty,
;; each after the one before. A change copies the list of chunks and the
;; chunks it lands in, and shares the rest with the rows before it, so an
;; earlier database keeps its rows.

(deftype Rows [chunks total])

;; A chunk past `wide` rows splits in two. One under `narrow` joins a
;; neighbour when the two hold `roomy` rows or fewer.
(def ^:private wide 256)
(def ^:private roomy 192)
(def ^:private narrow 64)

;; A change of at least one row in this many is sorted in as a whole. That
;; reads every row once, which costs what editing in an eighth of them does.
(def ^:private resort-above 8)

(def start
  "The state of the stage before any row."
  {:rows (Rows. (array) 0) :result []})

(defn total
  "How many rows a state holds in order, in the window or not."
  [state]
  (.-total ^Rows (:rows state)))

(defn- chunk-of
  "The index of the first chunk that ends at or after a row, or the
   number of chunks when the row is after every one."
  [order chunks row]
  (loop [lo 0 hi (alength chunks)]
    (if (== lo hi)
      lo
      (let [mid (unsigned-bit-shift-right (+ lo hi) 1)
            chunk (aget chunks mid)]
        (if (neg? (order (aget chunk (dec (alength chunk))) row))
          (recur (inc mid) hi)
          (recur lo mid))))))

(defn- slot-of
  "The index of the first row of a chunk at or after a row."
  [order chunk row]
  (loop [lo 0 hi (alength chunk)]
    (if (== lo hi)
      lo
      (let [mid (unsigned-bit-shift-right (+ lo hi) 1)]
        (if (neg? (order (aget chunk mid) row))
          (recur (inc mid) hi)
          (recur lo mid))))))

(defn- pack
  "Rows from a sorted array, in chunks with room to grow."
  [sorted]
  (let [n (alength sorted)
        chunks (array)]
    (loop [i 0]
      (when (< i n)
        (.push chunks (.slice sorted i (min n (+ i roomy))))
        (recur (+ i roomy))))
    (Rows. chunks n)))

(defn- join!
  "Join a short chunk to the shorter of its neighbours when one chunk
   can hold both."
  [chunks own i]
  (let [n (alength chunks)
        size (fn [k] (alength (aget chunks k)))
        j (cond
            (== n 1) -1
            (zero? i) 1
            (== i (dec n)) (dec i)
            (< (size (dec i)) (size (inc i))) (dec i)
            :else (inc i))]
    (when (and (>= j 0) (<= (+ (size i) (size j)) roomy))
      (let [lo (min i j)
            joined (.concat (aget chunks lo) (aget chunks (inc lo)))]
        (.add own joined)
        (.splice chunks lo 2 joined)))))

(defn- resort
  "The rows after many leave and many enter: the rows that stay, with
   those that enter after them, sorted again. The rows that stay are in
   order already, which a sort takes as one run, so the cost is a pass over
   them and a sort of those that enter."
  [spec ^Rows rows gone added]
  (let [chunks (.-chunks rows)
        leaving (when (pos? (alength gone)) (persistent! (reduce conj! (transient #{}) gone)))
        all (array)]
    (dotimes [c (alength chunks)]
      (let [chunk (aget chunks c)]
        (dotimes [i (alength chunk)]
          (let [row (aget chunk i)]
            (when-not (and (some? leaving) (contains? leaving row))
              (.push all row))))))
    (when-not (== (alength all) (- (.-total rows) (alength gone)))
      (fail "Cannot remove a row that is absent" {:leaving (alength gone)}))
    (dotimes [a (alength added)] (.push all (aget added a)))
    (pack (arrange spec all))))

(defn- edit
  "The rows after a few leave and a few enter. The list of chunks is
   copied. A chunk that changes is copied the first time and edited in
   place after that, and the others are shared with the rows before."
  [{order :compare} ^Rows rows gone added]
  (let [chunks (.slice (.-chunks rows))
        own (js/Set.)
        mine (fn [i]
               (let [chunk (aget chunks i)]
                 (if (.has own chunk)
                   chunk
                   (let [copy (.slice chunk)]
                     (.add own copy)
                     (aset chunks i copy)
                     copy))))]
    (dotimes [g (alength gone)]
      (let [row (aget gone g)
            ci (chunk-of order chunks row)
            si (if (< ci (alength chunks)) (slot-of order (aget chunks ci) row) -1)]
        (when-not (and (>= si 0) (zero? (order (aget (aget chunks ci) si) row)))
          (fail "Cannot remove a row that is absent" {:row row}))
        (let [chunk (mine ci)]
          (.splice chunk si 1)
          (cond
            (zero? (alength chunk)) (.splice chunks ci 1)
            (< (alength chunk) narrow) (join! chunks own ci)))))
    (dotimes [a (alength added)]
      (let [row (aget added a)
            ci (min (chunk-of order chunks row) (dec (alength chunks)))
            si (slot-of order (aget chunks ci) row)]
        (when (and (< si (alength (aget chunks ci)))
                   (zero? (order (aget (aget chunks ci) si) row)))
          (fail "Cannot add a row that is present" {:row row}))
        (let [chunk (mine ci)]
          (.splice chunk si 0 row)
          (when (> (alength chunk) wide)
            (let [tail (.splice chunk (unsigned-bit-shift-right (alength chunk) 1))]
              (.add own tail)
              (.splice chunks (inc ci) 0 tail))))))
    (Rows. chunks (+ (- (.-total rows) (alength gone)) (alength added)))))

(defn- span
  "The rows from one place in the order up to another, as an array."
  [^Rows rows from to]
  (let [chunks (.-chunks rows)
        out (array)]
    (loop [ci 0 skip from want (- to from)]
      (when (and (pos? want) (< ci (alength chunks)))
        (let [chunk (aget chunks ci)
              n (alength chunk)]
          (if (>= skip n)
            (recur (inc ci) (- skip n) want)
            (let [taken (min want (- n skip))]
              (dotimes [i taken] (.push out (aget chunk (+ skip i))))
              (recur (inc ci) 0 (- want taken)))))))
    out))

(defn- beyond?
  "Whether every changed row is after a row."
  [order row gone added]
  (and (loop [i 0] (or (== i (alength gone)) (and (pos? (order (aget gone i) row)) (recur (inc i)))))
       (loop [i 0] (or (== i (alength added)) (and (pos? (order (aget added i) row)) (recur (inc i)))))))

(defn- differ
  "The next window as a vector, and the rows that entered and left it.
   Both windows are in order, so one pass finds them. A window with the
   same rows is the vector that was there, and a row that stays is the
   object that was there, whichever equal object the chunks hold: after a
   view is built again they hold the rows of the new build."
  [order was next]
  (let [n (count was)
        m (alength next)]
    (loop [i 0 j 0 out (transient {})]
      (cond
        (and (== i n) (== j m))
        (let [out (persistent! out)]
          [(if (zero? (count out)) was (vec next)) out])
        (== i n) (recur i (inc j) (assoc! out (aget next j) 1))
        (== j m) (recur (inc i) j (assoc! out (-nth was i) -1))
        :else
        (let [a (-nth was i)
              b (aget next j)
              c (if (identical? a b) 0 (order a b))]
          (cond
            (neg? c) (recur (inc i) j (assoc! out a -1))
            (pos? c) (recur i (inc j) (assoc! out b 1))
            ;; The same row. It is written only when the chunks hold another
            ;; object for it, so a window that was not built again writes nothing.
            :else (do (when-not (identical? a b) (aset next j a))
                      (recur (inc i) (inc j) out))))))))

(defn paired
  "What stands beside each row of a window, from what stood beside the
   rows of the window before it: a map for a row under :keys, or a row of
   maps for a row of IDs. was holds the rows of the window before and
   held what stood beside each, at the same place.

   Both windows are in order and a row that stays is the object it was,
   so one pass pairs them. A row at its place keeps what stood beside it,
   or takes (stay row old) when stay is given. A row that is not at its
   place entered, or the row at that place left: (entered? row) says
   which, and a row that entered takes (make row). So a change costs the
   rows that entered and a pass over the rest, and no row is hashed or
   looked up. A row that is not found at its place is made anew, so
   nothing here can show the value of another row."
  [was held rows entered? stay make]
  (let [n (count was)
        m (count rows)]
    (loop [i 0 j 0 out (transient [])]
      (if (== j m)
        (persistent! out)
        (let [row (-nth rows j)]
          (cond
            (and (< i n) (identical? row (-nth was i)))
            (let [old (-nth held i)]
              (recur (inc i) (inc j) (conj! out (if (nil? stay) old (stay row old)))))
            (or (== i n) (entered? row)) (recur i (inc j) (conj! out (make row)))
            :else (recur (inc i) j out)))))))

(defn advance
  "Carry a change of rows into the order and its window. delta maps each
   row to 1 when it enters the result and to -1 when it leaves. Return the
   next state, whose :result is the window as a vector, and the rows that
   entered and left the window in the same form as delta.

   A row has one place in the order, so a window changes only when a row
   enters or leaves it, and the rows returned say all that changed. When
   none did, :result is the vector that was there. Changes after a full
   window cost a search each and do not read the window."
  [{:keys [compare limit offset] :as spec} state delta]
  (if (zero? (count delta))
    [state {}]
    (let [gone (array)
          added (array)
          _ (reduce-kv (fn [_ row w] (.push (if (neg? w) gone added) row) nil) nil delta)
          before (:rows state)
          rows (if (>= (* resort-above (count delta)) (.-total ^Rows before))
                 (resort spec before gone added)
                 (edit spec before gone added))
          window (:result state)
          state (assoc state :rows rows)
          full? (and (some? limit) (== limit (count window)))]
      (if (and full? (or (zero? limit) (beyond? compare (peek window) gone added)))
        [state {}]
        (let [end (if (nil? limit) (.-total rows) (+ offset limit))
              [result out] (differ compare window (span rows offset end))]
          [(if (identical? result window) state (assoc state :result result)) out])))))
