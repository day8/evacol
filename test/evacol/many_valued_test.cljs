(ns evacol.many-valued-test
  "Writes to many-valued attributes. For an entity with many values a
   transaction that only adds values, or only retracts one, keeps what it
   changes and not the set of the values, and storage puts a new value
   before the others of its entity without packing them again. The first
   test runs a seeded stream of transactions, in every form in which a
   many-valued attribute is written, beside a plain model: for each
   attribute a map from an entity to its values in stored order. The
   second counts the work of one write to an entity with 20,000 values,
   and the next two the searches of one transaction with many writes. The
   last six are single cases: a report that lists what went before what
   came, a value that two entities of one block share, a block of
   booleans, a block that shrinks to one row and to none, the hash of a
   table after each kind of write, and a transaction whose stored order
   depends on how many values are left. None reads a clock."
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.set :as set]
            [evacol.core :as d]
            [evacol.live :as live]
            [evacol.storage :as storage]))

(defn- rng [seed]
  (let [s (volatile! (inc (mod seed 2147483646)))]
    (fn [n]
      (vswap! s #(mod (* 48271 %) 2147483647))
      (mod (quot @s 7) n))))

(defn- pick [r xs] (nth xs (r (count xs))))

(def ^:private many [:nums :marks :alias :tags :kinds :scores :spans :notes :flags :friend :handle])
(def ^:private single [:name :email :boss])
(def ^:private derived [:nums2 :pals])
(def ^:private many? (set many))

(defn- schema [block-size]
  (let [o {:block-size block-size}
        m (fn [spec] (merge spec o {:many? true}))]
    {:name (merge {:type :string} o)
     :email (merge {:type :string :unique? true :upsert? true} o)
     :boss (merge {:type :ref} o)
     :nums (m {:type :int})
     :marks (m {:type :int :index? true})
     :alias (m {:type :string})
     :tags (m {:type :keyword :index? true})
     :kinds (m {:type :keyword})
     :scores (m {:type :double})
     :spans (m {:type :long :index? true})
     :notes (m {:type :any})
     :flags (m {:type :boolean})
     :friend (m {:type :ref})
     :handle (m {:type :string :unique? true :upsert? true})}))

(defn- value
  "A value of a, from a range that the values of a crowded entity half fill."
  [r a span]
  (case a
    :nums (- (r (* 2 span)) span)
    :marks (r (* 2 span))
    :alias (str "a" (r (* 2 span)))
    :tags (keyword (str "t" (r (* 2 span))))
    :kinds (keyword (str "k" (r 24)))
    ;; A whole number has the hash of the one 2,147,483,647 above it. Half
    ;; the scores are one of 48 whole numbers, or stand that far above
    ;; one, once or twice, so that up to three of them share a hash. The
    ;; other half are quarters.
    :scores (if (zero? (r 2))
              (+ (r 48) (* 2147483647 (r 3)))
              (/ (r (* 8 span)) 4))
    ;; So `x + 2^32` has the hash of `x + 2`, and both can be drawn.
    :spans (+ (r span) (* 4294967296 (r 3)))
    ;; A vector and a list of the same items are one value in two forms.
    :notes (let [i (r 60) j (r 3)]
             (case (r 6) 0 i 1 (str "s" i) 2 (keyword (str "n" i)) 3 [i j] 4 (list i j) {:k i}))
    :flags (zero? (r 2))
    :friend (inc (r (+ 40 (* 2 span))))
    :handle (str "h" (r 500))))

(defn- some-values [r a span n]
  (loop [out [] seen #{} tries 0]
    (if (or (= n (count out)) (> tries (* 6 (inc n))))
      out
      (let [v (value r a span)]
        (if (contains? seen v)
          (recur out seen (inc tries))
          (recur (conj out v) (conj seen v) (inc tries)))))))

(defn- collection [r a span]
  (let [vs (some-values r a span (+ 2 (r 11)))]
    (case (r 3) 0 vs 1 (set vs) (apply list vs))))

(defn- people
  "Forty people. The first two are crowded: `sizes` says how many values
   each has of which attributes. Everyone else has up to thirteen of each,
   so some have more than eight. Two report to the first."
  [r span sizes]
  (mapv (fn [e]
          (reduce (fn [m a]
                    (let [n (get-in sizes [e a] (r 14))
                          vs (if (= a :handle)
                               (mapv #(str "h" e "-" %) (range (if (<= e 2) n (min n 3))))
                               (some-values r a span n))]
                      (cond-> m (seq vs) (assoc a vs))))
                  (cond-> {:db/id e :name (str "N" (mod e 9)) :email (str "u" e)}
                    (#{3 4} e) (assoc :boss 1))
                  many))
        (range 1 41)))

;; The model: for a many-valued attribute a map from an entity to a vector
;; of its values in stored order, and for any other a map to the value.
(defn- read-model [db]
  {:order (into {} (map (fn [a] [a (reduce (fn [m [e v]] (update m e (fnil conj []) v)) {} (d/datoms db a))]))
                (concat many derived))
   :one (into {} (map (fn [a] [a (into {} (map vec) (d/datoms db a))])) single)})

(defn- staged
  "The values of a for e at this point of a transaction, as a set."
  [st a e]
  (or (get-in st [:sets a e]) (set (get-in st [:order a e]))))

(defn- edit [st a e f]
  (assoc-in st [:sets a e] (f (staged st a e))))

(defn- named
  "The entity that has the email of a lookup ref, or nil."
  [st ref]
  (some (fn [[e v]] (when (= v (second ref)) e)) (get-in st [:one :email])))

(defn- wipe
  "Take away every fact of e and every reference to it."
  [st e]
  (let [st (reduce (fn [st a] (if (seq (staged st a e)) (edit st a e (constantly #{})) st)) st many)
        st (reduce (fn [st a] (update-in st [:one a] dissoc e)) st single)
        st (reduce (fn [st other] (if (contains? (staged st :friend other) e) (edit st :friend other #(disj % e)) st))
                   st (distinct (concat (keys (get-in st [:order :friend])) (keys (get-in st [:sets :friend])))))]
    (update-in st [:one :boss] (fn [m] (into {} (remove (fn [[_ b]] (= b e))) m)))))

(defn- model-op
  "One operation of a transaction, applied to the model. ids says what
   each temporary ID, and each map with no ID, stands for."
  [st ids i form]
  (let [entity (fn [st e] (cond (vector? e) (named st e) (nil? e) (ids [:at i]) (neg? e) (ids e) :else e))
        target (fn [st a v]
                 (cond (not (#{:friend :boss} a)) v
                       (vector? v) (named st v)
                       (neg? v) (ids v)
                       :else v))
        add (fn [st e a raw]
              (let [v (target st a raw)]
                (cond (or (nil? e) (nil? v)) (assoc st :refused true)
                      (many? a) (edit st a e #(conj % v))
                      :else (assoc-in st [:one a e] v))))]
    (if (map? form)
      (let [e (entity st (:db/id form))]
        (reduce-kv (fn [st a v]
                     (cond (= a :db/id) st
                           ;; A lookup ref is one reference, not a collection of two.
                           (and (many? a) (not (and (= a :friend) (vector? v) (keyword? (first v)))))
                           (reduce #(add %1 e a %2) st v)
                           :else (add st e a v)))
                   st form))
      (let [[op e a raw] form
            e (entity st e)]
        (case [op (count form)]
          [:db/add 4] (add st e a raw)
          [:db/retract 4] (let [v (target st a raw)]
                            (cond (nil? v) (assoc st :refused true)
                                  (nil? e) st
                                  (many? a) (if (contains? (staged st a e) v) (edit st a e #(disj % v)) st)
                                  (= v (get-in st [:one a e])) (update-in st [:one a] dissoc e)
                                  :else st))
          [:db/retract 3] (cond (nil? e) st
                                (many? a) (if (seq (staged st a e)) (edit st a e (constantly #{})) st)
                                :else (update-in st [:one a] dissoc e))
          [:db/retractEntity 2] (if (some? e) (wipe st e) st))))))

(declare model-op)

(defn- soft-ids
  "What each temporary ID and each map with no ID stands for: the entity
   that has its email or its handle when the transaction reaches the map,
   or a new one, whose ID the report gives. A refused transaction has no
   report, and a number stands in."
  [st tx report]
  (first
   (reduce-kv
    (fn [[ids st] i form]
      (let [id (:db/id form)
            ids (if (and (map? form) (or (nil? id) (and (number? id) (neg? id))))
                  (let [email (:email form)
                        handle (first (:handle form))
                        holder (or (when email (named st [:email email]))
                                   (when handle
                                     (some (fn [e] (when (contains? (staged st :handle e) handle) e))
                                           (distinct (concat (keys (get-in st [:order :handle]))
                                                             (keys (get-in st [:sets :handle])))))))]
                    (assoc ids (if (nil? id) [:at i] id)
                           (or holder
                               (when-not (map? report) (+ 900000 i))
                               (if (nil? id)
                                 (some (fn [[[e v] w]] (when (and (pos? w) (= v email)) e)) (get-in report [:changes :email]))
                                 (get-in report [:tempids id])))))
                  ids)]
        [ids (model-op st ids i form)]))
    [{} st] tx)))

(defn- pals [order one]
  (set (for [[a b] (:boss one) c (get-in order [:friend b])] [a c])))

(defn- difference [was now]
  (merge (zipmap (set/difference now was) (repeat 1))
         (zipmap (set/difference was now) (repeat -1))))

(defn- expected-changes
  "The net changes of a transaction, from the model before it and the
   model's state after its last operation."
  [model st]
  (let [of-sets (reduce-kv
                 (fn [out a cells]
                   (reduce-kv (fn [out e after]
                                (let [was (set (get-in model [:order a e]))
                                      delta (difference (set (map #(vector e %) was)) (set (map #(vector e %) after)))]
                                  (if (seq delta) (update out a merge delta) out)))
                              out cells))
                 {} (:sets st))
        of-ones (reduce (fn [out a]
                          (let [delta (difference (set (map vec (get-in model [:one a]))) (set (map vec (get-in st [:one a]))))]
                            (if (seq delta) (assoc out a delta) out)))
                        of-sets single)
        friends (reduce-kv (fn [m e after] (assoc m e (vec after))) (get-in model [:order :friend]) (get-in st [:sets :friend]))
        pal-delta (difference (pals (:order model) (:one model)) (pals {:friend friends} (:one st)))]
    (cond-> of-ones
      (:nums of-sets) (assoc :nums2 (:nums of-sets))
      (seq pal-delta) (assoc :pals pal-delta))))

(defn- unique-broken? [st]
  (let [emails (vals (get-in st [:one :email]))
        handles (mapcat #(staged st :handle %)
                        (distinct (concat (keys (get-in st [:order :handle])) (keys (get-in st [:sets :handle])))))]
    (not (and (or (empty? emails) (apply distinct? emails))
              (or (empty? handles) (apply distinct? handles))))))

(defn- commit
  "The model after a transaction. A new value of an entity is stored
   before the values it had, and the new values of one transaction in the
   order in which the report lists them."
  [model st changes]
  {:one (:one st)
   :order (reduce-kv
           (fn [order a delta]
             (if (or (many? a) (some #{a} derived))
               (let [by-entity (reduce (fn [m [[e v] w]]
                                         (update m e (fn [[added gone]]
                                                       (if (pos? w)
                                                         [(conj (or added []) v) (or gone #{})]
                                                         [(or added []) (conj (or gone #{}) v)]))))
                                       {} delta)]
                 (reduce-kv (fn [order e [added gone]]
                              ;; false is a value, so the set is asked and not called.
                              (let [now (into added (remove #(contains? gone %)) (get-in order [a e]))]
                                (if (seq now) (assoc-in order [a e] now) (update order a dissoc e))))
                            order by-entity))
               order))
           (:order model) changes)})

(defn- in-stored-form
  "The model with each value of :notes in the form in which db holds it.
   A vector and a list of the same items are one value, and a block keeps
   one form of it for all its entities. A block that is packed again can
   so give an entity the form that another entity of the block was given."
  [model db]
  (let [forms (reduce (fn [m [e v]] (assoc-in m [e v] v)) {} (d/datoms db :notes))]
    (update-in model [:order :notes]
               (fn [by-entity]
                 (reduce-kv (fn [m e vs] (assoc m e (mapv #(get-in forms [e %] %) vs))) by-entity by-entity)))))

(defn- rows [cells]
  (into [] (mapcat (fn [e] (map #(vector e %) (get cells e)))) (sort (keys cells))))

(defn- gen-op [r model span]
  (let [a (pick r many)
        e (case (r 4) (0 1) (pick r [1 2]) 2 (+ 3 (r 6)) (+ 3 (r 38)))
        held (get-in model [:order a e])
        v (value r a span)
        there (if (seq held) (pick r held) v)
        other (inc (r 40))]
    (case (r 18)
      (0 1 2) [:db/add e a v]
      3 [:db/add e a there]
      (4 5) [:db/retract e a there]
      6 [:db/retract e a v]
      7 {:db/id e a [v]}
      8 {:db/id e a (collection r a span)}
      9 (if (> e 2) [:db/retract e a] [:db/retract e a there])
      10 [:db/retractEntity (if (zero? (r 3)) (+ 3 (r 38)) (value r :friend span))]
      11 [:db/add [:email (str "u" e)] a v]
      12 [:db/retract [:email (str "u" e)] a there]
      13 [:db/add e :friend [:email (str "u" other)]]
      14 [:db/retract e :friend [:email (str "u" other)]]
      15 {:db/id e :friend (pick r [[:email (str "u" other)] [[:email (str "u" other)] (value r :friend span)]])}
      16 (pick r [[:db/add e :name (str "N" (r 9))] [:db/add e :boss (pick r [1 2 1 5])] [:db/retract e :boss 1]])
      17 [:db/retractEntity [:email (str "u" (+ 3 (r 38)))]])))

(defn- gen-tx
  "One transaction: an operation, several, the same value twice, more
   operations on one entity than a transaction searches for, a collection,
   a new entity that a crowded one refers to, an entity found by its email
   or its handle, every value replaced, values of one hash that come or
   go together, a value named in its other form, a handle that changes
   hands before a map names an entity by it, or a transaction that is
   refused after it wrote to a crowded entity."
  [r model span step]
  (let [op #(gen-op r model span)
        hub (pick r [1 2])
        a (pick r many)
        plain (if (= a :handle) :nums a)
        held (get-in model [:order a hub])
        v (value r a span)
        x (if (and (seq held) (zero? (r 2))) (pick r held) v)
        i (inc (r 40))
        kind (r 32)]
    (cond
      ;; A crowded entity is written to, and then an entity is named by an
      ;; email that nobody has: the whole transaction is refused.
      (zero? (mod step 37))
      [[:db/add hub a v] [:db/retract hub a x] [:db/add [:email "nobody"] :name "N"]]

      ;; Three whole numbers of one hash come, in any order. Or two values
      ;; of one hash go, the one in the later row first, on their own or
      ;; with a third value of that hash.
      (< 28 kind)
      (let [a (pick r [:scores :spans])
            hub (if (= a :scores) 1 2)
            pairs (filter next (vals (group-by hash (get-in model [:order a hub]))))
            x (r 48)
            turn (r 3)]
        (if (or (empty? pairs) (zero? (r 3)))
          (mapv (fn [k] [:db/add hub a (+ x (* 2147483647 (mod (+ k turn) 3)))]) (range 3))
          (let [[p q] (pick r (vec pairs))
                other (+ 2147483647 q)]
            (pick r [[[:db/retract hub a q] [:db/retract hub a p]]
                     [[:db/retract hub a q] [:db/add hub a other] [:db/retract hub a p]]
                     [[:db/add hub a other] [:db/retract hub a q] [:db/retract hub a p] [:db/add hub a q]]]))))

      ;; A value that is stored as a vector is named as a list, or the
      ;; other way round.
      (= kind 28)
      (let [stored (filterv sequential? (get-in model [:order :notes 2]))
            x (when (seq stored) (pick r stored))
            y (if (vector? x) (apply list x) (vec x))]
        (if (nil? x)
          [(op)]
          (pick r [[[:db/retract 2 :notes y]]
                   [[:db/add 2 :notes y]]
                   [[:db/retract 2 :notes y] [:db/add 2 :notes y]]
                   [[:db/retract 2 :notes y] [:db/add 2 :notes (value r :notes span)]]])))

      ;; A crowded entity gains or loses a handle, and then a map names an
      ;; entity by that handle.
      (< 25 kind)
      (let [h (str "h" step "x")
            h0 (or (first (get-in model [:order :handle hub])) h)
            who {:db/id -1 :name "H"}]
        (pick r [[[:db/add hub :handle h] (assoc who :handle [h])]
                 [[:db/retract hub :handle h0] (assoc who :handle [h0])]
                 [[:db/retract hub :handle h0] [:db/add hub :handle h0] (assoc who :handle [h0] :nums [step])]
                 [[:db/add hub :handle h] [:db/retract hub :handle h] (assoc who :handle [h])]]))

      (< kind 11) [(op)]
      (< kind 15) (mapv (fn [_] (op)) (range (+ 2 (r 4))))
      (= kind 15) (pick r [[[:db/add hub a x] [:db/add hub a x]]
                           [[:db/add hub a x] [:db/retract hub a x]]
                           [[:db/retract hub a x] [:db/add hub a x]]
                           [[:db/retract hub a x] [:db/retract hub a x] [:db/add hub a v]]])
      (< kind 19) (mapv (fn [_]
                          (let [y (if (and (seq held) (zero? (r 2))) (pick r held) (value r a span))]
                            (if (zero? (r 3)) [:db/retract hub a y] [:db/add hub a y])))
                        (range (+ 6 (r 12))))
      (= kind 19) [{:db/id hub a (collection r a span)} {:db/id (+ 3 (r 38)) a (collection r a span)}]
      (= kind 20) (let [fresh {:db/id -1 :name "T" :email (str "t" step) plain (collection r plain span)}]
                    (pick r [[[:db/add hub :friend -1] fresh [:db/add -1 :friend hub]]
                             [fresh [:db/add hub :friend -1] {:db/id -2 :name "S" :friend [-1 hub]}]
                             [[:db/add -1 :friend hub] fresh]]))
      (= kind 21) (let [known {:db/id -1 :email (str "u" i) plain (collection r plain span)}]
                    (pick r [[[:db/add hub :friend -1] known]
                             [known [:db/add hub :friend -1]]
                             [[:db/retract hub :friend i] [:db/add hub :friend -1] known]
                             [[:db/add hub :friend i] [:db/add hub :friend -1] known]]))
      (= kind 22) [{:email (str "u" i) plain (collection r plain span)}]
      (= kind 23) (let [h (or (first (get-in model [:order :handle i])) (str "h" (r 500)))]
                    [{:db/id -1 :handle [h] :name "H" plain (collection r plain span)} [:db/add hub :friend -1]])
      :else [[:db/retract hub a] [:db/add hub a v] [:db/add hub a x]])))

(defn- reaction [compute]
  (let [close (volatile! nil)
        adapter (live/adapter {:make-derived-value (fn [_ f] (fn [x] (f x)))
                               :add-on-dispose! (fn [_ f] (vreset! close f))
                               :dispose! (fn [_] (@close))})]
    [((:make-derived-value adapter) [:state] compute) #(@close)]))

(defn- open [q & in]
  (let [handler (live/query [] q)]
    (reaction (fn [db] (handler db (into [:sub] in))))))

(defn- facts-differ
  "Those of the attributes whose rows in db are not those of the model, in
   order, or whose table counts another number of rows."
  [db model attrs]
  (remove (fn [a]
            (let [expected (if (contains? (:order model) a)
                             (rows (get-in model [:order a]))
                             (vec (sort-by first (get-in model [:one a]))))]
              (and (= expected (vec (d/datoms db a)))
                   (= (count expected) (:rows (d/table-info db a))))))
          attrs))

(def ^:private stored (concat many derived single))

(defn- run
  "Apply steps generated transactions. Return what went wrong, and counts
   of what the stream held."
  [seed steps block-size span sizes]
  (let [r (rng seed)
        start (people r span sizes)
        db (-> (d/db-with (d/empty-db (schema block-size)) start)
               (d/derive :nums2 {:type :int :many? true :block-size block-size} '[:find ?e ?n :where [?e :nums ?n]])
               (d/derive :pals {:type :ref :many? true :block-size block-size}
                         '[:find ?a ?c :where [?a :boss ?b] [?b :friend ?c]])
               (d/materialise :tag-counts '[:find ?e (count ?t) :where [?e :tags ?t]])
               (d/materialise :both '[:find ?e ?v :where [?e :nums ?v] [?e :marks ?v]]))
        errors (volatile! [])
        counts (volatile! {:refused 0 :accepted 0 :edits 0 :crowded 0 :new 0 :twins 0})
        ;; Does one entity change in two values of one hash?
        twins? (fn [delta] (some next (vals (group-by (fn [[[e v] _]] [e (hash v)]) delta))))
        [read-alias! close-alias!] (open '[:find ?e ?a :where [?e :alias ?a]])
        [read-spans! close-spans!] (open '[:find [?v ...] :in $ ?e :where [?e :spans ?v]] 2)]
    ;; The load stored what it was given.
    (doseq [person start a many]
      (when-not (= (set (get person a)) (set (get-in (read-model db) [:order a (:db/id person)])))
        (vswap! errors conj [0 a (:db/id person) :load])))
    (loop [step 1 db db model (read-model db) saved []]
      (if (> step steps)
        (do (close-alias!)
            (close-spans!)
            ;; Every database kept along the way still shows what it showed.
            (doseq [[at db model] saved]
              (when-let [wrong (seq (facts-differ db model stored))]
                (vswap! errors conj [at :older-value-changed (vec wrong)])))
            {:errors @errors :counts @counts})
        (let [tx (gen-tx r model span step)
              note! (fn [& x] (vswap! errors conj (into [step] x)))
              report (try (d/with db tx) (catch :default error (ex-message error)))
              before {:order (:order model) :one (:one model) :sets {}}
              ids (soft-ids before tx report)
              st (reduce-kv (fn [st i form] (model-op st ids i form)) before tx)
              refuse? (or (:refused st) (unique-broken? st))]
          (cond
            (not= refuse? (string? report))
            (do (note! :refusal (if (string? report) report :accepted) tx)
                (recur (inc step) db model saved))

            refuse?
            (do (vswap! counts update :refused inc)
                (recur (inc step) db model saved))

            :else
            (let [after (:db-after report)
                  changes (:changes report)
                  expected (expected-changes model st)
                  model (in-stored-form (commit model st changes) after)
                  cells (for [[a m] (:sets st) [e _] m] [a e])]
              (vswap! counts #(-> % (update :accepted inc)
                                  (update :edits + (count (filter (fn [[a e]] (< 8 (count (get-in before [:order a e])))) cells)))
                                  (update :crowded + (count (filter (fn [[a e]] (< block-size (count (get-in model [:order a e])))) cells)))
                                  (update :new + (count (:tempids report)))
                                  (update :twins + (count (filter (fn [a] (twins? (get changes a))) [:scores :spans])))))
              (when-not (= expected changes)
                (note! :changes (vec (remove #(= (get expected %) (get changes %)) (distinct (concat (keys expected) (keys changes)))))))
              ;; The changes of an entity come in the order of the set of
              ;; its values: those that went, as they were stored, and then
              ;; those that came. Up to eight changes of an attribute are
              ;; reported in the order in which they were found. A
              ;; reference to a new entity enters the set as another number.
              (doseq [[a e] cells
                      :when (and (<= (count (get changes a)) 8) (not (and (= a :friend) (seq ids))))]
                (let [was (staged before a e)
                      now (get-in st [:sets a e])
                      wanted (concat (map #(vector [e %] -1) (set/difference was now))
                                     (map #(vector [e %] 1) (set/difference now was)))
                      found (keep (fn [[[id v] w]] (when (= id e) [[id v] w])) (get changes a))]
                  (when-not (= (pr-str wanted) (pr-str found))
                    (note! :order a e (pr-str wanted) (pr-str found)))))
              ;; An entity that lost one value of several still lists the attribute.
              (doseq [[a e] cells
                      :when (> e 2)]
                (when-not (= (some? (seq (get-in model [:order a e]))) (contains? (d/pull after '[*] e) a))
                  (note! :directory a e)))
              ;; A temporary ID that an email or a handle names an entity for stands for that entity.
              (doseq [[t id] (:tempids report)]
                (when-not (= id (ids t)) (note! :tempid t id)))
              ;; Every attribute at each twelfth step, and at the others
              ;; those that the transaction changed.
              (when-let [wrong (seq (facts-differ after model (if (zero? (mod step 12)) stored (keys changes))))]
                (note! :facts (vec wrong)))
              ;; The bytes that a table says it holds are those of the
              ;; arrays that its blocks hold, whichever way they were written.
              (doseq [a stored]
                (when-not (= (:bytes (d/table-info after a)) (:bytes (d/retained-info [after] a)))
                  (note! :bytes a (:bytes (d/table-info after a)) (:bytes (d/retained-info [after] a)))))
              ;; d/pull gives the values of an entity as a set, which shows
              ;; up to eight of them in stored order.
              (doseq [[a e] cells]
                (let [held (get-in model [:order a e] [])
                      pulled (get (d/pull after [a] e) a #{})]
                  (when-not (and (= (set held) pulled) (or (< 8 (count held)) (= held (vec pulled))))
                    (note! :pull a e))))
              ;; Views and live queries that read the attributes.
              (when-not (= (set (map (fn [[e vs]] [e (count vs)]) (get-in model [:order :tags]))) (d/view after :tag-counts))
                (note! :view :tag-counts))
              (when-not (= (set (for [[e vs] (get-in model [:order :nums])
                                      v (filter (set (get-in model [:order :marks e])) vs)]
                                  [e v]))
                           (d/view after :both))
                (note! :view :both))
              (when-not (= (set (rows (get-in model [:order :alias]))) (read-alias! after))
                (note! :live :alias))
              (when-not (= (set (get-in model [:order :spans 2])) (set (read-spans! after)))
                (note! :live :spans))
              (when-not (= (set (get-in model [:order :nums 1] []))
                           (set (d/q '[:find [?v ...] :in $ ?e :where [?e :nums ?v]] after 1)))
                (note! :query :nums))
              (recur (inc step) after model (if (zero? (mod step 12)) (conj saved [step after model]) saved)))))))))

(deftest writes-to-many-valued-attributes-agree-with-a-model
  ;; Blocks of 512 rows and two entities with 600 values of five
  ;; attributes each, blocks of 4,096 rows and 4,500 values, and blocks of
  ;; 16 rows, where an entity with 17 values has a block of its own.
  (doseq [[seed steps block-size span sizes]
          [[1 170 512 600 {1 {:nums 600 :alias 600 :tags 600 :friend 600 :scores 600}
                           2 {:marks 600 :spans 600 :notes 150 :kinds 20 :handle 30}}]
           [20261230 110 4096 4500 {1 {:nums 4500 :alias 4500 :friend 4500 :tags 600 :scores 600}
                                    2 {:marks 4500 :spans 4500 :notes 150 :kinds 20 :handle 30}}]
           [77 170 16 40 {1 {:nums 40 :alias 40 :tags 40 :friend 40 :scores 40}
                          2 {:marks 40 :spans 40 :notes 40 :kinds 20 :handle 30}}]]]
    (let [{:keys [errors counts]} (run seed steps block-size span sizes)]
      (is (= [] (vec (take 12 errors))) (str "seed " seed ", block size " block-size))
      ;; The stream held each kind of step it is meant to.
      (is (every? pos? (vals counts)) (str "seed " seed " " (pr-str counts))))))

(defn- work
  "How much f does that grows with the values of an entity: the values
   that storage/lookup puts in a set, the items pushed onto an array that
   already has more than 1,024, which a block packed again is, and the
   rows asked of a set of entities, which a block cut down row by row is."
  [f]
  (let [lookup storage/lookup
        array (.-prototype js/Array)
        push (.-push array)
        set-proto (.-prototype js/Set)
        has (.-has set-proto)
        n (volatile! 0)]
    (set! storage/lookup (fn [table e] (let [out (lookup table e)] (vswap! n + (count out)) out)))
    (set! (.-push array)
          (fn [] (this-as this (when (< 1024 (.-length this)) (vswap! n inc)) (.apply push this (js-arguments)))))
    (set! (.-has set-proto) (fn [x] (this-as this (vswap! n inc) (.call has this x))))
    (try (f)
         (finally (set! storage/lookup lookup)
                  (set! (.-push array) push)
                  (set! (.-has set-proto) has)))
    @n))

(deftest one-write-to-an-entity-with-many-values-does-a-bounded-amount
  ;; One entity has 20,000 values. On its own, and after other entities in
  ;; a second run, each write below visits a handful of them. A write that
  ;; made the set of the values, or packed their block again, would visit
  ;; 20,000 or more. Two kinds of write do, and each is named here with
  ;; what it visits: a block of keywords, or of values of any type, is
  ;; packed again when a value comes or goes, and the second new value of
  ;; a transaction makes the set there; and a transaction that both gives
  ;; the entity a value and takes one away makes the set.
  (let [n 20000
        packed #{"add one" "add one in a map" "retract one"}
        columns {:int [{:type :int} #(- % 7) -9 #{}]
                 :indexed-int [{:type :int :index? true} identity -9 #{}]
                 :string [{:type :string} #(str "s" %) "none" #{}]
                 :keyword [{:type :keyword :index? true} #(keyword (str "k" %)) :none packed]
                 :double [{:type :double} #(/ % 4) -0.5 #{}]
                 :ref [{:type :ref} #(+ 100 %) 7 #{}]
                 :any [{:type :any} #(vector % "x") [:none] packed]}]
    (doseq [[label [spec value absent packed]] columns
            others [0 30]]
      (let [db (d/db-with (d/empty-db {:vs (assoc spec :many? true) :name {:type :string}})
                          (conj (mapv (fn [e] {:db/id e :vs [(value 0)] :name "x"}) (range 1 (inc others)))
                                {:db/id 50 :vs (mapv value (range n))}))
            fresh (value (+ n 5))]
        (doseq [[what tx rows] [["add one" [[:db/add 50 :vs fresh]] (inc n)]
                                ["add one in a map" [{:db/id 50 :vs [fresh]}] (inc n)]
                                ["add three" (mapv (fn [i] [:db/add 50 :vs (value (+ n i))]) (range 3)) (+ n 3)]
                                ["add one that is there" [[:db/add 50 :vs (value 77)]] n]
                                ["retract one" [[:db/retract 50 :vs (value 77)]] (dec n)]
                                ["retract one that is not there" [[:db/retract 50 :vs absent]] n]
                                ["add one and retract one" [[:db/add 50 :vs fresh] [:db/retract 50 :vs (value 9000)]] n]]]
          (let [after (volatile! nil)
                done (work #(vreset! after (d/db-with db tx)))
                said (str label ", " what ", " others " other entities: " done " values were visited")]
            (is (= rows (- (:rows (d/table-info @after :vs)) others)) (str label ", " what))
            (if (or (= what "add one and retract one") (packed what) (and (= what "add three") (seq packed)))
              (is (<= n done) said)
              (is (< done 64) said))))))))

(deftest an-index-says-without-a-search-that-a-value-is-new
  ;; One transaction gives 300 values to an entity with 20,000 values of
  ;; an indexed attribute. Another entity has every one of the 300 and
  ;; this one has none. The index says so of each, so the rows of the
  ;; entity are never searched and the set of its values is never made.
  (let [n 20000
        db (d/db-with (d/empty-db {:vs {:type :int :many? true :index? true}})
                      [{:db/id 50 :vs (vec (range n))} {:db/id 51 :vs (vec (range n (+ n 300)))}])
        typed (.-prototype js/Int32Array)
        index-of (.-indexOf typed)
        searches (volatile! 0)
        after (volatile! nil)]
    (set! (.-indexOf typed) (fn [x i] (this-as this (vswap! searches inc) (.call index-of this x i))))
    (let [done (try (work #(vreset! after (d/db-with db (mapv (fn [i] [:db/add 50 :vs (+ n i)]) (range 300)))))
                    (finally (set! (.-indexOf typed) index-of)))]
      (is (zero? @searches))
      (is (< done 64))
      (is (= (+ n 600) (:rows (d/table-info @after :vs))))
      (is (= (set (range (+ n 300))) (set (keep (fn [[e v]] (when (= e 50) v)) (d/datoms @after :vs))))))))

(defn- searches-and-readings
  "How many times f asks storage whether an entity has a value, which
   without an index is a search of its rows, and how many times it reads
   all the values of an entity into a set."
  [f]
  (let [held storage/held
        lookup storage/lookup
        searches (volatile! 0)
        readings (volatile! 0)]
    (set! storage/held (fn [t e v] (vswap! searches inc) (held t e v)))
    (set! storage/lookup (fn [t e] (vswap! readings inc) (lookup t e)))
    (try (f)
         (finally (set! storage/held held)
                  (set! storage/lookup lookup)))
    [@searches @readings]))

(deftest many-writes-to-one-entity-search-its-values-eight-times
  ;; One transaction adds 300 values to an entity with many and takes 20
  ;; away. Where the entity has a block to itself, of numbers or of
  ;; distinct strings, a search is one scan of its values, and the first
  ;; eight writes each search them. Then the transaction reads them into
  ;; the set that it keeps for an entity with few values, and every later
  ;; write asks the set. At its end it reads them once more, to tell what
  ;; the set gained and lost: two readings in all. Anywhere else the
  ;; first write searches and the second reads: in a block that a second
  ;; entity shares, before the entity or after it, and behind a
  ;; dictionary, where a search compares the values one by one. Keywords
  ;; and values of any type lie behind a dictionary, and so do the
  ;; strings of a block that has one of them twice. A retraction of a
  ;; value that the entity lacks is a search too: a transaction made only
  ;; of 300 of them is counted in the same way.
  (doseq [[label spec value n [other shared] allowed]
          [[":int" {:type :int} identity 20000 nil 8]
           [":int, before another entity in its block" {:type :int} identity 200 [51 9999] 1]
           [":int, after another entity in its block" {:type :int} identity 200 [49 9999] 1]
           [":double" {:type :double} #(/ % 4) 20000 nil 8]
           [":string" {:type :string} #(str "s" %) 20000 nil 8]
           [":string, in a shared block" {:type :string} #(str "s" %) 200 [51 "other"] 1]
           [":string, one in its block twice" {:type :string} #(str "s" %) 200 [51 "s7"] 1]
           [":keyword" {:type :keyword} #(keyword (str "k" %)) 20000 nil 1]
           [":any" {:type :any} #(vector % "x") 2000 nil 1]]]
    (let [db (d/db-with (d/empty-db {:vs (assoc spec :many? true)})
                        (cond-> [{:db/id 50 :vs (mapv value (range n))}]
                          other (conj {:db/id other :vs [shared]})))
          of (fn [db] (set (keep (fn [[e v]] (when (= e 50) v)) (d/datoms db :vs))))
          mixed (into (mapv (fn [i] [:db/add 50 :vs (value (+ n i))]) (range 300))
                      (map (fn [i] [:db/retract 50 :vs (value (* 7 i))]) (range 20)))
          absent (mapv (fn [i] [:db/retract 50 :vs (value (+ n i))]) (range 300))
          after (volatile! nil)]
      (when other (is (= 1 (:blocks (d/table-info db :vs))) label))
      (is (= [allowed 2] (searches-and-readings #(vreset! after (d/db-with db mixed)))) label)
      (is (= (reduce disj (set (map value (range (+ n 300)))) (map #(value (* 7 %)) (range 20))) (of @after)) label)
      (is (= [allowed 2] (searches-and-readings #(vreset! after (d/db-with db absent)))) label)
      (is (= (vec (d/datoms db :vs)) (vec (d/datoms @after :vs))) label)))
  ;; An entity with eight values is asked nothing: its rows are the set,
  ;; and the end of the transaction reads them once. One with nine is
  ;; asked once about one new value, and its values are never read.
  (doseq [[label spec value] [[":int" {:type :int} identity]
                              [":keyword" {:type :keyword} #(keyword (str "k" %))]]
          [held-values counted] [[8 [0 1]] [9 [1 0]]]]
    (let [small (d/db-with (d/empty-db {:vs (assoc spec :many? true)}) [{:db/id 50 :vs (mapv value (range held-values))}])]
      (is (= counted (searches-and-readings #(d/db-with small [[:db/add 50 :vs (value 100)]])))
          (str label ", " held-values " values")))))

(deftest a-value-that-went-is-reported-before-the-value-that-came
  ;; The changes of an entity list what went and then what came. A
  ;; transaction that gives an entity with twenty values one more and
  ;; takes another away, in either order, reports the two in that order,
  ;; whichever of them a hash map of the two would list first.
  (let [db (d/db-with (d/empty-db {:vs {:type :int :many? true}}) [{:db/id 50 :vs (vec (range 20))}])]
    (doseq [x (range 128 160)
            :let [y (mod x 20)]
            [said tx] [["add, retract" [[:db/add 50 :vs x] [:db/retract 50 :vs y]]]
                       ["retract, add" [[:db/retract 50 :vs y] [:db/add 50 :vs x]]]]
            :let [report (d/with db tx)]]
      (is (= [[[50 y] -1] [[50 x] 1]] (vec (get-in report [:changes :vs]))) (str said ": " x ", " y))
      (is (= (-> (set (range 20)) (disj y) (conj x)) (set (map second (d/datoms (:db-after report) :vs))))))))

(deftest a-value-is-looked-for-among-the-rows-of-its-entity
  ;; Two entities share a block and six of their values. A write to the
  ;; second finds a shared value in its own rows, though the first holds
  ;; it at an earlier row.
  (doseq [spec [{:type :int :many? true} {:type :int :many? true :index? true} {:type :double :many? true}]]
    (let [db (d/db-with (d/empty-db {:vs spec}) [{:db/id 1 :vs (vec (range 12))} {:db/id 2 :vs (vec (range 6 18))}])
          of (fn [db e] (set (keep (fn [[id v]] (when (= id e) v)) (d/datoms db :vs))))
          gone (d/with db [[:db/retract 2 :vs 7]])
          again (d/with db [[:db/add 2 :vs 7]])]
      (is (= 1 (:blocks (d/table-info db :vs))) (pr-str spec))
      (is (= [[[2 7] -1]] (vec (get-in gone [:changes :vs]))) (pr-str spec))
      (is (= (disj (set (range 6 18)) 7) (of (:db-after gone) 2)) (pr-str spec))
      (is (= (set (range 12)) (of (:db-after gone) 1)) (pr-str spec))
      ;; A value that the entity has is not added again.
      (is (empty? (get-in again [:changes :vs])) (pr-str spec))
      (is (= (vec (d/datoms db :vs)) (vec (d/datoms (:db-after again) :vs))) (pr-str spec)))))

(deftest a-block-of-booleans-keeps-the-dictionary-of-its-type
  ;; Every block of booleans has the same two dictionary entries, also the
  ;; block of one entity that loses one of its two values.
  (let [db (d/db-with (d/empty-db {:flags {:type :boolean :many? true}}) [{:db/id 1 :flags [true false]}])
        after (d/db-with db [[:db/retract 1 :flags false]])]
    (is (= [[1 true]] (vec (d/datoms after :flags))))
    (is (= 2 (:dictionary-entries (d/retained-info [db after] :flags))))))

(defn- nine-friends
  "Eighteen entities. The first refers to the last nine, and its
   references are the only rows of their table."
  []
  (d/db-with (d/empty-db {:friend {:type :ref :many? true} :name {:type :string}})
             (conj (mapv (fn [e] {:db/id e :name "x"}) (range 2 19))
                   {:db/id 1 :friend (vec (range 10 19))})))

(deftest a-block-of-one-entity-shrinks-to-one-row-and-to-none
  ;; One row needs no array of offsets, and a block with no row is dropped.
  (let [db (nine-friends)
        without (fn [db vs] (d/db-with db (mapv (fn [v] [:db/retract 1 :friend v]) vs)))
        info #(select-keys (d/table-info % :friend) [:rows :blocks :bytes])
        one (without db (range 10 18))]
    (is (= {:rows 9 :blocks 1 :bytes 45} (info db)))
    (is (= {:rows 1 :blocks 1 :bytes 4} (info one)))
    (is (= [[1 18]] (vec (d/datoms one :friend))))
    (is (= {:rows 0 :blocks 0 :bytes 0} (info (without (without db (range 10 16)) (range 16 19)))))
    ;; The same when each value goes in a transaction of its own.
    (let [singly (reduce (fn [db v] (without db [v])) db (range 10 18))]
      (is (= {:rows 1 :blocks 1 :bytes 4} (info singly)))
      (is (= [[1 18]] (vec (d/datoms singly :friend))))
      (is (= {:rows 0 :blocks 0 :bytes 0} (info (without singly [18])))))))

(deftest a-table-of-a-crowded-entity-that-was-hashed-and-then-written-has-a-hash-of-its-own
  ;; A block list keeps its hash once it has been asked for, and the hash is
  ;; made of the numbers that the blocks were given when they were made. So
  ;; every block that a write makes needs a number of its own, whichever way
  ;; the write takes through storage. Entity 5 has 40 values and a block to
  ;; itself, and entities 1 and 2 share the block before it. Two writes that
  ;; put a new block in the same place leave lists that differ in that block
  ;; alone, so their hashes differ only when its numbers do.
  (doseq [[label spec value] [[":int" {:type :int} identity]
                              [":string" {:type :string} #(str "s" %)]
                              [":keyword" {:type :keyword} #(keyword (str "k" %))]]
          indexed? [false true]]
    (let [said (str label (when indexed? ", indexed"))
          db (d/db-with (d/empty-db {:vs (cond-> (assoc spec :many? true :block-size 16) indexed? (assoc :index? true))})
                        [{:db/id 1 :vs (mapv value (range 3))}
                         {:db/id 2 :vs (mapv value (range 10 21))}
                         {:db/id 5 :vs (mapv value (range 100 140))}])
          of #(get-in % [:tables :vs])
          list-hash #(hash (:blocks (of %)))
          hashes [(hash db) (hash (of db)) (list-hash db)]
          alone [["one value added" [[:db/add 5 :vs (value 200)]]]
                 ["three values added" (mapv (fn [i] [:db/add 5 :vs (value (+ 200 i))]) (range 3))]
                 ["a map with two values" [{:db/id 5 :vs [(value 300) (value 301)]}]]
                 ["one value retracted" [[:db/retract 5 :vs (value 120)]]]
                 ["one value added and one retracted" [[:db/add 5 :vs (value 200)] [:db/retract 5 :vs (value 120)]]]]
          shared [["one value retracted beside others" [[:db/retract 2 :vs (value 15)]]]
                  ["one value added beside others" [[:db/add 2 :vs (value 50)]]]
                  ["the only values of an entity retracted" [[:db/retract 1 :vs]]]]]
      (is (= 2 (:blocks (d/table-info db :vs))) said)
      (doseq [group [alone shared]]
        (let [afters (mapv (fn [[_ tx]] (d/db-with db tx)) group)]
          (doseq [[[what] after] (map vector group afters)]
            (is (= 2 (:blocks (d/table-info after :vs))) (str said ", " what))
            (is (not= (of db) (of after)) (str said ", " what))
            (is (not= (list-hash db) (list-hash after)) (str said ", " what))
            (is (not= (hash (of db)) (hash (of after))) (str said ", " what))
            (is (not= (hash db) (hash after)) (str said ", " what)))
          (is (apply distinct? (map list-hash afters)) said)))
      ;; A value added and taken away again leaves the facts as they were, in a
      ;; block made anew: another list, and another hash.
      (let [undone (d/db-with (d/db-with db [[:db/add 5 :vs (value 200)]]) [[:db/retract 5 :vs (value 200)]])]
        (is (= (set (d/datoms db :vs)) (set (d/datoms undone :vs))) said)
        (is (not= (of db) (of undone)) said)
        (is (not= (list-hash db) (list-hash undone)) said))
      (is (= hashes [(hash db) (hash (of db)) (list-hash db)]) said))))

(deftest references-to-new-entities-are-stored-in-the-order-of-the-set
  ;; An entity with nine references loses six of them and gains two new
  ;; entities in one transaction. The two enter the set of its values under
  ;; their temporary IDs, and a set that began with nine values lists -2
  ;; before -1. Five values are left, and a set of five that is made again
  ;; with the real IDs keeps that order, so the second new entity is stored
  ;; first. Nine values or more would be listed in the order of the real IDs.
  (let [db (nine-friends)
        tx (-> (mapv (fn [v] [:db/retract 1 :friend v]) (range 10 16))
               (into [[:db/add 1 :friend -1] [:db/add 1 :friend -2] {:db/id -1 :name "a"} {:db/id -2 :name "b"}]))
        report (d/with db tx)
        stored (map second (d/datoms db :friend))]
    (is (= {-1 19 -2 20} (:tempids report)))
    (is (= (concat [20 19] (filter #{16 17 18} stored))
           (map second (d/datoms (:db-after report) :friend))))
    ;; Without the first four retractions nine values are left.
    (is (= (concat [19 20] (remove #{14 15} stored))
           (map second (d/datoms (d/db-with db (subvec tx 4)) :friend))))
    ;; Without any retraction the transaction keeps what came and makes no
    ;; set. The two are reported and stored in the order of the real IDs,
    ;; though a hash map lists the temporary IDs the other way round.
    (let [given (d/with db (subvec tx 6))]
      (is (= {-1 19 -2 20} (:tempids given)))
      (is (= [[[1 19] 1] [[1 20] 1]] (vec (get-in given [:changes :friend]))))
      (is (= (concat [19 20] stored) (map second (d/datoms (:db-after given) :friend)))))))
