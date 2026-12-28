(ns evacol.facts
  "Resolve an ordered transaction against its parent, then publish net changes."
  (:require [clojure.set :as set]
            [evacol.storage :as storage]
            [evacol.directory :as directory]))

(defn- id? [x]
  (and (js/Number.isInteger x) (<= 1 x 4294967295)))

(defn immutable? [x]
  (cond
    (or (keyword? x) (string? x) (boolean? x) (symbol? x) (uuid? x)
        (js/Number.isFinite x)) true
    (map? x) (and (not (record? x)) (every? immutable? (keys x)) (every? immutable? (vals x)))
    (or (vector? x) (list? x) (set? x)) (every? immutable? x)
    :else false))

(def ^:private valid
  {:int #(and (js/Number.isInteger %) (<= -2147483648 % 2147483647))
   :long #(js/Number.isSafeInteger %)
   :double #(js/Number.isFinite %)
   :ref id? :keyword keyword? :string string? :boolean boolean? :any immutable?})

(defn check-id [e]
  (when-not (id? e)
    (throw (ex-info "Entity IDs must be positive uint32 integers" {:id e}))))

(defn check-value [spec a v]
  (when-not ((valid (:type spec)) v)
    (throw (ex-info "Value does not match the attribute type"
                    {:attribute a :type (:type spec) :value v}))))

