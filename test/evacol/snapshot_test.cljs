(ns evacol.snapshot-test
  (:require [cljs.reader :as reader]
            [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]))

(defn- origin []
  (-> (d/empty-db {:pay {:type :int} :reports-to {:type :ref}
                   :extra {:type :any} :label {:type :string :many? true}})
      (d/db-with [{:db/id 1 :pay 85 :label ["a" "b"] :extra {:old [1 false "ok"]}}
                  {:db/id 2 :pay 125 :reports-to 1 :label ["b" "c"]}])
      (d/derive :double {:type :int} '[:find ?e ?v :where [?e :pay ?p] [(* ?p 2) ?v]])
      (d/closure :above :reports-to)
      (d/materialise :earners '[:find ?e :in $ ?floor :where
                                [?e :double ?v] [(>= ?v ?floor)]] 200)
      (d/materialise :bosses '[:find ?b :where [(:view :earners) ?e] [?e :above ?b]])))

(defn- message [f]
  (try (f) nil (catch :default e (ex-message e))))

(defn- as-sets
  "A snapshot with the facts of each attribute as a set. The vector of a
   many-valued attribute keeps the values of one entity in the order they
   are stored, which is not one order for one set of facts. Two databases
   have the same facts and views when these are equal."
  [snap]
  (update snap :facts update-vals set))

(deftest portable-values
  (let [a (origin)
        checkpoint (d/snapshot a)
        b (d/restore (reader/read-string (pr-str checkpoint)))
        edit [[:db/add 2 :pay 95]]]
    (is (= #{:pay :extra :label :reports-to} (set (keys (:facts checkpoint)))))
    (is (every? vector? (vals (:facts checkpoint))))
    (is (= {:pay [[1 85] [2 125]]
            :reports-to [[2 1]]
            :extra [[1 {:old [1 false "ok"]}]]}
           (dissoc (:facts checkpoint) :label)))
    (is (= [1 1 2 2] (map first (:label (:facts checkpoint)))))
    (is (= #{[1 "a"] [1 "b"] [2 "b"] [2 "c"]} (set (:label (:facts checkpoint)))))
    (is (= (as-sets checkpoint) (as-sets (d/snapshot b))))
    (is (= (d/pull a '[*] 1) (d/pull b '[*] 1)))
    (doseq [k [:double :above :earners :bosses]]
      (is (= (d/view a k) (d/view b k))))
    (is (= (:view-changes (d/with a edit)) (:view-changes (d/with b edit))))
    (is (= #{[1]} (d/view a :bosses)))
    (is (= #{} (d/view (d/db-with b edit) :bosses)))
    (doseq [bad [(assoc checkpoint :format 42) (assoc checkpoint :facts {})
                 (assoc-in checkpoint [:facts :pay] #{[1 10]})
                 (assoc-in checkpoint [:facts :pay] [[1 10 42]])
                 (assoc-in checkpoint [:facts :pay] [[0 10]])
                 (assoc-in checkpoint [:facts :pay] [[1 10] [1 11]])
                 (assoc-in checkpoint [:facts :pay] [[1 "10"]])
                 (assoc checkpoint :definitions [[:closure :test :test]])]]
      (is (thrown? cljs.core/ExceptionInfo (d/restore bad))))))

(deftest comparing-an-edit-stops-before-maintained-indexes
  (let [db (origin)
        child (d/db-with db [{:db/id 2 :pay 95 :extra :changed}])
        trap (reify IEquiv (-equiv [_ _] (throw (js/Error. "walked a secondary index"))))
        probe (assoc db :directory trap :plans trap :arrangements trap)]
    (is (map? child))
    (is (not= child probe))
    (is (= db (d/db-with db [{:db/id 2 :pay 125}])))))

(deftest dropping-a-view-is-local
  (let [a (origin)
        b (-> a (d/drop-view :bosses) (d/drop-view :earners)
              (d/drop-view :double) (d/drop-view :above))]
    (is (thrown? cljs.core/ExceptionInfo (d/drop-view a :above)))
    (is (thrown? cljs.core/ExceptionInfo (d/drop-view a :double)))
    (is (thrown? cljs.core/ExceptionInfo (d/view b :bosses)))
    (is (= #{[1]} (d/view a :bosses)))
    (is (not (contains? (d/pull b '[*] 2) :double)))
    (is (empty? (:definitions (d/snapshot b))))
    (is (= (:facts (d/snapshot a)) (:facts (d/snapshot b))))))

(deftest arrangements-live-as-long-as-consumers
  (let [q '[:find ?e ?f :where [?e :label ?t] [?f :label ?t]]
        a (-> (origin) (d/materialise :one q) (d/materialise :two q))
        b (d/drop-view a :one)
        c (d/drop-view b :two)]
    (is (some? (get-in a [:arrangements :label [1]])))
    (is (identical? (get-in a [:arrangements :label [1]])
                    (get-in b [:arrangements :label [1]])))
    (is (not (contains? (:arrangements c) :label)))
    (is (= #{[1 1] [2 2]} (d/view (d/db-with b [[:db/retract 2 :label "b"]]) :two)))))

;; == the facts of a snapshot
;;
;; A single-valued and a many-valued attribute of each type, in blocks of
;; four rows, so that a few dozen entities fill many blocks. The facts are
;; built by several routes. A snapshot tells the routes apart only in the
;; order of the values of one entity.

(def ^:private kinds [:int :long :double :ref :keyword :string :boolean :any])

(defn- one [t] (keyword "one" (name t)))
(defn- many [t] (keyword "many" (name t)))

(def ^:private typed
  (into {} (mapcat (fn [t] [[(one t) {:type t :block-size 4}]
                            [(many t) {:type t :many? true :block-size 4}]]))
        kinds))

(def ^:private ids (into (vec (range 1 41)) [70000 3000000000 4294967295]))

(defn- value
  "The i-th value of type t for entity e. Two values of one entity differ."
  [t e i]
  (let [k (mod e 1000)]
    (case t
      :int (- (* 7 i) k)
      :long (+ (* k 4294967296) i)
      :double (+ (/ k 8) (* i 0.5))
      :ref (+ 100 k (* 3 i))
      :keyword (keyword (str "k" (mod k 3)) (str "v" i))
      :string (str "s" k " \"" i "\"\n")
      :boolean (odd? (+ k i))
      :any (case (mod (+ k i) 7)
             0 {:id k :at [i {:deep #{k "x"}}]}
             1 #{k [i] :member}
             2 [k i "x" true]
             3 (list :l k i)
             4 (symbol (str "sym" i))
             5 (+ i 0.25)
             6 (uuid (str "00000000-0000-4000-8000-0000000000" (+ 10 i)))))))

(defn- held
  "How many values of the many-valued attribute of type t entity e has.
   Some have none, and some have more than a small set keeps in the order
   they came."
  [t e]
  (cond (= t :boolean) (inc (mod e 2))
        (zero? (mod e 9)) 12
        :else (mod e 4)))

(def ^:private additions
  (vec (for [e ids t kinds
             [a v] (cons [(one t) (value t e 0)]
                         (for [i (range 1 (inc (held t e)))] [(many t) (value t e i)]))]
         [:db/add e a v])))

(defn- shuffled [seed xs]
  (let [state (volatile! seed)]
    (mapv peek (sort-by first (mapv (fn [x] [(vswap! state #(mod (* 48271 %) 2147483647)) x]) xs)))))

(def ^:private stray
  "Facts that do not belong: another value for each single-valued fact,
   values an entity does not end with, and entities that do not stay."
  (vec (concat
        (for [e ids t kinds] [:db/add e (one t) (value t e 1)])
        (for [e ids t kinds i [20 21]
              :when (if (= t :boolean) (and (= i 20) (= 1 (held t e))) true)]
          [:db/add e (many t) (value t e (if (= t :boolean) 2 i))])
        (for [e [41 42 43 80000] t kinds a [(one t) (many t)]] [:db/add e a (value t e 3)]))))

(defn- built
  "The same facts by six routes."
  []
  (let [blank (d/empty-db typed)
        loaded (d/db-with blank (shuffled 11 additions))
        edited (:db-after (d/with blank (shuffled 12 additions)))]
    {:loaded loaded
     :edited edited
     :an-entity-at-a-time (reduce d/db-with blank (shuffled 13 (vals (group-by second additions))))
     ;; Half of the facts and all that do not belong are loaded. Then the
     ;; facts come a few at a time, each stray value and entity goes, and
     ;; every fifth fact is retracted and added again.
     :adds-and-retractions
     (as-> (d/db-with blank (shuffled 14 (into stray (take-nth 2 additions)))) db
       (reduce d/db-with db (partition-all 9 (shuffled 15 additions)))
       (reduce d/db-with db (partition-all 5 (shuffled 16 (for [[_ e a v] stray :when (= "many" (namespace a))]
                                                              [:db/retract e a v]))))
       (d/db-with db (mapv #(vector :db/retractEntity %) [41 42 43 80000]))
       (reduce (fn [db add] (-> db (d/db-with [(assoc add 0 :db/retract)]) (d/db-with [add])))
               db (take-nth 5 (shuffled 17 additions))))
     :restored (d/restore (d/snapshot edited))
     :restored-from-text (d/restore (reader/read-string (pr-str (d/snapshot loaded))))}))

(defn- facts-of [db]
  (into {} (map (fn [a] [a (set (d/datoms db a))])) (keys (:schema db))))

(deftest single-valued-facts-are-stored-in-entity-order-however-the-database-was-built
  (doseq [[route db] (built) t kinds
          :let [pairs (vec (d/datoms db (one t)))]]
    (is (= (mapv (fn [e] [e (value t e 0)]) (sort ids)) pairs) (str route " " t))
    (is (= pairs (get-in (d/snapshot db) [:facts (one t)])) (str route " " t))))

(deftest equal-facts-give-snapshots-that-are-equal-as-sets-however-the-database-was-built
  (let [dbs (built)
        expected (reduce (fn [m [_ e a v]] (update m a conj [e v]))
                         (zipmap (keys typed) (repeat #{})) additions)
        snaps (map d/snapshot (vals dbs))]
    (doseq [[route db] dbs
            :let [facts (:facts (d/snapshot db))]]
      (is (= expected (facts-of db)) (str route))
      (is (= expected (update-vals facts set)) (str route))
      ;; A vector is the table as it is stored: each fact once, and the
      ;; facts of one entity together, with the entities ascending.
      (doseq [[a pairs] facts]
        (is (vector? pairs) (str route " " a))
        (is (= pairs (vec (d/datoms db a))) (str route " " a))
        (is (= (count pairs) (count (expected a))) (str route " " a))
        (is (= (map first pairs) (sort (map first pairs))) (str route " " a))))
    (is (apply = (map as-sets snaps)))
    ;; The routes do not store the values of one entity in one order, so
    ;; the snapshots themselves are not all equal. They differ under the
    ;; many-valued attributes alone.
    (is (apply not= snaps))
    (is (apply = (map #(select-keys (:facts %) (map one kinds)) snaps)))))

(deftest a-snapshot-survives-text-with-values-of-every-type
  (let [db (:loaded (built))
        snap (d/snapshot db)
        back (reader/read-string (pr-str snap))
        restored (d/restore back)]
    (is (= snap back))
    (is (= (as-sets snap) (as-sets (d/snapshot restored))))
    (is (= (facts-of db) (facts-of restored)))
    (doseq [a (keys typed) e [1 9 40 70000]]
      (is (= (d/pull db [a] e) (d/pull restored [a] e)) (str a " " e)))
    (doseq [shape [map? set? vector? list? symbol? uuid? number?]
            a [:one/any :many/any]]
      (is (some shape (map peek (get-in back [:facts a]))) (str a)))))

(deftest a-snapshot-restores-facts-views-derived-attributes-closures-and-the-mark
  (let [db (-> (:edited (built))
               (d/derive :twice {:type :int} '[:find ?e ?v :where [?e :one/int ?i] [(* ?i 2) ?v]])
               (d/derive :refs {:type :ref :many? true} '[:find ?e ?r :where [?e :many/ref ?r]])
               (d/closure :reaches :one/ref)
               (d/materialise :strings '[:find ?e ?s :where [?e :many/string ?s] [?e :one/boolean true]])
               (d/materialise :counts '[:find ?k (count ?e) :where [?e :one/keyword ?k]])
               ;; The entity with the highest ID goes, and the mark stays.
               (d/db-with [[:db/retractEntity 4294967295]]))
        back (d/restore (d/snapshot db))]
    (is (= 4294967295 (:max-id (d/snapshot db)) (:max-id (d/snapshot back))))
    (is (not-any? #(= 4294967295 (first %)) (mapcat #(d/datoms back %) (keys typed))))
    (is (= (as-sets (d/snapshot db)) (as-sets (d/snapshot back))))
    (is (= 5 (count (:definitions (d/snapshot back)))))
    (is (= (facts-of db) (facts-of back)))
    (is (seq (d/datoms back :twice)))
    (is (seq (d/datoms back :refs)))
    (is (seq (d/datoms back :reaches)))
    (doseq [k [:twice :refs :reaches :strings :counts]]
      (is (seq (d/view back k)) (str k))
      (is (= (d/view db k) (d/view back k)) (str k)))
    (doseq [e [1 9 40 70000]]
      (is (= (d/pull db '[*] e) (d/pull back '[*] e)) (str e)))
    (is (= "No entity IDs are left" (message #(d/db-with back [{:one/int 1}]))))))

(deftest restore-reads-a-vector-that-is-not-in-entity-order
  ;; A caller may have put the data together itself.
  (let [db (:loaded (built))
        snap (d/snapshot db)
        scattered (update snap :facts update-vals #(shuffled 21 %))
        back (d/restore scattered)]
    (is (not= snap scattered))
    (is (= (as-sets snap) (as-sets (d/snapshot back))))
    (is (= (facts-of db) (facts-of back)))
    (doseq [t kinds]
      (is (= (get-in snap [:facts (one t)]) (get-in (d/snapshot back) [:facts (one t)])) (str t)))
    ;; A pair that comes twice under a many-valued attribute is one fact.
    (doseq [t kinds]
      (is (= (facts-of db) (facts-of (d/restore (update-in snap [:facts (many t)] #(into % %)))))
          (str t)))))

(deftest restore-refuses-facts-that-are-not-in-the-form-of-a-snapshot
  (let [snap (d/snapshot (:loaded (built)))
        table "Invalid snapshot table"
        id "Entity IDs must be positive uint32 integers"
        mismatch "Value does not match the attribute type"
        with (fn [a pairs] (message #(d/restore (assoc-in snap [:facts a] pairs))))]
    (is (nil? (with :one/int [[1 10]])))
    (is (nil? (with :many/int [[1 10] [1 11]])))
    ;; A set where a vector is expected, which a snapshot once had.
    (is (= table (with :one/int #{[1 10]})))
    (is (= table (with :many/int #{[1 10] [1 11]})))
    (is (= table (with :one/int #{})))
    (is (= table (message #(d/restore (as-sets snap)))))
    (is (= table (with :one/int (list [1 10]))))
    (is (= table (with :one/int {1 10})))
    (is (= table (with :one/int nil)))
    ;; A pair that is not a vector of two.
    (doseq [pair [[1 10 42] [1] [] (list 1 10) #{1 10} {1 10} 1 nil]]
      (is (= table (with :one/int [pair])) (pr-str pair))
      (is (= table (with :many/int [pair])) (pr-str pair)))
    ;; Two values for a single-valued attribute.
    (is (= table (with :one/int [[1 10] [1 11]])))
    (is (= table (with :one/int [[1 10] [2 10] [1 10]])))
    ;; An entity that is no ID.
    (doseq [e [0 -1 1.5 "1" :one nil 4294967296]]
      (is (= id (with :one/int [[e 10]])) (pr-str e))
      (is (= id (with :many/int [[e 10]])) (pr-str e)))
    ;; A reference that is no ID, and a value of another type.
    (doseq [v [0 -1 1.5 "1" [:one/string "s1"] nil]]
      (is (= mismatch (with :one/ref [[1 v]])) (pr-str v))
      (is (= mismatch (with :many/ref [[1 7] [1 v]])) (pr-str v)))
    (doseq [t kinds :when (not= t :any)]
      (is (= mismatch (with (one t) [[1 {:not "of the type"}]])) (str t))
      (is (= mismatch (with (many t) [[1 {:not "of the type"}]])) (str t)))
    (is (= mismatch (with :one/any [[1 (js/Date. 0)]])))
    (is (= mismatch (with :many/any [[1 (js/Date. 0)]])))))

(deftest restore-refuses-a-snapshot-without-its-allocation-mark
  (let [snap (d/snapshot (origin))
        structure "Invalid snapshot structure or format"]
    (is (= 2 (:max-id snap)))
    (is (= structure (message #(d/restore (dissoc snap :max-id)))))
    (is (= structure (message #(d/restore (assoc snap :max-id nil)))))
    ;; A mark below the facts is raised to them.
    (is (= (as-sets snap) (as-sets (d/snapshot (d/restore (assoc snap :max-id 0))))))))
