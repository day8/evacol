(ns evacol.pull
  "Read entities as maps. A flat pattern reads columns. A nested pattern
   also follows references, for a whole batch of entities at a time."
  (:require [evacol.facts :as facts]
            [evacol.storage :as storage]))

;; A compiled pattern. fields are its plain attributes and manys says
;; which of them are many-valued. A link leads to the entities of another
;; level, or to bare IDs when it has no level. A loop leads back to the
;; level that holds it. keys are the keys of a row in column order: the
;; fields, then the links. Only the first proof columns hold facts of the
;; entity itself.
(deftype Level [^:mutable all? ^:mutable fields ^:mutable manys ^:mutable links ^:mutable loops
                ^:mutable keys ^:mutable proof])
(deftype Join [key attr back? many? level depth])

;; One entity on the path of a level that repeats: its map so far, the
;; loop being followed and the maps of that loop's targets.
(deftype Frame [i left before ^:mutable m ^:mutable q ^:mutable ids ^:mutable p ^:mutable acc])

(declare pull rows)

(defn- backwards
  "The attribute that an entry such as :_manager reads from value to
   entity, or nil. A declared attribute of that very name is read as itself."
  [tables x]
  (when (and (keyword? x) (not (contains? tables x)) (= "_" (.charAt (name x) 0)))
    (let [a (keyword (namespace x) (subs (name x) 1))]
      (when (contains? tables a) a))))

(defn- spelling
  "A keyword's text. Two keywords of one text need not be one object."
  [^Keyword k]
  (.-fqn k))

;; What a plain entry is compiled with, where a map gives a pattern.
(def ^:private plain (js-obj))

