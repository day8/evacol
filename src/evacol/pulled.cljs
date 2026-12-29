(ns evacol.pulled
  "A pulled column: (pull ?e pattern) in :find. The query finds rows of
   entity IDs. This stage replaces each ID by its map, and keeps the maps
   of a view current from the facts that a transaction changed."
  (:refer-clojure :exclude [compile])
  (:require [evacol.facts :as facts]
            [evacol.pull :as pull]
            [evacol.shape :as shape]))

(defn element? [term]
  (and (seq? term) (= 'pull (first term))))

(defn present?
  "Whether :find holds a pull element. Every query asks, so it builds nothing."
  [find]
  (reduce (fn [_ term] (if (element? term) (reduced true) false)) false find))

(defn- fail [reason form]
  (throw (ex-info reason {:form form})))

(defn compile
  "Read the pull elements of :find. Return the terms that the query itself
   finds, where each element is the variable it pulls, and a description
   of each element. A pattern is a vector, or an :in variable given one."
  [db seed find]
  (let [specs (volatile! [])
        terms (into []
                    (map-indexed
                     (fn [i term]
                       (if (element? term)
                         (let [[v given] (case (count term)
                                           3 (rest term)
                                           4 (when (= '$ (second term)) (drop 2 term))
                                           nil)
                               attrs (if (contains? seed given) (get seed given) given)]
                           (when-not (and (symbol? v) (= "?" (.charAt (name v) 0)))
                             (fail "Expected (pull ?entity pattern) in :find" term))
                           (when-not (vector? attrs)
                             (fail "A pull pattern is a vector, or an :in variable that is given one" term))
                           (let [{:keys [forward reverse all? nested? recursive?]} (pull/sources db attrs)]
                             (vswap! specs conj
                                     {:pos i :variable v :attrs attrs
                                      :forward forward :reverse reverse :flat? (not nested?)
                                      :all? all? :recursive? recursive?
                                      ;; Whether an entity has any fact at all decides if a
                                      ;; reverse reference shows, so such a pattern is woken
                                      ;; by every attribute, as * is.
                                      :wake-all? (or all? (pos? (count reverse)))}))
                           v)
                         term)))
                    find)]
    {:find terms :pulls @specs}))

(defn attach
  "Mark a plan as having pulled columns. It wakes for the attributes that
   the patterns read, beside those that the clauses read."
  [db plan pulls]
  (let [needs (into (:deps plan) (mapcat #(concat (:forward %) (:reverse %))) pulls)]
    (-> plan
        (assoc :pulls pulls :needs needs
               :deps (if (some :wake-all? pulls) (into needs (keys (:schema db))) needs)))))

(defn- root
  "The entity ID in a pulled position of a row."
  [spec x]
  (when-not (facts/id? x)
    (throw (ex-info "A pulled variable must be bound to entity IDs"
                    {:variable (:variable spec) :value x})))
  x)

(defn- roots
  "A function of a row that refuses it when a pulled position holds
   anything but an entity ID."
  [pulls]
  (let [specs (into-array pulls)]
    (fn [row]
      (dotimes [i (alength specs)]
        (let [spec (aget specs i)]
          (root spec (nth row (:pos spec))))))))

;; Rows in an order are pulled only inside their window. The rule that a
;; pulled variable holds entity IDs is a rule of the query, so every row
;; that the query finds is held to it, in the window or not. A row is
;; tested for its type and not pulled.

(defn check
  "Refuse the rows of a fresh query when a pulled position of any row
   holds anything but an entity ID."
  [pulls rows]
  (let [refuse (roots pulls)]
    (if (instance? PersistentHashSet rows)
      (reduce-kv (fn [_ row _] (refuse row)) nil (.-hash-map rows))
      (reduce (fn [_ row] (refuse row)) nil rows))))

(defn check-entering
  "Refuse a change of rows when a pulled position of a row that enters
   holds anything but an entity ID. delta maps each row to 1 when it
   enters and to -1 when it leaves."
  [pulls delta]
  (let [refuse (roots pulls)]
    (reduce-kv (fn [_ row w] (when (pos? w) (refuse row))) nil delta)))

(defn- guarded
  "Run f, which puts pulled maps in rows. A set hashes its rows and
   compares them, and both descend a map on the call stack, so a map that
   a recursive pattern nested some thousands deep fails there. Say which
   pattern it was, in place of the engine's own error. A view hashes each
   map of such a pattern as it enters, whatever the number of its rows."
  [pulls f]
  (if-some [spec (some #(when (:recursive? %) %) pulls)]
    (try
      (f)
      (catch :default error
        (if (and (not (instance? ExceptionInfo error))
                 (re-find #"(?i)call stack|recursion" (str (.-message error))))
          (throw (ex-info (str "A pulled map nests too deep for a row, which is hashed and compared. "
                               "Give the recursion a depth, as in {:leader 100}, or read the entity "
                               "with d/pull. Pattern: " (pr-str (:attrs spec)))
                          {:variable (:variable spec) :pattern (:attrs spec)} error))
          (throw error))))
    (f)))

(defn- pull-all
  "A JavaScript Map from each ID of a Set to its map, pulled in one batch."
  [db attrs ids]
  (let [ids (pull/ascending (js/Array.from ids))
        pulled (pull/each db attrs ids)
        found (js/Map.)]
    (dotimes [i (alength ids)] (.set found (aget ids i) (aget pulled i)))
    found))

(defn- shown
  "A row of IDs with each pulled position replaced by its map. find gives
   the map of an ID for the element at an index."
  [positions find base]
  (let [n (alength positions)]
    (loop [i 0 row base]
      (if (== i n)
        row
        (let [pos (aget positions i)]
          (recur (inc i) (assoc row pos (find i (nth base pos)))))))))

(defn fill
  "The rows of a fresh query with each pulled position replaced by the map
   of its entity. Each entity is pulled once, in one batch for each element.
   finish, when given, makes of each row what the result is to hold. The
   rows go into a set, or into the collection given as to: a vector takes
   them in the order they are in, which is how a window is filled."
  ([db pulls rows] (fill db pulls rows nil #{}))
  ([db pulls rows finish] (fill db pulls rows finish #{}))
  ([db pulls rows finish to]
  (if (zero? (count rows))
    to
    (guarded
     pulls
     (fn []
       (let [n (count pulls)
             positions (into-array (map :pos pulls))
             wanted (into-array (map (fn [_] (js/Set.)) pulls))
             all (array)]
         (reduce (fn [_ row]
                   (.push all row)
                   (dotimes [i n]
                     (.add (aget wanted i) (root (nth pulls i) (nth row (aget positions i))))))
                 nil rows)
         (let [maps (into-array (map-indexed (fn [i spec] (pull-all db (:attrs spec) (aget wanted i))) pulls))
               find (fn [i id] (.get (aget maps i) id))
               lone? (and (== n 1) (== 1 (count (aget all 0))))]
           (loop [i 0 out (transient to)]
             (if (== i (alength all))
               (persistent! out)
               (let [row (aget all i)]
                 (recur (inc i)
                        (conj! out (let [row (if lone?
                                               [(.get (aget maps 0) (nth row 0))]
                                               (shown positions find row))]
                                     (if (nil? finish) row (finish row)))))))))))))))

(defn- one
  "A row of IDs with each pulled position replaced by its map, pulled for
   this row alone."
  [db pulls row]
  (reduce (fn [row {:keys [pos attrs] :as spec}]
            (assoc row pos (aget (pull/each db attrs (array (root spec (nth row pos)))) 0)))
          row pulls))

(defn shaped
  "The value of a fresh query whose form is not plain rows, from its rows
   of IDs. A collection of maps is read off the distinct IDs, and a single
   row is filled alone. Neither builds a set of maps, so no map is hashed
   or compared, and a map may nest as deep as d/pull allows. Rows as maps
   are a set, as plain rows are."
  [db pulls {:keys [form names] :as kind} rows]
  (case form
    :collection (let [spec (nth pulls 0)
                      ids (js/Set.)]
                  (reduce (fn [_ row] (.add ids (root spec (nth row 0))) nil) nil rows)
                  (vec (pull/each db (:attrs spec) (pull/ascending (js/Array.from ids)))))
    :relation (fill db pulls rows #(shape/as-map names %))
    (when-some [row (first rows)]
      (shape/of-row kind (one db pulls row)))))

;; What a view keeps for one element. maps holds the map of each entity
;; that some row pulls, and rows the rows that show it. For a pattern that
;; reads other entities, readers leads from each entity that a pull read
;; to the pulled entities whose maps read it. The entities that one pull
;; read are those inside its map. An entry of rows or readers is the one
;; thing it holds, or a set of them.
(def ^:private blank {:maps {} :rows {} :readers {}})

(defn start
  "The state of the stage before any row."
  [pulls]
  {:result #{} :els (mapv (constantly blank) pulls)})

(defn- link
  "Add x to what a transient index holds under k."
  [index k x]
  (let [held (get index k)]
    (assoc! index k (cond
                      (nil? held) x
                      (set? held) (conj held x)
                      (= held x) held
                      :else #{held x}))))

(defn- unlink
  "Take x from what a transient index holds under k."
  [index k x]
  (let [held (get index k)]
    (cond
      (set? held) (let [left (disj held x)]
                    (assoc! index k (if (== 1 (count left)) (first left) left)))
      (= held x) (dissoc! index k)
      :else index)))

(defn- each-held [held f]
  (cond
    (nil? held) nil
    (set? held) (reduce (fn [_ x] (f x) nil) nil held)
    :else (f held)))

(defn- entities
  "The ID of every map inside a pulled map, as an array: the entity and
   each entity that its pattern reached. A map that several others share
   is visited once, and a long chain uses no call stack."
  [m]
  (let [ids (js/Set.)
        visited (js/Set.)
        stack (array m)]
    (loop []
      (when (pos? (alength stack))
        (let [x (.pop stack)]
          (cond
            (map? x) (when-not (.has visited x)
                       (.add visited x)
                       (when-some [id (get x :db/id)] (.add ids id))
                       (reduce-kv (fn [_ _ v] (when (or (map? v) (set? v)) (.push stack v)) nil) nil x))
            (set? x) (reduce (fn [_ v] (when (map? v) (.push stack v)) nil) nil x)))
        (recur)))
    (js/Array.from ids)))

(defn- touch!
  "Add to want the entities whose pull read a fact that this transaction
   changed. A changed fact [e v] of a forward attribute is read by the
   pulls that read e, and one of a reverse attribute by the pulls that
   read v.

   A pattern with a reverse reference reads one thing more of an entity:
   whether it has any fact at all, since only an entity that has one
   shows the entities that refer to it. So for such a pattern a fact of
   an attribute that it does not name counts as read when its entity came
   into existence or went out of it in this transaction. The entity is
   looked for among those read before the two databases are asked."
  [before db {:keys [forward reverse all? wake-all? flat?]} maps readers changes want]
  (let [schema (:schema db)
        read (if flat? maps readers)
        hit (fn [x]
              (if flat?
                (when (some? (get maps x)) (.add want x))
                (each-held (get readers x) #(.add want %))))
        turned? (fn [e]
                  (and (some? (get read e))
                       (or (nil? before) (not= (pull/has-facts? before e) (pull/has-facts? db e)))))]
    (reduce-kv (fn [_ a delta]
                 (let [forward? (if all? (contains? schema a) (contains? forward a))
                       back? (contains? reverse a)
                       existence? (and wake-all? (not forward?) (contains? schema a))]
                   (when (or forward? back? existence?)
                     (reduce-kv (fn [_ fact _]
                                  (let [e (nth fact 0)]
                                    (when (or forward? (and existence? (turned? e))) (hit e)))
                                  (when back? (hit (nth fact 1)))
                                  nil)
                                nil delta))
                   nil))
               nil changes)))

(defn- same-array? [a b]
  (and (== (alength a) (alength b))
       (loop [i 0] (or (== i (alength a)) (and (== (aget a i) (aget b i)) (recur (inc i)))))))

(defn- carry
  "Move the rows and pull the entities that advance found. Return the next
   state, the rows that entered and left, and how many entities were pulled."
  [db pulls stage gone added wants]
  (let [n (count pulls)
        before (:els stage)
        positions (into-array (map :pos pulls))
        was (into-array (map :maps before))
        maps (into-array (map #(transient (:maps %)) before))
        rows (into-array (map #(transient (:rows %)) before))
        readers (into-array (map #(transient (:readers %)) before))
        prior (fn [i id] (get (aget was i) id))
        current (fn [i id] (get (aget maps i) id))
        dirty (volatile! (pos? (+ (alength gone) (alength added))))
        pulled (volatile! 0)
        result (volatile! (transient (:result stage)))
        delta (volatile! (transient {}))
        leave (fn [row] (vswap! result disj! row) (vswap! delta assoc! row -1))
        enter (fn [row] (vswap! result conj! row) (vswap! delta assoc! row 1))
        moved (js/Set.)
        forget (fn [i r m]
                 (let [had (entities m)]
                   (dotimes [y (alength had)]
                     (aset readers i (unlink (aget readers i) (aget had y) r)))))]
    ;; Rows that left. Their entities stay until the end, so a row that
    ;; replaces one of them in this transaction finds the map still there.
    (dotimes [g (alength gone)]
      (let [base (aget gone g)]
        (leave (shown positions prior base))
        (dotimes [i n]
          (aset rows i (unlink (aget rows i) (nth base (aget positions i)) base)))))
    ;; Pull the entities that read a change, and those that are new.
    (dotimes [i n]
      (let [{:keys [attrs flat? recursive?] :as spec} (nth pulls i)
            pos (aget positions i)
            want (aget wants i)
            entering (js/Set.)]
        (dotimes [a (alength added)]
          (.add entering (root spec (nth (aget added a) pos))))
        ;; An entity whose last row left, and which no row brings back, is
        ;; forgotten below. It is not pulled once more for that.
        (when (pos? (alength gone))
          (.forEach want (fn [r]
                           (when (and (nil? (get (aget rows i) r)) (not (.has entering r)))
                             (.delete want r)))))
        (.forEach entering (fn [r] (when (nil? (get (aget maps i) r)) (.add want r))))
        (when (pos? (.-size want))
          (let [ids (pull/ascending (js/Array.from want))
                found (pull/each db attrs ids)]
            (vswap! pulled + (alength ids))
            (dotimes [x (alength ids)]
              (let [r (aget ids x)
                    old (get (aget maps i) r)
                    new (aget found x)
                    ;; A set of eight rows or fewer compares its rows and
                    ;; hashes none, so it would take a map that a recursive
                    ;; pattern nested too deep to hash, and every later
                    ;; transaction that read the map would fail on it. Such
                    ;; a map is hashed as it enters, where the failure is
                    ;; named, and a view holds no map that it cannot hash.
                    known (when (or recursive? (some? old)) (hash new))]
                ;; Equal maps have equal hashes, and a map keeps its hash.
                (when-not (and (some? old) (== (hash old) known) (= old new))
                  (vreset! dirty true)
                  (aset maps i (assoc! (aget maps i) r new))
                  (when (some? old)
                    (each-held (get (aget rows i) r) #(.add moved %)))
                  (when-not flat?
                    (let [seen (entities new)]
                      (when-not (and (some? old) (same-array? (entities old) seen))
                        (when (some? old) (forget i r old))
                        (dotimes [y (alength seen)]
                          (aset readers i (link (aget readers i) (aget seen y) r)))))))))))))
    ;; Rows that stay and show a map that changed.
    (.forEach moved (fn [base]
                      (leave (shown positions prior base))
                      (enter (shown positions current base))))
    ;; Rows that entered.
    (dotimes [a (alength added)]
      (let [base (aget added a)]
        (enter (shown positions current base))
        (dotimes [i n]
          (aset rows i (link (aget rows i) (nth base (aget positions i)) base)))))
    ;; Entities that no row shows any more.
    (dotimes [g (alength gone)]
      (let [base (aget gone g)]
        (dotimes [i n]
          (let [r (nth base (aget positions i))
                m (get (aget maps i) r)]
            (when (and (some? m) (nil? (get (aget rows i) r)))
              (when-not (:flat? (nth pulls i)) (forget i r m))
              (aset maps i (dissoc! (aget maps i) r)))))))
    (if @dirty
      [(assoc stage
              :result (persistent! @result)
              :els (mapv (fn [i] {:maps (persistent! (aget maps i)) :rows (persistent! (aget rows i))
                                  :readers (persistent! (aget readers i))})
                         (range n)))
       (persistent! @delta)
       @pulled
       (pos? (.-size moved))]
      [stage {} @pulled false])))

(defn advance
  "Carry a change of the rows of IDs, and of the facts, into the rows of
   maps. Return the next state, the rows that entered and left, the
   number of entities that were pulled, and whether a row that stays shows
   a map that changed. before is the database that the changes were made
   to.

   A row that leaves takes its row of maps with it. An entity whose pull
   read a changed fact is pulled again, with the entities that the rows
   entering bring, and each row that shows a map which changed leaves and
   enters. A map equal to the one before is dropped for the one before, so
   a row that it stands in keeps its identity. An entity that no row shows
   any more is forgotten last. With every? each entity is pulled again, for
   a change that no transaction reports."
  [before db pulls stage base-delta changes every?]
  (let [gone (array)
        added (array)
        _ (reduce-kv (fn [_ base w] (.push (if (neg? w) gone added) base) nil) nil base-delta)
        ;; The entities to pull again, for each element.
        wants (into-array
               (map (fn [spec el]
                      (let [want (js/Set.)]
                        (cond
                          every? (reduce-kv (fn [_ r _] (.add want r) nil) nil (:maps el))
                          (pos? (count changes)) (touch! before db spec (:maps el) (:readers el) changes want))
                        want))
                    pulls (:els stage)))]
    (if (and (zero? (alength gone)) (zero? (alength added))
             (not (some #(pos? (.-size %)) wants)))
      ;; No row moved and no pull read a changed fact.
      [stage {} 0 false]
      (guarded pulls #(carry db pulls stage gone added wants)))))

(defn window
  "Carry a change of a window into its rows of maps. bases is the window
   as rows of IDs in order, and entered the rows that entered and left it.
   The stage holds what advance keeps for those rows, and the window twice:
   as the rows of IDs that it last saw, and as rows of maps, each at the
   place of its row of IDs. Return the next stage, the rows of maps that
   entered and left, and the number of entities that were pulled.

   Both windows are in order and a row of IDs that stays is the object it
   was, so one pass pairs them. A row at its place keeps its row of maps,
   unless a map in it changed. A row that is not at its place entered, or
   the row at that place left, which entered says. So a window in which a
   row enters costs that row and a pass over the rest, and no row is
   hashed or looked up. With every? each entity is pulled again, as for
   advance."
  [before db pulls stage bases entered changes every?]
  (guarded
   pulls
   (fn []
     (let [stage (or stage {:pulled (start pulls) :bases [] :result []})
           [pulled out read moved?] (advance before db pulls (:pulled stage) entered changes every?)]
       (if (zero? (count out))
         [(if (and (identical? pulled (:pulled stage)) (identical? bases (:bases stage)))
            stage
            (assoc stage :pulled pulled :bases bases))
          out read]
         (let [was (:bases stage)
               held (:result stage)
               n (count was)
               m (count bases)
               positions (into-array (map :pos pulls))
               maps (into-array (map :maps (:els pulled)))
               find (fn [i id] (get (aget maps i) id))
               result (loop [i 0 j 0 result (transient [])]
                        (if (== j m)
                          (persistent! result)
                          (let [base (-nth bases j)]
                            (cond
                              (and (< i n) (identical? base (-nth was i)))
                              (let [old (-nth held i)]
                                ;; A row of maps that changed is in out, as one that left.
                                (recur (inc i) (inc j)
                                       (conj! result (if (and moved? (contains? out old))
                                                       (shown positions find base)
                                                       old))))
                              (or (== i n) (pos? (get entered base 0)))
                              (recur i (inc j) (conj! result (shown positions find base)))
                              :else (recur (inc i) j result)))))]
           [{:pulled pulled :bases bases :result result} out read]))))))
