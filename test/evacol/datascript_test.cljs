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
        tally (volatile! {:same 0 :renumbered 0 :both-refuse 0 :ours-refuses 0 :theirs-refuses 0})]
    (doseq [tx (take 6000 (random-transactions 20261228))]
      (let [[mine a] (outcome #(ours tx))
            [other b] (outcome #(theirs tx))]
        (cond
          (and (= :ok mine) (= :ok other))
          (if (= a b)
            (vswap! tally update :same inc)
            (do (vswap! tally update :renumbered inc)
                (is (same-but-for-ids? a b) (pr-str tx))))
          (= :error mine other) (vswap! tally update :both-refuse inc)
          ;; EvaCol alone refuses a new entity that is left with no fact.
          (= :error mine)
          (do (vswap! tally update :ours-refuses inc)
              (is (= "A new entity needs at least one fact" a) (pr-str tx)))
          ;; DataScript checks a unique value as each operation is applied,
          ;; EvaCol once the transaction has been read. DataScript also gives
          ;; up on a temporary ID that is found to be an entity twice over.
          :else
          (do (vswap! tally update :theirs-refuses inc)
              (is (re-find #"(?i)unique constraint|conflicting upsert" (str b)) (pr-str tx))))))
    ;; The supply has to reach every outcome to be worth running.
    (is (< 3000 (:same @tally)) (pr-str @tally))
    (is (< 500 (:both-refuse @tally)) (pr-str @tally))
    (is (< 20 (:theirs-refuses @tally)) (pr-str @tally))))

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
