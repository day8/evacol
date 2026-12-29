(ns evacol.shape
  "The form of a result. A query finds a set of rows. :find can ask for
   them as they are, for the one value of each row as a collection, for
   one row, or for one value, and :keys, :strs or :syms turn a row into a
   map. Every form is a way to present the same rows, so a view keeps its
   rows as any view does and keeps the presented value beside them."
  (:refer-clojure :exclude [compile]))

(defn- fail [reason form]
  (throw (ex-info reason {:form form})))

(defn marked?
  "Whether a query asks for anything but plain rows. Every query asks, so
   it reads the first and the last term of :find and nothing else."
  [find named strs syms]
  (or (some? named) (some? strs) (some? syms)
      (vector? (nth find 0 nil))
      (= '. (peek find))))

(defn- element? [x]
  (not (or (vector? x) (= '. x) (= '... x) (nil? x))))

(defn- names-of
  "The key of each position, from the symbols after :keys, :strs or :syms."
  [named strs syms elements query]
  (let [given (or named strs syms)
        kind (cond named ":keys" strs ":strs" :else ":syms")]
    (when (< 1 (count (remove nil? [named strs syms])))
      (fail "Expected one of :keys, :strs and :syms, since a row becomes one map" query))
    (when-not (every? #(and (symbol? %) (element? %)) given)
      (fail (str kind " takes a symbol for each :find element, as in :keys name age") given))
    (when-not (= (count given) (count elements))
      (fail (str kind " takes one name for each :find element: " (count elements)
                 " here, and " (count given) " given")
            given))
    (when-not (apply distinct? given)
      (fail (str kind " names each position once, since two positions cannot share a key") given))
    (mapv (cond named keyword strs str :else identity) given)))

(defn compile
  "Read the form of :find. Return the elements that the query finds as
   :find, and under :shape what to make of its rows."
  [find named strs syms query]
  (let [[form elements]
        (cond
          (= '. (peek find))
          (if (and (= 2 (count find)) (element? (nth find 0)))
            [:scalar [(nth find 0)]]
            (fail "The scalar form is one element and then a dot, as in [:find ?name . :where …]" find))
          (vector? (nth find 0 nil))
          (let [inner (nth find 0)]
            (when (next find)
              (fail (str "A collection form such as [?name ...] or a tuple form such as [?name ?age] "
                         "is the whole of :find")
                    find))
            (if (= '... (peek inner))
              (if (and (= 2 (count inner)) (element? (nth inner 0)))
                [:collection [(nth inner 0)]]
                (fail "The collection form is one element and then ..., as in [:find [?name ...] :where …]"
                      find))
              (if (and (seq inner) (every? element? inner))
                [:tuple inner]
                (fail "The tuple form holds the elements of one row, as in [:find [?name ?age] :where …]"
                      find))))
          :else [:relation find])
        names (when (or named strs syms)
                (when (#{:scalar :collection} form)
                  (fail (str ":keys, :strs and :syms name the positions of a row, so they go with rows "
                             "or with the tuple form. The " (name form) " form gives a value, not a row")
                        query))
                (names-of named strs syms elements query))]
    {:find elements
     :shape (cond-> {:form form} names (assoc :names names))}))

(defn as-map
  "A row as a map. The names are distinct, so a short row goes straight
   into the array that an array map keeps."
  [names row]
  (let [n (count names)]
    (if (< 8 n)
      (zipmap names row)
      (let [pairs (js/Array. (* 2 n))]
        (dotimes [i n]
          (aset pairs (* 2 i) (nth names i))
          (aset pairs (inc (* 2 i)) (nth row i)))
        (PersistentArrayMap. nil n pairs nil)))))

(defn- firsts
  "The first value of each row, as a vector."
  [rows]
  (if (instance? PersistentHashSet rows)
    ;; The map inside a set walks its nodes without making a sequence.
    (persistent! (reduce-kv (fn [out row _] (conj! out (nth row 0)))
                            (transient []) (.-hash-map rows)))
    (into [] (map #(nth % 0)) rows)))

(defn blank
  "What a form gives for no rows. Rows in an order are a vector."
  [{:keys [form]} ordered?]
  (case form
    :relation (if ordered? [] #{})
    :collection []
    nil))

(defn of-row
  "One row as the scalar or the tuple form shows it."
  [{:keys [form names]} row]
  (cond
    (= :scalar form) (nth row 0)
    names (as-map names row)
    :else row))

(defn fresh
  "The value of a fresh query, from its rows. Rows in an order are a
   vector: rows as maps and a collection keep the order, and the scalar
   and the tuple form show the first row."
  [{:keys [form names] :as shape} rows ordered?]
  (case form
    :relation (into (if ordered? [] #{}) (map #(as-map names %)) rows)
    :collection (firsts rows)
    (when-some [row (first rows)] (of-row shape row))))

(defn- filled
  "The row that a plan with pulled columns shows for a row of IDs: each
   pulled position holds the map that the plan keeps for its entity."
  [plan base]
  (let [els (get-in plan [:projection :els])]
    (reduce-kv (fn [row i {:keys [pos]}]
                 (assoc row pos (get (:maps (nth els i)) (nth base pos))))
               base (:pulls plan))))

(defn- another
  "Choose the row that the scalar or the tuple form shows, once the row
   shown is no longer among the rows. A row of plain values that changed
   is another row, so any row will do. A row with a pulled map is one
   entity's, and an edit to the entity replaces the map: the plan is
   anchored on the row of IDs behind it, and shows the row that those
   IDs give now for as long as they are in the result."
  [plan shape rows]
  (if (:pulls plan)
    (let [bases (get-in plan [:base :result])
          was (:shown-base plan)
          base (if (and (some? was) (contains? bases was)) was (first bases))
          row (when (some? base) (filled plan base))]
      (assoc plan :shown-base base :shown-row row :shown (when (some? row) (of-row shape row))))
    (let [row (first rows)]
      (assoc plan :shown-row row :shown (when (some? row) (of-row shape row))))))

(defn- along
  "The maps of rows in an order, from the maps of the rows before them:
   was holds those rows and maps the map of each, at the same place. Both
   vectors of rows are in the order and a row that stays is the object it
   was, so one pass pairs them. A row at its place keeps its map. A row
   that is not at its place entered, or the row at that place left, which
   delta says. So a change costs a map for each row that entered and a
   pass over the rest, and no row is hashed or looked up."
  [names was maps rows delta]
  (let [n (count was)
        m (count rows)]
    (loop [i 0 j 0 out (transient [])]
      (if (== j m)
        (persistent! out)
        (let [row (-nth rows j)]
          (cond
            (and (< i n) (identical? row (-nth was i))) (recur (inc i) (inc j) (conj! out (-nth maps i)))
            (or (== i n) (pos? (get delta row 0))) (recur i (inc j) (conj! out (as-map names row)))
            :else (recur (inc i) j out)))))))

(defn present
  "Bring the value that a plan shows in line with its rows. delta is the
   rows that entered and left since the value was last made, or nil when
   that is not known.

   Rows that did not change give the plan back as it is, so the value
   keeps its identity. A collection is made again from the rows, and each
   value in it is the one the row holds. Rows as maps follow the delta,
   so a map that stays is the same object. The scalar and the tuple form
   show one row, and keep showing it for as long as it is among the rows:
   which row they show is otherwise not defined, and a subscription must
   not flip between rows on a change that touched neither. A row with a
   pulled map stays on its entity while the entity is in the result.

   Rows in an order are a vector, and the value follows it: the maps and
   the values of a collection stand in the order of their rows, and the
   scalar and the tuple form show the first row. A row that stays in the
   vector keeps its map."
  [plan delta]
  (let [rows (get-in plan [:projection :result])
        was (:shown-of plan)]
    (if (identical? rows was)
      plan
      (let [{:keys [form names] :as shape} (:shape plan)
            ordered? (some? (:ordered plan))
            plan (assoc plan :shown-of rows)]
        (case form
          :relation
          (assoc plan :shown
                 (cond
                   (or (nil? was) (nil? delta)) (fresh shape rows ordered?)
                   ordered? (along names was (:shown plan) rows delta)
                   :else (reduce-kv (fn [maps row w]
                                      (if (pos? w) (conj maps (as-map names row)) (disj maps (as-map names row))))
                                    (:shown plan) delta)))
          :collection (assoc plan :shown (firsts rows))
          (if ordered?
            ;; Rows in an order say which of them is first.
            (assoc plan :shown (when-some [row (first rows)] (of-row shape row)))
            (let [row (:shown-row plan)]
              (if (and (some? row) (contains? rows row))
                plan
                (another plan shape rows)))))))))

(defn carry
  "Take the value that an earlier plan of the same query showed into a
   plan built anew, where it still stands: the same rows show the same
   value, and one row that is still there is still the row shown. A row
   with a pulled map is found by its row of IDs, and shows the map that
   the new plan pulled unless that map is equal to the one shown. Rows in
   an order show their first row, so only the same rows carry a value."
  [old plan]
  (let [rows (get-in plan [:projection :result])
        shape (:shape plan)
        row (:shown-row old)
        base (:shown-base old)]
    (cond
      (nil? (:shape old)) plan
      (identical? rows (:shown-of old))
      (assoc plan :shown-of rows :shown (:shown old) :shown-row row :shown-base base)
      (not (#{:scalar :tuple} (:form shape))) plan
      (nil? (:pulls plan))
      (if (and (some? row) (contains? rows row))
        (assoc plan :shown (:shown old) :shown-row row)
        plan)
      (and (some? base) (contains? (get-in plan [:base :result]) base))
      (let [now (filled plan base)]
        (assoc plan :shown-base base :shown-row now
               ;; Equality descends a map on the call stack, so maps too
               ;; deep to compare count as a new value.
               :shown (if (try (= now row) (catch :default _ false))
                        (:shown old)
                        (of-row shape now))))
      :else plan)))