(defn- compile-level
  "Check a pattern at every depth and turn it into levels."
  [db attrs]
  (when-not (vector? attrs)
    (throw (ex-info "Pull expects an attribute vector" {:attrs attrs})))
  (let [tables (:tables db)
        schema (:schema db)
        level (Level. false nil nil nil nil nil 0)
        fields (array)
        ;; What each name in the pattern stands for: true for a field, or
        ;; the join of a key. A map decides over a plain entry, and the
        ;; later of two maps decides between them.
        names (js/Map.)
        join (fn [_ k sub]
               (let [a (or (backwards tables k) k)
                     spec (get schema a)
                     back? (not (identical? a k))
                     many? (or back? (true? (:many? spec)))]
                 (when-not (contains? tables a)
                   (throw (ex-info "Unknown attribute" {:attribute a})))
                 (when-not (= :ref (:type spec))
                   (throw (ex-info (if back?
                                     "A reverse pull needs a reference attribute"
                                     "A nested pull needs a reference attribute")
                                   {:attribute a})))
                 (.set names (spelling k)
                       (cond
                         (identical? plain sub) (Join. k a back? many? nil nil)
                         (vector? sub) (Join. k a back? many? (compile-level db sub) nil)
                         (= '... sub) (Join. k a back? many? level 0)
                         (and (js/Number.isInteger sub) (pos? sub)) (Join. k a back? many? level sub)
                         :else (throw (ex-info "A map in a pull needs a pattern, ... or a depth"
                                               {:attribute k :pattern sub}))))
                 nil))
        links (array)
        back (array)
        loops (array)]
    (dotimes [i (count attrs)]
      (let [x (nth attrs i)]
        (cond
          (map? x) (reduce-kv join nil x)
          (contains? tables x) (when-not (.has names (spelling x))
                                 (.set names (spelling x) true)
                                 (.push fields x))
          (= '* x) (set! (.-all? level) true)
          (= :db/id x) nil
          (backwards tables x) (when-not (.has names (spelling x)) (join nil x plain))
          :else (throw (ex-info "Unknown attribute" {:attribute x})))))
    ;; Forward links come first. Only their values show that an entity exists.
    (.forEach names (fn [j]
                      (when-not (true? j)
                        (.push (cond (some? (.-depth ^Join j)) loops (.-back? ^Join j) back :else links) j))))
    (set! (.-fields level) (.filter fields #(true? (.get names (spelling %)))))
    (set! (.-manys level) (.map (.-fields level) #(true? (:many? (get schema %)))))
    (set! (.-links level) (.concat links back))
    (set! (.-loops level) loops)
    (set! (.-keys level) (.concat (.-fields level) (.map (.-links level) #(.-key ^Join %))))
    (set! (.-proof level) (+ (alength (.-fields level)) (alength links)))
    level))

(defn- same?
  "Is b the pattern a, which has been compiled? A list equals a vector of
   the same entries and is no pattern, so equality alone cannot say. A
   sorted map is taken for a new pattern: it throws when it is asked for a
   key that it cannot compare with its own."
  [a b]
  (cond
    (identical? a b) true
    (vector? a) (and (vector? b)
                     (== (count a) (count b))
                     (loop [i 0]
                       (or (== i (count a))
                           (and (same? (nth a i) (nth b i)) (recur (inc i))))))
    (map? a) (and (map? b)
                  (not (sorted? b))
                  (== (count a) (count b))
                  (reduce-kv (fn [_ k sub]
                               (or (and (contains? b k) (same? sub (get b k)))
                                   (reduced false)))
                             true a))
    :else (= a b)))

;; The levels last compiled for each pattern, by the pattern's hash. They
;; hold no database state, so they serve every database of one schema. A
;; pattern written in place is a new vector at every call and still finds
;; its levels here.
(defonce ^:private plans (js/Map.))

(defn- plan [db attrs]
  (let [schema (:schema db)
        code (hash attrs)
        hit (.get plans code)]
    (if (and hit (identical? schema (aget hit 0)) (same? (aget hit 1) attrs))
      (aget hit 2)
      (let [level (compile-level db attrs)]
        (when (< 255 (.-size plans)) (.clear plans))
        (.set plans code #js [schema attrs level])
        level))))

(defn- held?
  "Whether the directory holds an entity, which it does while the entity
   has a fact."
  [dir e]
  (contains? dir e))

(defn has-facts?
  "Whether an entity has a fact. A pull gives only such an entity a map of
   its own, and so only such an entity shows the entities that refer to it."
  [db e]
  (held? (:directory db) e))

(defn- survey
  "How to read a batch of IDs: an order to visit them in, unless they
   already ascend, or what the directory knows of each when a lookup per
   ID is cheaper than a walk."
  [db ids]
  (let [n (alength ids)
        ordered? (loop [i 0 prev 0 ordered? true]
                   (if (== i n) ordered?
                       (let [e (aget ids i)]
                         (facts/check-id e)
                         (recur (inc i) e (and ordered? (<= prev e))))))
        ;; Avoid sorting a small scattered request or walking thousands
        ;; of intervening blocks for distant, already ordered IDs. One ID
        ;; needs no walk at all.
        points? (or (== n 1)
                    (and (< n 128)
                         (or (not ordered?) (> (- (aget ids (dec n)) (aget ids 0)) (* 512 n)))))
        dir (:directory db)]
    #js [(when-not (or ordered? points?)
           (let [order (js/Uint32Array. n)]
             (dotimes [i n] (aset order i i))
             (.sort order (fn [i j] (- (aget ids i) (aget ids j))))))
         ;; An unknown entity in a scattered request costs no lookups.
         (when points? (.map ids #(held? dir %)))]))

(defn- members
  "The IDs of a set, or the one ID that stands for a set of one, as an
   array. The map inside a set is walked without making a sequence of it."
  [entry]
  (cond
    (number? entry) (array entry)
    (instance? PersistentHashSet entry)
    (reduce-kv (fn [ids id _] (.push ids id) ids) (array) (.-hash-map ^PersistentHashSet entry))
    :else (to-array entry)))

(defn- column
  "One attribute's values in request order. A hole reads as nil. The
   values of a many-valued attribute are a set, or an array for a caller
   that follows them."
  [t many? ids how arrays?]
  (let [n (alength ids)
        col (js/Array. n)]
    (if-some [known (aget how 1)]
      (dotimes [i n]
        (when (aget known i)
          (let [e (aget ids i)
                v (if many? (storage/lookup t e) (storage/lookup-one t e))]
            (when (if many? (seq v) (some? v))
              (aset col i (if (and many? arrays?) (members v) v))))))
      (storage/gather! t many? ids (aget how 0) col arrays?))
    col))

(defn- references
  "Where a join leads from each ID: one ID, or an array of them when the
   join can lead to many. A reverse join that is not followed keeps the
   entry of the reverse index as it is."
  [tables ^Join j ids how]
  (let [t (get tables (.-attr j))]
    (if (.-back? j)
      (let [index (:index t)
            follow? (or (.-level j) (.-depth j))
            n (alength ids)
            col (js/Array. n)]
        (dotimes [i n]
          (when-some [entry (get index (aget ids i))]
            (aset col i (if follow? (members entry) entry))))
        col)
      (column t (.-many? j) ids how true))))

(defn ascending
  "The distinct IDs of an array in ascending order, which is often how
   they arrive, as a new array."
  [ids]
  (let [n (alength ids)
        sorted (if (loop [i 1] (or (>= i n) (and (<= (aget ids (dec i)) (aget ids i)) (recur (inc i)))))
                 ids
                 (.sort (js/Uint32Array. ids)))
        out (array)]
    (loop [i 0 prev 0]
      (when (< i n)
        (let [id (aget sorted i)]
          (when-not (== id prev) (.push out id))
          (recur (inc i) id))))
    out))

(defn- position
  "Where an ID is in the ascending array that holds it. References often
   arrive in order, so the place after the last one found is tried first."
  [ids id near]
  (let [next (inc near)]
    (cond
      (== (aget ids near) id) near
      (and (< next (alength ids)) (== (aget ids next) id)) next
      :else (loop [lo 0 hi (dec (alength ids))]
              (let [mid (unsigned-bit-shift-right (+ lo hi) 1)
                    x (aget ids mid)]
                (cond (== x id) mid
                      (< x id) (recur (inc mid) hi)
                      :else (recur lo (dec mid))))))))

(defn overflow?
  "Whether an error is the engine's own for a call stack that ran out.
   V8 and JavaScriptCore name the call stack in it, and SpiderMonkey the
   recursion."
  [error]
  (and (not (instance? ExceptionInfo error))
       (some? (re-find #"(?i)call stack|recursion" (str (.-message error))))))

(defn- unhashed?
  "Whether a value is a map or a set that has not been asked for its hash.
   One that has been asked keeps the answer, and by then every map and
   set inside it has been asked too."
  [v]
  (cond
    (instance? PersistentArrayMap v) (nil? (.-__hash ^PersistentArrayMap v))
    (instance? PersistentHashMap v) (nil? (.-__hash ^PersistentHashMap v))
    (instance? PersistentHashSet v) (nil? (.-__hash ^PersistentHashSet v))
    :else false))

(defn- push-unhashed!
  "Push every second element of an array, from a start, that is a map or
   a set with no hash yet."
  [arr start stack]
  (loop [i start]
    (when (< i (alength arr))
      (let [v (aget arr i)]
        (when (unhashed? v) (.push stack v)))
      (recur (+ i 2)))))

(defn- push-inside!
  "Push the maps and sets with no hash yet that are the values of a
   pulled map or the members of a set. A set of more than eight asked
   each member for its hash as it was built, so only a smaller set is
   looked into."
  [x stack]
  (cond
    (instance? PersistentArrayMap x)
    (push-unhashed! (.-arr ^PersistentArrayMap x) 1 stack)
    (instance? PersistentHashMap x)
    (reduce-kv (fn [_ _ v] (when (unhashed? v) (.push stack v)) nil) nil x)
    :else
    (let [members (.-hash-map ^PersistentHashSet x)]
      (when (instance? PersistentArrayMap members)
        (push-unhashed! (.-arr ^PersistentArrayMap members) 0 stack)))))

(defn- hash-inside!
  "Ask each of these maps for its hash, and before it every map and set
   inside it, the deepest first. The hash of a map descends on the call
   stack through every map inside it that has none, and a chain of
   references can be longer than the call stack is deep. Asked in this
   order, each finds the hash of what it holds already there. The path
   of the walk is kept in an array."
  [maps]
  (let [stack (array)
        ;; Where in the stack each map or set of the current path is.
        ;; What is inside it lies above it.
        path (array)]
    (dotimes [k (alength maps)]
      (.push stack (aget maps k))
      (loop []
        (let [top (dec (alength stack))]
          (when-not (neg? top)
            (let [x (aget stack top)]
              (cond
                ;; Everything inside it has its hash.
                (and (pos? (alength path)) (== top (aget path (dec (alength path)))))
                (do (hash x) (.pop path) (.pop stack))
                ;; Reached before by another way.
                (not (unhashed? x))
                (.pop stack)
                :else
                (do (push-inside! x stack)
                    (if (== top (dec (alength stack)))
                      (do (hash x) (.pop stack))
                      (.push path top))))
              (recur))))))))

(defn- set-of
  "A set of maps for different IDs, so no two of them are equal and a
   small set needs no comparison at all. A set of more than eight asks
   each map for its hash, which fails for a map that nests deeper than
   the call stack. deep? says that the caller takes a map of any depth:
   the set is then built again, with what is inside the maps asked
   first. Few maps nest that deep, so the plain way is tried first and a
   map that does not costs nothing more.

   The second try can fail as the first did. A set compares maps that
   may be equal, and two maps of more than eight keys can agree, key
   after key and level after level, down a chain each of its own. No
   hash ends that comparison, so the failure is told by name, with the
   error of the engine as its cause. Any other error is thrown as it is.

   A caller that puts the maps in the rows of a set or of a view leaves
   deep? false. It refuses a map that nests too deep to compare by the
   failure of its hash, and a hash that was there already would let such
   a map in."
  [maps deep?]
  (let [n (alength maps)]
    (cond
      (<= n (.-HASHMAP-THRESHOLD PersistentArrayMap))
      (let [kvs (js/Array. (* 2 n))]
        (dotimes [i n]
          (aset kvs (* 2 i) (aget maps i))
          (aset kvs (inc (* 2 i)) nil))
        (PersistentHashSet. nil (PersistentArrayMap. nil n kvs nil) nil))
      deep?
      (try (.fromArray PersistentHashSet maps true)
           (catch :default error
             (when-not (overflow? error) (throw error))
             (hash-inside! maps)
             (try (.fromArray PersistentHashSet maps true)
                  (catch :default error
                    (throw (if (overflow? error)
                             (ex-info (str "A set of pulled maps nests too deep to compare. "
                                           "Give the recursion a depth, as in {:manager 100}.")
                                      {:maps n} error)
                             error))))))
      :else (.fromArray PersistentHashSet maps true))))

(defn- follow!
  "Replace each reference in a link's column by the map it leads to, or
   by a set of them. Each target is read once, however many refer to it."
  [db ^Join j col deep?]
  (let [n (alength col)]
    (if-some [level (.-level j)]
      (let [many? (.-many? j)
            all (array)]
        (dotimes [i n]
          (when-some [v (aget col i)]
            (if many?
              (dotimes [k (alength v)] (.push all (aget v k)))
              (.push all v))))
        (when (pos? (alength all))
          ;; Sorting the targets finds the distinct ones and puts them in
          ;; the order that reads them fastest.
          (let [kids (ascending all)
                maps (rows db level kids true deep?)]
            (loop [i 0 at 0]
              (when (< i n)
                (recur (inc i)
                       (if-some [v (aget col i)]
                         (if many?
                           (let [at (areduce v k at at
                                             (let [at (position kids (aget v k) at)]
                                               (aset v k (aget maps at))
                                               at))]
                             (aset col i (set-of v deep?))
                             at)
                           (let [at (position kids v at)]
                             (aset col i (aget maps at))
                             at))
                         at)))))))
      ;; An underscore entry outside a map. Its IDs stay as they are.
      (dotimes [i n]
        (when-some [v (aget col i)] (aset col i (storage/entry-set v)))))))

(defn- pulled
  "Build one row at its final size, or nil for an unknown entity. Only
   the first `proof` columns hold facts of the entity itself."
  [dir known e keys cols proof i]
  (let [nf (alength keys)
        found (loop [f 0 c 0]
                (if (== f nf) c
                    (recur (inc f) (if (nil? (aget cols f i)) c (inc c)))))]
    ;; A value proves the entity exists. Only an empty row needs the
    ;; directory, unless a scattered request has already read it.
    (when (or (if (== proof nf)
                (pos? found)
                (loop [f 0] (and (< f proof) (or (some? (aget cols f i)) (recur (inc f))))))
              (if known (aget known i) (held? dir e)))
      (let [kvs (js/Array. (* 2 (inc found)))]
        (aset kvs 0 :db/id)
        (aset kvs 1 e)
        (loop [f 0 j 2]
          (when (< f nf)
            (let [v (aget cols f i)]
              (recur (inc f)
                     (if (nil? v) j
                         (do (aset kvs j (aget keys f))
                             (aset kvs (inc j) v)
                             (+ j 2)))))))
        ;; The same map types as assoc. A wide row needs a hash map.
        (if (< found (.-HASHMAP-THRESHOLD PersistentArrayMap))
          (PersistentArrayMap. nil (inc found) kvs nil)
          (.fromArray PersistentHashMap kvs true))))))

(def ^:private everything '[*])

(defn- fixed
  "Each ID's map without the loops of its level, or nil where the entity
   has no facts."
  [db ^Level level ids deep?]
  (let [n (alength ids)
        how (survey db ids)
        tables (:tables db)
        links (.-links level)
        followed (.map links (fn [j]
                               (let [col (references tables j ids how)]
                                 (follow! db j col deep?)
                                 col)))
        out (js/Array. n)]
    (if (.-all? level)
      (dotimes [i n]
        (aset out i (when-some [m (pull db everything (aget ids i))]
                      (areduce links q m m
                               (if-some [v (aget followed q i)]
                                 (assoc m (.-key ^Join (aget links q)) v)
                                 m)))))
      (let [fields (.-fields level)
            manys (.-manys level)
            cols (.concat (.map fields (fn [a f] (column (get tables a) (aget manys f) ids how false)))
                          followed)
            keys (.-keys level)
            proof (.-proof level)
            dir (:directory db)
            known (aget how 1)]
        (dotimes [i n]
          (aset out i (pulled dir known (aget ids i) keys cols proof i)))))
    out))

(defn- grown
  "Rows of a level that repeats itself along its loops. Every entity the
   loops can reach is read in one batch. Each row is then assembled from
   those parts along its own path."
  [db ^Level level ids stub? deep?]
  (let [loops (.-loops level)
        nl (alength loops)
        tables (:tables db)
        at (js/Map.)
        found (array)
        note (fn [into id]
               (let [size (.-size at)]
                 (.set at id -1)
                 (when (< size (.-size at)) (.push found id) (.push into id))))
        roots (array)
        _ (dotimes [k (alength ids)] (note roots (aget ids k)))
        ;; No path is longer than its depths allow together.
        bound (areduce loops q total 0
                       (let [depth (.-depth ^Join (aget loops q))]
                         (if (zero? depth) js/Infinity (+ total depth))))
        _ (loop [frontier (ascending roots) round 0]
            (when (and (pos? (alength frontier)) (< round bound))
              (let [how (survey db frontier)
                    reached (array)]
                (dotimes [q nl]
                  (let [col (references tables (aget loops q) frontier how)]
                    (dotimes [i (alength frontier)]
                      (when-some [v (aget col i)]
                        (if (number? v)
                          (note reached v)
                          (dotimes [k (alength v)] (note reached (aget v k))))))))
                (recur (ascending reached) (inc round)))))
        nodes (ascending found)
        n (alength nodes)
        _ (dotimes [i n] (.set at (aget nodes i) i))
        base (fixed db level nodes deep?)
        how (survey db nodes)
        refs (.map loops #(references tables % nodes how))
        on-path (js/Uint8Array. n)
        ;; A map built without meeting its own path is the same on every
        ;; path, so it is kept. A depth makes it depend on the levels left.
        kept (when (.every loops #(zero? (.-depth ^Join %))) (js/Array. n))
        cuts (array 0)
        stack (array)
        open (fn [i left]
               (aset on-path i 1)
               (.push stack (Frame. i left (aget cuts 0) (aget base i) 0 nil 0 nil)))
        ;; A chain of references can be longer than the call stack is
        ;; deep, so the entities of the current path are kept in a stack.
        build (fn [root left]
                (open root left)
                (loop []
                  (let [^Frame f (aget stack (dec (alength stack)))
                        q (.-q f)]
                    (cond
                      ;; Every loop of this entity is in its map.
                      (== q nl)
                      (let [m (.-m f)]
                        (.pop stack)
                        (aset on-path (.-i f) 0)
                        (when (and kept (== (.-before f) (aget cuts 0)))
                          (aset kept (.-i f) m))
                        (if (zero? (alength stack))
                          m
                          (let [^Frame above (aget stack (dec (alength stack)))]
                            (.push (.-acc above) m)
                            (recur))))
                      ;; Begin the next loop, if the entity has it.
                      (nil? (.-ids f))
                      (do (if-some [v (aget refs q (.-i f))]
                            (do (set! (.-ids f) (if (number? v) (array v) v))
                                (set! (.-p f) 0)
                                (set! (.-acc f) (array)))
                            (set! (.-q f) (inc q)))
                          (recur))
                      ;; Every target of this loop has its map.
                      (== (.-p f) (alength (.-ids f)))
                      (let [^Join j (aget loops q)
                            acc (.-acc f)]
                        (set! (.-m f) (assoc (.-m f) (.-key j)
                                             (if (.-many? j) (set-of acc deep?) (aget acc 0))))
                        (set! (.-ids f) nil)
                        (set! (.-q f) (inc q))
                        (recur))
                      :else
                      (let [id (aget (.-ids f) (.-p f))
                            room (aget (.-left f) q)
                            c (.get at id)]
                        (set! (.-p f) (inc (.-p f)))
                        (cond
                          ;; Past the depth, or a target with no facts.
                          (or (zero? room) (nil? (aget base c)))
                          (.push (.-acc f) {:db/id id})
                          (and kept (some? (aget kept c)))
                          (.push (.-acc f) (aget kept c))
                          ;; Back at an entity of this path.
                          (== 1 (aget on-path c))
                          (do (aset cuts 0 (inc (aget cuts 0)))
                              (.push (.-acc f) {:db/id id}))
                          :else
                          (open c (if (neg? room)
                                    (.-left f)
                                    (let [less (.slice (.-left f))]
                                      (aset less q (dec room))
                                      less))))
                        (recur))))))
        left (.map loops #(if (zero? (.-depth ^Join %)) -1 (.-depth ^Join %)))
        out (js/Array. (alength ids))]
    (dotimes [k (alength ids)]
      (let [i (.get at (aget ids k))]
        (aset out k (cond
                      (nil? (aget base i)) (when stub? {:db/id (aget ids k)})
                      (and kept (some? (aget kept i))) (aget kept i)
                      :else (build i left)))))
    out))

(defn- rows
  "The map of each ID under a level, in request order. An entity with no
   facts gives nil, or a map of its ID alone when stub? says that the
   caller holds a reference to it. deep? says that the caller takes a map
   however deep it nests."
  [db ^Level level ids stub? deep?]
  (if (pos? (alength (.-loops level)))
    (grown db level ids stub? deep?)
    (let [out (fixed db level ids deep?)]
      (when stub?
        (dotimes [i (alength ids)]
          (when (nil? (aget out i)) (aset out i {:db/id (aget ids i)}))))
      out)))

(defn- pull-id [db attrs e]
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
        ;; Only a keyword is looked up: a map would be compared with every
        ;; attribute name.
        m (reduce
           (fn [m a]
             (if (= a :db/id)
               m
               (if-some [t (when (keyword? a) (get tables a))]
                 (if (or all? (contains? present a))
                   (assoc m a (if (:many? (get schema a))
                                (storage/lookup t e)
                                (storage/lookup-one t e)))
                   m)
                 (reduced tables))))
           (when present {:db/id e}) (if all? present attrs))]
    (if (identical? m tables)
      (aget (rows db (plan db attrs) #js [e] false true) 0)
      m)))

(defn pull [db attrs e]
  (if (vector? e)
    (if-some [id (facts/lookup db e)]
      (pull-id db attrs id)
      ;; A lookup ref that names no entity is a missing entity. The pattern
      ;; is still checked, as it is for an ID that no entity has.
      (do (when-not (vector? attrs)
            (throw (ex-info "Pull expects an attribute vector" {:attrs attrs})))
          (when-not (= (quote [*]) attrs) (plan db attrs))
          nil))
    (pull-id db attrs e)))

(defn- some-lookup?
  "Whether a batch of IDs holds a lookup ref."
  [ids n]
  (loop [i 0]
    (cond (== i n) false
          (number? (aget ids i)) (recur (inc i))
          (vector? (aget ids i)) true
          :else (recur (inc i)))))

;; Stands in a batch for a lookup ref that names no entity.
(def ^:private nobody (js-obj))

(defn pull-many [db attrs ids]
  (when-not (vector? attrs)
    (throw (ex-info "Pull expects an attribute vector" {:attrs attrs})))
  (let [all? (= attrs '[*])
        tables (:tables db)
        flat? (or all? (every? #(or (= :db/id %) (contains? tables %)) attrs))
        level (when-not flat? (plan db attrs))
        ids (to-array ids)
        n (alength ids)]
    (cond
      (zero? n) []
      ;; A lookup ref stands for the ID of its entity. One that names no
      ;; entity gives nil, as an ID that no entity has does.
      (some-lookup? ids n)
      (let [find (facts/resolver db)
            found (.map ids #(if (vector? %) (or (find %) nobody) %))
            pulled (pull-many db attrs (.filter found #(not (identical? nobody %))))]
        (loop [i 0 j 0 out (transient [])]
          (cond
            (== i n) (persistent! out)
            (identical? nobody (aget found i)) (recur (inc i) j (conj! out nil))
            :else (recur (inc i) (inc j) (conj! out (nth pulled j))))))
      all? (mapv #(pull db attrs %) ids)
      flat?
      (let [fields (to-array (disj (set attrs) :db/id))
            how (survey db ids)
            ;; One array of values per attribute, in request order. Rows
            ;; are built once all their values are known.
            schema (:schema db)
            cols (.map fields #(column (get tables %) (:many? (get schema %)) ids how false))
            dir (:directory db)
            known (aget how 1)
            out (js/Array. n)]
        (dotimes [i n]
          (aset out i (pulled dir known (aget ids i) fields cols (alength fields) i)))
        (vec out))
      :else (do (dotimes [i n] (facts/check-id (aget ids i)))
                (vec (rows db level ids false true))))))

(defn each
  "The map of each ID in an ascending array of distinct IDs, as an array.
   An ID with no facts gives a map of the ID alone, as a reference to it
   does inside a pull: the caller found the entity and so refers to it.
   deep? says that the caller hashes and compares none of the maps, so a
   map may nest as deep as d/pull allows. Without it the maps are for the
   rows of a set or of a view, which hash and compare them, so a map too
   deep for that is not made ready for it."
  ([db attrs ids] (each db attrs ids false))
  ([db attrs ids deep?] (rows db (plan db attrs) ids true deep?)))

(defn sources
  "What a pattern can read. :forward is the attributes whose facts about
   an entity it reads, :reverse those it reads from value to entity.
   :all? says that some level reads every attribute, :nested? that it
   reads the facts of an entity other than the one pulled, and :recursive?
   that some level repeats itself, so that the data decides how deep a
   map nests."
  [db attrs]
  (let [seen (js/Set.)
        forward (volatile! #{})
        reverse (volatile! #{})
        all? (volatile! false)
        nested? (volatile! false)
        recursive? (volatile! false)
        walk (fn walk [^Level level]
               (when-not (.has seen level)
                 (.add seen level)
                 (when (.-all? level) (vreset! all? true))
                 (when (pos? (alength (.-loops level))) (vreset! recursive? true))
                 (vswap! forward into (.-fields level))
                 (doseq [^Join j (concat (.-links level) (.-loops level))]
                   (vswap! (if (.-back? j) reverse forward) conj (.-attr j))
                   (when (or (.-level j) (some? (.-depth j))) (vreset! nested? true))
                   (when-some [sub (.-level j)] (walk sub)))))]
    (walk (plan db attrs))
    {:forward @forward :reverse @reverse :all? @all? :nested? @nested? :recursive? @recursive?}))
