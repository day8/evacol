(ns evacol.datascript-test
  "Use the published JavaScript build as a second engine for the common subset.
   Strings name attributes in its JS API. Keywords name them in our library."
  (:require ["datascript" :as ref]
            [cljs.test :refer-macros [deftest is]]
            [clojure.walk :as walk]
            [evacol.core :as d]))

(def ^:private schema
  {:team {:type :string :index? true} :pay {:type :int}
   :mentor {:type :ref} :tag {:type :string :many? true}})

(def ^:private queries
  {:by-team '[:find ?team (sum ?pay) (count ?e)
              :where [?e :team ?team] [?e :pay ?pay]]
   :names '[:find ?e :where [?e :team "Engineering"] [?e :pay ?p] [(>= ?p 100)]]
   :edges '[:find ?e ?team :where [?e :mentor ?m] [?m :team ?team]]
   :pairs '[:find ?e ?f :where [?e :tag ?t] [?f :tag ?t] [(not= ?e ?f)]]
   :missing '[:find ?e :where [?e :team _] (not [?e :tag "oncall"])]
   :payroll '[:find (sum ?p) :with ?e :where [?e :pay ?p]]})

(defn- ref-query [query ref-db]
  (let [q (walk/postwalk (fn [x] (if (contains? schema x) (name x) x)) query)]
    (into #{} (map vec) (array-seq (ref/q (pr-str q) ref-db)))))

(defn- reference-tx [tx]
  (into-array (map (fn [[op e a v]] (array (str op) e (name a) v)) tx)))

(defn- check-step [[db ref-db] tx]
  (let [db (d/db-with db tx)
        ref-db (ref/db_with ref-db (reference-tx tx))]
    (doseq [[k q] queries]
      (is (= (ref-query q ref-db) (d/q q db) (d/view db k)) (name k)))
    [db ref-db]))

(deftest common-datalog-results
  (let [db (reduce-kv d/materialise (d/empty-db schema) queries)
        ref-db (ref/empty_db #js {"tag" #js {":db/cardinality" ":db.cardinality/many"}
                                  "mentor" #js {":db/valueType" ":db.type/ref"}})
        root (check-step [db ref-db]
                         (vec (mapcat (fn [e] [[:db/add e :team "Engineering"]
                                              [:db/add e :pay 100]
                                              [:db/add e :tag "oncall"]
                                              [:db/add e :mentor (inc (mod e 12))]])
                                      (range 1 13))))]
    (reduce (fn [parent i]
              (let [e (inc (mod (* i 7) 12))]
                (check-step (if (zero? (mod i 19)) root parent)
                            [[:db/add e :pay (+ 80 (mod (* 11 i) 40))]
                             [:db/add e :team (if (odd? i) "Sales" "Engineering")]
                             [:db/add e :mentor (inc (mod i 12))]
                             [(if (< (mod i 5) 3) :db/retract :db/add) e :tag "oncall"]
                             [:db/add e :tag (str "skill-" (mod i 7))]])))
            root (range 64))))

(deftest migration-boundaries
  ;; Pin differences that can silently change the shape of a UI value.
  (let [tx [[:db/add 1 :team "Engineering"] [:db/add 1 :mentor 2]]
        db (d/db-with (d/empty-db schema) tx)
        other (ref/db_with (ref/empty_db #js {"mentor" #js {":db/valueType" ":db.type/ref"}})
                           (reference-tx tx))
        read-ref (fn [pattern id] (js->clj (ref/pull other pattern id)))]
    (is (= {"team" "Engineering"} (read-ref "[\"team\"]" 1)))
    (is (= {:db/id 1 :team "Engineering"} (d/pull db [:team] 1)))
    (is (= {"mentor" {":db/id" 2}} (read-ref "[\"mentor\"]" 1)))
    (is (= {:db/id 1 :mentor 2} (d/pull db [:mentor] 1)))
    (is (= {":db/id" 77} (read-ref "[*]" 77)))
    (is (nil? (d/pull db '[*] 77)))
    (is (empty? (ref-query '[:find ?e :where [?e "absent" _]] other)))
    (is (thrown? js/Error (d/q '[:find ?e :where [?e :absent _]] db)))))

(deftest nested-pull-boundaries
  ;; The same pattern follows the same references in both libraries. The
  ;; maps differ in :db/id, in the collection that holds several targets
  ;; and in what becomes of a target with no facts.
  (let [tx [[:db/add 1 :team "Engineering"] [:db/add 1 :mentor 2] [:db/add 1 :friend 2]
            [:db/add 1 :friend 3] [:db/add 2 :team "Sales"] [:db/add 2 :mentor 9]
            [:db/add 3 :team "Sales"]]
        db (d/db-with (d/empty-db (assoc schema :friend {:type :ref :many? true})) tx)
        other (ref/db_with (ref/empty_db #js {"mentor" #js {":db/valueType" ":db.type/ref"}
                                              "friend" #js {":db/valueType" ":db.type/ref"
                                                            ":db/cardinality" ":db.cardinality/many"}})
                           (reference-tx tx))
        read-ref (fn [pattern id] (js->clj (ref/pull other pattern id)))]
    (is (= {"team" "Engineering" "mentor" {"team" "Sales"}}
           (read-ref "[\"team\" {\"mentor\" [\"team\"]}]" 1)))
    (is (= {:db/id 1 :team "Engineering" :mentor {:db/id 2 :team "Sales"}}
           (d/pull db [:team {:mentor [:team]}] 1)))
    (is (= {"friend" [{"team" "Sales"} {"team" "Sales"}]}
           (read-ref "[{\"friend\" [\"team\"]}]" 1)))
    (is (= {:db/id 1 :friend #{{:db/id 2 :team "Sales"} {:db/id 3 :team "Sales"}}}
           (d/pull db [{:friend [:team]}] 1)))
    ;; Entity 9 has no facts. DataScript drops it, and the map with it.
    (is (nil? (read-ref "[{\"mentor\" [\"team\"]}]" 2)))
    (is (= {:db/id 2 :mentor {:db/id 9}} (d/pull db [{:mentor [:team]}] 2)))
    (is (nil? (read-ref "[{\"mentor\" [\"team\"]}]" 3)))
    (is (= {:db/id 3} (d/pull db [{:mentor [:team]}] 3)))
    (is (= {":db/id" 2 "team" "Sales" "mentor" {":db/id" 9}} (read-ref "[*]" 2)))
    (is (= {:db/id 2 :team "Sales" :mentor 9} (d/pull db '[*] 2)))
    ;; Backwards, DataScript wraps each ID in a map and EvaCol returns a set
    ;; of IDs. DataScript answers for entity 9 too, which has no facts.
    (is (= {"_friend" [{":db/id" 1}]} (read-ref "[\"_friend\"]" 2)))
    (is (= {:db/id 2 :_friend #{1}} (d/pull db [:_friend] 2)))
    (is (= {"_mentor" [{"team" "Sales"}]} (read-ref "[{\"_mentor\" [\"team\"]}]" 9)))
    (is (nil? (d/pull db [{:_mentor [:team]}] 9)))
    (is (= {:db/id 2 :_mentor #{{:db/id 1 :team "Engineering"}}}
           (d/pull db [{:_mentor [:team]}] 2)))))

(deftest recursive-pull-boundaries
  ;; 1 has mentor 2, 2 has mentor 3 and 3 has mentor 1.
  (let [tx [[:db/add 1 :team "A"] [:db/add 1 :mentor 2] [:db/add 2 :team "B"]
            [:db/add 2 :mentor 3] [:db/add 3 :team "C"] [:db/add 3 :mentor 1]]
        db (d/db-with (d/empty-db schema) tx)
        other (ref/db_with (ref/empty_db #js {"mentor" #js {":db/valueType" ":db.type/ref"}})
                           (reference-tx tx))
        read-ref (fn [pattern id] (js->clj (ref/pull other pattern id)))]
    ;; Around a cycle DataScript expands the starting entity a second time.
    (is (= {"team" "A" "mentor" {"team" "B" "mentor" {"team" "C" "mentor"
                                                    {"team" "A" "mentor" {":db/id" 2}}}}}
           (read-ref "[\"team\" {\"mentor\" ...}]" 1)))
    (is (= {:db/id 1 :team "A"
            :mentor {:db/id 2 :team "B" :mentor {:db/id 3 :team "C" :mentor {:db/id 1}}}}
           (d/pull db '[:team {:mentor ...}] 1)))
    ;; Past the depth DataScript leaves the reference out and EvaCol keeps its ID.
    (is (= {"team" "A" "mentor" {"team" "B"}} (read-ref "[\"team\" {\"mentor\" 1}]" 1)))
    (is (= {:db/id 1 :team "A" :mentor {:db/id 2 :team "B" :mentor {:db/id 3}}}
           (d/pull db [:team {:mentor 1}] 1)))))

(def ^:private linked (assoc schema :friend {:type :ref :many? true}))

(def ^:private linked-reference
  #js {"tag" #js {":db/cardinality" ":db.cardinality/many"}
       "mentor" #js {":db/valueType" ":db.type/ref"}
       "friend" #js {":db/valueType" ":db.type/ref" ":db/cardinality" ":db.cardinality/many"}})

(defn- reference-form
  "An entity map or an operation as the JavaScript API takes it."
  [form]
  (if (map? form)
    (let [out (js-obj)]
      (doseq [[k v] form]
        (unchecked-set out (if (= :db/id k) ":db/id" (name k)) (if (vector? v) (into-array v) v)))
      out)
    (into-array (cons (str (first form)) (map #(if (keyword? %) (name %) %) (rest form))))))

(defn- reference-facts [ref-db]
  (into #{} (map (fn [datom] [(unchecked-get datom "e") (keyword (unchecked-get datom "a"))
                              (unchecked-get datom "v")]))
        (array-seq (ref/datoms ref-db ":eavt"))))

(defn- stored [db]
  (into #{} (mapcat (fn [a] (map (fn [[e v]] [e a v]) (d/datoms db a)))) (keys linked)))

(defn- reported [report]
  (dissoc (js->clj (unchecked-get report "tempids")) ":db/current-tx"))

(deftest new-entities-get-the-same-ids
  ;; Both libraries give a new entity the next ID above the highest entity
  ;; ID used, in order of first mention, and report temporary IDs alike.
  (let [conn (ref/create_conn linked-reference)]
    (reduce
     (fn [db tx]
       (let [report (d/with db tx)
             other (ref/transact conn (into-array (map reference-form tx)))]
         (is (= (reported other) (into {} (map (fn [[k v]] [(str k) v])) (:tempids report)))
             (pr-str tx))
         (is (= (reference-facts (ref/db conn)) (stored (:db-after report))) (pr-str tx))
         (:db-after report)))
     (d/empty-db linked)
     [[{:db/id 101 :team "Engineering" :pay 100} {:db/id 102 :team "Sales" :mentor 101}]
      ;; Maps with no ID.
      [{:team "Sales" :pay 90} {:team "Support" :tag ["oncall" "lead"] :mentor 101}]
      ;; Temporary IDs, two of them referred to before their entities appear.
      [{:db/id -1 :team "Engineering" :mentor -2 :friend [-3 101]}
       {:db/id -2 :team "Sales"}
       [:db/add -3 :team "Support"]
       [:db/add 102 :friend -1]
       [:db/add -2 :pay -5]]
      ;; The highest ID is retracted and is not given out again.
      [[:db/retractEntity 107]]
      [{:db/id -7 :team "Late"} {:team "Later" :friend [-7]}]
      ;; An explicit entity ID above the rest moves the next one.
      [{:db/id 500 :team "High"}]
      [{:db/id -1 :team "Above" :mentor -1}]])))

(deftest new-entity-boundaries
  ;; Where the two libraries part over a new entity.
  (let [base [{:db/id 101 :team "Engineering"} {:db/id 102 :team "Sales" :mentor 101}]
        db (d/db-with (d/empty-db linked) base)
        before (stored db)
        theirs (fn [tx]
                 (let [conn (ref/create_conn linked-reference)]
                   (ref/transact conn (into-array (map reference-form base)))
                   (let [report (ref/transact conn (into-array (map reference-form tx)))]
                     [(reported report) (set (remove before (reference-facts (ref/db conn))))])))
        ours (fn [tx]
               (let [report (d/with db tx)]
                 [(:tempids report) (set (remove before (stored (:db-after report))))]))]
    ;; A new entity with no facts: DataScript does nothing and EvaCol throws.
    (is (= [{} #{}] (theirs [{}]) (theirs [{:db/id -1}])))
    (is (thrown-with-msg? js/Error #"needs at least one fact" (ours [{}])))
    (is (thrown-with-msg? js/Error #"needs at least one fact" (ours [{:db/id -1}])))
    ;; Both refuse a temporary ID that is only ever a value, or is retracted.
    (is (thrown-with-msg? js/Error #"only as value" (theirs [[:db/add 101 :mentor -1]])))
    (is (thrown-with-msg? js/Error #"needs at least one fact" (ours [[:db/add 101 :mentor -1]])))
    (is (thrown? js/Error (theirs [[:db/retractEntity -1]])))
    (is (thrown-with-msg? js/Error #"cannot be retracted" (ours [[:db/retractEntity -1]])))
    ;; DataScript lets an explicit ID land on the one it has just given out.
    (let [tx [{:team "New"} {:db/id 103 :team "Taken"}]]
      (is (= [{} #{[103 :team "Taken"]}] (theirs tx)))
      (is (= [{} #{[104 :team "New"] [103 :team "Taken"]}] (ours tx))))
    ;; A reference above every entity ID moves the next ID in EvaCol alone.
    (let [tx [[:db/add 101 :mentor 500] {:db/id -1 :team "New"}]]
      (is (= [{"-1" 103} #{[101 :mentor 500] [103 :team "New"]}] (theirs tx)))
      (is (= [{-1 501} #{[101 :mentor 500] [501 :team "New"]}] (ours tx))))
    ;; DataScript also takes a string as a temporary ID.
    (is (= [{"nora" 103} #{[103 :team "New"]}] (theirs [{:db/id "nora" :team "New"}])))
    (is (thrown-with-msg? js/Error #"positive uint32" (ours [{:db/id "nora" :team "New"}])))))

;; Lookup refs and upserts, on random transactions. DataScript takes
;; attributes as strings and a lookup ref as an array.

(def ^:private keyed
  {:label {:type :string :many? true}
   :email {:type :string :unique? true :upsert? true}
   :code {:type :int :unique? true :upsert? true}
   :badge {:type :int :unique? true}
   :alias {:type :string :unique? true :upsert? true :many? true}
   :score {:type :int}
   :boss {:type :ref}
   :peers {:type :ref :many? true}})

(def ^:private keyed-reference
  #js {"label" #js {":db/cardinality" ":db.cardinality/many"}
       "email" #js {":db/unique" ":db.unique/identity"}
       "code" #js {":db/unique" ":db.unique/identity"}
       "badge" #js {":db/unique" ":db.unique/value"}
       "alias" #js {":db/unique" ":db.unique/identity" ":db/cardinality" ":db.cardinality/many"}
       "boss" #js {":db/valueType" ":db.type/ref"}
       "peers" #js {":db/valueType" ":db.type/ref" ":db/cardinality" ":db.cardinality/many"}})

(def ^:private keyed-base
  [{:db/id 1 :label ["one"] :email "e1" :code 1 :badge 1 :score 10 :alias ["a1" "a2"]}
   {:db/id 2 :label ["two"] :email "e2" :code 2 :badge 2 :boss 1}
   {:db/id 3 :label ["three"] :email "e3" :peers [1 2] :alias ["a3"]}])

(defn- keyed-part [x]
  (cond
    (keyword? x) (name x)
    (or (vector? x) (set? x)) (into-array (map keyed-part x))
    :else x))

(defn- keyed-form [form]
  (if (map? form)
    (let [out (js-obj)]
      (doseq [[k v] form]
        (unchecked-set out (if (= :db/id k) ":db/id" (name k)) (keyed-part v)))
      out)
    (into-array (cons (str (first form)) (map keyed-part (rest form))))))

(defn- fresh-ids [low facts tempids]
  (sort (into #{} (filter #(<= low %))
              (concat (map first facts) (vals tempids)
                      (keep (fn [[_ a v]] (when (#{:boss :peers} a) v)) facts)))))

(defn- renamed [id facts tempids]
  [(into #{} (map (fn [[e a v]] [(id e) a (if (#{:boss :peers} a) (id v) v)])) facts)
   (into {} (map (fn [[t e]] [t (id e)])) tempids)])

(defn- renumbered
  "Facts and temporary IDs with each new entity ID replaced by its rank
   among the new IDs. The two libraries can leave different gaps."
  [facts tempids]
  (let [rank (into {} (map-indexed (fn [i id] [id (+ 1000 i)])) (fresh-ids 4 facts tempids))]
    (renamed #(get rank % %) facts tempids)))

(defn- orderings [xs]
  (if (empty? xs)
    [[]]
    (for [x xs, more (orderings (remove #{x} xs))] (cons x more))))

(defn- same-but-for-ids?
  "Whether two renumbered results are one result under some renaming of
   the new entities. DataScript numbers a new entity that a map refers to
   before the entity of the map when the reference is the first entry of
   the map it reads. EvaCol always numbers the entity of the map first."
  [[facts tempids] other]
  (let [fresh (fresh-ids 1000 facts tempids)]
    (boolean (some (fn [order]
                     (let [id (zipmap fresh order)]
                       (= other (renamed #(get id % %) facts tempids))))
                   (orderings fresh)))))

(defn- gives-identity?
  "Whether tx gives the temporary ID t a value of an identity attribute."
  [tx t]
  (some (fn [form]
          (if (map? form)
            (and (= t (:db/id form)) (some #{:email :code :alias} (keys form)))
            (and (= :db/add (first form)) (= t (nth form 1)) (#{:email :code :alias} (nth form 2)))))
        tx))

(defn- merged-by-defect?
  "Whether DataScript gave two temporary IDs of tx one entity although
   neither carries an identity value and EvaCol kept them apart.
   DataScript 1.8.1 does that after it reads a transaction again for an
   upsert: a temporary ID that it numbered as a reference before the
   second reading keeps that ID, and the next new entity is given the
   same one. One of the two then loses its facts."
  [tx [_ ours] [_ theirs]]
  (boolean (some (fn [[t e]]
                   (some (fn [[u f]]
                           (and (< t u) (= e f) (not= (ours t) (ours u))
                                (not (gives-identity? tx t)) (not (gives-identity? tx u))))
                         theirs))
                 theirs)))

(defn- retracts-by-lookup-refs?
  "Whether a form retracts a reference named by a lookup ref from an
   entity named by one."
  [form]
  (and (vector? form) (= 4 (count form)) (= :db/retract (first form))
       (vector? (nth form 1)) (vector? (nth form 3))))

(defn- named-maps
  "tx with a temporary ID of its own on every map that has no :db/id."
  [tx]
  (vec (map-indexed (fn [i form]
                      (if (and (map? form) (nil? (:db/id form))) (assoc form :db/id (- -100 i)) form))
                    tx)))

(defn- with-ids
  "tx with each temporary ID replaced by the ID that tempids gives it."
  [tx tempids]
  (let [id #(if (and (number? %) (neg? %)) (tempids %) %)
        entry (fn [a v]
                (cond
                  (#{:db/id :boss} a) (id v)
                  ;; Several references, or one that may be a lookup ref.
                  (= :peers a) (if (and (vector? v) (not (keyword? (first v)))) (mapv id v) (id v))
                  :else v))]
    (mapv (fn [form]
            (if (map? form)
              (into {} (map (fn [[a v]] [a (entry a v)])) form)
              (let [[op e a v] form]
                (case (count form)
                  4 [op (id e) a (entry a v)]
                  3 [op (id e) a]
                  [op (id e)]))))
          tx)))

(defn- outcome
  "The result of running f: its value, or the message it threw."
  [f]
  (try [:ok (f)] (catch :default error [:error (ex-message error)])))

(defn- random-transactions
  "A lazy supply of small transactions that mix maps, temporary IDs,
   upsert values, lookup refs and retractions. Most of the lookup refs
   name an entity. A few name one that only an earlier operation of the
   transaction can have made, or none at all."
  [seed]
  (let [state (volatile! seed)
        roll (fn [n]
               (vswap! state #(mod (* % 48271) 2147483647))
               (mod @state n))
        pick (fn [xs] (nth xs (roll (count xs))))
        counter (volatile! 0)
        label #(str "L" (vswap! counter inc))
        refs [1 2 3 1 2 3 -1 -2 -1 [:email "e1"] [:code 2] [:badge 1] [:email "e2"] [:alias "a3"]
              [:email "e4"]]
        fixed [1 2 3 1 2 3 [:email "e1"] [:badge 2] [:email "e3"] [:code 1] [:email "e4"] [:email "e5"]]
        subjects [-1 -2 -3 -1 -2 -1 1 2 3 [:email "e2"] [:code 2] [:badge 1] [:alias "a2"] [:email "e4"]]
        fact (fn []
               (case (roll 10)
                 9 [:alias (str "a" (inc (roll 5)))]
                 (0 1) [:label (label)]
                 (2 3) [:email (str "e" (inc (roll 5)))]
                 4 [:code (inc (roll 5))]
                 5 [:badge (inc (roll 5))]
                 6 [:score (roll 100)]
                 7 [:boss (pick refs)]
                 8 [:peers (pick refs)]))
        entity-map (fn []
                     (let [id (if (zero? (roll 3)) nil (pick subjects))
                           row (reduce (fn [m _]
                                         (let [[a v] (fact)]
                                           (assoc m a (cond (= :label a) [v]
                                                            (= :alias a) (if (zero? (roll 2)) [v] [v (str "a" (inc (roll 5)))])
                                                            (= :peers a) [v (pick refs)]
                                                            :else v))))
                                       {} (range (inc (roll 3))))]
                       (cond-> row (some? id) (assoc :db/id id))))
        operation (fn []
                    (case (roll 8)
                      (0 1 2 3) (entity-map)
                      (4 5) (let [[a v] (fact)] [:db/add (pick subjects) a v])
                      6 (let [[a v] (fact)]
                          (if (zero? (roll 2))
                            [:db/retract (pick fixed) a (if (#{:boss :peers} a) (pick fixed) v)]
                            [:db/retract (pick fixed) a]))
                      7 [:db/retractEntity (pick fixed)]))]
    (repeatedly #(vec (repeatedly (inc (roll 5)) operation)))))

(deftest lookup-refs-and-upserts-agree-on-random-transactions
  (let [db (d/db-with (d/empty-db keyed) keyed-base)
        stored #(into #{} (mapcat (fn [a] (map (fn [[e v]] [e a v]) (d/datoms % a)))) (keys keyed))
        ours (fn [tx]
               (let [report (d/with db tx)]
                 (renumbered (stored (:db-after report)) (:tempids report))))
        theirs (fn [tx]
                 (let [conn (ref/create_conn keyed-reference)]
                   (ref/transact conn (into-array (map keyed-form keyed-base)))
                   (let [report (ref/transact conn (into-array (map keyed-form tx)))]
                     (renumbered (reference-facts (ref/db conn))
                                 (into {} (map (fn [[k v]] [(js/parseInt k) v])) (reported report))))))
        tally (volatile! {:same 0 :renumbered 0 :both-refuse 0 :ours-refuses 0 :theirs-refuses 0
                          :theirs-merges 0})]
    (doseq [tx (concat (take 6000 (random-transactions 20261228)) (take 6000 (random-transactions 11)))]
      (let [[mine a] (outcome #(ours tx))
            [other b] (outcome #(theirs tx))]
        (cond
          (and (= :ok mine) (= :ok other))
          (cond
            (= a b) (vswap! tally update :same inc)
            (merged-by-defect? tx a b) (vswap! tally update :theirs-merges inc)
            :else (do (vswap! tally update :renumbered inc)
                      (is (same-but-for-ids? a b) (pr-str tx))))
          (= :error mine other) (vswap! tally update :both-refuse inc)
          ;; EvaCol alone refuses a new entity that is left with no fact. It
          ;; also checks the reference that a retraction names when the
          ;; entity of the retraction is a lookup ref that names nobody.
          (= :error mine)
          (do (vswap! tally update :ours-refuses inc)
              (is (or (= "A new entity needs at least one fact" a)
                      (and (= "A lookup ref names no entity" a) (some retracts-by-lookup-refs? tx)))
                  (pr-str tx)))
          ;; DataScript checks a unique value as each operation is applied,
          ;; EvaCol once the transaction has been read. DataScript also gives
          ;; up on a temporary ID that is found to be an entity twice over.
          :else
          (do (vswap! tally update :theirs-refuses inc)
              (is (re-find #"(?i)unique constraint|conflicting upsert" (str b)) (pr-str tx))))))
    ;; The supply has to reach every outcome to be worth running.
    (is (< 3000 (:same @tally)) (pr-str @tally))
    (is (< 500 (:both-refuse @tally)) (pr-str @tally))
    (is (< 20 (:theirs-refuses @tally)) (pr-str @tally))
    (println "random comparison" (pr-str @tally))))

(deftest a-temporary-id-means-what-its-id-means
  ;; A transaction gives the result of the same transaction with the ID
  ;; that each temporary ID came to stand for written in its place. A map
  ;; with no ID is first given a temporary ID of its own, which changes
  ;; nothing.
  (let [db (d/db-with (d/empty-db keyed) keyed-base)
        stored #(into #{} (mapcat (fn [a] (map (fn [[e v]] [e a v]) (d/datoms % a)))) (keys keyed))
        run (fn [tx]
              (let [report (d/with db tx)]
                [(stored (:db-after report)) (:max-id (:db-after report)) (:tempids report)]))
        tally (volatile! {:same 0 :refused 0 :found 0})]
    (doseq [seed [3 20261229]
            tx (take 10000 (random-transactions seed))]
      (let [named (named-maps tx)
            [plain a] (outcome #(run tx))
            [status b] (outcome #(run named))]
        (if (= :error status)
          (do (vswap! tally update :refused inc)
              (is (= [:error b] [plain a]) (pr-str tx)))
          (let [[facts mark tempids] b]
            (vswap! tally update :same inc)
            (when (some #(<= % 3) (vals tempids)) (vswap! tally update :found inc))
            (is (= [:ok [facts mark]] [plain (when (= :ok plain) (subvec a 0 2))]) (pr-str tx))
            (is (= [:ok [facts mark]] (outcome #(subvec (run (with-ids named tempids)) 0 2)))
                (pr-str tx))))))
    (println "substitution" (pr-str @tally))
    (is (< 8000 (:same @tally)) (pr-str @tally))
    (is (< 2000 (:found @tally)) (pr-str @tally))
    (is (< 2000 (:refused @tally)) (pr-str @tally))))

(deftest the-loader-and-the-editor-agree-on-random-additions
  ;; d/db-with packs additions into an empty database with the loader, and
  ;; hands a batch to the ordered editor when a lookup ref or a repeated
  ;; upsert value needs the order. d/with always uses the editor.
  (let [empty-db (d/empty-db keyed)
        stored #(into #{} (mapcat (fn [a] (map (fn [[e v]] [e a v]) (d/datoms % a)))) (keys keyed))
        addition? #(or (map? %) (= :db/add (first %)))
        tally (volatile! {:same 0 :both-refuse 0})]
    (doseq [tx (take 4000 (map #(filterv addition? %) (random-transactions 7)))]
      (let [[loaded a] (outcome #(stored (d/db-with empty-db tx)))
            [edited b] (outcome #(stored (:db-after (d/with empty-db tx))))]
        (is (= loaded edited) (pr-str tx))
        (if (= :ok loaded edited)
          (do (vswap! tally update :same inc)
              (is (= a b) (pr-str tx)))
          (vswap! tally update :both-refuse inc))))
    (is (< 1000 (:same @tally)) (pr-str @tally))
    (is (< 500 (:both-refuse @tally)) (pr-str @tally))))

(deftest lookup-ref-and-upsert-boundaries
  ;; Where the two libraries agree and where they part over a lookup ref
  ;; or an upsert. Each outcome is [temporary IDs, facts added, facts
  ;; removed], or the message that was thrown.
  (let [db (d/db-with (d/empty-db keyed) keyed-base)
        stored #(into #{} (mapcat (fn [a] (map (fn [[e v]] [e a v]) (d/datoms % a)))) (keys keyed))
        before (stored db)
        change (fn [tempids after] [tempids (set (remove before after)) (set (remove after before))])
        ours (fn [tx] (let [report (d/with db tx)]
                        (change (:tempids report) (stored (:db-after report)))))
        theirs (fn [tx]
                 (let [conn (ref/create_conn keyed-reference)]
                   (ref/transact conn (into-array (map keyed-form keyed-base)))
                   (let [report (ref/transact conn (into-array (map keyed-form tx)))]
                     (change (into {} (map (fn [[k v]] [(js/parseInt k) v])) (reported report))
                             (reference-facts (ref/db conn))))))
        both (fn [tx] (let [a (ours tx)] (is (= a (theirs tx)) (pr-str tx)) a))
        refuse (fn [mine other tx]
                 (is (thrown-with-msg? js/Error mine (ours tx)) (pr-str tx))
                 (is (thrown-with-msg? js/Error other (theirs tx)) (pr-str tx)))
        other (ref/db_with (ref/empty_db keyed-reference) (into-array (map keyed-form keyed-base)))
        read-ref (fn [id] (js->clj (ref/pull other "[\"score\"]" id)))]
    ;; A lookup ref finds an entity by a unique attribute of either kind.
    (is (= [{} #{[2 :score 5]} #{}] (both [[:db/add [:badge 2] :score 5]])))
    (is (= [{} #{[2 :score 5] [3 :boss 1]} #{[2 :boss 1]}]
           (both [{:db/id [:email "e2"] :score 5} [:db/add [:code 1] :score 10]
                  [:db/retract [:email "e2"] :boss [:email "e1"]]
                  [:db/add [:alias "a3"] :boss [:alias "a2"]]])))
    ;; It is resolved against the transaction so far.
    (is (= [{-1 4} #{[4 :email "new"] [4 :score 2]} #{}]
           (both [{:db/id -1 :email "new" :score 1} [:db/add [:email "new"] :score 2]])))
    (refuse #"names no entity" #"Nothing found"
            [[:db/retract 1 :email "e1"] [:db/add [:email "e1"] :score 5]])
    ;; One that names no entity: both refuse an addition and a reference,
    ;; and both let a retraction pass.
    (refuse #"names no entity" #"Nothing found" [[:db/add [:email "zz"] :score 5]])
    (refuse #"names no entity" #"Nothing found" [{:db/id [:email "zz"] :score 5}])
    (refuse #"names no entity" #"Nothing found" [[:db/add 1 :boss [:email "zz"]]])
    (refuse #"names no entity" #"Nothing found" [[:db/retract 2 :boss [:email "zz"]]])
    (is (= [{} #{} #{}]
           (both [[:db/retractEntity [:email "zz"]] [:db/retract [:email "zz"] :score]
                  [:db/retract [:email "zz"] :score 10]])))
    (refuse #"needs a unique attribute" #"(?i)unique" [[:db/add [:score 10] :label "x"]])
    ;; A pull by lookup ref, and by one that names no entity.
    (is (= {:db/id 1 :score 10} (d/pull db [:score] [:email "e1"])))
    (is (= {"score" 10} (read-ref #js ["email" "e1"])))
    (is (nil? (d/pull db [:score] [:email "zz"])))
    (is (nil? (read-ref #js ["email" "zz"])))
    ;; DataScript has no types, so a value of the wrong kind finds nothing.
    (is (nil? (read-ref #js ["email" 7])))
    (is (nil? (read-ref #js ["email" nil])))
    (is (thrown-with-msg? js/Error #"does not match the attribute type" (d/pull db [:score] [:email 7])))
    (is (thrown-with-msg? js/Error #"does not match the attribute type" (d/pull db [:score] [:email nil])))
    ;; A pair under a many-valued reference in a map: DataScript reads it
    ;; as one lookup ref only for an identity attribute.
    (is (= [{} #{[2 :peers 1]} #{}] (both [{:db/id 2 :peers [:email "e1"]}])))
    (is (= [{} #{[2 :peers 1]} #{}] (ours [{:db/id 2 :peers [:badge 1]}])))
    (is (thrown? js/Error (theirs [{:db/id 2 :peers [:badge 1]}])))
    ;; A map or a temporary ID that carries an identity value is the
    ;; entity that holds it. A reference to the temporary ID follows.
    (is (= [{-1 1 -2 3} #{[2 :score 5] [1 :boss 3] [3 :score 6]} #{}]
           (both [{:email "e2" :score 5} {:db/id -1 :code 1 :boss -2} {:db/id -2 :email "e3" :score 6}])))
    (is (= [{-1 2} #{[2 :score 7] [1 :boss 2]} #{}]
           (both [[:db/add 1 :boss -1] [:db/add -1 :score 7] [:db/add -1 :email "e2"]])))
    ;; Two new maps with one new value are one entity.
    (is (= [{} #{[4 :email "new"] [4 :score 2]} #{}]
           (both [{:email "new" :score 1} {:email "new" :score 2}])))
    ;; A unique attribute that is not an identity does not redirect.
    (refuse #"already in use" #"unique constraint" [{:badge 1 :score 5}])
    ;; Values that belong to two entities, and an explicit ID that is given
    ;; a value another entity holds.
    (refuse #"name two entities" #"Conflicting upsert" [{:email "e1" :code 2}])
    (refuse #"name two entities" #"Conflicting upsert"
            [{:db/id -1 :email "e1"} {:db/id -1 :email "e2"}])
    (refuse #"already in use" #"Conflicting upsert" [{:db/id 3 :email "e1"}])
    ;; DataScript checks a unique value as each operation is applied, and
    ;; EvaCol once the transaction has been read. Two entities can swap.
    (let [swap [{:db/id 1 :email "e2"} {:db/id 2 :email "e1"}]]
      (is (= [{} #{[1 :email "e2"] [2 :email "e1"]} #{[1 :email "e1"] [2 :email "e2"]}] (ours swap)))
      (is (thrown-with-msg? js/Error #"Conflicting upsert" (theirs swap))))
    (let [swap [[:db/add 1 :badge 2] [:db/add 2 :badge 1]]]
      (is (= [{} #{[1 :badge 2] [2 :badge 1]} #{[1 :badge 1] [2 :badge 2]}] (ours swap)))
      (is (thrown-with-msg? js/Error #"unique constraint" (theirs swap))))
    ;; While two entities hold a value, EvaCol finds neither by it.
    (refuse #"already in use" #"unique constraint"
            [[:db/add 1 :badge 2] [:db/add [:badge 2] :score 5] [:db/add 2 :badge 9]])
    ;; EvaCol refuses a new entity that the transaction leaves with no fact.
    (let [tx [{:db/id -1 :email "new"} [:db/retractEntity [:email "new"]]]]
      (is (thrown-with-msg? js/Error #"needs at least one fact" (ours tx)))
      (is (= [{-1 4} #{} #{}] (theirs tx))))
    ;; DataScript 1.8.1 can refuse [:db/retract e a] on an identity attribute
    ;; of an entity that the transaction found by an upsert. Naming the
    ;; value lets it through.
    (let [tx [{:email "e2" :score 5} [:db/retract 2 :email]]]
      (is (= [{} #{[2 :score 5]} #{[2 :email "e2"]}] (ours tx)))
      (is (thrown-with-msg? js/Error #"Conflicting upsert" (theirs tx))))
    (is (= [{} #{[2 :score 5]} #{[2 :email "e2"]}]
           (both [{:email "e2" :score 5} [:db/retract 2 :email "e2"]])))
    ;; Two new entities, one of which refers to the other. EvaCol numbers
    ;; the entity of the fact first. DataScript numbers the one referred
    ;; to first when the reference is the first fact it reads.
    (let [tx [[:db/add -2 :boss -1] [:db/add -1 :score 5] [:db/add -2 :score 6]]]
      (is (= {-2 4 -1 5} (first (ours tx))))
      (is (= {-1 4 -2 5} (first (theirs tx)))))
    (let [tx [{:db/id -2 :boss -1 :score 6} {:db/id -1 :score 5}]]
      (is (= {-2 4 -1 5} (first (ours tx))))
      (is (= {-1 4 -2 5} (first (theirs tx)))))
    (is (= {-2 4 -1 5} (first (both [{:db/id -2 :score 6 :boss -1} {:db/id -1 :score 5}]))))
    ;; A retraction between a reference written with a temporary ID and
    ;; the upsert value that shows which entity the ID names.
    (is (= [{-1 1} #{} #{[2 :boss 1]}]
           (both [[:db/add 2 :boss -1] [:db/retract 2 :boss 1] {:db/id -1 :email "e1"}])))
    (is (= [{-1 2} #{} #{}]
           (both [[:db/add 1 :peers -1] [:db/retract 1 :peers [:email "e2"]] [:db/add -1 :code 2]])))
    ;; A name that has joined the new entity of another name stays with
    ;; it. The name that created the entity can still turn out to be an
    ;; older one.
    (refuse #"name two entities" #"Conflicting upsert"
            [{:db/id -2 :email "new" :label ["N"]} {:db/id -1 :email "new"} [:db/add -1 :code 2]])
    (is (= [{-2 2 -1 2} #{[2 :email "new"]} #{[2 :email "e2"]}]
           (both [{:db/id -2 :email "new"} {:db/id -1 :email "new"} [:db/add -2 :code 2]])))
    ;; A lookup ref that finds a new entity does not upsert in either.
    (refuse #"already in use" #"(?i)conflict|unique"
            [{:email "new" :score 1} {:db/id [:email "new"] :code 9} {:db/id [:email "new"] :code 1}])
    ;; A temporary ID that is found to be an entity after it has a fact:
    ;; DataScript leaves a gap in the IDs that follow and EvaCol leaves none.
    (let [tx [{:db/id -1 :score 1} {:db/id -2 :score 2} {:db/id -3 :score 3} [:db/add -2 :email "e1"]]]
      (is (= {-1 4 -2 1 -3 5} (first (ours tx))))
      (is (= {-1 4 -2 1 -3 6} (first (theirs tx)))))
    ;; Naming the value in the retraction gets past DataScript only when
    ;; the value is the entity's own.
    (let [tx [{:code 2} [:db/retract 2 :code 1]]]
      (is (= [{} #{} #{}] (ours tx)))
      (is (thrown? js/Error (theirs tx))))
    ;; A temporary ID with a fact of its own, which an upsert value then
    ;; resolves to the new entity of another name. DataScript had numbered
    ;; it by then and leaves that ID unused.
    (let [tx [[:db/add -1 :score 1] {:db/id -2 :alias ["q"]} [:db/add -1 :alias "q"]]]
      (is (= [{-1 4 -2 4} #{[4 :score 1] [4 :alias "q"]} #{}] (ours tx)))
      (is (= [{-1 5 -2 5} #{[5 :score 1] [5 :alias "q"]} #{}] (theirs tx))))
    ;; The name that created that entity then turns out to be entity 2, and
    ;; both names go there. DataScript refuses to resolve -1 a second time.
    (let [tx [[:db/add -1 :score 1] {:db/id -2 :alias ["q"]} [:db/add -1 :alias "q"]
              [:db/add -2 :email "e2"] {:db/id -3 :alias ["q"] :score 8}]]
      (is (= [{-1 2 -2 2 -3 2} #{[2 :score 8] [2 :alias "q"]} #{}] (ours tx)))
      (is (thrown-with-msg? js/Error #"Conflicting upsert" (theirs tx))))
    ;; A retraction whose entity is a lookup ref that names nobody: EvaCol
    ;; still checks the reference it names, and DataScript does not.
    (let [tx [[:db/retract [:email "zz"] :boss [:email "yy"]]]]
      (is (thrown-with-msg? js/Error #"names no entity" (ours tx)))
      (is (= [{} #{} #{}] (theirs tx))))
    ;; A defect of DataScript 1.8.1 that the random comparison steps over:
    ;; -1 and -3 get one ID and the score of -3 is lost.
    (let [tx [[:db/add -2 :boss -1] {:db/id -2 :email "e1"} {:db/id -3 :score 7} {:db/id -1 :score 8}]
          mine (ours tx)
          [ids added] (theirs tx)]
      (is (= [{-2 1 -1 4 -3 5} #{[1 :boss 4] [4 :score 8] [5 :score 7]} #{}] mine))
      (is (= (ids -1) (ids -3)))
      (is (not-any? #(= 7 (peek %)) added))
      (is (merged-by-defect? tx [nil (first mine)] [nil ids])))
    ;; DataScript resolves a lookup ref in a query. To EvaCol it is plain
    ;; data, and d/entid resolves it first.
    (is (= [[10]] (js->clj (ref/q "[:find ?v :where [[\"email\" \"e1\"] \"score\" ?v]]" other))))
    (is (= #{} (d/q '[:find ?v :where [[:email "e1"] :score ?v]] db)))
    (is (= #{[10]} (d/q '[:find ?v :in $ ?e :where [?e :score ?v]] db (d/entid db [:email "e1"]))))))

(def ^:private disjunctions
  ;; Each entry is a query and its inputs. DataScript reads a collection
  ;; from a JavaScript array.
  [['[:find ?e :where (or [?e :team "Sales"] [?e :tag "oncall"])]]
   ['[:find ?e ?team :where [?e :team ?team] (or [?e :pay 100] [?e :tag "skill-3"] [?e :mentor 1])]]
   ['[:find (count ?e) (sum ?p) :where [?e :pay ?p] (or [?e :team "Sales"] [?e :tag "oncall"])]]
   ['[:find ?team (count ?e) :where [?e :team ?team] [?e :pay ?p]
      (or [?e :tag "oncall"] (and [(> ?p 100)] [?e :mentor 2]) [?e :mentor 3])]]
   ['[:find (sum ?p) :with ?e :where [?e :pay ?p] (or [?e :tag "oncall"] [?e :tag "skill-1"])]]
   ['[:find ?a ?b :where (or [?a :mentor ?b] (and [?b :mentor ?a] [?a :team "Sales"]))]]
   ['[:find ?e ?x :where [?e :pay ?p] (or [?e :team ?x] [?e :tag ?x]) (or [(> ?p 100)] [?e :mentor 2])]]
   ['[:find ?e :where [?e :team _]
      (or-join [?e] (not [?e :tag "oncall"]) (and [?e :mentor ?m] [?m :team "Sales"]))]]
   ['[:find ?e ?p :where [?e :pay ?p]
      (or-join [?e ?p] (and [?r :mentor ?e] [?r :pay ?p])
               (and [?e :mentor ?m] [?m :pay ?q] [(< ?q ?p)]))]]
   ['[:find ?e ?m :where [?e :mentor ?m]
      (or-join [?e] (and [?e :mentor ?m] [?m :tag "oncall"])
               (and [?e :tag ?t] (or-join [?t] (and [?m :tag ?t] [?m :team "Sales"]))))]]
   ['[:find ?e ?t :where [?e :pay ?p] (or [(< ?p 90)] [(> ?p 110)]) [?e :tag ?t]]]
   ['[:find ?e :in $ [?team ...] :where [?e :team ?team]] ["Sales" "Legal"]]
   ['[:find ?e :in $ [?team ...] :where [?e :team ?team]] []]
   ['[:find ?team (count ?e) (sum ?p) :in $ [?team ...] :where [?e :team ?team] [?e :pay ?p]]
    ["Sales" "Engineering" "Sales"]]
   ['[:find ?e ?t :in $ [?e ...] :where [?e :tag ?t]] [1 2 3 5 8 40]]
   ['[:find ?e :in $ [?tag ...] [?least ...] :where [?e :tag ?tag] [?e :pay ?p] [(> ?p ?least)]]
    ["oncall" "skill-2"] [95 110]]
   ['[:find ?e ?team :in $ [?team ...] :where [?e :pay ?p] [(> ?p 100)] [?e :team ?team]]
    ["Sales"]]
   ['[:find ?e ?x :in $ [?x ...] :where [?e :pay 100]] [1 2]]
   ['[:find ?e :in $ [?x ...] :where [?e :pay 100]] []]
   ['[:find ?e :in $ [?team ?least] :where [?e :team ?team] [?e :pay ?p] [(>= ?p ?least)]]
    ["Sales" 100]]
   ['[:find ?e ?least :in $ [[?team ?least]] :where [?e :team ?team] [?e :pay ?p] [(>= ?p ?least)]]
    [["Sales" 100] ["Engineering" 110] ["Legal" 0] ["Sales" 90]]]
   ['[:find ?e ?label :in $ [[?p ?label]] :where [?e :team "Sales"] [?e :pay ?p]]
    [[100 "par"] [91 "low"] [102 "high"] [100 "even"]]]
   ['[:find ?e ?m :in $ [?team ...] [?tag ...]
      :where [?e :mentor ?m] (or [?e :team ?team] [?m :tag ?tag])]
    ["Sales"] ["oncall" "skill-5"]]
   ['[:find ?e ?team :in $ [?team ...] :where [?e :pay _] (not [?e :team ?team])]
    ["Sales" "Engineering"]]])

(defn- ref-query-with [query ref-db inputs]
  (let [q (walk/postwalk (fn [x] (if (contains? schema x) (name x) x)) query)]
    ;; The package is compiled separately, so call it as plain JavaScript.
    ;; ClojureScript's apply would read this build's property names from it.
    (into #{} (map vec)
          (array-seq (.apply ref/q nil (into-array (into [(pr-str q) ref-db] (map clj->js) inputs)))))))

(deftest inputs-and-disjunction-agree
  (let [named (map-indexed (fn [i entry] (into [(keyword (str "d" i))] entry)) disjunctions)
        check (fn [[db ref-db] tx]
                (let [db (d/db-with db tx)
                      ref-db (ref/db_with ref-db (reference-tx tx))]
                  (doseq [[k q & inputs] named]
                    (is (= (ref-query-with q ref-db inputs) (apply d/q q db inputs) (d/view db k))
                        (pr-str q inputs)))
                  [db ref-db]))
        db (reduce (fn [db [k q & inputs]] (apply d/materialise db k q inputs))
                   (d/empty-db schema) named)
        ref-db (ref/empty_db #js {"tag" #js {":db/cardinality" ":db.cardinality/many"}
                                  "mentor" #js {":db/valueType" ":db.type/ref"}})
        root (check [db ref-db]
                    (vec (mapcat (fn [e] [[:db/add e :team (if (< e 5) "Sales" "Engineering")]
                                          [:db/add e :pay (+ 90 (* 3 e))]
                                          [:db/add e :tag "oncall"]
                                          [:db/add e :mentor (inc (mod e 12))]])
                                 (range 1 13))))]
    (reduce (fn [parent i]
              (let [e (inc (mod (* i 7) 12))]
                (check (if (zero? (mod i 23)) root parent)
                       [[:db/add e :pay (+ 80 (mod (* 11 i) 40))]
                        [:db/add e :team (nth ["Sales" "Engineering" "Legal"] (mod i 3))]
                        [:db/add e :mentor (inc (mod i 12))]
                        [(if (< (mod i 5) 3) :db/retract :db/add) e :tag "oncall"]
                        [(if (odd? i) :db/add :db/retract) (inc (mod i 12)) :tag (str "skill-" (mod i 4))]
                        [:db/add e :tag (str "skill-" (mod i 7))]])))
            root (range 96))))

(deftest input-and-disjunction-boundaries
  ;; Pin what each library does with a form or a value at the edge.
  (let [tx [[:db/add 1 :team "Sales"] [:db/add 1 :pay 100] [:db/add 2 :team "Legal"] [:db/add 2 :pay 90]
            [:db/add 2 :mentor 1]]
        db (d/db-with (d/empty-db schema) tx)
        other (ref/db_with (ref/empty_db #js {"mentor" #js {":db/valueType" ":db.type/ref"}})
                           (reference-tx tx))
        theirs (fn [q & inputs] (try (ref-query-with q other inputs)
                                     (catch :default _ :refused)))
        ours (fn [q & inputs] (try (apply d/q q db inputs)
                                   (catch :default _ :refused)))
        both (fn [q & inputs] [(apply theirs q inputs) (apply ours q inputs)])
        by-team '[:find ?e :in $ [?team ...] :where [?e :team ?team]]]
    ;; Both refuse a value that is not a collection.
    (is (= [:refused :refused] (both by-team "Sales")))
    (is (= [:refused :refused] (both by-team 7)))
    ;; DataScript reads nil as an empty collection. Here nil is refused.
    (is (= [#{} :refused] (both by-team nil)))
    ;; Both ignore the elements of a tuple past the last variable and refuse a short one.
    (is (= [#{[1]} #{[1]}]
           (both '[:find ?e :in $ [?team ?pay] :where [?e :team ?team] [?e :pay ?pay]]
                 ["Sales" 100 :more])))
    (is (= [:refused :refused]
           (both '[:find ?e :in $ [?team ?pay] :where [?e :team ?team] [?e :pay ?pay]] ["Sales"])))
    ;; Both refuse a variable that two bindings name.
    (is (= [:refused :refused]
           (both '[:find ?e :in $ [?team ...] ?team :where [?e :team ?team]]
                 ["Sales" "Legal"] "Sales")))
    ;; DataScript nests binding forms to any depth. Here there are four shapes.
    (is (= [#{[1]} :refused]
           (both '[:find ?e :in $ [[?team ?pay] ...] :where [?e :team ?team] [?e :pay ?pay]]
                 [["Sales" 100]])))
    (is (= [#{[1] [2]} :refused]
           (both '[:find ?e :in $ [[?team [?pay ...]]] :where [?e :team ?team] [?e :pay ?pay]]
                 [["Sales" [100]] ["Legal" [90 91]]])))
    ;; DataScript lets a binding ignore its whole argument.
    (is (= [#{[1]} :refused] (both '[:find ?e :in $ _ :where [?e :team "Sales"]] 5)))
    ;; Both refuse an or whose branches bind different variables.
    (is (= [:refused :refused] (both '[:find ?e :where (or [?e :team "Sales"] [?e :mentor ?m])])))
    (is (= [:refused :refused]
           (both '[:find ?e :where (or [?e :team "Sales"] (and [?e :mentor ?m] [?m :pay 100]))])))
    ;; Both let a branch leave out a variable that is already bound.
    (is (= [#{[1 100] [2 90]} #{[1 100] [2 90]}]
           (both '[:find ?e ?p :where [?e :pay ?p] (or [(> ?p 95)] [?e :team "Legal"])])))
    ;; A variable outside the list of or-join is another variable in both.
    (is (= [#{[2 90]} #{[2 90]}]
           (both '[:find ?e ?p :where [?e :pay ?p] (or-join [?e] (and [?e :mentor ?p] [?p :pay 100]))])))
    ;; Both refuse an or with no branch and an or-join that leaves a listed variable unbound.
    (is (= [:refused :refused] (both '[:find ?e :where [?e :pay _] (or)])))
    (is (= [:refused :refused]
           (both '[:find ?e ?m :where (or-join [?e ?m] [?e :team "Sales"] [?e :mentor ?m])])))
    ;; Both refuse a group outside an or.
    (is (= [:refused :refused] (both '[:find ?e :where (and [?e :team "Sales"] [?e :pay 100])])))
    ;; DataScript accepts required variables in or-join and negation of
    ;; several clauses. Here each is refused.
    (is (= [#{[2]} :refused]
           (both '[:find ?e :where [?e :pay ?p] (or-join [[?p] ?e] (and [?e :mentor ?m] [?m :pay ?q] [(< ?p ?q)]))])))
    (is (= [#{[2]} :refused]
           (both '[:find ?e :where [?e :pay _] (or [?e :team "Legal"] (not [?e :pay 100] [?e :team "Sales"]))])))
    (is (= [#{[2]} :refused]
           (both '[:find ?e :where [?e :pay _] (or [?e :team "Legal"] (not-join [?e] [?e :team "Sales"]))])))
    ;; DataScript lets a binding of blanks alone ignore its argument.
    (is (= [#{[1]} :refused] (both '[:find ?e :in $ [_ ...] :where [?e :team "Sales"]] [1 2])))
    (is (= [#{[1]} :refused] (both '[:find ?e :in $ [_ _] :where [?e :team "Sales"]] [1 2])))
    (is (= [#{[1]} :refused] (both '[:find ?e :in $ [[_ _]] :where [?e :team "Sales"]] [[1 2]])))
    ;; DataScript takes the variables of or-join as a list too.
    (is (= [#{[1]} :refused] (both '[:find ?e :where [?e :team _] (or-join (?e) [?e :pay 100])])))
    ;; DataScript refuses an or whose branch holds an or-join with a local
    ;; variable. Here the local variable ends inside the branch.
    (is (= [:refused #{[2]}]
           (both '[:find ?e :where [?e :team _]
                   (or [?e :pay 77] (or-join [?e] (and [?e :mentor ?m] [?m :pay 100])))])))
    ;; A variable in both positions of the pattern that first binds it:
    ;; DataScript takes the value of any fact, and here the fact must point
    ;; at its own entity. Once the variable is bound, both compare.
    (is (= [#{[1]} #{}] (both '[:find ?x :where [?x :mentor ?x]])))
    (is (= [#{} #{}] (both '[:find ?m :where [?e :mentor ?m] [?m :mentor ?m]])))
    ;; Both accept a predicate whose two operands are one variable.
    (is (= [#{[1] [2]} #{[1] [2]}] (both '[:find ?e :where [?e :pay ?p] [(= ?p ?p)]])))
    (is (= [#{} #{}] (both '[:find ?e :where [?e :pay ?p] [(< ?p ?p)]])))
    ;; DataScript reads a JavaScript array as a collection. Here a collection
    ;; is a ClojureScript collection or sequence, lazy or not.
    (is (= [#{[1]} :refused] (both by-team #js ["Sales"])))
    (is (= [#{[1]} #{[1]}] (both by-team (map identity ["Sales" "Nowhere"]))))
    (is (= [#{[1] [2]} #{[1] [2]}] (both by-team (concat (list "Sales") (keys {"Legal" 1})))))
    ;; An empty collection gives no rows in both, even for a variable nothing uses.
    (is (= [#{} #{}] (both by-team [])))
    (is (= [#{} #{}] (both '[:find ?e :in $ [?x ...] :where [?e :team "Sales"]] [])))))

(def ^:private optionals
  ;; get-else, missing? and pull in :find, each with its inputs.
  [['[:find ?e ?p :where [?e :team _] [(get-else $ ?e :pay 0) ?p]]]
   ['[:find ?p (count ?e) :where [?e :team _] [(get-else $ ?e :pay -1) ?p]]]
   ['[:find ?e ?t :where [?e :pay _] [(get-else $ ?e :team "none") ?t]]]
   ['[:find ?e ?p :in $ ?d :where [?e :team _] [(get-else $ ?e :pay ?d) ?p]] 7]
   ['[:find ?e ?m ?mp :where [?e :mentor ?m] [(get-else $ ?m :pay 0) ?mp]]]
   ['[:find ?e ?x :where [?e :team _] [?x :pay ?p] [(get-else $ ?e :pay 100) ?p]]]
   ['[:find (sum ?p) :with ?e :where [?e :team _] [(get-else $ ?e :pay 5) ?p] [(< ?p 110)]]]
   ['[:find ?e ?p :where [?e :team _]
      (or (and [?e :tag "oncall"] [(get-else $ ?e :pay 0) ?p]) (and [?e :mentor 2] [(get-else $ ?e :pay 1) ?p]))]]
   ['[:find ?e ?p :in $ [?e ...] :where [(get-else $ ?e :pay 0) ?p]] [1 2 3 40]]
   ['[:find ?e :where [?e :team _] [(missing? $ ?e :pay)]]]
   ['[:find ?e :where [?e :pay _] [(missing? $ ?e :tag)]]]
   ['[:find ?e ?m :where [?e :mentor ?m] [(missing? $ ?m :team)]]]
   ['[:find ?e (pull ?e [:team :pay]) :where [?e :team _]]]
   ['[:find (pull ?e [:team :tag]) :where [?e :pay ?p] [(> ?p 100)]]]
   ['[:find (pull ?m [:team {:mentor [:pay]}]) (count ?e) :where [?e :mentor ?m]]]
   ['[:find ?e (pull ?m [:pay {:_mentor [:team]}]) :where [?e :mentor ?m] [?e :team "Sales"]]]
   ['[:find (pull ?e [:team]) (pull ?m [:team :pay]) :where [?e :mentor ?m]]]
   ['[:find (pull ?m [:team]) :with ?e :where [?e :mentor ?m]]]
   ['[:find (pull ?e [:pay {:mentor [:team {:mentor [:tag]}]}]) :in $ [?e ...]
      :where [(get-else $ ?e :pay 0) ?p] [(< ?p 1000)]]
    [1 2 3 40]]
   ['[:find ?team (pull ?e [:pay {:mentor [:team]}]) :in $ [?team ...] :where [?e :team ?team]
      (or [?e :tag "oncall"] [?e :mentor 2])]
    ["Sales" "Legal"]]])

(defn- their-pattern
  "A pull pattern as DataScript reads it. EvaCol names the entity in every
   map, and DataScript does so where the pattern asks for :db/id."
  [pattern]
  (into [:db/id]
        (map (fn [x]
               (cond
                 (map? x) (into {} (map (fn [[k v]] [(name k) (if (vector? v) (their-pattern v) v)])) x)
                 (keyword? x) (name x)
                 :else x)))
        pattern))

(defn- their-form [query]
  (walk/postwalk (fn [x]
                   (cond
                     (and (seq? x) (= 'pull (first x))) (list 'pull (second x) (their-pattern (nth x 2)))
                     (contains? schema x) (name x)
                     :else x))
                 query))

(defn- our-shape
  "A pulled map of DataScript's JavaScript API as EvaCol returns it: the
   keys are keywords and the values of a many-valued attribute are a set."
  [x]
  (cond
    (map? x) (into {} (map (fn [[k v]] [(if (#{"id" ":db/id"} k) :db/id (keyword k)) (our-shape v)])) x)
    (vector? x) (into #{} (map our-shape) x)
    :else x))

(defn- their-rows [query ref-db inputs]
  (into #{} (map (fn [row] (mapv our-shape (js->clj row))))
        (array-seq (.apply ref/q nil (into-array (into [(pr-str (their-form query)) ref-db]
                                                     (map clj->js) inputs))))))

(deftest optional-values-and-pulls-agree
  (let [named (map-indexed (fn [i entry] (into [(keyword (str "o" i))] entry)) optionals)
        tx-for (fn [tx] (into-array (map (fn [[op e a v]]
                                           (if (= :db/retractEntity op)
                                             (array ":db.fn/retractEntity" e)
                                             (array (str op) e (name a) v)))
                                         tx)))
        check (fn [[db ref-db] tx]
                (let [db (d/db-with db tx)
                      ref-db (ref/db_with ref-db (tx-for tx))]
                  (doseq [[k q & inputs] named]
                    (is (= (their-rows q ref-db inputs) (apply d/q q db inputs) (d/view db k))
                        (pr-str q inputs)))
                  [db ref-db]))
        db (reduce (fn [db [k q & inputs]] (apply d/materialise db k q inputs))
                   (d/empty-db schema) named)
        ref-db (ref/empty_db #js {"tag" #js {":db/cardinality" ":db.cardinality/many"}
                                  "mentor" #js {":db/valueType" ":db.type/ref"}})
        root (check [db ref-db]
                    (vec (mapcat (fn [e] (cond-> [[:db/add e :team (if (< e 5) "Sales" "Engineering")]
                                                  [:db/add e :tag "oncall"]
                                                  [:db/add e :mentor (inc (mod e 14))]]
                                           (odd? e) (conj [:db/add e :pay (+ 90 (* 3 e))])))
                                 (range 1 13))))]
    (reduce (fn [parent i]
              (let [e (inc (mod (* i 7) 12))
                    other (inc (mod (* i 5) 12))]
                (check (if (zero? (mod i 23)) root parent)
                       (case (mod i 4)
                         0 [[:db/add e :pay (+ 80 (mod (* 11 i) 40))]
                            [:db/add e :mentor (inc (mod i 14))]]
                         ;; The entity keeps a team and loses its pay.
                         1 [[:db/retractEntity e]
                            [:db/add e :team (nth ["Sales" "Engineering" "Legal"] (mod i 3))]
                            [:db/add other :tag (str "skill-" (mod i 4))]]
                         2 [[:db/add e :team (nth ["Sales" "Engineering" "Legal"] (mod i 3))]
                            [:db/add e :tag (str "skill-" (mod i 7))]
                            [:db/add other :mentor e]]
                         [[:db/retractEntity other]
                          [:db/add e :pay (+ 80 (mod (* 11 i) 40))]
                          [:db/add 13 :pay i]]))))
            root (range 96))))

(deftest optional-value-and-pull-boundaries
  ;; Pin what each library does at the edge.
  (let [tx [[:db/add 1 :team "Sales"] [:db/add 1 :pay 100] [:db/add 1 :tag "b"] [:db/add 1 :tag "a"]
            [:db/add 2 :team "Legal"] [:db/add 2 :mentor 9]]
        db (d/db-with (d/empty-db schema) tx)
        other (ref/db_with (ref/empty_db #js {"tag" #js {":db/cardinality" ":db.cardinality/many"}
                                              "mentor" #js {":db/valueType" ":db.type/ref"}})
                           (reference-tx tx))
        theirs (fn [q & inputs] (try (their-rows q other inputs) (catch :default _ :refused)))
        ours (fn [q & inputs] (try (apply d/q q db inputs) (catch :default _ :refused)))
        both (fn [q & inputs] [(apply theirs q inputs) (apply ours q inputs)])]
    ;; DataScript binds the first value of a many-valued attribute. EvaCol refuses.
    (is (= [#{[1 "a"] [2 "none"]} :refused]
           (both '[:find ?e ?t :where [?e :team _] [(get-else $ ?e :tag "none") ?t]])))
    ;; Both refuse nil as the default, and an entity that is not yet bound.
    (is (= [:refused :refused] (both '[:find ?e ?p :where [?e :team _] [(get-else $ ?e :pay nil) ?p]])))
    (is (= [:refused :refused] (both '[:find ?e ?p :where [(get-else $ ?e :pay 0) ?p] [?e :team _]])))
    ;; DataScript gives the default for an attribute that nothing declares.
    ;; EvaCol refuses the attribute.
    (is (= [[[1 0] [2 0]] :refused]
           [(sort (js->clj (ref/q "[:find ?e ?p :where [?e \"team\"] [(get-else $ ?e \"zzz\" 0) ?p]]" other)))
            (ours '[:find ?e ?p :where [?e :team _] [(get-else $ ?e :zzz 0) ?p]])]))
    ;; DataScript refuses a value that is no entity ID. EvaCol finds no fact
    ;; about it and binds the default.
    (is (= [:refused #{["Sales" 0] ["Legal" 0]}]
           (both '[:find ?t ?p :where [_ :team ?t] [(get-else $ ?t :pay 0) ?p]])))
    ;; A number that is no ID gives the default in both.
    (is (= [#{[1.5 0]} #{[1.5 0]}] (both '[:find ?x ?p :in $ ?x :where [(get-else $ ?x :pay 0) ?p]] 1.5)))
    ;; missing? takes such a value in both, and it has no fact.
    (is (= [#{["Sales"] ["Legal"]} #{["Sales"] ["Legal"]}]
           (both '[:find ?t :where [_ :team ?t] [(missing? $ ?t :pay)]])))
    ;; DataScript resolves a lookup ref bound to the entity. EvaCol reads the
    ;; vector as a value that is no entity ID.
    (let [keyed (ref/db_with (ref/empty_db #js {"team" #js {":db/unique" ":db.unique/identity"}})
                             (reference-tx [[:db/add 1 :team "Sales"] [:db/add 1 :pay 100]]))
          ours (d/db-with (d/empty-db {:team {:type :string :unique? true} :pay {:type :int}})
                          [[:db/add 1 :team "Sales"] [:db/add 1 :pay 100]])]
      (is (= [[100]] (js->clj (ref/q "[:find ?p :in $ ?x :where [(get-else $ ?x \"pay\" 0) ?p]]"
                                     keyed #js ["team" "Sales"]))))
      (is (= #{[0]} (d/q '[:find ?p :in $ ?x :where [(get-else $ ?x :pay 0) ?p]] ours [:team "Sales"]))))
    ;; DataScript takes get-else or missing? inside not. EvaCol's not takes a
    ;; pattern, and the same rows come from a pattern or a predicate.
    (is (= [#{[1]} :refused]
           (both '[:find ?e :in $ ?p :where [?e :team _] (not [(get-else $ ?e :pay 0) ?p])] 0)))
    (is (= [#{[1]} :refused] (both '[:find ?e :where [?e :team _] (not [(missing? $ ?e :pay)])])))
    (is (= #{[1]}
           (ours '[:find ?e :in $ ?p :where [?e :team _] [(get-else $ ?e :pay 0) ?q] [(not= ?q ?p)]] 0)
           (ours '[:find ?e :where [?e :team _] [?e :pay _]])))
    ;; get-some binds a pair, which EvaCol has no binding for.
    (is (= [[[1 ["pay" 100]] [2 ["mentor" 9]]] :refused]
           [(sort (js->clj (ref/q "[:find ?e ?x :where [?e \"team\"] [(get-some $ ?e \"pay\" \"mentor\") ?x]]" other)))
            (ours '[:find ?e ?x :where [?e :team _] [(get-some $ ?e :pay :mentor) ?x]])]))
    ;; An entity with no facts pulls as its ID alone in both, where the
    ;; pattern asks DataScript for :db/id.
    (is (= [#{[{:db/id 9}]} #{[{:db/id 9}]}] (both '[:find (pull ?m [:team]) :where [_ :mentor ?m]])))
    ;; Without :db/id DataScript's map is nil when no attribute is found.
    (is (= [[nil]] (js->clj (ref/q "[:find (pull ?m [\"team\"]) :where [_ \"mentor\" ?m]]" other))))
    ;; Both refuse to pull a value that is no entity ID.
    (is (= [:refused :refused] (both '[:find (pull ?t [:pay]) :where [_ :team ?t]])))
    ;; Both name the database in the element, or leave it out.
    (is (= (ours '[:find (pull ?e [:team]) :where [?e :pay _]])
           (ours '[:find (pull $ ?e [:team]) :where [?e :pay _]])
           (their-rows '[:find (pull ?e [:team]) :where [?e :pay _]] other [])
           (into #{} (map (fn [row] (mapv our-shape (js->clj row))))
                 (array-seq (ref/q "[:find (pull $ ?e [:db/id \"team\"]) :where [?e \"pay\"]]" other)))))))

(def ^:private forms
  ;; Each scalar and tuple query here can match one row at most, so both
  ;; libraries have one answer to give.
  [['[:find [?team ...] :where [_ :team ?team]]]
   ['[:find [?e ...] :where [?e :pay ?p] [(> ?p 100)]]]
   ['[:find [?tag ...] :where [_ :tag ?tag]]]
   ['[:find (count ?e) . :where [?e :team "Sales"]]]
   ['[:find (sum ?p) . :with ?e :where [?e :pay ?p]]]
   ['[:find [(count ?e) (sum ?p) (max ?p)] :where [?e :pay ?p]]]
   ['[:find [(count ?e) ...] :where [?e :team "Legal"]]]
   ['[:find ?team . :in $ ?e :where [?e :team ?team]] 3]
   ['[:find [?team ?p] :in $ ?e :where [?e :team ?team] [?e :pay ?p]] 5]
   ['[:find ?team (count ?e) :keys team heads :where [?e :team ?team]]]
   ['[:find ?e ?p :strs id pay :where [?e :pay ?p] [?e :team "Sales"]]]
   ['[:find [?team (count ?e)] :syms team heads :in $ ?team :where [?e :team ?team]] "Sales"]
   ['[:find [(pull ?e [:team :pay]) ...] :where [?e :team "Sales"]]]
   ['[:find (pull ?e [:team {:mentor [:team]}]) . :in $ ?e :where [?e :team _]] 2]
   ['[:find [(pull ?e [:pay]) ?team] :in $ ?e :where [?e :team ?team]] 4]
   ['[:find [?e ...] :in $ [?team ...] :where [?e :team ?team] (or [?e :tag "oncall"] [?e :mentor 2])]
    ["Sales" "Legal"]]
   ['[:find [?p ...] :in $ [?e ...] :where [(get-else $ ?e :pay 0) ?p]] [1 2 3 40]]])

(defn- find-form [query]
  (let [find (vec (take-while (complement keyword?) (rest query)))]
    (cond
      (= '. (peek find)) :scalar
      (and (vector? (first find)) (= '... (peek (first find)))) :collection
      (vector? (first find)) :tuple
      :else :relation)))

(defn- named-by-strings [m]
  (when (some? m) (into {} (map (fn [[k v]] [(name k) v])) m)))

(defn- comparable
  "A result in a form that the two libraries can be compared in. A
   collection has no order, so it is counted. The keys of a map reach us
   from DataScript's JavaScript API as strings."
  [query result]
  (let [keyed? (some #{:keys :strs :syms} query)]
    (case (find-form query)
      :collection (frequencies result)
      :relation (into #{} (map named-by-strings) result)
      :tuple (if keyed? (named-by-strings result) result)
      result)))

(defn- their-value [query ref-db inputs]
  (let [raw (js->clj (.apply ref/q nil (into-array (into [(pr-str (their-form query)) ref-db]
                                                         (map clj->js) inputs))))
        ours #(if (map? %) (our-shape %) %)]
    (comparable query
                (case (find-form query)
                  ;; For a tuple with names and no row, DataScript gives a map
                  ;; of nils where EvaCol gives nil. find-form-boundaries pins it.
                  (:collection :tuple) (when (some? raw)
                                         (if (map? raw)
                                           (when (some some? (vals raw)) raw)
                                           (mapv ours raw)))
                  :scalar (ours raw)
                  raw))))

(deftest the-forms-of-find-agree
  (let [named (map-indexed (fn [i entry] (into [(keyword (str "f" i))] entry)) forms)
        tx-for (fn [tx] (into-array (map (fn [[op e a v]]
                                           (if (= :db/retractEntity op)
                                             (array ":db.fn/retractEntity" e)
                                             (array (str op) e (name a) v)))
                                         tx)))
        compared (volatile! 0)
        check (fn [[db ref-db] tx]
                (let [db (d/db-with db tx)
                      ref-db (ref/db_with ref-db (tx-for tx))]
                  (doseq [[k q & inputs] named]
                    (vswap! compared inc)
                    (is (= (their-value q ref-db inputs)
                           (comparable q (apply d/q q db inputs))
                           (comparable q (d/view db k)))
                        (pr-str q inputs)))
                  [db ref-db]))
        db (reduce (fn [db [k q & inputs]] (apply d/materialise db k q inputs))
                   (d/empty-db schema) named)
        ref-db (ref/empty_db #js {"tag" #js {":db/cardinality" ":db.cardinality/many"}
                                  "mentor" #js {":db/valueType" ":db.type/ref"}})
        ;; The first check is of the empty database: each form with no rows.
        root (check (check [db ref-db] [])
                    (vec (mapcat (fn [e] (cond-> [[:db/add e :team (if (< e 5) "Sales" "Engineering")]
                                                  [:db/add e :tag "oncall"]
                                                  [:db/add e :mentor (inc (mod e 14))]]
                                           (odd? e) (conj [:db/add e :pay (+ 90 (* 3 e))])))
                                 (range 1 13))))]
    (reduce (fn [parent i]
              (let [e (inc (mod (* i 7) 12))
                    other (inc (mod (* i 5) 12))]
                (check (if (zero? (mod i 23)) root parent)
                       (case (mod i 4)
                         0 [[:db/add e :pay (+ 80 (mod (* 11 i) 40))]
                            [:db/add e :mentor (inc (mod i 14))]]
                         1 [[:db/retractEntity e]
                            [:db/add e :team (nth ["Sales" "Engineering" "Legal"] (mod i 3))]
                            [:db/add other :tag (str "skill-" (mod i 4))]]
                         2 [[:db/add e :team (nth ["Sales" "Engineering" "Legal"] (mod i 3))]
                            [:db/add e :tag (str "skill-" (mod i 7))]
                            [:db/add other :mentor e]]
                         [[:db/retractEntity other]
                          [:db/add e :pay (+ 80 (mod (* 11 i) 40))]
                          [:db/add 13 :pay i]]))))
            root (range 96))
    (is (= (* 98 (count forms)) @compared))))

(deftest find-form-boundaries
  ;; Pin what each library does at the edge.
  (let [tx [[:db/add 1 :team "Sales"] [:db/add 1 :pay 100] [:db/add 2 :team "Legal"] [:db/add 2 :pay 100]
            [:db/add 3 :team "Sales"] [:db/add 3 :pay 90]]
        db (d/db-with (d/empty-db schema) tx)
        other (ref/db_with (ref/empty_db #js {}) (reference-tx tx))
        theirs (fn [q] (js->clj (ref/q (pr-str (their-form q)) other)))
        said (fn [f] (try (f) :accepted (catch :default e (if (instance? ExceptionInfo e) (ex-message e) :raw))))]
    ;; No rows: nil for one row or one value, an empty vector for a collection.
    (is (nil? (theirs '[:find ?p . :where [9 :pay ?p]])))
    (is (nil? (d/q '[:find ?p . :where [9 :pay ?p]] db)))
    (is (nil? (theirs '[:find [?p ?t] :where [9 :pay ?p] [9 :team ?t]])))
    (is (nil? (d/q '[:find [?p ?t] :where [9 :pay ?p] [9 :team ?t]] db)))
    (is (= [] (theirs '[:find [?p ...] :where [9 :pay ?p]])))
    (is (= [] (d/q '[:find [?p ...] :where [9 :pay ?p]] db)))
    ;; A count of nothing is no row in both, so the scalar is nil and not 0.
    (is (nil? (theirs '[:find (count ?e) . :where [?e :team "Absent"]])))
    (is (nil? (d/q '[:find (count ?e) . :where [?e :team "Absent"]] db)))
    ;; :with and no aggregate. DataScript keeps a row for each binding, so a
    ;; value repeats. EvaCol's result is a set, and :with changes nothing.
    (is (= [[90] [100] [100]] (sort (theirs '[:find ?p :with ?e :where [?e :pay ?p]]))))
    (is (= #{[90] [100]} (d/q '[:find ?p :with ?e :where [?e :pay ?p]] db)))
    (is (= [90 100 100] (sort (theirs '[:find [?p ...] :with ?e :where [?e :pay ?p]]))))
    (is (= [90 100] (sort (d/q '[:find [?p ...] :with ?e :where [?e :pay ?p]] db))))
    ;; Without :with both give each value once.
    (is (= [90 100] (sort (theirs '[:find [?p ...] :where [_ :pay ?p]]))))
    ;; A tuple with :keys and no row: DataScript gives a map of nils.
    (is (= {"p" nil "t" nil} (theirs '[:find [?p ?t] :keys p t :where [9 :pay ?p] [9 :team ?t]])))
    (is (nil? (d/q '[:find [?p ?t] :keys p t :where [9 :pay ?p] [9 :team ?t]] db)))
    ;; A name used twice: DataScript lets the later position win, so rows merge.
    (is (= #{{"x" "Sales"} {"x" "Legal"}} (set (theirs '[:find ?p ?t :keys x x :where [?e :pay ?p] [?e :team ?t]]))))
    (is (re-find #":keys names each position once"
                 (said #(d/q '[:find ?p ?t :keys x x :where [?e :pay ?p] [?e :team ?t]] db))))
    ;; A name that is no symbol: DataScript returns plain rows.
    (is (= #{[90] [100]} (set (theirs '[:find ?p :keys "p" :where [_ :pay ?p]]))))
    (is (re-find #":keys takes a symbol" (said #(d/q '[:find ?p :keys "p" :where [_ :pay ?p]] db))))
    ;; An empty tuple.
    (is (= [] (theirs '[:find [] :where [_ :pay ?p]])))
    (is (re-find #"tuple form holds the elements of one row" (said #(d/q '[:find [] :where [_ :pay ?p]] db))))
    ;; Both refuse names with a form that gives a value, a wrong count of
    ;; names, two kinds of names, and a form that is not the whole of :find.
    (doseq [q ['[:find [?p ...] :keys p :where [_ :pay ?p]]
               '[:find ?p . :keys p :where [_ :pay ?p]]
               '[:find ?p ?t :keys p :where [?e :pay ?p] [?e :team ?t]]
               '[:find ?p :keys p :strs p :where [_ :pay ?p]]
               '[:find [?p ...] ?t :where [?e :pay ?p] [?e :team ?t]]
               '[:find ?p . ?t :where [?e :pay ?p] [?e :team ?t]]
               '[:find ?p ... :where [_ :pay ?p]]
               '[:find [?p ?t ...] :where [?e :pay ?p] [?e :team ?t]]]]
      (is (thrown? js/Error (theirs q)) (pr-str q))
      (is (string? (said #(d/q q db))) (pr-str q)))
    ;; Both read the sections in any order.
    (is (= #{{"p" 90} {"p" 100}} (set (theirs '[:keys p :where [_ :pay ?p] :find ?p]))))
    (is (= #{{:p 90} {:p 100}} (d/q '[:keys p :where [_ :pay ?p] :find ?p] db)))))

(def ^:private rule-set
  '[[(teammate ?a ?b) [?a :team ?t] [?b :team ?t] [(not= ?a ?b)]]
    [(well-paid ?e) [?e :pay ?p] [(> ?p 100)]]
    [(well-paid ?e) [?e :tag "oncall"]]
    [(tagged ?e) [?e :tag ?t]]
    [(has-tag ?e ?t) [?e :tag ?t]]
    [(mentored ?e ?m) [?e :mentor ?m]]
    [(grand ?e ?g) (mentored ?e ?m) (mentored ?m ?g)]
    [(paid-mentor ?e ?m) (mentored ?e ?m) (well-paid ?m)]
    [(in-team ?e ?team) [?e :team ?team]]
    [(peer ?a ?b) (teammate ?a ?b)]
    [(peer ?a ?b) [?a :mentor ?b]]
    [(above ?least ?e) [?e :pay ?p] [(> ?p ?least)]]
    [(paid-well ?e) (well-paid ?e)]
    [(marked ?e) (or-join [?e] [?e :tag "oncall"] (and [?e :pay ?p] [(> ?p 110)]))]])

(def ^:private rule-queries
  ;; Each entry is a query and its inputs, where :rules stands for the rules.
  [['[:find ?e :in $ % :where (well-paid ?e)] :rules]
   ['[:find ?a ?b :in $ % :where (teammate ?a ?b)] :rules]
   ['[:find (count ?e) :in $ % :where (tagged ?e)] :rules]
   ['[:find (sum ?p) :with ?e :in $ % :where (tagged ?e) [?e :pay ?p]] :rules]
   ['[:find ?team (count ?e) :in $ % :where [?e :team ?team] (well-paid ?e)] :rules]
   ['[:find ?e ?g :in $ % :where (grand ?e ?g)] :rules]
   ['[:find ?e ?m :in $ % :where (paid-mentor ?e ?m)] :rules]
   ['[:find ?a ?b :in $ % :where (peer ?a ?b)] :rules]
   ['[:find ?e :in $ % :where (has-tag ?e "skill-3")] :rules]
   ['[:find ?t :in $ % :where (has-tag 3 ?t)] :rules]
   ['[:find ?e :in $ % :where (mentored ?e _)] :rules]
   ['[:find ?p :in $ % :where (well-paid ?p)] :rules]
   ['[:find ?t ?e :in $ % :where (teammate ?t ?e) (well-paid ?t) (well-paid ?e)] :rules]
   ['[:find ?e :in $ % ?team :where (in-team ?e ?team)] :rules "Sales"]
   ['[:find ?e :in $ ?team % :where (in-team ?e ?team) (well-paid ?e)] "Engineering" :rules]
   ['[:find ?e ?team :in $ % [?team ...] :where (in-team ?e ?team) (well-paid ?e)] :rules ["Sales" "Legal"]]
   ['[:find ?e ?least :in $ [[?team ?least]] % :where [?e :team ?team] (above ?least ?e)]
    [["Sales" 100] ["Engineering" 110] ["Legal" 0]] :rules]
   ['[:find ?e :in $ % :where [?e :team _] (or (well-paid ?e) [?e :mentor 1])] :rules]
   ['[:find ?e :in $ % :where [?e :team _]
      (or-join [?e] (and (mentored ?e ?m) (well-paid ?m)) [?e :tag "skill-2"])] :rules]
   ['[:find ?e :in $ % :where [?e :team _] (not (has-tag ?e "oncall"))] :rules]
   ['[:find ?e :in $ % :where ($ well-paid ?e)] :rules]
   ;; A call that gives only constants is a test, and shares no variable.
   ['[:find ?e :in $ % :where [?e :team _] (well-paid 3)] :rules]
   ['[:find ?e :in $ % :where [?e :team _] (paid-well 5)] :rules]
   ['[:find ?e :in $ % :where (paid-mentor ?e 2)] :rules]
   ['[:find ?e :in $ % :where (marked ?e)] :rules]])

(defn- their-rules
  "Rules as DataScript's JavaScript API takes them: a string of EDN, with
   a string for each attribute."
  [rules]
  (pr-str (walk/postwalk (fn [x] (if (contains? schema x) (name x) x)) rules)))

(deftest rules-agree
  (let [named (map-indexed (fn [i entry] (into [(keyword (str "r" i))] entry)) rule-queries)
        ours #(if (= :rules %) rule-set %)
        theirs #(if (= :rules %) (their-rules rule-set) %)
        check (fn [[db ref-db] tx]
                (let [db (d/db-with db tx)
                      ref-db (ref/db_with ref-db (reference-tx tx))]
                  (doseq [[k q & inputs] named]
                    (is (= (ref-query-with q ref-db (map theirs inputs)) (apply d/q q db (map ours inputs))
                           (d/view db k))
                        (pr-str q inputs)))
                  [db ref-db]))
        db (reduce (fn [db [k q & inputs]] (apply d/materialise db k q (map ours inputs)))
                   (d/empty-db schema) named)
        ref-db (ref/empty_db #js {"tag" #js {":db/cardinality" ":db.cardinality/many"}
                                  "mentor" #js {":db/valueType" ":db.type/ref"}})
        root (check [db ref-db]
                    (vec (mapcat (fn [e] [[:db/add e :team (if (< e 5) "Sales" "Engineering")]
                                          [:db/add e :pay (+ 90 (* 3 e))]
                                          [:db/add e :tag "oncall"]
                                          [:db/add e :mentor (inc (mod e 12))]])
                                 (range 1 13))))]
    (reduce (fn [parent i]
              (let [e (inc (mod (* i 7) 12))]
                (check (if (zero? (mod i 23)) root parent)
                       [[:db/add e :pay (+ 80 (mod (* 11 i) 40))]
                        [:db/add e :team (nth ["Sales" "Engineering" "Legal"] (mod i 3))]
                        [:db/add e :mentor (inc (mod i 12))]
                        [(if (< (mod i 5) 3) :db/retract :db/add) e :tag "oncall"]
                        [(if (odd? i) :db/add :db/retract) (inc (mod i 12)) :tag (str "skill-" (mod i 4))]
                        [:db/add e :tag (str "skill-" (mod i 7))]])))
            root (range 96))))

(deftest rule-boundaries
  ;; Pin what each library does with rules at the edge. 2 is mentored by 1
  ;; and 3 by 2.
  (let [tx [[:db/add 1 :team "Sales"] [:db/add 1 :pay 120] [:db/add 2 :team "Legal"] [:db/add 2 :pay 90]
            [:db/add 2 :mentor 1] [:db/add 3 :team "Legal"] [:db/add 3 :mentor 2] [:db/add 3 :tag "oncall"]
            [:db/add 3 :pay 95]]
        db (d/db-with (d/empty-db schema) tx)
        other (ref/db_with (ref/empty_db #js {"mentor" #js {":db/valueType" ":db.type/ref"}
                                              "tag" #js {":db/cardinality" ":db.cardinality/many"}})
                           (reference-tx tx))
        theirs (fn [q rules & inputs] (try (ref-query-with q other (cons (their-rules rules) inputs))
                                           (catch :default _ :refused)))
        ours (fn [q rules & inputs] (try (apply d/q q db rules inputs)
                                         (catch :default e (if (instance? ExceptionInfo e) :refused :raw))))
        both (fn [q rules & inputs] [(apply theirs q rules inputs) (apply ours q rules inputs)])
        paid '[[(paid ?e) [?e :pay _]]]]
    ;; A recursive rule. DataScript evaluates it. EvaCol refuses it, and
    ;; d/closure maintains the same pairs.
    (let [up '[[(up ?a ?b) [?a :mentor ?b]] [(up ?a ?b) [?a :mentor ?m] (up ?m ?b)]]]
      (is (= [#{[2 1] [3 2] [3 1]} :refused] (both '[:find ?a ?b :in $ % :where (up ?a ?b)] up)))
      (is (= #{[2 1] [3 2] [3 1]} (d/view (d/closure db :up :mentor) :up)))
      ;; A recursive rule that the query does not call is no obstacle.
      (is (= [#{[1] [2] [3]} #{[1] [2] [3]}]
             (both '[:find ?e :in $ % :where (paid ?e)] (into paid up)))))
    ;; not takes one pattern in EvaCol, so a rule inside it is one pattern.
    (is (= [#{[1] [2]} #{[1] [2]}]
           (both '[:find ?e :in $ % :where [?e :team _] (not (on-call ?e))] '[[(on-call ?e) [?e :tag "oncall"]]])))
    (is (= [#{[2]} :refused]
           (both '[:find ?e :in $ % :where [?e :team _] (not (well-paid ?e))] rule-set)))
    (is (= [#{[1] [3]} :refused]
           (both '[:find ?e :in $ % :where [?e :team _] (not (paid-mentor ?e 1))] rule-set)))
    ;; A blank argument. DataScript writes the blank into the body, where
    ;; each place it lands matches on its own. EvaCol keeps the variable.
    (let [sales '[[(sales-mentor ?e ?m) [?e :mentor ?m] [?m :team "Sales"]]]]
      (is (= [#{[2 1]} #{[2 1]}] (both '[:find ?e ?m :in $ % :where (sales-mentor ?e ?m)] sales)))
      (is (= [#{[2] [3]} #{[2]}] (both '[:find ?e :in $ % :where (sales-mentor ?e _)] sales)))
      (is (= [#{[2] [3]} #{[3]}]
             (both '[:find ?e :in $ % :where (under ?e _ "Legal")]
                   '[[(under ?p ?boss ?team) [?p :mentor ?boss] [?boss :team ?team]]]))))
    ;; The head that lists what must arrive bound. DataScript parses it and
    ;; then gives the variables in the vector no value, so the rule tests
    ;; nothing with them. EvaCol reads them as the first arguments.
    (is (= [#{[1] [2] [3]} #{[2] [3]}]
           (both '[:find ?e :in $ % :where (in-team "Legal" ?e)] '[[(in-team [?team] ?e) [?e :team ?team]]])))
    (is (= [:refused #{[1]}]
           (both '[:find ?e :in $ % :where (above 100 ?e)] '[[(above [?least] ?e) [?e :pay ?p] [(> ?p ?least)]]])))
    ;; A call that gives only constants, to a rule of two definitions.
    (is (= [#{["Sales"] ["Legal"]} #{["Sales"] ["Legal"]}]
           (both '[:find ?team :in $ % :where (well-paid 3) [_ :team ?team]] rule-set)))
    (is (= [#{} #{}] (both '[:find ?team :in $ % :where (well-paid 2) [_ :team ?team]] rule-set)))
    ;; A constant that reaches an or-join in the body of a rule. DataScript
    ;; writes it into the vector of the or-join and then refuses the query.
    ;; In EvaCol the constant takes the variable out of the vector.
    (let [marked '[[(marked ?e) (or-join [?e] [?e :tag "oncall"] (and [?e :pay ?p] [(> ?p 110)]))]]]
      (is (= [#{[1] [3]} #{[1] [3]}] (both '[:find ?e :in $ % :where (marked ?e)] marked)))
      (is (= [:refused #{["Sales"] ["Legal"]}]
             (both '[:find ?team :in $ % :where (marked 3) [_ :team ?team]] marked)))
      (is (= [:refused #{}] (both '[:find ?team :in $ % :where (marked 2) [_ :team ?team]] marked))))
    ;; Under not, EvaCol writes _ for a blank and for a variable of the
    ;; rule's own, which is what DataScript's rewriting comes to.
    (let [rs '[[(ment ?e ?m) [?e :mentor ?m]] [(tagged ?e) [?e :tag ?t]]]]
      (is (= [#{[1]} #{[1]}] (both '[:find ?e :in $ % :where [?e :team _] (not (ment ?e _))] rs)))
      (is (= [#{[1] [2]} #{[1] [2]}] (both '[:find ?e :in $ % :where [?e :team _] (not (tagged ?e))] rs)))
      ;; A not that holds only constants.
      (is (= [:refused #{}] (both '[:find ?e :in $ % :where [?e :team _] (not (ment 2 1))] rs)))
      (is (= [:refused #{[1] [2] [3]}] (both '[:find ?e :in $ % :where [?e :team _] (not (ment 1 2))] rs))))
    ;; A constant that reaches a not in the body of a rule.
    (let [rs '[[(free ?e) [?e :team _] (not [?e :mentor _])]]]
      (is (= [#{[1]} #{[1]}] (both '[:find ?e :in $ % :where (free ?e)] rs)))
      (is (= [:refused #{["Sales"] ["Legal"]}] (both '[:find ?team :in $ % :where (free 1) [_ :team ?team]] rs))))
    ;; A rule that calls a rule that calls a rule. DataScript refuses the
    ;; query, whatever the variables of the three are called.
    (let [rs '[[(ment ?e ?m) [?e :mentor ?m]] [(grand ?e ?g) (ment ?e ?m) (ment ?m ?g)]
               [(great ?e ?g) (grand ?e ?m) (ment ?m ?g)]]
          ;; The same three rules with no name used in two of them.
          apart '[[(ment ?e ?m) [?e :mentor ?m]] [(grand ?a ?c) (ment ?a ?b) (ment ?b ?c)]
                  [(great ?x ?z) (grand ?x ?y) (ment ?y ?z)]]
          more [[:db/add 4 :team "Legal"] [:db/add 4 :mentor 3]]
          db4 (d/db-with db more)
          other4 (ref/db_with other (reference-tx more))
          theirs4 (fn [q rules]
                    (try (ref-query-with q other4 [(their-rules rules)])
                         (catch :default e
                           (if (re-find #"Insufficient bindings" (str (.-message e))) :insufficient :refused))))
          q '[:find ?e ?g :in $ % :where (great ?e ?g)]]
      (is (= [#{[3 1]} #{[3 1]}] (both '[:find ?e ?g :in $ % :where (grand ?e ?g)] rs)))
      (is (= [:refused #{}] (both q rs)))
      (is (= [:insufficient #{[4 1]}] [(theirs4 q rs) (d/q q db4 rs)]))
      (is (= [:insufficient #{[4 1]}] [(theirs4 q apart) (d/q q db4 apart)])))
    ;; A call with an argument too few. DataScript answers.
    (is (= [#{[3]} :refused] (both '[:find ?e :in $ % :where (has-tag ?e)] '[[(has-tag ?e ?t) [?e :tag ?t]]])))
    ;; Two variables in the vector of the head, and a vector that is not first.
    (is (= [#{} #{[3]}]
           (both '[:find ?e :in $ % :where (r "Legal" 95 ?e)] '[[(r [?team ?pay] ?e) [?e :team ?team] [?e :pay ?pay]]])))
    (is (= [:refused :refused]
           (both '[:find ?e :in $ % :where (r ?e "Legal")] '[[(r ?e [?team]) [?e :team ?team]]])))
    ;; A clause of a rule runs where the call stands, in both, so a test
    ;; needs its variable bound by then.
    (let [rich '[[(rich ?p) [(> ?p 100)]]]]
      (is (= [#{[1]} #{[1]}] (both '[:find ?e :in $ % :where [?e :pay ?p] (rich ?p)] rich)))
      (is (= [:refused :refused] (both '[:find ?e :in $ % :where (rich ?p) [?e :pay ?p]] rich))))
    ;; A call with an argument too many, and a head variable that the body
    ;; never uses. DataScript answers as if the extra were not there.
    (is (= [#{[1] [2] [3]} :refused] (both '[:find ?e :in $ % :where (paid ?e ?x)] paid)))
    (is (= [#{[1] [2] [3]} :refused] (both '[:find ?e :in $ % :where (lost ?e ?x)] '[[(lost ?e ?x) [?e :pay _]]])))
    ;; What both refuse.
    (is (= [:refused :refused] (both '[:find ?e :in $ % :where (nope ?e)] paid)))
    (is (= [:refused :refused] (both '[:find ?e :in $ % :where [?e :team _]] '[[(two ?e) [?e :pay _]] [(two ?e ?x) [?e :pay ?x]]])))
    (is (= [:refused :refused] (both '[:find ?e :in $ % :where [?e :team _]] '[[(twice ?e ?e) [?e :pay _]]])))
    (is (= [:refused :refused] (both '[:find ?e :in $ % :where [?e :team _]] '[[(none ?e)]])))
    (is (= :refused (try (ref-query '[:find ?e :where (paid ?e)] other) (catch :default _ :refused))))
    (is (= :refused (try (d/q '[:find ?e :where (paid ?e)] db) (catch :default _ :refused))))
    ;; DataScript also reads rules from a string. EvaCol takes them as data.
    (is (= #{[1] [2] [3]} (theirs '[:find ?e :in $ % :where (paid ?e)] paid)))
    (is (= :refused (ours '[:find ?e :in $ % :where (paid ?e)] "[[(paid ?e) [?e :pay _]]]")))))
