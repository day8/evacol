(ns evacol.pulled
  "A pulled column: (pull ?e pattern) in :find. The query finds rows of
   entity IDs. This stage replaces each ID by its map, and keeps the maps
   of a view current from the facts that a transaction changed."
  (:refer-clojure :exclude [compile])
  (:require [evacol.facts :as facts]
            [evacol.pull :as pull]))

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
                           (let [{:keys [forward reverse all? nested?]} (pull/sources db attrs)]
                             (vswap! specs conj
                                     {:pos i :variable v :attrs attrs
                                      :forward forward :reverse reverse :flat? (not nested?)
                                      ;; Whether an entity has any fact at all decides if a
                                      ;; reverse reference shows, so such a pattern depends on
                                      ;; every attribute, as * does.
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

(defn- ascending
  "The IDs of a JavaScript Set as a plain array in ascending order. A typed
   array sorts numbers without a comparison function."
  [ids]
  (js/Array.from (.sort (js/Uint32Array.from ids))))

(defn- pull-all
  "A JavaScript Map from each ID of a Set to its map, pulled in one batch."
  [db attrs ids]
  (let [ids (ascending ids)
        pulled (pull/each db attrs ids)
        found (js/Map.)]
    (dotimes [i (alength ids)] (.set found (aget ids i) (aget pulled i)))
    found))

(defn fill
  "The rows of a fresh query with each pulled position replaced by the map
   of its entity. Each entity is pulled once, in one batch for each element."
  [db pulls rows]
  (if (zero? (count rows))
    rows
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
            lone? (and (== n 1) (== 1 (count (aget all 0))))]
        (loop [i 0 out (transient #{})]
          (if (== i (alength all))
            (persistent! out)
            (let [row (aget all i)]
              (recur (inc i)
                     (conj! out (if lone?
                                  [(.get (aget maps 0) (nth row 0))]
                                  (loop [j 0 row row]
                                    (if (== j n)
                                      row
                                      (let [pos (aget positions j)]
                                        (recur (inc j) (assoc row pos (.get (aget maps j) (nth row pos)))))))))))))))))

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
   read v."
  [db {:keys [forward reverse wake-all? flat?]} maps readers changes want]
  (let [schema (:schema db)
        hit (fn [x]
              (if flat?
                (when (some? (get maps x)) (.add want x))
                (each-held (get readers x) #(.add want %))))]
    (reduce-kv (fn [_ a delta]
                 (let [forward? (if wake-all? (contains? schema a) (contains? forward a))
                       back? (contains? reverse a)]
                   (when (or forward? back?)
                     (reduce-kv (fn [_ fact _]
                                  (when forward? (hit (nth fact 0)))
                                  (when back? (hit (nth fact 1)))
                                  nil)
                                nil delta))
                   nil))
               nil changes)))

(defn- shown [positions maps base]
  (let [n (alength positions)]
    (loop [i 0 row base]
      (if (== i n)
        row
        (let [pos (aget positions i)]
          (recur (inc i) (assoc row pos (get (aget maps i) (nth base pos)))))))))

(defn- same-array? [a b]
  (and (== (alength a) (alength b))
       (loop [i 0] (or (== i (alength a)) (and (== (aget a i) (aget b i)) (recur (inc i)))))))

(defn advance
  "Carry a change of the rows of IDs, and of the facts, into the rows of
   maps. Return the next state and the rows that entered and left.

   A row that leaves takes its row of maps with it. An entity whose pull
   read a changed fact is pulled again, with the entities that the rows
   entering bring, and each row that shows a map which changed leaves and
   enters. A map equal to the one before is dropped for the one before, so
   a row that it stands in keeps its identity. An entity that no row shows
   any more is forgotten last. With every? each entity is pulled again, for
   a change that no transaction reports."
  [db pulls stage base-delta changes every?]
  (let [n (count pulls)
        before (:els stage)
        gone (array)
        added (array)
        _ (reduce-kv (fn [_ base w] (.push (if (neg? w) gone added) base) nil) nil base-delta)
        ;; The entities to pull again, for each element.
        wants (into-array
               (map (fn [spec el]
                      (let [want (js/Set.)]
                        (cond
                          every? (reduce-kv (fn [_ r _] (.add want r) nil) nil (:maps el))
                          (pos? (count changes)) (touch! db spec (:maps el) (:readers el) changes want))
                        want))
                    pulls before))]
    (if (and (zero? (alength gone)) (zero? (alength added))
             (not (some #(pos? (.-size %)) wants)))
      ;; No row moved and no pull read a changed fact.
      [stage {}]
      (let [positions (into-array (map :pos pulls))
            was (into-array (map :maps before))
            maps (into-array (map #(transient (:maps %)) before))
            rows (into-array (map #(transient (:rows %)) before))
            readers (into-array (map #(transient (:readers %)) before))
            dirty (volatile! (pos? (+ (alength gone) (alength added))))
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
            (leave (shown positions was base))
            (dotimes [i n]
              (aset rows i (unlink (aget rows i) (nth base (aget positions i)) base)))))
        ;; Pull the entities that read a change, and those that are new.
        (dotimes [i n]
          (let [{:keys [attrs flat?] :as spec} (nth pulls i)
                pos (aget positions i)
                want (aget wants i)]
            (dotimes [a (alength added)]
              (let [r (root spec (nth (aget added a) pos))]
                (when (nil? (get (aget maps i) r)) (.add want r))))
            (when (pos? (.-size want))
              (let [ids (ascending want)
                    pulled (pull/each db attrs ids)]
                (dotimes [x (alength ids)]
                  (let [r (aget ids x)
                        old (get (aget maps i) r)
                        new (aget pulled x)]
                    ;; Equal maps have equal hashes, and a map keeps its hash.
                    (when-not (and (some? old) (== (hash old) (hash new)) (= old new))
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
                          (leave (shown positions was base))
                          (enter (shown positions maps base))))
        ;; Rows that entered.
        (dotimes [a (alength added)]
          (let [base (aget added a)]
            (enter (shown positions maps base))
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
           (persistent! @delta)]
          [stage {}])))))
