(ns evacol.core
  "Immutable columnar EAV databases and incrementally maintained views."
  (:refer-clojure :exclude [derive])
  (:require [evacol.reachability :as reach]
            [evacol.facts :as facts]
            [evacol.flow :as flow]
            [evacol.ordered :as ordered]
            [evacol.pull :as pull]
            [evacol.query :as query]
            [evacol.storage :as storage]
            [evacol.transition :as transition]))

(defn empty-db
  "Create a snapshot. Each keyword in schema declares one typed EV table."
  [schema]
  (when-not (map? schema)
    (throw (ex-info "Schema must be a map" {})))
  ;; Keep the fixed set of fields in comparison order. A changed column
  ;; usually differs at a block token, before a directory or join is walked.
  ;; :max-id is the allocation mark: the highest entity ID this database or
  ;; any ancestor of it has used. A new entity gets the next one.
  (reduce-kv facts/add-attribute
             (array-map :tables {} :schema {} :order [] :directory {} :field-sets {}
                        :plans {} :derived #{} :views {} :arrangements {} :max-id 0)
             schema))

(defn entid
  "The ID that names an entity: an ID as it is, or the ID of the entity
   that a lookup ref such as [:email \"bob@x.com\"] names, which is nil when
   no entity has that value. The attribute of a lookup ref must be unique."
  [db id]
  (if (vector? id)
    (facts/lookup db id)
    (do (facts/check-id id) id)))

(defn pull
  "Return the requested attributes of an entity or nil for a missing entity.
   The entity is named by its ID or by a lookup ref.
   Use * for every attribute. Many-valued fields are sets. A map such as
   {:manager [:name]} replaces a reference with the entity it names.
   :_manager reads the reference backwards. In a map, ... or a depth in
   place of the inner pattern repeats the pattern along the reference."
  [db attrs id]
  (pull/pull db attrs id))

(defn pull-many
  "Return one pull result per ID or lookup ref in caller order, including
   repeated IDs and nil for each missing entity. Explicit fields can be
   read in batches."
  [db attrs ids]
  (pull/pull-many db attrs ids))

(defn datoms
  "Sequence of [entity value] pairs for an attribute in entity order."
  [db attr]
  (storage/entries (facts/table db attr)))

;; What d/q keeps of a query it has compiled, as an array: the schema, a
;; plan to bind to the inputs of a call, the position of the rules among
;; the inputs, the rules, the inputs of the last call and the plan for
;; them, and the query. The inputs of a call are kept only when none of
;; them is a collection, and the plan to bind is then the plan that was
;; compiled, and otherwise that plan without the values of its inputs. A
;; plan holds no database state. Off named views it is a function of the
;; form, the inputs and the schema alone.
;;
;; A query object finds what is kept for it in `compiled`, and a query
;; that is built anew for each call finds it by value in `recent`, under
;; its hash. `recent` holds what it holds for as long as it holds it, so
;; it has a bound. A plan that is found by value moves to the newest
;; place, and at the bound the oldest place goes: a plan that was found
;; longest ago, or a query that was compiled once and not seen since.
(defonce ^:private compiled (js/WeakMap.))
(defonce ^:private recent (js/Map.))
(def ^:private most 256)

(defn- form-hash
  "A hash of a query for `recent`. It reads vectors, lists, maps, sets
   and scalars, and nothing that may have no end. Forms that are equal
   hash alike, so a list and a vector with the same items do, and
   same-form? tells them apart. The hashes of the items are combined and
   not added up, since a whole number is its own hash, and two queries
   that differ in two numbers would often add up to the same."
  [x]
  (cond
    ;; Most items of a query are symbols and keywords, which keep their hash.
    (or (symbol? x) (keyword? x)) (-hash x)
    (vector? x) (let [n (count x)]
                  (loop [i 0 h 1]
                    (if (< i n) (recur (inc i) (hash-combine h (form-hash (nth x i)))) h)))
    (instance? List x) (loop [xs x h 1]
                         (if (nil? xs) h (recur (next xs) (hash-combine h (form-hash (first xs))))))
    (or (string? x) (number? x) (boolean? x)) (hash x)
    ;; The entries of a map and the items of a set come in any order.
    (map? x) (reduce-kv (fn [h k v] (bit-or (+ h (hash-combine (form-hash k) (form-hash v))) 0)) 1 x)
    (set? x) (reduce (fn [h y] (bit-or (+ h (hash-combine 2 (form-hash y))) 0)) 2 x)
    (uuid? x) (hash x)
    :else 0))

(defn- same-form?
  "Whether b is the form a in every item and in every type: a vector for
   a vector, a list for a list, a symbol for a symbol. `=` will not do. A
   list equals a vector with the same items, and the query that holds
   one where the other belongs is refused. a is a form that was kept, so
   it is immutable, and b is read only as far as a goes. A sorted map or
   set in b is the same as nothing, since it throws when it is asked
   for a key that it cannot compare with its own."
  [a b]
  (cond
    (js/Object.is a b) true
    (or (symbol? a) (keyword? a)) (= a b)
    (vector? a) (and (vector? b)
                     (let [n (count a)]
                       (and (== n (count b))
                            (loop [i 0]
                              (or (== i n) (and (same-form? (nth a i) (nth b i)) (recur (inc i))))))))
    (instance? List a) (and (instance? List b) (== (count a) (count b))
                            (loop [xs a ys b]
                              (or (nil? xs)
                                  (and (same-form? (first xs) (first ys)) (recur (next xs) (next ys))))))
    (map? a) (and (map? b) (not (record? b)) (not (sorted? b)) (== (count a) (count b))
                  (reduce-kv (fn [_ k v]
                               (let [found (find b k)]
                                 (or (and found (same-form? k (key found)) (same-form? v (val found)))
                                     (reduced false))))
                             true a))
    (set? a) (and (set? b) (not (sorted? b)) (== (count a) (count b))
                  (reduce (fn [_ x]
                            (let [y (get b x b)]
                              (or (and (not (identical? y b)) (same-form? x y)) (reduced false))))
                          true a))
    (uuid? a) (= a b)
    :else false))

(defn- plain?
  "Whether no input is a collection, the rules at position at aside. Only
   such inputs are kept and compared with those of the next call, since
   an unchecked lazy sequence can equal a checked vector."
  [inputs at]
  (loop [xs (seq inputs) i 0]
    (cond
      (nil? xs) true
      (and (not (== i at)) (coll? (first xs))) false
      :else (recur (next xs) (inc i)))))

(defn- plan-for [db query inputs]
  (let [schema (:schema db)
        held (.get compiled query)
        h (when (and (nil? held) (vector? query)) (form-hash query))
        hit (or held
                (when-some [found (when (some? h) (.get recent h))]
                  (when (and (array? found) (same-form? (aget found 6) query))
                    ;; What is found goes to the newest place, so that what
                    ;; leaves at the bound is what was used longest ago.
                    (.delete recent h)
                    (.set recent h found)
                    (.set compiled query found)
                    found)))
        at (when hit (aget hit 2))]
    (or (when (and hit (identical? schema (aget hit 0))
                   ;; The calls to rules were replaced by the clauses of these rules.
                   (or (nil? at) (same-form? (aget hit 3) (nth inputs at nil))))
          (if (and (aget hit 5) (= (aget hit 4) inputs))
            (aget hit 5)
            (when-some [plan (query/rebind db (aget hit 1) inputs)]
              (when (plain? inputs at)
                (aset hit 4 inputs)
                (aset hit 5 plan))
              plan)))
        (let [plan (query/compile-query db query inputs)
              at (:rules plan)
              rules (when at (nth inputs at))]
          ;; Keep only a form that was immutable as given, and rules that
          ;; were, which leaves them as the plan's own copy. A source in
          ;; the schema is the same column wherever the schema is.
          (when (and (:rebind plan)
                     (identical? query (:query plan))
                     (or (nil? at) (identical? rules (nth (:inputs plan) at)))
                     (every? #(contains? schema %) (:deps plan)))
            ;; A plan for inputs that are no collections holds nothing that
            ;; a caller could miss, and is kept as it is.
            (let [plain (plain? inputs at)
                  entry (array schema (if plain plan (query/unbound plan)) at rules
                               (when plain inputs) (when plain plan) query)
                  h (if (nil? h) (form-hash query) h)]
              (.set compiled query entry)
              ;; A query takes a place in `recent` when it is compiled, and
              ;; its plan takes that place when it is compiled again. So a
              ;; query that is built once, with a value in its text that no
              ;; other call has, leaves no plan behind.
              (if (.has recent h)
                (.set recent h entry)
                (do (when (<= most (.-size recent))
                      (.delete recent (.-value (.next (.keys recent)))))
                    (.set recent h true)))))
          plan))))

(defn q
  "Run a fresh Datalog query. Returns a set of rows, or what the form of
   :find asks for: a vector of values for [:find [?x ...]], one row or nil
   for [:find [?x ?y]], one value or nil for [:find ?x .]. With :keys,
   :strs or :syms a row is a map. With :order-by, :limit or :offset the
   rows, the maps or the values come as a vector in order."
  [query db & inputs]
  (query/batch db (plan-for db query inputs)))

(defn view
  "Read a materialised view: its rows, or the value that the form of its
   :find asks for. Its identity survives net-zero result changes."
  [db k]
  (let [views (:views db)
        rows (get views k)
        marked (meta views)]
    (cond
      (nil? rows) (throw (ex-info "Unknown view" {:view k}))
      ;; The map of views names those in a form in its metadata, so a
      ;; database with none of them pays one test for nil here.
      (nil? marked) rows
      (contains? (:shaped marked) k) (:shown (get (:plans db) k))
      :else rows)))

(defn- mark-shaped
  "Record in the metadata of the map of views whether view k shows a form
   other than its rows. assoc and dissoc on that map keep the metadata."
  [db k shaped?]
  (update db :views
          (fn [views]
            (let [names (:shaped (meta views) #{})
                  names (if shaped? (conj names k) (disj names k))]
              (with-meta views (when (seq names) {:shaped names}))))))

(defn- check-name [db k]
  (when (or (not (keyword? k)) (= k :db/id)
            (contains? (:schema db) k) (contains? (:plans db) k))
    (throw (ex-info "Invalid or duplicate view name" {:name k}))))

(defn- pulled? [db k]
  (some? (get-in db [:plans k :pulls])))

(defn- reread
  "Pull again for each view whose pattern reads every attribute, after a
   derived attribute arrived or went. No transaction reports that change."
  [db deps]
  (if-not (pulled? db (peek (:order db)))
    db
    (reduce (fn [db k]
              (let [plan (get-in db [:plans k])]
                (if (some :wake-all? (:pulls plan))
                  (let [[plan] (flow/refresh db (update plan :deps deps))]
                    (-> db (assoc-in [:plans k] plan)
                        (assoc-in [:views k] (get-in plan [:projection :result]))))
                  db)))
            db (:order db))))

(defn- install [db k spec plan tuples]
  (let [db (if spec
             (do
               (when (:shape plan)
                 (throw (ex-info (str "A derived attribute is made of [entity value] rows. Write :find "
                                      "?entity ?value, with no collection, tuple or scalar form and no "
                                      ":keys, :strs or :syms")
                                 {:view k})))
               (when-not (= 2 (:width plan))
                 (throw (ex-info "Derived attributes require [entity value] results" {:view k})))
               (when (:pulls plan)
                 (throw (ex-info "A derived attribute cannot hold a pulled map" {:view k})))
               (when (:ordered plan)
                 (throw (ex-info "A derived attribute cannot have an order, a limit or an offset" {:view k})))
               ;; A pattern that a view holds would change what it reads.
               (when-some [a (pull/backwards (:tables db) k)]
                 (throw (ex-info "A derived attribute cannot have the name of a reverse reference"
                                 {:attribute k :reference a})))
               (-> db (facts/add-attribute k spec)
                   (update :derived conj k)
                   (facts/publish k (zipmap tuples (repeat 1)))
                   (reread #(conj % k))))
             db)]
    (-> (if (:shape plan) (mark-shaped db k true) db)
        (assoc-in [:plans k] plan)
        (assoc-in [:views k] tuples)
        ;; A view with a pulled column reads the database after every other
        ;; view has published, and no view reads it, so those views stay last.
        (update :order (fn [order]
                         (if (or (:pulls plan) (not (pulled? db (peek order))))
                           (conj order k)
                           (let [i (count (take-while #(not (pulled? db %)) order))]
                             (into (conj (subvec order 0 i) k) (subvec order i)))))))))

(defn- register [db k spec query inputs]
  (check-name db k)
  (let [[prepared loaded] (flow/prepare db query inputs)]
    ;; The plan holds its own copy of a collection, tuple or relation input.
    (install prepared k spec (assoc loaded :inputs (or (:inputs loaded) (vec inputs)) :advance flow/advance)
             (get-in loaded [:projection :result]))))

(defn materialise
  "Attach a named query. Previously registered views are available via
   [(:view :view-name) ?x ...]."
  [db k query & inputs]
  (register db k nil query inputs))

(defn derive
  "Maintain a two-column query as a read-only attribute and a named view."
  [db k spec query & inputs]
  (when-not (map? spec)
    (throw (ex-info "Derived attributes require a specification" {:attribute k})))
  ;; Nothing is ever transacted under a derived attribute.
  (when (:upsert? spec)
    (throw (ex-info "A derived attribute cannot upsert" {:attribute k})))
  (register db k spec query inputs))

(defn- advance-closure [_ _ {:keys [reach source] :as plan} updates]
  (let [[next-reach output info] (reach/advance reach (get updates source))]
    [(assoc plan :reach next-reach) output info]))

(defn closure
  "Derive all pairs reachable through one or more edges of a reference attribute."
  [db k attr]
  (check-name db k)
  (when-not (= :ref (get-in db [:schema attr :type]))
    (throw (ex-info "Closure needs a reference attribute" {:attribute attr})))
  (let [state (reach/build (datoms db attr))]
    (install db k {:type :ref :many? true}
             {:source attr :deps #{attr} :width 2 :reach state :advance advance-closure}
             (set (reach/pairs state)))))

(defn- adjust [tuples delta]
  (reduce-kv (fn [s row w] (if (pos? w) (conj s row) (disj s row))) tuples delta))

(defn- reads?
  "Whether a view with these dependencies reads any of the sources that
   have changed."
  [deps changed]
  (let [n (alength changed)]
    (loop [i 0]
      (cond
        (== i n) false
        (contains? deps (aget changed i)) true
        :else (recur (inc i))))))

(defn- advance-plan
  "Advance view k, which reads a source that changed. changed is the
   array of those sources. :work of acc is a transient map, which the
   first view to be advanced makes."
  [before acc k plan changed]
  (let [db (:db acc)
        [next-plan delta stats] ((:advance plan) before db plan (:updates acc))
        held (:work acc)
        work (assoc! (or held (transient {})) k stats)
        acc (cond-> acc
              ;; The map is another object when it is made, and again once it
              ;; has outgrown an array.
              (not (identical? work held)) (assoc :work work)
              (not (identical? plan next-plan)) (assoc-in [:db :plans k] next-plan))]
    (if (empty? delta)
      acc
      (let [derived? (contains? (:derived db) k)
            result (if (:reach plan) (adjust (view db k) delta)
                       (get-in next-plan [:projection :result]))
            ;; No clause reads a view with a pulled column or an order, so
            ;; its rows are not handed on as a source that changed.
            source? (not (or (:pulls next-plan) (:ordered next-plan)))]
        (when source? (.push changed k))
        (-> acc
            (assoc-in [:db :views k] result)
            (cond-> source? (assoc-in [:updates k] delta))
            (assoc-in [:view-changes k] delta)
            (cond-> derived?
              (assoc-in [:changes k] delta)
              derived? (update :db facts/publish k delta))
            (update :db query/maintain k delta))))))

(defn- step-plan [before acc k plan changed]
  (try
    (advance-plan before acc k plan changed)
    (catch :default error
      (throw (ex-info (str "Updating view " k " failed. " (ex-message error))
                      (assoc (ex-data error) :view k) error)))))

(defn- finish [db base delta tempids]
  (let [next-db (if (seq (:arrangements base)) (reduce-kv query/maintain base delta) base)
        start {:db next-db :changes delta :view-changes {} :updates delta}
        order (:order db)
        report (if (and (seq delta) (pos? (count order)))
                 ;; A view's own plan is as the database before holds it until
                 ;; the view is advanced, so the plans are read from there. The
                 ;; sources that have changed so far are kept in an array as
                 ;; well, so that a view that reads none of them is skipped
                 ;; and nothing is made for it.
                 (let [plans (:plans db)
                       changed (reduce-kv (fn [out source _] (.push out source) out) (array) delta)]
                   (reduce (fn [acc k]
                             (let [plan (get plans k)]
                               (if (reads? (:deps plan) changed)
                                 (step-plan db acc k plan changed)
                                 acc)))
                           start order))
                 start)]
    (when (seq delta)
      (transition/record! db (:db report) (:updates report)))
    {:db-before db :db-after (:db report) :changes (:changes report)
     :view-changes (:view-changes report)
     :work (if-some [work (:work report)] (persistent! work) {})
     :tempids tempids}))

(defn with
  "Apply one ordered transaction atomically. Return both snapshots, net
   attribute and view differences, counts of changes at each active stage,
   and the ID behind each temporary ID. A negative :db/id is a temporary
   ID and names a new entity, as does a map with no :db/id. Either names an
   existing entity instead when it carries a value of an upsert attribute
   that the entity holds. A lookup ref such as [:email \"bob@x.com\"] names
   the entity with that value of a unique attribute."
  [db tx]
  (let [[delta top tempids] (facts/transaction db tx)
        ;; A transaction that changes nothing returns the database it was given.
        base (if (seq delta) (facts/raise db top) db)]
    (finish db (facts/publish base delta) delta tempids)))

(defn db-with
  "Return a child database. The input remains a usable value."
  [db tx]
  (if-let [[base changes] (when (and (empty? (:directory db)) (sequential? tx))
                            (facts/load-initial db tx (transition/observed? db)))]
    (if (seq changes) (:db-after (finish db base changes nil)) base)
    (:db-after (with db tx))))

(defn table-info
  "Rows, blocks and typed payload bytes. Excludes dictionaries and indexes."
  [db attr]
  (storage/table-info (facts/table db attr)))

(defn retained-info
  "Unique typed buffers and dictionary slots retained by one attribute across snapshots."
  [dbs attr]
  (storage/retained-info (map #(facts/table % attr) dbs)))

(defn string-block
  "Diagnostic copy of the string block containing e, or nil if that fact is absent."
  [db attr e]
  (storage/string-block (facts/table db attr) e))

(defn- describe-step [step]
  (if (= :or (:kind step))
    (cond-> {:kind :or
             :branches (mapv #(mapv describe-step (:steps %)) (:branches step))}
      (:retain step) (assoc :retain (:retain step))
      (:optional step) (assoc :get-else (select-keys (:optional step) [:attribute :default])))
    (cond-> (assoc (into {} (filter (comp #{:source :access :kind :cols :expr :elements
                                            :negative? :scan-filter :retain} key)) step)
                   :left-keys (count (:left step)))
      (= :input (:kind step)) (assoc :variables (:terms step)))))

(defn explain
  "Inspect how a view gets its inputs and how many keys its joins retain."
  [db k]
  ;; Reading the view refuses a name under which the database holds none.
  (view db k)
  (let [{:keys [deps source reach steps histogram projection pulls base shape ordered window]} (get-in db [:plans k])]
    (cond-> {:dependencies deps
             :rows (count (get-in db [:views k]))}
      ;; The rows are counted whatever the form: a scalar shows one of them.
      shape (assoc :form (:form shape))
      (:names shape) (assoc :names (:names shape))
      ;; Every row is kept in order, in the window or not.
      ordered (assoc :order (cond-> {:by (:by ordered) :offset (:offset ordered)
                                     :rows-in-order (ordered/total (if pulls window projection))}
                              (some? (:limit ordered)) (assoc :limit (:limit ordered))))
      pulls (assoc :pulls (mapv (fn [{:keys [variable attrs]} {:keys [maps readers]}]
                                  {:variable variable :pattern attrs :entities (count maps)
                                   :entities-read (if (seq readers) (count readers) (count maps))})
                                pulls (:els (if ordered (:pulled projection) projection))))
      reach (assoc :closure source)
      ;; With a pulled column the rows of IDs are kept beside the rows of maps.
      histogram (assoc :value-counts {:attribute histogram
                                      :groups (count (:support (if (or pulls ordered) base projection)))})
      steps (assoc :steps (mapv describe-step steps)))))

(defn- trim-arrangements [db]
  (assoc db :arrangements
         (reduce (fn [out {:keys [access source cols]}]
                   (if (= :arranged access)
                     (let [path [source cols]]
                       (assoc-in out path (get-in (:arrangements db) path)))
                     out))
                 {} (query/all-steps (mapcat :steps (vals (:plans db)))))))

(defn drop-view
  "Detach a leaf view from this branch. Remove its column if it is derived.
   Dependent views must be removed first."
  [db k]
  (let [tuples (view db k)
        ;; A pattern with * wakes for every attribute and needs only those
        ;; that its query and its pattern name.
        deps (filterv #(let [plan (get-in db [:plans %])]
                         (contains? (or (:needs plan) (:deps plan)) k))
                      (:order db))]
    (when (seq deps)
      (throw (ex-info "View still has dependents" {:view k :dependents deps})))
    (let [db (if (contains? (:derived db) k)
               (-> db
                   (update :schema dissoc k)
                   (update :tables dissoc k)
                   (update :derived disj k)
                   (facts/remove-field k (into #{} (map first) tuples))
                   (reread #(disj % k)))
               db)]
      (-> (if (some? (meta (:views db))) (mark-shaped db k false) db)
          (update :order (fn [order] (filterv #(not= k %) order)))
          (update :plans dissoc k)
          (update :views dissoc k)
          (trim-arrangements)))))

(defn snapshot
  "Plain data for archiving. Rebuildable indexes, compiled functions and
   derived tuples are omitted. The facts of an attribute are a vector of
   [entity value] pairs as its table stores them: by entity, and the
   values of one entity in an order that depends on how they were
   written. So equal facts need not give equal snapshots."
  [db]
  (let [schema (apply dissoc (:schema db) (:derived db))]
    {:format :evacol/v1
     :max-id (:max-id db)
     :schema schema
     ;; A table is read out as it stands. A set of the pairs would hash
     ;; every fact of the database.
     :facts (into {} (map (fn [a] [a (storage/pairs (facts/table db a))])) (keys schema))
     :definitions
     (mapv (fn [k]
             (let [{:keys [query inputs source reach]} (get-in db [:plans k])]
               (cond
                 reach [:closure k source]
                 (contains? (:derived db) k) [:derive k (get-in db [:schema k]) query inputs]
                 :else [:materialise k query inputs])))
           (:order db))}))

(defn- restore-table [db tx a pairs]
  (let [spec (get-in db [:schema a])
        invalid #(throw (ex-info "Invalid snapshot table" {:attribute a :type (:type spec)}))
        seen (when-not (:many? spec) (js/Set.))]
    (when-not (vector? pairs) (invalid))
    (reduce (fn [out pair]
              (when-not (and (vector? pair) (= 2 (count pair))) (invalid))
              (let [[e v] pair]
                ;; A saved fact names real IDs. A negative one would be
                ;; read as a new entity.
                (facts/check-id e)
                (when (= :ref (:type spec)) (facts/check-value spec a v))
                ;; The editor allows overwrites. A saved single-valued
                ;; column must already have just one pair per numeric ID.
                (when seen
                  (when (.has seen e) (invalid))
                  (.add seen e))
                (conj! out [:db/add e a v])))
            tx pairs)))

(defn- restore-definition [db form]
  (let [[kind k a b c] form]
    (cond
      (and (= kind :materialise) (= 4 (count form)) (vector? b))
      (apply materialise db k a b)
      (and (= kind :derive) (= 5 (count form)) (vector? c))
      (apply derive db k a b c)
      (and (= kind :closure) (= 3 (count form))) (closure db k a)
      :else (throw (ex-info "Invalid snapshot definition" {:definition form})))))

(defn restore
  "Rebuild a snapshot made by snapshot. Recheck the schema and recompute
   views. The pairs of an attribute may come in any order."
  [{:keys [format schema facts definitions max-id]}]
  (when-not (and (= format :evacol/v1)
                 (map? schema) (map? facts) (= (set (keys facts)) (set (keys schema)))
                 (vector? definitions) (every? vector? definitions)
                 (js/Number.isInteger max-id) (<= 0 max-id 4294967295))
    (throw (ex-info "Invalid snapshot structure or format" {:format format})))
  (let [db (empty-db schema)
        tx (persistent! (reduce-kv #(restore-table db %1 %2 %3) (transient []) facts))
        ;; The facts give the mark its floor. The saved mark can be higher,
        ;; when the highest ID ever used has since been retracted.
        loaded (facts/raise (db-with db tx) max-id)]
    (reduce restore-definition loaded definitions)))
