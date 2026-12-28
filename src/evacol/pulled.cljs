(ns evacol.pulled
  "A pulled column: (pull ?e pattern) in :find. The query finds rows of
   entity IDs. This stage replaces each ID by its map, and keeps the maps
   of a view current from the facts that a transaction changed."
  (:refer-clojure :exclude [compile])
  (:require [evacol.facts :as facts]
            [evacol.pull :as pull]))

(defn element? [term]
  (and (seq? term) (= 'pull (first term))))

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

(defn- ascending [ids]
  (.sort ids (fn [a b] (- a b))))

(defn fill
  "The rows of a fresh query with each pulled position replaced by the map
   of its entity. Each entity is pulled once, in one batch for each element."
  [db pulls rows]
  (if (zero? (count rows))
    rows
    (let [maps (mapv (fn [{:keys [pos attrs] :as spec}]
                       (let [seen (js/Set.)]
                         (reduce (fn [_ row] (.add seen (root spec (nth row pos))) nil) nil rows)
                         (let [ids (ascending (js/Array.from seen))
                               pulled (pull/each db attrs ids)
                               found (js/Map.)]
                           (dotimes [i (alength ids)] (.set found (aget ids i) (aget pulled i)))
                           found)))
                     pulls)
          n (count pulls)]
      (persistent!
       (reduce (fn [out row]
                 (conj! out (loop [i 0 row row]
                              (if (== i n)
                                row
                                (let [pos (:pos (nth pulls i))]
                                  (recur (inc i) (assoc row pos (.get (nth maps i) (nth row pos)))))))))
               (transient #{}) rows)))))

;; What a view keeps for one element. maps holds the map of each entity
;; that some row pulls, and rows the rows that pull it. For a pattern that
;; reads other entities, reads holds the entities each pull read, and
;; readers the same relation from the entity read to the pulls that read it.
(def ^:private blank {:maps {} :rows {} :reads {} :readers {}})

(defn start
  "The state of the stage before any row. out leads from a row of IDs to
   the row of maps that the view shows for it."
  [pulls]
  {:result #{} :out {} :els (mapv (constantly blank) pulls)})

(defn- touched
  "The entities whose pull read a fact that this transaction changed. A
   changed fact [e v] of a forward attribute is read by the pulls that
   read e, and one of a reverse attribute by the pulls that read v."
  [db {:keys [forward reverse wake-all? flat?]} {:keys [maps readers]} changes]
  (let [schema (:schema db)
        hit (fn [acc x]
              (if flat?
                (if (contains? maps x) (conj! acc x) acc)
                (if-some [roots (get readers x)] (reduce conj! acc roots) acc)))]
    (persistent!
     (reduce-kv (fn [acc a delta]
                  (let [forward? (if wake-all? (contains? schema a) (contains? forward a))
                        back? (contains? reverse a)]
                    (if (or forward? back?)
                      (reduce-kv (fn [acc fact _]
                                   (cond-> acc
                                     forward? (hit (nth fact 0))
                                     back? (hit (nth fact 1))))
                                 acc delta)
                      acc)))
                (transient #{}) changes))))

(defn- same-array? [a b]
  (and (some? a) (== (alength a) (alength b))
       (loop [i 0] (or (== i (alength a)) (and (== (aget a i) (aget b i)) (recur (inc i)))))))

(defn- forget [readers reads r]
  (areduce reads i m readers
           (let [x (aget reads i)
                 left (disj (get m x) r)]
             (if (zero? (count left)) (dissoc m x) (assoc m x left)))))

(defn- note [readers reads r]
  (areduce reads i m readers
           (let [x (aget reads i)]
             (assoc m x (conj (get m x #{}) r)))))

(defn- reread
  "Pull the wanted entities of one element again, in one batch. Return the
   element and the rows whose map is no longer what the view shows. A map
   equal to the one before is dropped for the one before, so that a row
   it stands in keeps its identity."
  [db {:keys [attrs flat?]} el want moved]
  (let [ids (ascending (to-array want))
        pulled (pull/each db attrs ids)]
    (loop [i 0 maps (:maps el) reads (:reads el) readers (:readers el) moved moved]
      (if (== i (alength ids))
        [(assoc el :maps maps :reads reads :readers readers) moved]
        (let [r (aget ids i)
              before (get maps r)
              after (aget pulled i)
              same? (and (some? before) (= before after))
              seen (when-not flat? (pull/reads db attrs r))
              had (when-not flat? (get reads r))
              unmoved? (or flat? (same-array? had seen))]
          (recur (inc i)
                 (if same? maps (assoc maps r after))
                 (if unmoved? reads (assoc reads r seen))
                 (if unmoved? readers (note (if had (forget readers had r) readers) seen r))
                 (if (or same? (nil? before)) moved (into moved (get (:rows el) r)))))))))

(defn- shown [pulls els base]
  (let [n (count pulls)]
    (loop [i 0 row base]
      (if (== i n)
        row
        (let [pos (:pos (nth pulls i))]
          (recur (inc i) (assoc row pos (get (:maps (nth els i)) (nth base pos)))))))))

(defn advance
  "Carry a change of the rows of IDs, and of the facts, into the rows of
   maps. Return the next state and the rows that entered and left.

   A row that leaves takes its row of maps with it. An entity whose pull
   read a changed fact is pulled again, with the entities that the rows
   entering bring, and each row whose map changed leaves and enters. An
   entity that no row pulls any more is forgotten last, so that a row which
   is replaced in one transaction keeps the map of its entity. With every?
   each entity is pulled again, for a change that no transaction reports."
  [db pulls stage base-delta changes every?]
  (let [n (count pulls)
        positions (mapv :pos pulls)
        gone (into [] (keep (fn [[base w]] (when (neg? w) base))) base-delta)
        added (into [] (keep (fn [[base w]] (when (pos? w) base))) base-delta)
        ;; Rows that left.
        [result out els delta]
        (reduce (fn [[result out els delta] base]
                  (let [row (get out base)]
                    [(disj result row) (dissoc out base)
                     (reduce (fn [els i]
                               (update-in els [i :rows (nth base (nth positions i))] disj base))
                             els (range n))
                     (assoc delta row -1)]))
                [(:result stage) (:out stage) (:els stage) {}] gone)
        ;; Entities to pull: those that read a change, and those that are new.
        [els moved]
        (reduce (fn [[els moved] i]
                  (let [spec (nth pulls i)
                        el (nth els i)
                        maps (:maps el)
                        stale (cond
                                every? (set (keys maps))
                                (zero? (count changes)) #{}
                                :else (touched db spec el changes))
                        want (reduce (fn [want base]
                                       (let [r (root spec (nth base (:pos spec)))]
                                         (if (contains? maps r) want (conj want r))))
                                     stale added)]
                    (if (zero? (count want))
                      [els moved]
                      (let [[el moved] (reread db spec el want moved)]
                        [(assoc els i el) moved]))))
                [els #{}] (range n))
        ;; Rows that stay and show a new map.
        [result out delta]
        (reduce (fn [[result out delta :as acc] base]
                  (if-some [before (get out base)]
                    (let [after (shown pulls els base)]
                      [(-> result (disj before) (conj after)) (assoc out base after)
                       (-> delta (assoc before -1) (assoc after 1))])
                    acc))
                [result out delta] moved)
        ;; Rows that entered.
        [result out els delta]
        (reduce (fn [[result out els delta] base]
                  (let [row (shown pulls els base)]
                    [(conj result row) (assoc out base row)
                     (reduce (fn [els i]
                               (update-in els [i :rows (nth base (nth positions i))] (fnil conj #{}) base))
                             els (range n))
                     (assoc delta row 1)]))
                [result out els delta] added)
        ;; Entities that no row pulls any more.
        els (reduce (fn [els base]
                      (reduce (fn [els i]
                                (let [r (nth base (nth positions i))
                                      el (nth els i)]
                                  (if (and (contains? (:rows el) r) (zero? (count (get (:rows el) r))))
                                    (let [had (get (:reads el) r)]
                                      (assoc els i (cond-> (-> el (update :rows dissoc r) (update :maps dissoc r))
                                                     had (-> (update :reads dissoc r)
                                                             (update :readers forget had r)))))
                                    els)))
                              els (range n)))
                    els gone)]
    (if (and (zero? (count delta)) (identical? els (:els stage)))
      [stage {}]
      [(assoc stage :result result :out out :els els) delta])))