(defn add-attribute [db a spec]
  (when-not (and (keyword? a) (not= :db/id a) (not (contains? (:schema db) a))
                 (not (contains? (:plans db) a)))
    (throw (ex-info "Invalid or duplicate attribute" {:attribute a})))
  (when-not (and (map? spec) (contains? valid (:type spec))
                 (every? #{:type :many? :index? :unique? :block-size} (keys spec))
                 (every? #(boolean? (get spec % false)) [:many? :index? :unique?]))
    (throw (ex-info "Invalid attribute specification" {:attribute a :spec spec})))
  (let [spec (cond-> spec
               (or (:unique? spec) (= :ref (:type spec))) (assoc :index? true))]
    (-> db
        (assoc-in [:schema a] spec)
        (assoc-in [:tables a] (storage/empty-table spec)))))

(defn table [db a]
  (or (get-in db [:tables a])
      (throw (ex-info "Unknown attribute" {:attribute a}))))

(defn- check-base [db a]
  (when (contains? (:derived db) a)
    (throw (ex-info "Derived attributes are read-only" {:attribute a})))
  (or (get-in db [:schema a])
      (throw (ex-info "Unknown attribute" {:attribute a}))))

;; The new entities of one transaction. top is the highest ID that an added
;; fact has named, as its entity or as a reference, and starts at the mark
;; of the parent. named holds the key of each new entity in order of first
;; appearance, as an entity or in a reference, with whether a fact has been
;; added for it. A temporary ID is its own key. A map with no ID gets a key
;; that no caller can write, a negative half. refs? says that a reference
;; still holds a temporary ID.
(deftype Alloc [^:mutable top ^:mutable named ^:mutable autos ^:mutable refs?])

(defn- temp? [x]
  (and (js/Number.isSafeInteger x) (neg? x)))

(defn- new! [^Alloc alloc k]
  (let [named (or (.-named alloc) (set! (.-named alloc) (js/Map.)))]
    (when-not (.has named k) (.set named k false))
    k))

(defn- entity
  "The key that an addition is staged under: a real ID as it is, or the
   key of a new entity. Only a map may leave the ID out."
  [^Alloc alloc e map?]
  (cond
    (id? e) e
    (temp? e) (new! alloc e)
    (and map? (nil? e)) (let [n (.-autos alloc)]
                          (set! (.-autos alloc) (inc n))
                          (new! alloc (- -0.5 n)))
    :else (throw (ex-info "Entity IDs must be positive uint32 integers" {:id e}))))

(defn- existing
  "An ID that a retraction may name. A new entity has nothing to retract."
  [e]
  (when (temp? e)
    (throw (ex-info "A temporary ID cannot be retracted" {:id e})))
  (check-id e)
  e)

(defn- note!
  "Check the value of one added fact and record what the fact means for
   allocation. A temporary ID is a value only of a reference."
  [^Alloc alloc spec a e v]
  (let [ok? (valid (:type spec))
        ref? (identical? ok? id?)]
    (when-not (ok? v)
      (if (and ref? (temp? v))
        (do (set! (.-refs? alloc) true) (new! alloc v))
        (throw (ex-info "Value does not match the attribute type"
                        {:attribute a :type (:type spec) :value v}))))
    (if (neg? e)
      (.set (.-named alloc) e true)
      (when (> e (.-top alloc)) (set! (.-top alloc) e)))
    (when (and ref? (> v (.-top alloc))) (set! (.-top alloc) v))))

(defn- lacking [k row]
  (ex-info "A new entity needs at least one fact"
           (cond row {:entity row} (js/Number.isInteger k) {:tempid k} :else {})))

(defn- settle
  "Give each new entity the next free ID, in order of first appearance.
   Return a map from its key to that ID, or nil when there is none."
  [^Alloc alloc]
  (when-some [named (.-named alloc)]
    (let [real (js/Map.)]
      (.forEach named
                (fn [fact? k]
                  (when-not fact? (throw (lacking k nil)))
                  (let [id (inc (.-top alloc))]
                    (when (> id 4294967295)
                      (throw (ex-info "No entity IDs are left" {:max-id (.-top alloc)})))
                    (set! (.-top alloc) id)
                    (.set real k id))))
      real)))

(defn- real-id
  "The ID behind a reference."
  [real v]
  (if (neg? v) (.get real v) v))

(defn- values-at [db pending a e]
  (or (get-in pending [:cells e a])
      (if (neg? e) #{} (storage/lookup (table db a) e))))

(defn- edit [db alloc pending op e a v]
  (let [spec (check-base db a)]
    (if (= op :db/add)
      (do
        (note! alloc spec a e v)
        (cond-> (assoc-in pending [:cells e a]
                          (if (:many? spec) (conj (values-at db pending a e) v) #{v}))
          (= :ref (:type spec)) (update-in [:inbound v] (fnil conj #{}) [e a])))
      (do
        (when (and (temp? v) (= :ref (:type spec)))
          (throw (ex-info "A temporary ID cannot be retracted" {:id v})))
        (check-value spec a v)
        (assoc-in pending [:cells e a] (disj (values-at db pending a e) v))))))

(defn- entity-map [^Alloc alloc spec-of pending row add]
  (let [e (entity alloc (:db/id row) true)
        out (reduce-kv
             (fn [acc a value]
               (cond
                 (= :db/id a) acc
                 (:many? (spec-of a))
                 (do
                   (when-not (or (vector? value) (set? value) (list? value))
                     (throw (ex-info "Many-valued map entries require a collection" {:attribute a})))
                   (reduce #(add %1 e a %2) acc value))
                 :else (add acc e a value)))
             pending row)]
    ;; A map with no ID is the only place its entity can get a fact.
    (when (and (neg? e) (not (js/Number.isInteger e)) (not (.get (.-named alloc) e)))
      (throw (lacking e row)))
    out))

(defn- retract-entity [db alloc pending e]
  (existing e)
  ;; Include both incoming edges in the old indexes and changes earlier in this batch.
  (let [out (remove (:derived db) (get-in db [:directory e]))
        fields (concat out (keys (get-in pending [:cells e])))
        initial (assoc-in pending [:cells e] (zipmap fields (repeat #{})))
        with-incoming (reduce-kv
                       (fn [p a spec]
                         (if (and (= :ref (:type spec)) (not (contains? (:derived db) a)))
                           (storage/reduce-matches
                            (table db a) '= e (fn [p id _] (edit db alloc p :db/retract id a e)) p)
                           p)) initial (:schema db))]
    (reduce (fn [p [id a]] (edit db alloc p :db/retract id a e))
            with-incoming (get-in pending [:inbound e]))))

(defn- apply-op [db alloc pending form]
  (cond
    (map? form) (entity-map alloc #(check-base db %) pending form #(edit db alloc %1 :db/add %2 %3 %4))
    (vector? form)
    (let [[op e a v] form]
      (cond
        (and (= 4 (count form)) (= :db/add op)) (edit db alloc pending op (entity alloc e false) a v)
        (and (= 4 (count form)) (= :db/retract op)) (edit db alloc pending op (existing e) a v)
        (and (= 3 (count form)) (= :db/retract op))
        (do (existing e) (check-base db a) (assoc-in pending [:cells e a] #{}))
        (and (= 2 (count form)) (= :db/retractEntity op)) (retract-entity db alloc pending e)
        :else (throw (ex-info "Invalid transaction operation" {:op form}))))
    :else (throw (ex-info "Expected a vector operation or entity map" {:op form}))))

(defn- check-unique [spec a t v]
  (when (and (:unique? spec) (> (storage/seek-count t v) 1))
    (throw (ex-info "Unique value already in use" {:attribute a :value v}))))

(defn- addition? [form]
  (or (map? form)
      (and (vector? form) (= 4 (count form)) (= :db/add (nth form 0)))))

(defn- load-column [directory needed? ^Alloc alloc real [db changes] a cells]
  (let [spec (get-in db [:schema a])
        refs? (and (.-refs? alloc) (= :ref (:type spec)))
        ;; All entities acquire attributes in the same order. Adding a to
        ;; a shared set therefore produces a single new set for the group.
        empty-fields #{}
        extended (js/Map.)
        rows (array)]
    (.forEach cells
              (fn [v e]
                ;; A new entity was staged under its key.
                (let [e (if (neg? e) (.get real e) e)]
                  (directory/extend-page! directory e empty-fields extended a)
                  (if (:many? spec)
                    (run! #(.push rows [e (if refs? (real-id real %) %)]) v)
                    (.push rows [e (if refs? (real-id real v) v)])))))
    (let [t (storage/load-table (table db a) rows)]
      (when (:unique? spec)
        (dotimes [i (alength rows)] (check-unique spec a t (second (aget rows i)))))
      ;; Reuse the final pairs while they are still available. An observed
      ;; parent needs a full handoff. Named plans need only their sources.
      [(assoc-in db [:tables a] t)
       (if (and needed? (needed? a))
         (assoc changes a (persistent! (reduce #(assoc! %1 %2 1) (transient {}) rows)))
         changes)])))

(defn- field-sets [directory]
  ;; Keys are canonical by construction. Only live sets and their entity
  ;; counts survive the loader. The JS identity map is private scratch.
  (let [counts (js/Map.)]
    (reduce-kv (fn [_ _ fields] (.set counts fields (inc (or (.get counts fields) 0))))
               nil directory)
    (let [sets (volatile! {})]
      (.forEach counts (fn [n fields] (vswap! sets assoc fields [fields n])))
      @sets)))

(defn- stage-additions
  "Allocate only for attributes that occur in this batch. All scratch maps
   are private to this call."
  [db tx needed?]
  (let [specs (js/Map.)
        alloc (Alloc. (:max-id db) nil 0 false)
        ;; Check each attribute once per batch. Only a keyword is remembered,
        ;; so any other key fails in check-base as before.
        spec-of (fn [a]
                  (if (keyword? a)
                    (or (.get specs (.-fqn ^Keyword a))
                        (let [spec (check-base db a)]
                          (.set specs (.-fqn ^Keyword a) spec)
                          spec))
                    (check-base db a)))
        add (fn [columns e a v]
              (let [spec (spec-of a)
                    existing (get columns a)
                    cells (or existing (js/Map.))]
                (note! alloc spec a e v)
                ;; Numeric IDs have JS map equality. Values, including :any,
                ;; use ClojureScript equality for cardinality-many membership.
                (.set cells e (if (:many? spec) (conj (or (.get cells e) #{}) v) v))
                (if existing columns (assoc columns a cells))))
        staged (reduce (fn [cols form]
                         (if (map? form)
                           (entity-map alloc spec-of cols form add)
                           (let [[_ e a v] form] (add cols (entity alloc e false) a v))))
                       {} tx)
        real (settle alloc)]
    (if (empty? staged)
      [db {}]
      (let [directory (js/Map.)
            [loaded changes] (reduce-kv #(load-column directory needed? alloc real %1 %2 %3)
                                        [db {}] staged)
            by-id (directory/finish directory)]
        [(assoc loaded :directory by-id :field-sets (field-sets by-id) :max-id (.-top alloc))
         changes]))))

(defn load-initial
  "Pack additions into an empty database. Return the database and just the
   changes needed by readers, or nil to use the ordered editor."
  [db tx observed?]
  (when (every? addition? tx)
    (stage-additions db tx (cond observed? (constantly true)
                                 (seq (:plans db)) (into #{} (mapcat :deps) (vals (:plans db)))))))

(defn- resolve-cells
  "Move the cells of each new entity to its real ID and put real IDs in
   the references that hold a temporary one."
  [db ^Alloc alloc real cells]
  (let [schema (:schema db)
        refs? (.-refs? alloc)]
    (reduce-kv
     (fn [out e fields]
       (let [fields (if refs?
                      (reduce-kv (fn [m a after]
                                   (if (and (= :ref (get-in schema [a :type])) (some neg? after))
                                     (assoc m a (into #{} (map #(real-id real %)) after))
                                     m))
                                 fields fields)
                      fields)]
         (if (neg? e)
           ;; A later operation of the transaction can have taken away
           ;; every fact that an earlier one gave the entity.
           (if (some seq (vals fields))
             (assoc out (.get real e) fields)
             (throw (lacking e nil)))
           (assoc out e fields))))
     {} cells)))

(defn- reported [real]
  (let [out (volatile! {})]
    (when real
      (.forEach real (fn [id k] (when (js/Number.isInteger k) (vswap! out assoc k id)))))
    @out))

(defn raise
  "The database with its allocation mark at top or above."
  [db top]
  (if (> top (:max-id db)) (assoc db :max-id top) db))

(defn transaction
  "The net changes of an ordered transaction, the highest ID it used and
   the real ID of each temporary ID."
  [db tx]
  (when-not (sequential? tx)
    (throw (ex-info "Expected a sequence of operations" {})))
  (let [alloc (Alloc. (:max-id db) nil 0 false)
        staged (:cells (reduce #(apply-op db alloc %1 %2) {:cells {}} tx))
        real (settle alloc)
        cells (if real (resolve-cells db alloc real staged) staged)]
    [(reduce-kv
      (fn [d e fields]
        (reduce-kv
         (fn [d a after]
           (if (get-in db [:schema a :many?])
             (let [before (storage/lookup (table db a) e)]
               (if (= before after)
                 d
                 (let [changes (reduce #(assoc %1 [e %2] -1) (get d a {}) (set/difference before after))]
                   (assoc d a (reduce #(assoc %1 [e %2] 1) changes (set/difference after before))))))
             (let [before (storage/lookup-one (table db a) e)
                   v (first after)]
               (if (= before v)
                 d
                 (assoc d a (cond-> (get d a {})
                              (some? before) (assoc [e before] -1)
                              (some? v) (assoc [e v] 1)))))))
         d fields))
      {} cells)
     (.-top alloc)
     (reported real)]))

(defn- install-fields [db edits]
  ;; Only publish the final field set of each entity. Removing five fields
  ;; from one entity must not rewrite its directory page five times.
  (if (zero? (.-size edits))
    db
    (let [pool (volatile! (:field-sets db)) dir (:directory db)]
      (.forEach edits
                (fn [fields e]
                  (when-let [old (get dir e)]
                    (let [n (second (get @pool old))]
                      (if (== n 1) (vswap! pool dissoc old)
                          (vswap! pool assoc old [old (dec n)]))))
                  (if (empty? fields)
                    (.set edits e nil)
                    (let [[shared n] (or (get @pool fields) [fields 0])]
                      (.set edits e shared)
                      (vswap! pool assoc shared [shared (inc n)])))))
      (assoc db :directory (directory/patch dir edits) :field-sets @pool))))

(defn remove-field [db a ids]
  (let [edits (js/Map.)]
    (run! #(.set edits % (disj (get (:directory db) %) a)) ids)
    (install-fields db edits)))

(defn- stage-column [edits db a changes]
  (if (empty? changes)
    db
    (let [spec (get-in db [:schema a])
          derived? (contains? (:derived db) a)
          ;; A derived fact can name an entity that has no stored fact. The
          ;; mark covers it too, so that no new entity is given its ID.
          top (if derived?
                (reduce-kv (fn [top [e v] w]
                             (if (pos? w)
                               (do (check-id e)
                                   (check-value spec a v)
                                   (max top e))
                               top))
                           0 changes)
                0)
          t (storage/apply-delta (table db a) changes)
          many? (:many? spec)
          dir (:directory db)
          touched (reduce-kv
                   (fn [m [e v] w]
                     (when (and (:unique? spec) (pos? w)) (check-unique spec a t v))
                     (assoc m e (or (pos? w) (get m e false))))
                   {} changes)]
      (reduce-kv
       (fn [_ e added?]
         (when (and derived? (not many?) added? (> (count (storage/lookup t e)) 1))
           (throw (ex-info "Derived attribute produced multiple values" {:attribute a :id e})))
         (let [fields (or (.get edits e) (get dir e) #{})]
           (if added?
             (when-not (contains? fields a) (.set edits e (conj fields a)))
             (when (or (not many?) (empty? (storage/lookup t e)))
               (.set edits e (disj fields a))))))
       nil touched)
      (raise (assoc-in db [:tables a] t) top))))

(defn publish
  "Commit all base columns together. Publish derived columns individually
   in dependency order so downstream readers see a complete snapshot."
  ([db delta]
   (let [edits (js/Map.)]
     (install-fields (reduce-kv #(stage-column edits %1 %2 %3) db delta) edits)))
  ([db a changes]
   (let [edits (js/Map.)]
     (install-fields (stage-column edits db a changes) edits))))
