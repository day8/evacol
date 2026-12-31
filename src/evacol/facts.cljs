(ns evacol.facts
  "Resolve an ordered transaction against its parent, then publish net changes."
  (:require [evacol.storage :as storage]
            [evacol.directory :as directory]))

(defn id? [x]
  (and (js/Number.isInteger x) (<= 1 x 4294967295)))

(defn persistent-list?
  "True for a list that list or conj built, and for cons over one. cons
   puts an item before any sequence, so what follows it can be an array
   that changes or a sequence without an end. The walk stops at the first
   tail that is not a cons."
  [x]
  (loop [x x]
    (if (instance? Cons x)
      (recur (-rest x))
      (or (instance? List x) (instance? EmptyList x)))))

(defn immutable?
  "Whether x is a value that a fact, a query or an input can hold. A
   sorted map is none: it throws when it is asked for a key that it
   cannot order against its own, as = of a plain map and it does."
  [x]
  (cond
    (or (keyword? x) (string? x) (boolean? x) (symbol? x) (uuid? x)
        (js/Number.isFinite x)) true
    (map? x) (and (not (record? x)) (not (sorted? x))
                  (every? immutable? (keys x)) (every? immutable? (vals x)))
    (or (vector? x) (set? x) (persistent-list? x)) (every? immutable? x)
    :else false))

(def ^:private valid
  {:int #(and (js/Number.isInteger %) (<= -2147483648 % 2147483647))
   :long #(js/Number.isSafeInteger %)
   :double #(js/Number.isFinite %)
   :ref id? :keyword keyword? :string string? :boolean boolean? :any immutable?})

(defn check-id [e]
  (when-not (id? e)
    (throw (ex-info "Entity IDs must be positive uint32 integers" {:id e}))))

