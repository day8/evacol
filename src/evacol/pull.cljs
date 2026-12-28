(ns evacol.pull
  "Read entities as maps. A flat pattern reads columns. A nested pattern
   also follows references."
  (:require [evacol.facts :as facts]
            [evacol.storage :as storage]))

(defn- backwards
  "The attribute that an entry such as :_manager reads from value to
   entity, or nil. A declared attribute of that very name is read as itself."
  [db x]
  (when (and (keyword? x) (not (contains? (:tables db) x)) (= "_" (subs (name x) 0 1)))
    (let [a (keyword (namespace x) (subs (name x) 1))]
      (when (contains? (:tables db) a) a))))

(defn- check-reference [db x]
  (let [a (or (backwards db x) x)]
    (facts/table db a)
    (when-not (= :ref (get-in db [:schema a :type]))
      (throw (ex-info (if (= a x)
                        "A nested pull needs a reference attribute"
                        "A reverse pull needs a reference attribute")
                      {:attribute a})))))

(defn- check-pattern
  "Throw unless every entry of a pattern can be read, at every depth."
  [db attrs]
  (when-not (vector? attrs)
    (throw (ex-info "Pull expects an attribute vector" {:attrs attrs})))
  (run! (fn [x]
          (cond
            (or (= :db/id x) (= '* x)) nil
            (map? x)
            (reduce-kv (fn [_ k sub]
                         (check-reference db k)
                         (cond
                           (vector? sub) (check-pattern db sub)
                           (or (= '... sub) (and (js/Number.isInteger sub) (pos? sub))) nil
                           :else (throw (ex-info "A map in a pull needs a pattern, ... or a depth"
                                                 {:attribute k :pattern sub}))))
                       nil x)
            (backwards db x) (check-reference db x)
            :else (facts/table db x)))
        attrs))

(defn- nested
  "One entity under a checked pattern, or nil for an entity with no facts.
   Recursion applies the same pattern again. seen holds the entities it has
   been applied to on the way here, and limits the levels left to each key
   that gave a depth."
  [db attrs e seen limits]
  (when-some [present (get (:directory db) e)]
    (let [seen (conj seen e)
          schema (:schema db)
          tables (:tables db)
          many? #(:many? (get schema %))
          value (fn [a]
                  (if (many? a)
                    (storage/lookup (get tables a) e)
                    (storage/lookup-one (get tables a) e)))
          ;; Every entity that refers to this one through a, as a set.
          referrers (fn [k]
                      (when-some [a (backwards db k)]
                        (seq (storage/seek-value (get tables a) e))))
          ;; A reference always names its target. The map of a target that
          ;; is not expanded holds that ID and nothing else: a target with
          ;; no facts, one already on this path, or one past the depth.
          child (fn [k sub id]
                  (let [left (get limits k sub)]
                    (or (cond
                          (vector? sub) (nested db sub id #{} {})
                          (or (contains? seen id) (= 0 left)) nil
                          :else (nested db attrs id seen
                                        (if (number? left) (assoc limits k (dec left)) limits)))
                        {:db/id id})))
          plain (reduce (fn [m a]
                          (if (and (keyword? a) (contains? present a))
                            (assoc m a (value a))
                            m))
                        {:db/id e}
                        (if (some #(= '* %) attrs) present attrs))]
      (reduce (fn [m x]
                (cond
                  (map? x)
                  (reduce-kv (fn [m k sub]
                               (cond
                                 (contains? present k)
                                 (assoc m k (if (many? k)
                                              (into #{} (map #(child k sub %)) (value k))
                                              (child k sub (value k))))
                                 (referrers k)
                                 (assoc m k (into #{} (map #(child k sub %)) (referrers k)))
                                 :else m))
                             m x)
                  (referrers x) (assoc m x (set (referrers x)))
                  :else m))
              plain attrs))))

(defn pull [db attrs e]
  (facts/check-id e)
  (when-not (vector? attrs)
    (throw (ex-info "Pull expects an attribute vector" {:attrs attrs})))
  (let [present (get (:directory db) e)
        all? (= '[*] attrs)
        schema (:schema db)
        tables (:tables db)
        ;; The directory already names exactly the attributes of this entity.
        ;; Explicit requests must still check unknown names, even on a miss.
        ;; An entry that is not an attribute ends the flat read. No result
        ;; is the table map itself, so that map can stand for the ending.
        m (reduce
           (fn [m a]
             (if (= a :db/id)
               m
               (if-some [t (get tables a)]
                 (if (or all? (contains? present a))
                   (assoc m a (if (:many? (get schema a))
                                (storage/lookup t e)
                                (storage/lookup-one t e)))
                   m)
                 (reduced tables))))
           (when present {:db/id e}) (if all? present attrs))]
    (if (identical? m tables)
      (do (check-pattern db attrs)
          (nested db attrs e #{} {}))
      m)))

(defn- pulled
  "Build one pull-many row at its final size, or nil for an unknown entity."
  [dir known e fields cols i]
  (let [nf (alength fields)
        found (loop [f 0 c 0]
                (if (== f nf) c
                    (recur (inc f) (if (nil? (aget cols f i)) c (inc c)))))]
    ;; A value proves the entity exists. Only an empty row needs the
    ;; directory, unless a scattered request has already read it.
    (when (or (pos? found) (if known (aget known i) (contains? dir e)))
      (let [kvs (js/Array. (* 2 (inc found)))]
        (aset kvs 0 :db/id)
        (aset kvs 1 e)
        (loop [f 0 j 2]
          (when (< f nf)
            (let [v (aget cols f i)]
              (recur (inc f)
                     (if (nil? v) j
                         (do (aset kvs j (aget fields f))
                             (aset kvs (inc j) v)
                             (+ j 2)))))))
        ;; The same map types as assoc. A wide row needs a hash map.
        (if (< found (.-HASHMAP-THRESHOLD PersistentArrayMap))
          (PersistentArrayMap. nil (inc found) kvs nil)
          (.fromArray PersistentHashMap kvs true))))))

(defn- flat-many [db attrs all? ids]
  (let [fields (when-not all? (to-array (disj (set attrs) :db/id)))
        ids (to-array ids)
        n (alength ids)]
    (cond
      (zero? n) []
      all? (mapv #(pull db attrs %) ids)
      :else
      (let [ordered? (loop [i 0 prev 0 ordered? true]
                       (if (== i n) ordered?
                           (let [e (aget ids i)]
                             (facts/check-id e)
                             (recur (inc i) e (and ordered? (<= prev e))))))
            ;; Avoid sorting a small scattered request or walking thousands
            ;; of intervening blocks for distant, already ordered IDs.
            points? (and (< n 128)
                         (or (not ordered?) (> (- (aget ids (dec n)) (aget ids 0)) (* 512 n))))
            order (when-not (or ordered? points?)
                    (let [order (js/Uint32Array. n)]
                      (dotimes [i n] (aset order i i))
                      (.sort order (fn [i j] (- (aget ids i) (aget ids j))))))
            dir (:directory db)
            ;; An unknown entity in a scattered request costs no lookups.
            known (when points? (.map ids #(contains? dir %)))
            ;; One array of values per attribute, in request order. A hole
            ;; reads as nil. Rows are built once all their values are known.
            cols (.map fields
                       (fn [a]
                         (let [t (get (:tables db) a) many? (get-in db [:schema a :many?])
                               col (js/Array. n)]
                           (if points?
                             (dotimes [i n]
                               (when (aget known i)
                                 (let [e (aget ids i)
                                       v (if many? (storage/lookup t e) (storage/lookup-one t e))]
                                   (when (if many? (seq v) (some? v)) (aset col i v)))))
                             (storage/gather! t many? ids order col))
                           col)))
            rows (js/Array. n)]
        (dotimes [i n] (aset rows i (pulled dir known (aget ids i) fields cols i)))
        (vec rows)))))

(defn pull-many [db attrs ids]
  (when-not (vector? attrs)
    (throw (ex-info "Pull expects an attribute vector" {:attrs attrs})))
  (let [all? (= attrs '[*])
        tables (:tables db)]
    (if (or all? (every? #(or (= :db/id %) (contains? tables %)) attrs))
      (flat-many db attrs all? ids)
      (do (check-pattern db attrs)
          (mapv #(do (facts/check-id %) (nested db attrs % #{} {})) ids)))))