(defn- sorted-in
  "A sorted map in the value v, or nil. The collections that immutable?
   reads wait in an array and not on the call stack, so no value is too
   deep, and each is entered once, however many places hold it."
  [v]
  (let [todo (array v)
        seen (js/Set.)]
    (loop []
      (when-some [x (.pop todo)]
        (cond
          (and (map? x) (sorted? x)) x
          (or (map? x) (vector? x) (set? x) (persistent-list? x))
          (do (run! #(when (and (coll? %) (not (.has seen %))) (.add seen %) (.push todo %)) x)
              (recur))
          :else (recur))))))

(defn- mismatch
  "The error for a value that its attribute refuses. Under :any it names
   a sorted map, wherever one stands in the value, and holds that map as
   :sorted."
  [spec a v]
  (let [data {:attribute a :type (:type spec) :value v}
        found (when (= :any (:type spec)) (sorted-in v))]
    (if (some? found)
      (ex-info "A sorted map cannot be stored, so make it a plain map with (into {} m)"
               (assoc data :sorted found))
      (ex-info "Value does not match the attribute type" data))))

(defn check-value [spec a v]
  (when-not ((valid (:type spec)) v)
    (throw (mismatch spec a v))))

(defn add-attribute [db a spec]
  (when-not (and (keyword? a) (not= :db/id a) (not (contains? (:schema db) a))
                 (not (contains? (:plans db) a)))
    (throw (ex-info "Invalid or duplicate attribute" {:attribute a})))
  (when-not (and (map? spec) (contains? valid (:type spec))
                 (every? #{:type :many? :index? :unique? :upsert? :block-size} (keys spec))
                 (every? #(boolean? (get spec % false)) [:many? :index? :unique? :upsert?]))
    (throw (ex-info "Invalid attribute specification" {:attribute a :spec spec})))
  (when (and (:upsert? spec) (not (:unique? spec)))
    (throw (ex-info "An upsert attribute must be unique" {:attribute a :spec spec})))
  (let [spec (cond-> spec
               (or (:unique? spec) (= :ref (:type spec))) (assoc :index? true))]
    (-> db
        (assoc-in [:schema a] spec)
        (assoc-in [:tables a] (storage/empty-table spec)))))

(defn table [db a]
  (or (get (:tables db) a)
      (throw (ex-info "Unknown attribute" {:attribute a}))))

(defn- check-base [db a]
  (when (contains? (:derived db) a)
    (throw (ex-info "Derived attributes are read-only" {:attribute a})))
  (or (get (:schema db) a)
      (throw (ex-info "Unknown attribute" {:attribute a}))))

(defn- lookup-attribute
  "The attribute of a lookup ref, once the ref is known to be well formed."
  [db ref]
  (when-not (and (vector? ref) (== 2 (count ref)))
    (throw (ex-info "A lookup ref is a vector of an attribute and a value" {:lookup ref})))
  (let [a (nth ref 0)
        spec (or (get (:schema db) a) (throw (ex-info "Unknown attribute" {:attribute a})))]
    (when-not (:unique? spec)
      (throw (ex-info "A lookup ref needs a unique attribute" {:attribute a})))
    (check-value spec a (nth ref 1))
    a))

(defn lookup
  "The ID of the entity that a lookup ref names in db, or nil."
  [db ref]
  (let [a (lookup-attribute db ref)]
    (storage/seek-one (table db a) (nth ref 1))))

(defn resolver
  "A function from a lookup ref to the ID of the entity that it names in
   db, or nil. The refs of one batch mostly share an attribute, so the
   function keeps the table of the last attribute it saw."
  [db]
  (let [seen (array nil nil nil)]
    (fn [ref]
      (if (and (vector? ref) (== 2 (count ref))
               ;; Before the first ref nothing has been seen, and nil is no attribute.
               (some? (aget seen 0)) (keyword-identical? (aget seen 0) (nth ref 0)))
        (let [v (nth ref 1)]
          (check-value (aget seen 1) (aget seen 0) v)
          (storage/seek-one (aget seen 2) v))
        (let [a (lookup-attribute db ref)
              t (table db a)]
          (aset seen 0 a)
          (aset seen 1 (get (:schema db) a))
          (aset seen 2 t)
          (storage/seek-one t (nth ref 1)))))))

;; Whether a schema has an upsert attribute. A schema is a value, so the
;; answer is worked out once for each.
(defonce ^:private upserting (js/WeakMap.))

(defn- upserts? [schema]
  (let [hit (.get upserting schema)]
    (if (undefined? hit)
      (let [found (boolean (some :upsert? (vals schema)))]
        (.set upserting schema found)
        found)
      hit)))

;; The entities that one transaction names without an ID. Each has a name:
;; its temporary ID, or for a map with no :db/id a number made from the
;; place of the map in the transaction. A name stands for a slot while its
;; entity is new, and for an ID once an upsert value shows that the entity
;; already exists.
;;
;; top is the highest ID that an added fact has named, as its entity or as
;; a reference, and starts at the mark of the parent. named is the highest
;; ID that a retraction has named. It does not move the mark, but a new ID
;; has to clear it: the cells of a retraction are staged under its ID, and
;; a new entity given that ID would be staged over them.
;;
;; Slots are numbered in order of first appearance, as an entity or in a
;; reference. The facts of a slot are staged under the key -(slot + 1)
;; until the whole transaction has been read and its ID can be chosen.
;; slots maps a name to what it stands for: a key, or the ID of an existing
;; entity. alias maps a name to another name, once the two are known to be
;; one entity. temps holds the name each slot was made for, or nil for a
;; slot whose name now stands for something else. facts holds whether a
;; fact has been added for the slot. refs? says that a reference holds a
;; key. at is the place of the operation being read. held is who the
;; transaction has given each value of a unique attribute to, once a
;; lookup ref or an upsert value has asked.
(deftype Alloc [^:mutable top ^:mutable named ^:mutable slots ^:mutable temps ^:mutable facts
                ^:mutable refs? ^:mutable alias ^:mutable at ^:mutable held])

(defn- temp? [x]
  (and (js/Number.isSafeInteger x) (neg? x)))

(defn- unnamed
  "The name of the map with no :db/id at one place in the transaction.
   It lies below every safe integer, so it is never a temporary ID."
  [at]
  (- -9007199254740992 (* 2 at)))

;; Thrown by the ordered editor to read the transaction again from its
;; first operation, and by the loader to hand its batch to the editor.
(def ^:private again (js-obj))
(def ^:private ordered (js-obj))

(defn- slot!
  "The key of a new slot, made for the name t."
  [^Alloc alloc t]
  (when (nil? (.-temps alloc))
    (set! (.-temps alloc) (array))
    (set! (.-facts alloc) (array)))
  (.push (.-facts alloc) false)
  (- (.push (.-temps alloc) t)))

(defn- root
  "The name that stands for t and for every name known to be the same entity."
  [^Alloc alloc t]
  (if-some [alias (.-alias alloc)]
    (loop [t t]
      (let [u (.get alias t)]
        (if (undefined? u) t (recur u))))
    t))

(defn- key-of
  "What the name t stands for: the ID of an existing entity, or the key
   of its slot, which is made on first mention."
  [^Alloc alloc t]
  (let [slots (or (.-slots alloc) (set! (.-slots alloc) (js/Map.)))
        t (root alloc t)]
    (or (.get slots t)
        (let [k (slot! alloc t)]
          (.set slots t k)
          k))))

(defn- standing
  "What the name t stands for so far, or nil before its first mention."
  [^Alloc alloc t]
  (when-some [slots (.-slots alloc)]
    (let [k (.get slots (root alloc t))]
      (when-not (undefined? k) k))))

(defn- bind!
  "Let the name r stand for g: an existing entity, or the slot of
   another new one."
  [^Alloc alloc r g]
  (let [slots (or (.-slots alloc) (set! (.-slots alloc) (js/Map.)))]
    (if (neg? g)
      (do (.set (or (.-alias alloc) (set! (.-alias alloc) (js/Map.)))
                r (aget (.-temps alloc) (- -1 g)))
          (.delete slots r))
      (.set slots r g))))

(defn- lacking [t row]
  (ex-info "A new entity needs at least one fact"
           (cond row {:entity row} (temp? t) {:tempid t} :else {})))

(defn- missing [ref]
  (ex-info "A lookup ref names no entity" {:lookup ref}))

(defn- settle
  "Give each new entity the next free ID, in order of first appearance.
   Return the IDs by slot, or nil when the transaction has no new entity.
   The loader counts an entity for every name. With handoff? a batch
   that runs out of IDs goes to the editor, which knows whether an upsert
   value makes two of the names one entity."
  [^Alloc alloc handoff?]
  (when-some [temps (.-temps alloc)]
    (let [n (alength temps)
          real (make-array n)
          ;; Above every ID that the transaction names, in an addition or
          ;; in a retraction.
          base (max (.-top alloc) (.-named alloc))
          top (loop [i 0 top base]
                (cond
                  (== i n) top
                  ;; The name of this slot came to stand for another entity.
                  (nil? (aget temps i)) (recur (inc i) top)
                  :else (do (when-not (aget (.-facts alloc) i)
                              (throw (lacking (aget temps i) nil)))
                            (aset real i (inc top))
                            (recur (inc i) (inc top)))))]
      (when (> top 4294967295)
        (throw (if handoff? ordered (ex-info "No entity IDs are left" {:max-id base}))))
      ;; When every name came to stand for an entity that exists, nothing
      ;; is staged under a key and the mark stays where the facts left it.
      (when (> top base)
        (set! (.-top alloc) top)
        real))))

(defn- real-id
  "The ID behind a staged entity or reference."
  [real x]
  (if (neg? x) (aget real (- -1 x)) x))

(defn- cell-at [pending e a]
  (get (get (:cells pending) e) a))

;; The cell staged for one entity under one attribute is the set of its
;; values: those it has stored, with what the operations so far add and
;; take away. What the set gained and lost are the changes, in the order
;; of the set.
;;
;; For an entity with more than eight stored values the set is not made
;; while the transaction only gives it values, or takes one away and does
;; nothing else. Its cell is then an array of two: a map from each value
;; that came to 1, or from the one that went, as it is stored, to -1, and
;; how many more times the stored values may be searched. Storage says
;; how many times that is at first: eight where a search is one scan of
;; the values of the entity alone, and one anywhere else. Any other write
;; makes the set, and so does a search that may not be made.
;;
;; The changes must come out in the order that the set would give. A set
;; of more than eight items orders them by hash, and so does a map that
;; is a hash map from its first entry, as `no-edits` is. A set of up to
;; eight orders them by when they entered it, which only the set knows,
;; so those entities keep the set. So do the values of a unique
;; attribute, which a lookup ref and an upsert value read as a set.
(def ^:private no-edits (.-EMPTY PersistentHashMap))

(defn- stage
  "pending with the value v of a added to e, or without add? taken away.
   A cell of edits answers from them when it can. For any other value it
   asks storage whether e has it: a reverse index says no in one probe,
   and otherwise the values of e are searched once."
  [db pending e a v add?]
  (let [t (table db a)
        cell (or (cell-at pending e a)
                 (let [few (if (neg? e) #{} (storage/lookup-few t e))]
                   (cond
                     (not (number? few)) few
                     (get-in db [:schema a :unique?]) (storage/lookup t e)
                     :else (array no-edits few))))
        edits (when (array? cell) (aget cell 0))
        seeks (when edits (aget cell 1))
        w (get edits v)
        ;; The set is made for a value that the edits do not name, when no
        ;; search is left or the value is to go from a cell with edits.
        cell (if (and edits (nil? w) (or (zero? seeks) (not (or add? (zero? (count edits))))))
               (reduce-kv (fn [s x sign] (if (pos? sign) (conj s x) (disj s x))) (storage/lookup t e) edits)
               cell)]
    (assoc-in pending [:cells e a]
              (cond
                (not (array? cell)) (if add? (conj cell v) (disj cell v))
                ;; An edit that this operation repeats stays, and one that
                ;; it undoes goes.
                (some? w) (if (= add? (pos? w)) cell (array (dissoc edits v) seeks))
                :else (let [was (storage/held t e v)]
                        (array (cond
                                 (= add? (some? was)) edits
                                 add? (assoc edits v 1)
                                 :else (assoc edits was -1))
                               ;; An index that says no has searched
                               ;; nothing. After a value has gone, the next
                               ;; value that the edits do not name makes
                               ;; the set.
                               (cond
                                 (and (nil? was) (:index t)) seeks
                                 (or add? (nil? was)) (dec seeks)
                                 :else 0)))))))

(defn- hold
  "Record that e was given the value v of the unique attribute a."
  [held a v e]
  (let [by-value (get held a)
        es (get by-value v)]
    (if (and es (some #(== e %) es))
      held
      (assoc held a (assoc by-value v (conj (or es []) e))))))

(defn- given
  "Who the transaction has given each value of a unique attribute to, by
   attribute and value. Only a lookup ref and an upsert value read it, so
   it is gathered from the staged cells when the first of them asks and
   kept up from then on."
  [db ^Alloc alloc pending]
  (or (.-held alloc)
      (set! (.-held alloc)
            (let [schema (:schema db)]
              (reduce-kv
               (fn [held e fields]
                 (reduce-kv (fn [held a cell]
                              (if (:unique? (get schema a))
                                (reduce #(hold %1 a %2 e) held cell)
                                held))
                            held fields))
               {} (:cells pending))))))

(defn- holder
  "The entity that holds the value v of the unique attribute a at this
   point of the transaction: one that an earlier operation gave it to, or
   the one that has it in db and has not lost it since. While two
   entities hold the value, it names neither."
  [db ^Alloc alloc pending a v]
  (let [es (get (get (given db alloc pending) a) v)
        stored (storage/seek-one (table db a) v)
        kept (when (some? stored)
               (let [cell (cell-at pending stored a)]
                 (when (or (nil? cell) (contains? cell v)) stored)))]
    (if (nil? es)
      kept
      (reduce (fn [found e]
                (cond
                  (not (contains? (cell-at pending e a) v)) found
                  (nil? found) e
                  (== e found) found
                  :else (throw (ex-info "Unique value already in use" {:attribute a :value v}))))
              kept es))))

(defn- referent
  "The entity that a lookup ref names at this point of the transaction:
   an ID, the key of a new entity, or nil. The loader has no pending
   transaction to ask, and hands its batch to the editor."
  [db alloc pending ref]
  (when (nil? pending) (throw ordered))
  (holder db alloc pending (lookup-attribute db ref) (nth ref 1)))

(defn- subject
  "Who an addition is about: an ID, the name of an entity whose ID is
   not yet known, or the entity that a lookup ref finds, which can be the
   key of a new one. A name and a key are both negative, and named? tells
   them apart."
  [db alloc pending e]
  (cond
    (or (id? e) (temp? e)) e
    (vector? e) (or (referent db alloc pending e) (throw (missing e)))
    :else (check-id e)))

(defn- named?
  "Whether the subject s of an addition, written as e, is a name. A
   lookup ref names its entity as an ID does, also when the entity is new,
   so an upsert value never moves it."
  [e s]
  (and (neg? s) (not (vector? e))))

(defn- object
  "Who a retraction is about: an ID, the key of a new entity that a
   lookup ref names, or nil when a lookup ref names no entity. A
   temporary ID names a new entity, which has nothing to retract."
  [db ^Alloc alloc pending e]
  (cond
    (id? e) (do (when (> e (.-named alloc)) (set! (.-named alloc) e)) e)
    (temp? e) (throw (ex-info "A temporary ID cannot be retracted" {:id e}))
    (vector? e) (referent db alloc pending e)
    :else (check-id e)))

(defn- value
  "The value to stage for an added fact. A reference may name its entity
   by a temporary ID or a lookup ref, and the key of a new entity then
   stands in for it. The mark rises to an ID that a reference names."
  [db ^Alloc alloc pending spec a v]
  (let [ok? (valid (:type spec))
        ref? (identical? ok? id?)
        v (cond
            (ok? v) v
            (and ref? (temp? v)) (key-of alloc v)
            (and ref? (vector? v)) (or (referent db alloc pending v) (throw (missing v)))
            :else (throw (mismatch spec a v)))]
    (cond
      (not ref?) nil
      (neg? v) (set! (.-refs? alloc) true)
      (> v (.-top alloc)) (set! (.-top alloc) v))
    v))

(defn- mark!
  "Note a fact added to e: a new entity has one, and the mark covers the
   ID of any other."
  [^Alloc alloc e]
  (if (neg? e)
    (aset (.-facts alloc) (- -1 e) true)
    (when (> e (.-top alloc)) (set! (.-top alloc) e))))

(defn- clash [data]
  (ex-info "Upsert values name two entities" data))

(defn- resolved?
  "Whether the name t, which stands for k, has an entity that it did not
   create: one that exists, or a new one that another name created. Such
   a name stays with its entity. The name that created a new entity can
   still turn out to be another one."
  [^Alloc alloc t k]
  (or (pos? k) (not (== t (aget (.-temps alloc) (- -1 k))))))

(defn- shown
  "Entities as an error reports them. One that exists is its ID. A new
   one is the temporary ID it was created under, and is left out when a
   map with no ID created it. A key means nothing outside the
   transaction."
  [^Alloc alloc ks]
  (into [] (keep (fn [k]
                   (if (neg? k)
                     (let [t (aget (.-temps alloc) (- -1 k))] (when (temp? t) t))
                     k)))
        ks))

(defn- unify
  "The new entity staged under the key k turns out to be g: an existing
   entity, or another new one. Its name stands for g from here on. A slot
   that has only been referred to is replaced where it stands. A slot
   with facts was staged apart from g, and the order of its operations
   among those on g is lost, so the transaction is read again."
  [db ^Alloc alloc pending k g]
  (let [slot (- -1 k)
        inbound (:inbound pending)
        referrers (get inbound k)
        schema (:schema db)
        ;; Retracting an entity takes the references to it along,
        ;; retracting one reference to g passes over a cell that holds the
        ;; key instead, and a unique reference can itself name an entity.
        ;; All three would have gone differently had the references named
        ;; g from the start.
        in-place? (and (not (aget (.-facts alloc) slot))
                       (not (:swept pending))
                       (not (:dropped pending))
                       (not-any? #(:unique? (get schema (nth % 1))) referrers))
        r (aget (.-temps alloc) slot)]
    (aset (.-temps alloc) slot nil)
    (bind! alloc r g)
    (when-not in-place? (throw again))
    (if (empty? referrers)
      pending
      (let [pending (reduce (fn [p pair]
                              (let [e (nth pair 0)
                                    a (nth pair 1)
                                    cell (cell-at p e a)]
                                (if (if (array? cell) (get (aget cell 0) k) (contains? cell k))
                                  (stage db (stage db p e a k false) e a g true)
                                  p)))
                            pending referrers)
            there (get inbound g)]
        (assoc pending :inbound (assoc (dissoc inbound k) g (if there (into there referrers) referrers)))))))

(defn- add-fact
  "Stage one added fact about s: an ID, the key of a new entity that a
   lookup ref found, or with soft? a name. A name that still stands for
   the new entity it created becomes the entity that holds an upsert
   value it is given. Any other name has its entity already, and an
   upsert value that a second entity holds is refused."
  [db ^Alloc alloc pending s soft? a raw]
  (let [spec (check-base db a)
        e (if soft? (key-of alloc s) s)
        v (value db alloc pending spec a raw)
        h (when (and soft? (:upsert? spec)) (holder db alloc pending a v))
        move? (and (some? h) (not (== h e)))
        _ (when (and move? (resolved? alloc s e))
            (throw (clash (cond-> {:attribute a :value raw :ids (shown alloc [e h])}
                            (temp? s) (assoc :tempid s)))))
        pending (if move? (unify db alloc pending e h) pending)
        e (if move? h e)]
    (mark! alloc e)
    ;; What a later lookup ref or upsert value finds. An entity that is
    ;; already found by the value needs no record.
    (when (and (:unique? spec) (nil? h))
      (when-some [held (.-held alloc)]
        (set! (.-held alloc) (hold held a v e))))
    (cond-> (if (:many? spec) (stage db pending e a v true) (assoc-in pending [:cells e a] #{v}))
      (= :ref (:type spec)) (update-in [:inbound v] (fnil conj #{}) [e a]))))

(defn- retract-fact
  "Take the value v of a away from e. A lookup ref that names no entity
   gives nil for e, and the value is then checked as for any entity and
   nothing is staged."
  [db ^Alloc alloc pending e a v]
  (let [spec (check-base db a)
        ref? (= :ref (:type spec))
        _ (when (and ref? (temp? v))
            (throw (ex-info "A temporary ID cannot be retracted" {:id v})))
        v (if (and ref? (vector? v))
            (or (referent db alloc pending v) (throw (missing v)))
            (do (check-value spec a v) v))]
    (cond
      (nil? e) pending
      ;; A reference written with a temporary ID holds a key until the
      ;; entity behind it is known, and this retraction cannot tell whether
      ;; that is the entity it names. unify then reads the transaction again.
      (and ref? (.-refs? alloc)) (assoc (stage db pending e a v false) :dropped true)
      :else (stage db pending e a v false))))

(defn- lookup-shaped? [value]
  (and (vector? value) (== 2 (count value)) (keyword? (nth value 0))))

(defn- entity-map
  "Add each entry of a map as a fact about s."
  [spec-of pending row s add]
  (reduce-kv
   (fn [acc a value]
     (if (= :db/id a)
       acc
       (let [spec (spec-of a)]
         (if (and (:many? spec)
                  ;; A lookup ref is one reference, not a collection of two.
                  (not (and (= :ref (:type spec)) (lookup-shaped? value))))
           (do
             (when-not (or (vector? value) (set? value) (list? value))
               (throw (ex-info "Many-valued map entries require a collection" {:attribute a})))
             (reduce #(add %1 s a %2) acc value))
           (add acc s a value)))))
   pending row))

(defn- named-by
  "The entity that a reference in a map names so far: an ID, the key of
   a new entity, or nil for one that nothing has mentioned yet and for a
   value that add-fact will refuse."
  [db ^Alloc alloc pending v]
  (cond
    (id? v) v
    (temp? v) (standing alloc v)
    (vector? v) (referent db alloc pending v)
    :else nil))

(defn- claimed
  "The entity that the upsert values of a map belong to, or nil when
   none of them is held."
  [db alloc pending row]
  (let [schema (:schema db)]
    (reduce-kv
     (fn [found a value]
       (let [spec (get schema a)]
         (if (:upsert? spec)
           (let [ref? (= :ref (:type spec))
                 check (fn [found raw]
                         ;; A value that add-fact will refuse is not looked up.
                         (let [v (if ref? (named-by db alloc pending raw) (when ((valid (:type spec)) raw) raw))
                               h (when (some? v) (holder db alloc pending a v))]
                           (cond
                             (nil? h) found
                             (or (nil? found) (== h found)) h
                             :else (throw (clash {:entity row :attribute a :value raw
                                                  :ids (shown alloc [found h])})))))]
             (if (and (:many? spec)
                      (or (vector? value) (set? value) (list? value))
                      (not (and ref? (lookup-shaped? value))))
               (reduce check found value)
               (check found value)))
           found)))
     nil row)))

(defn- claim
  "Before any fact of a map is staged, let its name stand for the entity
   that its upsert values belong to."
  [db ^Alloc alloc pending s row]
  (if-not (upserts? (:schema db))
    pending
    (let [h (claimed db alloc pending row)
          k (when (some? h) (standing alloc s))]
      (cond
        (nil? h) pending
        (nil? k) (do (bind! alloc (root alloc s) h) pending)
        (== k h) pending
        (resolved? alloc s k) (throw (clash (cond-> {:entity row :ids (shown alloc [k h])}
                                              (temp? s) (assoc :tempid s))))
        :else (unify db alloc pending k h)))))

(defn- map-op [db ^Alloc alloc pending row]
  (let [id (:db/id row)
        ;; Only a map may leave the ID out.
        s (if (nil? id) (unnamed (.-at alloc)) (subject db alloc pending id))
        soft? (named? id s)
        pending (if soft? (claim db alloc pending s row) pending)]
    ;; The slot of a map comes before the slots of the entities it refers to.
    (when soft? (key-of alloc s))
    (let [out (entity-map #(check-base db %) pending row s #(add-fact db alloc %1 %2 soft? %3 %4))]
      ;; A map with no ID is the only place its entity can get a fact.
      (when (nil? id)
        (let [k (key-of alloc s)]
          (when (and (neg? k) (not (aget (.-facts alloc) (- -1 k))))
            (throw (lacking nil row)))))
      out)))

(defn- retract-entity [db pending e]
  ;; Include both incoming edges in the old indexes and changes earlier in this batch.
  (let [out (when (pos? e) (remove (:derived db) (get-in db [:directory e])))
        fields (concat out (keys (get-in pending [:cells e])))
        initial (assoc (assoc-in pending [:cells e] (zipmap fields (repeat #{}))) :swept true)
        with-incoming (if (neg? e)
                        ;; A new entity has no reference to it in the old indexes.
                        initial
                        (reduce-kv
                         (fn [p a spec]
                           (if (and (= :ref (:type spec)) (not (contains? (:derived db) a)))
                             (storage/reduce-matches
                              (table db a) '= e (fn [p id _] (stage db p id a e false)) p)
                             p)) initial (:schema db)))]
    (reduce (fn [p [id a]] (stage db p id a e false))
            with-incoming (get-in pending [:inbound e]))))

(defn- apply-op [db alloc pending form]
  (cond
    (map? form) (map-op db alloc pending form)
    (vector? form)
    (let [[op e a v] form n (count form)]
      (cond
        (and (== 4 n) (= :db/add op))
        (let [s (subject db alloc pending e)]
          (add-fact db alloc pending s (named? e s) a v))
        (and (== 4 n) (= :db/retract op))
        (retract-fact db alloc pending (object db alloc pending e) a v)
        (and (== 3 n) (= :db/retract op))
        (let [k (object db alloc pending e)]
          (check-base db a)
          (if (some? k) (assoc-in pending [:cells k a] #{}) pending))
        (and (== 2 n) (= :db/retractEntity op))
        (if-some [k (object db alloc pending e)] (retract-entity db pending k) pending)
        :else (throw (ex-info "Invalid transaction operation" {:op form}))))
    :else (throw (ex-info "Expected a vector operation or entity map" {:op form}))))

(defn- check-unique [spec a t v]
  (when (and (:unique? spec) (> (storage/seek-count t v) 1))
    (throw (ex-info "Unique value already in use" {:attribute a :value v}))))

(defn- addition? [form]
  (or (map? form)
      (and (vector? form) (= 4 (count form)) (= :db/add (nth form 0)))))

(defn- staged-key
  "The key that the loader stages an addition about e under: a real ID
   as it is, or the key of a new entity."
  [alloc e]
  (let [s (subject nil alloc nil e)]
    (if (neg? s) (key-of alloc s) s)))

(defn- new-cells
  "The staged values of one attribute by entity. The cells of an upsert
   attribute are marked, so that the loader can tell without reading the
   specification for every fact."
  [spec]
  (let [cells (js/Map.)]
    (when (:upsert? spec) (unchecked-set cells "upsert" true))
    cells))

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
                (let [e (real-id real e)]
                  (directory/extend-page! directory e empty-fields extended a)
                  (if (:many? spec)
                    (run! #(.push rows [e (if refs? (real-id real %) %)]) v)
                    (.push rows [e (if refs? (real-id real v) v)])))))
    (let [t (storage/load-table (table db a) rows)]
      (when (:unique? spec)
        (dotimes [i (alength rows)]
          (let [v (second (aget rows i))]
            ;; Two entities of the batch share the value. The editor
            ;; reports it, unless an upsert value shows them to be one
            ;; entity, which then has the value once.
            (when (> (storage/seek-count t v) 1) (throw ordered)))))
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
        alloc (Alloc. (:max-id db) 0 nil nil nil false nil 0 nil)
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
                    cells (or existing (new-cells spec))]
                ;; Numeric IDs have JS map equality. Values, including :any,
                ;; use ClojureScript equality for cardinality-many membership.
                (.set cells e (let [v (value nil alloc nil spec a v)]
                                (mark! alloc e)
                                (cond
                                  (:many? spec) (conj (or (.get cells e) #{}) v)
                                  ;; The value that goes was there for a
                                  ;; while, and an entity named in between
                                  ;; may have been found by it.
                                  (and (unchecked-get cells "upsert")
                                       (.has cells e) (not= v (.get cells e))) (throw ordered)
                                  :else v)))
                (if existing columns (assoc columns a cells))))
        staged (reduce (fn [cols form]
                         (if (map? form)
                           (let [id (:db/id form)
                                 e (if (nil? id) (slot! alloc (unnamed 0)) (staged-key alloc id))
                                 out (entity-map spec-of cols form e add)]
                             ;; A map with no ID is the only place its entity can get a fact.
                             (when (and (nil? id) (not (aget (.-facts alloc) (- -1 e))))
                               (throw (lacking nil form)))
                             out)
                           (let [[_ e a v] form] (add cols (staged-key alloc e) a v))))
                       {} tx)
        real (settle alloc (upserts? (:schema db)))]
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
   changes needed by readers, or nil to use the ordered editor. The editor
   takes every batch whose result can depend on the order of its
   operations: one with a lookup ref, which names an entity added earlier
   in the batch, one that gives a unique value to two entities, and one
   that replaces an upsert value."
  [db tx observed?]
  (when (every? addition? tx)
    (try
      (stage-additions db tx (cond observed? (constantly true)
                                   (seq (:plans db)) (into #{} (mapcat :deps) (vals (:plans db)))))
      (catch :default error
        (when-not (identical? error ordered) (throw error))))))

(defn- resolve-cells
  "Move the cells of each new entity to its real ID and put real IDs in
   the references that hold a key."
  [db ^Alloc alloc real cells]
  (let [schema (:schema db)
        refs? (.-refs? alloc)]
    (reduce-kv
     (fn [out e fields]
       (let [fields (if refs?
                      (reduce-kv (fn [m a after]
                                   (let [edits (when (array? after) (aget after 0))]
                                     (if (and (= :ref (get-in schema [a :type])) (some neg? (if edits (keys edits) after)))
                                       (assoc m a
                                              ;; Edits with a temporary ID are all values
                                              ;; that came. More than eight values are then
                                              ;; left, which a set would order by hash too.
                                              (if edits
                                                (array (reduce-kv #(assoc %1 (real-id real %2) %3) no-edits edits) 0)
                                                (into #{} (map #(real-id real %)) after)))
                                       m)))
                                 fields fields)
                      fields)]
         ;; A later operation of the transaction can have taken away
         ;; every fact that an earlier one gave a new entity.
         (when (and (neg? e) (not-any? seq (vals fields)))
           (throw (lacking (aget (.-temps alloc) (- -1 e)) nil)))
         (assoc out (real-id real e) fields)))
     {} cells)))

(defn- reported
  "The ID behind each temporary ID: one that was allocated, or the ID of
   the entity that an upsert value named."
  [^Alloc alloc real]
  (let [out (volatile! (transient {}))]
    (when-some [slots (.-slots alloc)]
      (.forEach slots (fn [k t] (when (temp? t) (vswap! out assoc! t (real-id real k))))))
    (when-some [alias (.-alias alloc)]
      (.forEach alias (fn [_ t] (when (temp? t) (vswap! out assoc! t (real-id real (key-of alloc t)))))))
    (persistent! @out)))

(defn raise
  "The database with its allocation mark at top or above."
  [db top]
  (if (> top (:max-id db)) (assoc db :max-id top) db))

(defn- read-all
  "Read the transaction in order. Return the staged cells, or again when
   a name came to stand for an entity that its earlier facts were not
   staged under."
  [db ^Alloc alloc tx]
  (set! (.-at alloc) -1)
  (try
    (:cells (reduce (fn [pending form]
                      (set! (.-at alloc) (inc (.-at alloc)))
                      (apply-op db alloc pending form))
                    {:cells {}} tx))
    (catch :default error
      (if (identical? error again) again (throw error)))))

(defn- note-change
  "Add the change of one fact to the changes of its attribute. They are
   kept in a transient map until the whole transaction has been read."
  [d a pair w]
  (let [held (get d a)
        next-held (assoc! (or held (transient {})) pair w)]
    (if (identical? held next-held) d (assoc d a next-held))))

(defn transaction
  "The net changes of an ordered transaction, the highest ID it used and
   the real ID of each temporary ID."
  [db tx]
  (when-not (sequential? tx)
    (throw (ex-info "Expected a sequence of operations" {})))
  (let [^Alloc alloc (Alloc. (:max-id db) 0 nil nil nil false nil -1 nil)
        staged (loop [cells (read-all db alloc tx)]
                 (if (identical? cells again)
                   ;; Every name keeps what it stands for. All else starts over.
                   (do (set! (.-top alloc) (:max-id db))
                       (set! (.-named alloc) 0)
                       (set! (.-refs? alloc) false)
                       (set! (.-held alloc) nil)
                       (.fill (.-facts alloc) false)
                       (recur (read-all db alloc tx)))
                   cells))
        real (settle alloc false)
        cells (if real (resolve-cells db alloc real staged) staged)]
    [(reduce-kv
      (fn [m a held] (assoc m a (persistent! held)))
      {}
      (reduce-kv
      (fn [d e fields]
        (reduce-kv
         (fn [d a after]
           (if (get-in db [:schema a :many?])
             (if (array? after)
               ;; The values that came, or the one that went.
               (reduce-kv (fn [d v w] (note-change d a [e v] w)) d (aget after 0))
               (let [before (storage/lookup (table db a) e)]
                 (if (= before after)
                   d
                   (let [d (reduce #(if (contains? after %2) %1 (note-change %1 a [e %2] -1)) d before)]
                     (reduce #(if (contains? before %2) %1 (note-change %1 a [e %2] 1)) d after)))))
             (let [before (storage/lookup-one (table db a) e)
                   v (first after)]
               (if (= before v)
                 d
                 (cond-> d
                   (some? before) (note-change a [e before] -1)
                   (some? v) (note-change a [e v] 1))))))
         d fields))
      {} cells))
     (.-top alloc)
     (reported alloc real)]))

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
          ;; Each entity the changes name, and whether a fact was added to it.
          ;; The IDs are numbers, so a plain map can hold them. It is dropped
          ;; when this column has been staged.
          ^js touched (js/Map.)
          ;; A derived attribute of one value must not be given two. Of the
          ;; entities that would be, the error names the one with the lowest
          ;; ID, whatever order the changes arrive in.
          single? (and derived? (not many?))
          broken (when single? (volatile! nil))]
      (reduce-kv
       (fn [_ pair w]
         (let [e (nth pair 0)]
           (when (and (:unique? spec) (pos? w)) (check-unique spec a t (nth pair 1)))
           (.set touched e (or (pos? w) (true? (.get touched e))))
           nil))
       nil changes)
      (.forEach touched
                (fn [added? e]
                  (when (and single? added? (> (count (storage/lookup t e)) 1)
                             (or (nil? @broken) (< e @broken)))
                    (vreset! broken e))
                  (let [fields (or (.get edits e) (get dir e) #{})]
                    (if added?
                      (when-not (contains? fields a) (.set edits e (conj fields a)))
                      ;; The first of its values, if it has one, says so.
                      (when (or (not many?) (nil? (storage/lookup-one t e)))
                        (.set edits e (disj fields a)))))))
      (when-some [e (when single? @broken)]
        (throw (ex-info "Derived attribute produced multiple values" {:attribute a :id e})))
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
