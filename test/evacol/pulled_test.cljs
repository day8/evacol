(ns evacol.pulled-test
  "(pull ?e pattern) in :find, fresh and maintained."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.core :as d]
            [evacol.maintained :as maintained]))

(def ^:private schema
  {:name {:type :string} :age {:type :int} :dept {:type :keyword}
   :manager {:type :ref} :friend {:type :ref :many? true} :tag {:type :string :many? true}
   :email {:type :string :unique? true :upsert? true}})

(def ^:private people
  [{:db/id 1 :name "Maya" :age 41 :dept :engineering :tag ["a" "b"] :email "maya@x"}
   {:db/id 2 :name "Bob" :dept :engineering :manager 1 :friend [1 3]}
   {:db/id 3 :name "Nora" :age 35 :dept :sales :manager 2 :friend [2]}
   {:db/id 4 :name "Ivan" :manager 9}])

(defn- db [] (d/db-with (d/empty-db schema) people))

(defn- message [f]
  (try (f) :no-error (catch :default e (if (ex-data e) (ex-message e) (str "raw " e)))))

(defn- stub [db pattern e]
  (or (d/pull db pattern e) {:db/id e}))

(defn- same-state
  "What a view keeps after a run of edits is what it keeps when it is
   registered on the database they led to: no map, row or reader is left
   behind, and none is missing."
  [db views]
  (let [again (d/restore (d/snapshot db))]
    (doseq [[k] views]
      (is (seq (get-in db [:plans k :projection :els])) (str k " has a pulled column"))
      (is (= (get-in again [:plans k :projection :els]) (get-in db [:plans k :projection :els]))
          (str k " state")))))

(deftest a-row-holds-the-map-that-pull-returns
  (let [db (db)
        named (d/q '[:find ?e :where [?e :name _]] db)]
    (doseq [pattern ['[:name :age] '[*] '[] '[:name {:manager [:name]}] '[:name :_manager]
                     '[:name {:_manager [:name :age]}] '[:name {:friend [:name {:manager [:name]}]}]
                     '[:name {:manager ...}] '[:name {:manager 1}] '[:db/id] '[:tag :friend]
                     '[* {:manager [*]}] '[:name {:friend 2}]]]
      (is (= (into #{} (map (fn [[e]] [e (d/pull db pattern e)])) named)
             (d/q (conj '[:find ?e] (list 'pull '?e pattern) :where '[?e :name _]) db))
          (pr-str pattern)))
    (testing "the map alone, the database named, and the pattern as an input"
      (is (= #{[{:db/id 1 :name "Maya"}] [{:db/id 2 :name "Bob"}] [{:db/id 3 :name "Nora"}] [{:db/id 4 :name "Ivan"}]}
             (d/q '[:find (pull ?e [:name]) :where [?e :name _]] db)
             (d/q '[:find (pull $ ?e [:name]) :where [?e :name _]] db)
             (d/q '[:find (pull ?e ?pattern) :in $ ?pattern :where [?e :name _]] db [:name])
             (into #{} (mapcat #(d/q '[:find (pull ?e [:name]) :in $ ?e :where [?e :name _]] db %)) [1 2 3 4])
             (d/q '[:find (pull $ ?e ?pattern) :in $ ?pattern :where [?e :name _]] db '[:name]))))
    (testing "several elements, one variable twice, and a variable beside its map"
      (is (= #{[2 {:db/id 2 :name "Bob"} {:db/id 1 :name "Maya" :age 41} {:db/id 2 :dept :engineering}]
               [3 {:db/id 3 :name "Nora"} {:db/id 2 :name "Bob"} {:db/id 3 :dept :sales}]
               [4 {:db/id 4 :name "Ivan"} {:db/id 9} {:db/id 4}]}
             (d/q '[:find ?e (pull ?e [:name]) (pull ?m [:name :age]) (pull ?e [:dept])
                    :where [?e :manager ?m]] db))))
    (testing "an entity with no facts is a map of its ID, since the row refers to it"
      (is (nil? (d/pull db [:name] 9)))
      (is (= #{[1 {:db/id 1 :name "Maya"}] [2 {:db/id 2 :name "Bob"}] [9 {:db/id 9}]}
             (d/q '[:find ?m (pull ?m [:name]) :where [_ :manager ?m]] db)
             (d/q '[:find ?m (pull ?m ?p) :in $ ?p :where [_ :manager ?m]] db [:name])))
      (is (= #{[{:db/id 9}] [{:db/id 77}]}
             (d/q '[:find (pull ?e [*]) :in $ [?e ...] :where [(missing? $ ?e :name)]] db [1 9 77]))))
    (testing "a number that is a value is read as an ID, as pull reads any ID"
      (is (= #{[41 {:db/id 41}] [35 {:db/id 35}]}
             (d/q '[:find ?a (pull ?a [:name]) :where [_ :age ?a]] db))))))

(deftest a-pull-beside-aggregates-and-with
  (let [db (db)]
    (is (= #{[{:db/id 1 :name "Maya"} 1] [{:db/id 2 :name "Bob"} 1] [{:db/id 9} 1]}
           (d/q '[:find (pull ?m [:name]) (count ?e) :where [?e :manager ?m]] db)))
    (is (= #{[{:db/id 1 :name "Maya"} 2 41] [{:db/id 3 :name "Nora"} 1 35]}
           (d/q '[:find (pull ?f [:name]) (count ?e) (max ?a) :where [?e :friend ?f] [?f :age ?a]]
                (d/db-with db [[:db/add 4 :friend 1]]))))
    (is (= #{[{:db/id 1 :name "Maya"}] [{:db/id 2 :name "Bob"}] [{:db/id 9}]}
           (d/q '[:find (pull ?m [:name]) :with ?e :where [?e :manager ?m]] db)))))

(deftest a-pull-meets-the-other-clauses
  (let [db (db)]
    (testing "or, or-join, negation, get-else and a collection input"
      (is (= #{[{:db/id 1 :name "Maya"}] [{:db/id 3 :name "Nora"}]}
             (d/q '[:find (pull ?e [:name]) :where [?e :name _] (or [?e :age 41] [?e :dept :sales])] db)))
      (is (= #{[{:db/id 1 :name "Maya"}] [{:db/id 2 :name "Bob"}]}
             (d/q '[:find (pull ?e [:name]) :where [?e :name _] (or-join [?e] [?r :manager ?e])] db)))
      (is (= #{[{:db/id 2 :name "Bob"} 0] [{:db/id 4 :name "Ivan"} 0]}
             (d/q '[:find (pull ?e [:name]) ?a :where [?e :name _] (not [?e :age _])
                    [(get-else $ ?e :age 0) ?a]] db)))
      (is (= #{[{:db/id 1 :name "Maya"}] [{:db/id 3 :name "Nora"}]}
             (d/q '[:find (pull ?e [:name]) :in $ [?e ...] :where [?e :age _]] db [1 2 3 9])))
      (is (= #{[:engineering {:db/id 1 :name "Maya"}] [:engineering {:db/id 2 :name "Bob"}]}
             (d/q '[:find ?d (pull ?e [:name]) :in $ [?d ...] :where [?e :dept ?d]] db [:engineering :legal]))))
    (testing "no row, no pull"
      (is (= #{} (d/q '[:find (pull ?e [:name]) :where [?e :age 99]] db)))
      (is (= #{} (d/q '[:find (pull ?e [:name]) :in $ [?e ...] :where [?e :age _]] db []))))))

(deftest forms-that-are-refused
  (let [db (db)]
    (is (= "Expected (pull ?entity pattern) in :find"
           (message #(d/q '[:find (pull ?e) :where [?e :name _]] db))
           (message #(d/q '[:find (pull 5 [:name]) :where [?e :name _]] db))
           (message #(d/q '[:find (pull ?db ?e [:name]) :where [?e :name _]] db))
           (message #(d/q '[:find (pull $ ?e [:name] :extra) :where [?e :name _]] db))))
    (is (= "A pull pattern is a vector, or an :in variable that is given one"
           (message #(d/q '[:find (pull ?e :name) :where [?e :name _]] db))
           (message #(d/q '[:find (pull ?e ?p) :where [?e :name _]] db))
           (message #(d/q '[:find (pull ?e ?p) :in $ ?p :where [?e :name _]] db :name))
           (message #(d/q '[:find (pull ?e ?n) :where [?e :name ?n]] db))))
    (is (= "Unknown attribute" (message #(d/q '[:find (pull ?e [:zzz]) :where [?e :name _]] db))))
    (is (= "A nested pull needs a reference attribute"
           (message #(d/q '[:find (pull ?e [{:name [:age]}]) :where [?e :name _]] db))))
    (is (= "Invalid :find term or unbound variable"
           (message #(d/q '[:find (pull ?z [:name]) :where [?e :name _]] db))))
    (is (= "A pulled variable must be bound to entity IDs"
           (message #(d/q '[:find (pull ?n [:name]) :where [_ :name ?n]] db))
           (message #(d/q '[:find (pull ?d [:name]) :where [_ :dept ?d]] db))))
    (testing "a view refuses what a fresh query refuses, when it is registered"
      (is (= "Unknown attribute" (message #(d/materialise db :v '[:find (pull ?e [:zzz]) :where [?e :name _]]))))
      (is (= "A pulled variable must be bound to entity IDs"
             (message #(d/materialise db :v '[:find (pull ?n [:name]) :where [_ :name ?n]])))))
    (testing "a derived attribute holds values, not maps"
      (is (= "A derived attribute cannot hold a pulled map"
             (message #(d/derive db :card {:type :any} '[:find ?e (pull ?e [:name]) :where [?e :name _]])))))
    (testing "no view reads a view with a pulled column"
      (let [viewed (d/materialise db :cards '[:find ?e (pull ?e [:name]) :where [?e :name _]])]
        (is (= "A view with a pulled column cannot be read by a view clause"
               (message #(d/q '[:find ?e :where [(:view :cards) ?e ?card]] viewed))
               (message #(d/materialise viewed :again '[:find ?e :where [(:view :cards) ?e _]]))))))))

(deftest a-scalar-or-tuple-form-holds-every-row-to-entity-ids
  ;; The form shows one row. The rule is one of the query, so a fresh query
  ;; checks the rows it does not show, as a view and a window do.
  (let [db (d/db-with (d/empty-db {:name {:type :string} :target {:type :int :many? true}})
                      [{:db/id 1 :target [2 0]} {:db/id 2 :name "Bob"}])
        scalar '[:find (pull ?x [:name]) . :where [?e :target ?x]]
        tuple '[:find [(pull ?x [:name]) ?e] :where [?e :target ?x]]]
    (doseq [query [scalar tuple]]
      (is (= "A pulled variable must be bound to entity IDs"
             (message #(d/q query db))
             (message #(d/materialise db :v query))
             (message #(d/q (conj query :limit 1) db)))
          (pr-str query)))
    (testing "rows that all hold entity IDs give what they gave"
      (let [db (d/db-with db [[:db/retract 1 :target 0] [:db/add 1 :target 3] {:db/id 3 :name "Nora"}])
            maps #{{:db/id 2 :name "Bob"} {:db/id 3 :name "Nora"}}]
        (is (contains? maps (d/q scalar db)))
        (is (contains? (into #{} (map (fn [m] [m 1])) maps) (d/q tuple db)))))))

(deftest a-derived-attribute-cannot-have-the-name-of-a-reverse-reference
  ;; :_manager in a pattern reads :manager backwards. An attribute of that
  ;; name would change what a pattern that a view already holds means.
  (let [db (db)
        up '[:find ?e ?m :where [?e :manager ?m]]
        named '[:find ?e ?n :where [?e :name ?n]]
        flat '[:find ?e (pull ?e [:name :_manager]) :where [?e :name _]]
        nested '[:find ?e (pull ?e [:name {:_manager [:name]}]) :where [?e :name _]]
        else (fn [f db] (try (f db) (catch :default _ db)))]
    (testing "with a view that pulls the reverse reference and with none, and for a closure"
      (is (= "A derived attribute cannot have the name of a reverse reference"
             (message #(d/derive db :_manager {:type :ref} up))
             (message #(d/derive (d/materialise db :led flat) :_manager {:type :ref} up))
             (message #(d/derive (d/empty-db {:org/parent {:type :ref}}) :org/_parent {:type :ref}
                                 '[:find ?e ?p :where [?e :org/parent ?p]]))
             (message #(d/closure db :_manager :manager)))))
    (testing "so a view, a fresh query and a restored snapshot read one thing"
      (doseq [start [db (d/empty-db schema)]
              add [#(d/derive % :_manager {:type :ref} up) #(d/closure % :_manager :manager)]]
        (let [after (-> (else add (d/materialise start :led flat))
                        (d/db-with [{:db/id 2 :name "Bob" :manager 1} {:db/id 5 :name "Ana"}])
                        (d/db-with [[:db/add 2 :manager 5]]))]
          (is (contains? (d/view after :led) [5 {:db/id 5 :name "Ana" :_manager #{2}}]))
          (is (= (d/q flat after) (d/view after :led) (d/view (d/restore (d/snapshot after)) :led))))))
    (testing "and a snapshot of a database that began empty can be restored"
      (let [began (else #(d/derive % :_manager {:type :string} named)
                        (d/materialise (d/empty-db schema) :led nested))]
        (is (= #{} (try (d/view (d/restore (d/snapshot began)) :led) (catch :default e (ex-message e)))))))
    (testing "a name that reads nothing backwards is an attribute, before and after its rest is one too"
      (let [led '[:find ?e (pull ?e [:name :_boss]) :where [?e :name _]]
            own (-> db (d/derive :_boss {:type :ref} up) (d/materialise :led led))
            both (d/derive own :boss {:type :ref} up)]
        (doseq [db [own both (d/restore (d/snapshot both))]]
          (is (= {:db/id 2 :name "Bob" :_boss 1} (d/pull db [:name :_boss] 2)))
          (is (contains? (d/view db :led) [2 {:db/id 2 :name "Bob" :_boss 1}]))
          (is (= (d/q led db) (d/view db :led))))))))

(def ^:private views
  [[:flat '[:find ?e (pull ?e [:name :age]) :where [?e :name _]]]
   [:alone '[:find (pull ?e [:name :tag :friend]) :where [?e :dept :engineering]]]
   [:all '[:find (pull ?e [*]) :where [?e :name _]]]
   [:nested '[:find ?e (pull ?e [:name {:manager [:name :age]}]) :where [?e :manager _]]]
   [:deep '[:find (pull ?e [:name {:friend [:name {:manager [:name {:manager [:age]}]}]}]) :where [?e :name _]]]
   [:reverse '[:find (pull ?e [:name :_manager]) :where [?e :name _]]]
   [:reports '[:find (pull ?m [:name {:_manager [:name :age]}]) :where [_ :manager ?m]]]
   [:chain '[:find (pull ?e [:name {:manager ...}]) :where [?e :name _]]]
   [:two-up '[:find (pull ?e [:name {:manager 2}]) :where [?e :name _]]]
   [:circle '[:find (pull ?e [:name {:friend 2}]) :where [?e :friend _]]]
   [:star '[:find (pull ?e [* {:manager [*]} {:_friend [:name]}]) :where [?e :age _]]]
   [:both '[:find ?e (pull ?e [:name]) (pull ?m [:name {:manager [:name]}]) (pull ?e [:dept :age])
            :where [?e :manager ?m]]]
   [:counted '[:find (pull ?m [:name :age]) (count ?e) :where [?e :manager ?m]]]
   [:grouped '[:find (pull ?f [:name]) (count ?e) (max ?a) :where [?e :friend ?f] [?e :name _]
               [(get-else $ ?e :age 0) ?a]]]
   [:input '[:find (pull ?e ?p) :in $ [?e ...] ?p :where [(get-else $ ?e :age 0) ?a] [(< ?a 40)]]
    [1 2 3 9 50] [:name :age {:manager [:name]}]]
   [:either '[:find (pull ?e [:name :dept]) :where [?e :name _] (or [?e :age 41] [?e :dept :sales])]]
   [:id-only '[:find (pull ?e [:db/id]) :where [?e :age _]]]])

(def ^:private edits
  [[[:db/add 2 :age 50]]
   [[:db/add 1 :name "May"]]
   [[:db/retract 2 :age 50] [:db/add 1 :tag "c"]]
   [[:db/add 9 :name "Zed"]]
   [[:db/add 9 :age 60] [:db/add 9 :manager 1]]
   [[:db/retract 9 :name "Zed"]]
   [[:db/retractEntity 9]]
   [[:db/add 4 :manager 1] [:db/retract 4 :manager 9]]
   [[:db/add 1 :manager 3]]
   [[:db/add 3 :friend 3] [:db/add 1 :friend 4]]
   [[:db/retract 1 :manager 3] [:db/add 1 :manager 1]]
   [[:db/retractEntity 1]]
   [{:db/id -1 :name "Kim" :age 22 :manager -2 :friend [2 -2]} {:db/id -2 :name "Lee" :dept :sales}]
   [{:email "maya@x" :name "Maya" :age 42 :dept :engineering}]
   [{:email "maya@x" :age 43 :friend [2]}]
   [[:db/add [:email "maya@x"] :manager 2] [:db/add 2 :manager 3]]
   [[:db/retractEntity 2] [:db/add 3 :age 36]]
   [[:db/add 3 :age 37] [:db/retract 3 :age 37]]
   [[:db/retract 3 :dept :sales] [:db/add 3 :dept :sales]]
   [[:db/retractEntity 3] [:db/retractEntity 4]]])

(deftest a-view-keeps-pulled-maps-current
  (let [db (maintained/register (db) views)]
    (doseq [[k q & inputs] views] (is (= (apply d/q q db inputs) (d/view db k)) (str k)))
    (same-state (maintained/follow db views edits) views)
    (testing "views registered before any fact"
      (same-state (maintained/follow (maintained/register (d/empty-db schema) views) views (cons people edits))
                  views))))

(deftest a-row-leaves-and-enters-when-its-map-changes
  (let [db (d/materialise (db) :nested (second (nth views 3)))
        near (d/with db [[:db/add 2 :name "Rob"]])
        far (d/with db [[:db/add 1 :age 42]])
        other (d/with db [[:db/add 4 :age 30] [:db/add 3 :age 99] [:db/add 1 :dept :sales]])]
    (testing "an attribute of the entity itself"
      (is (= {[2 {:db/id 2 :name "Bob" :manager {:db/id 1 :name "Maya" :age 41}}] -1
              [2 {:db/id 2 :name "Rob" :manager {:db/id 1 :name "Maya" :age 41}}] 1
              [3 {:db/id 3 :name "Nora" :manager {:db/id 2 :name "Bob"}}] -1
              [3 {:db/id 3 :name "Nora" :manager {:db/id 2 :name "Rob"}}] 1}
             (get-in near [:view-changes :nested]))))
    (testing "an attribute of the entity that a reference leads to"
      (is (= {[2 {:db/id 2 :name "Bob" :manager {:db/id 1 :name "Maya" :age 41}}] -1
              [2 {:db/id 2 :name "Bob" :manager {:db/id 1 :name "Maya" :age 42}}] 1}
             (get-in far [:view-changes :nested]))))
    (testing "a fact that no pull reads changes nothing, and the view keeps its identity"
      (is (nil? (get-in other [:view-changes :nested])))
      (is (identical? (d/view db :nested) (d/view (:db-after other) :nested))))
    (testing "an unchanged row is the same object after another row changed"
      (let [row (fn [db e] (first (filter #(= e (first %)) (d/view db :nested))))]
        (is (identical? (row db 4) (row (:db-after near) 4)))
        (is (identical? (second (row db 3)) (second (row (:db-after far) 3))))))))

(deftest a-reverse-reference-and-a-row-entering
  (let [db (d/materialise (db) :reports '[:find (pull ?m [:name {:_manager [:name]}]) :where [_ :manager ?m]])
        report (d/with db [[:db/add 4 :manager 1]])]
    (is (= {[{:db/id 1 :name "Maya" :_manager #{{:db/id 2 :name "Bob"}}}] -1
            [{:db/id 1 :name "Maya" :_manager #{{:db/id 2 :name "Bob"} {:db/id 4 :name "Ivan"}}}] 1
            [{:db/id 9}] -1}
           (get-in report [:view-changes :reports])))
    (testing "the first fact of an entity shows its reverse references"
      (is (= {[{:db/id 9}] -1 [{:db/id 9 :_manager #{{:db/id 4 :name "Ivan"}}}] 1}
             (get-in (d/with db [[:db/add 9 :age 1]]) [:view-changes :reports]))))))

(deftest a-pattern-with-a-star-follows-derived-attributes
  (let [query '[:find (pull ?e [*]) :where [?e :age _]]
        base (d/materialise (db) :all query)
        derived (d/derive base :boss-name {:type :string} '[:find ?e ?b :where [?e :manager ?m] [?m :name ?b]])
        check (fn [db] (is (= (d/q query db) (d/view db :all))) db)]
    (check derived)
    (is (contains? (ffirst (filter #(= 3 (:db/id (first %))) (d/view derived :all))) :boss-name))
    (testing "a change of the derived attribute reaches the map"
      (let [report (d/with derived [[:db/add 2 :name "Rob"]])]
        (check (:db-after report))
        (is (= 2 (count (get-in report [:view-changes :all]))))))
    (testing "views registered later keep the pulled view last"
      (let [later (d/materialise derived :names '[:find ?e ?n :where [?e :name ?n]])]
        (is (= :all (peek (:order later))))
        (check (d/db-with later [[:db/add 3 :manager 1] [:db/add 1 :name "M"]]))
        (is (= [:materialise :all] (subvec (peek (:definitions (d/snapshot later))) 0 2)))))
    (testing "dropping the derived attribute takes it out of the maps"
      (let [dropped (d/drop-view derived :boss-name)]
        (check dropped)
        (check (d/db-with dropped [[:db/add 2 :name "Rob"] [:db/add 3 :age 1]]))))
    (testing "a closure is a derived attribute too"
      (check (d/db-with (d/closure base :above :manager) [[:db/add 1 :manager 3]])))
    (testing "an attribute that the pattern names cannot be dropped under the view"
      (let [named (d/materialise derived :cards '[:find (pull ?e [:name :boss-name]) :where [?e :name _]])]
        (is (= "View still has dependents" (message #(d/drop-view named :boss-name))))
        (check (d/drop-view (d/drop-view named :cards) :boss-name))))))

;; People 1 to n, each led by the next.
(defn- chain [n]
  (d/db-with (d/empty-db {:name {:type :string} :leader {:type :ref}})
             (mapv (fn [i] (cond-> {:db/id i :name (str "p" i)} (< i n) (assoc :leader (inc i))))
                   (range 1 (inc n)))))

(def ^:private up '[:find (pull ?e [:name {:leader ...}]) :in $ [?e ...] :where [?e :name _]])
;; The names of the leaders are read by the query and not shown.
(def ^:private bare '[:find (pull ?e [:name {:leader [{:leader ...}]}]) :in $ [?e ...] :where [?e :name _]])

(def ^:private too-deep
  (str "A pulled map nests too deep for a row, which is hashed and compared. "
       "Give the recursion a depth, as in {:leader 100}, or read the entity with d/pull. "
       "Pattern: [:name {:leader ...}]"))

(defn- levels [m]
  (loop [m m n 0] (if m (recur (:leader m) (inc n)) n)))

(defn- last-level [m]
  (loop [m m] (if-some [above (:leader m)] (recur above) m)))

(deftest a-chain-of-some-hundred-levels-is-a-row
  (let [db (chain 300)
        row (fn [rows e] (some #(when (= e (:db/id (first %))) (first %)) rows))
        fresh (d/q up db [1 2])
        view (-> db (d/materialise :up up [1 2]) (d/materialise :bare bare [1]))]
    (is (= 300 (levels (row fresh 1))))
    (is (= 299 (levels (row fresh 2))))
    (is (= fresh (d/view view :up)))
    (testing "an edit at the far end changes the row"
      (let [report (d/with view [[:db/add 300 :name "end"]])
            after (:db-after report)]
        (is (= "end" (:name (last-level (row (d/view after :up) 1)))))
        (is (= (d/q up after [1 2]) (d/view after :up)))
        (is (= 2 (get-in report [:work :up :entities-pulled])))
        (is (= {-1 2 1 2} (frequencies (vals (get-in report [:view-changes :up])))))
        (testing "a map pulled again and found equal is the same object"
          ;; The name of a leader is read, so the map is pulled again. It is
          ;; equal to the one before at every one of its 300 levels.
          (is (= 1 (get-in report [:work :bare :entities-pulled])))
          (is (nil? (get-in report [:view-changes :bare])))
          (is (identical? (d/view view :bare) (d/view after :bare)))
          (is (= (d/q bare after [1]) (d/view after :bare))))))))

(deftest a-map-too-deep-for-a-row-is-refused-by-name
  ;; d/pull returns a chain of any length. A row is hashed and compared,
  ;; which descends the map on the call stack. A set of more than eight
  ;; rows hashes each of them.
  (let [db (chain 20000)]
    (is (= 20000 (levels (d/pull db '[:name {:leader ...}] 1))))
    (is (= too-deep (message #(d/q up db (range 1 11)))))
    (is (= too-deep (message #(d/materialise db :up up (range 1 11)))))
    (testing "a depth keeps the map shallow: 99 leaders, and the ID of the next"
      (let [rows (d/q '[:find (pull ?e [:name {:leader 99}]) :in $ [?e ...] :where [?e :name _]] db (range 1 11))]
        (is (= 10 (count rows)))
        (is (= #{101} (into #{} (map (comp levels first)) rows)))))
    (testing "a view on a short chain refuses the transaction that makes it too long"
      (let [short (d/materialise (chain 100) :up up [1])
            longer (into [[:db/add 100 :leader 101]]
                         (map (fn [i] (cond-> {:db/id i :name (str "p" i)} (< i 20000) (assoc :leader (inc i)))))
                         (range 101 20001))]
        (is (= (str "Updating view :up failed. " too-deep) (message #(d/with short longer))))
        (is (= 100 (levels (ffirst (d/view short :up)))))
        (is (= 101 (levels (ffirst (d/view (d/db-with short [{:db/id 101 :name "p101"} [:db/add 100 :leader 101]])
                                           :up)))))))))

(deftest a-view-refuses-a-map-too-deep-whatever-its-size
  ;; A set of eight rows or fewer compares its rows and hashes none. A view
  ;; hashes each map as it enters, so it never holds one that a later
  ;; transaction could not hash.
  (let [db (d/db-with (chain 20000) [{:db/id 30001 :name "s1" :leader 30002}
                                     {:db/id 30002 :name "s2" :leader 30003}
                                     {:db/id 30003 :name "s3"}])
        short [30001 30002 30003]
        top (fn [db] (some (fn [[m]] (when (= 30001 (:db/id m)) m)) (d/view db :up)))]
    (testing "three rows over the long chain are refused when the view is built, and one row is"
      (is (= too-deep (message #(d/materialise db :up up [1 2 3]))))
      (is (= too-deep (message #(d/materialise db :up up [5])))))
    (testing "a fresh query of one row hashes nothing, and returns the map"
      (is (= 19996 (levels (ffirst (d/q up db [5]))))))
    (testing "three rows over a short chain"
      (let [view (d/materialise db :up up short)]
        (is (= 3 (levels (top view))))
        (testing "reject the transaction that links the short chain to the long one"
          (is (= (str "Updating view :up failed. " too-deep) (message #(d/with view [[:db/add 30003 :leader 1]]))))
          (is (= (d/q up view short) (d/view view :up))))
        (testing "accept what comes after, along the short chain and off it"
          (let [renamed (d/db-with view [[:db/add 30002 :name "renamed"]])
                cut (d/db-with renamed [[:db/retract 30001 :leader]])
                joined (d/db-with cut [[:db/add 30001 :leader 30003] [:db/add 19000 :name "far"]])]
            (is (= "renamed" (get-in (top renamed) [:leader :name])))
            (is (= 1 (levels (top cut))))
            (is (= 2 (levels (top joined))))
            (is (= (d/q up joined short) (d/view joined :up)))))))
    (testing "a chain that the stack can hash is kept current in a view of one row"
      (let [view (d/materialise (chain 300) :up up [5])
            cut (d/db-with view [[:db/retract 100 :leader]])
            joined (d/db-with cut [[:db/add 100 :leader 101] [:db/add 250 :name "renamed"]])]
        (is (= [296 96 296] (mapv #(levels (ffirst (d/view % :up))) [view cut joined])))
        (is (= (d/q up joined [5]) (d/view joined :up)))))))

(deftest the-work-of-a-pulled-column-follows-the-change
  ;; The number of entities pulled in a transaction is reported for each
  ;; view. A stage that pulled every map again would give the same results.
  (let [db (-> (db)
               (d/materialise :cards '[:find (pull ?e [:name :age {:manager [:name :age]}]) :where [?e :name _]])
               (d/materialise :teams '[:find (pull ?m [:name {:_manager [:name]}]) :where [?m :name _]])
               (d/materialise :led '[:find (pull ?m [:name :_manager]) :where [_ :manager ?m]])
               (d/materialise :ivans '[:find (pull ?e [:name :age]) :where [?e :name "Ivan"]]))
        work (fn [tx k] (get-in (d/with db tx) [:work k]))
        pulled (fn [tx k] (:entities-pulled (work tx k)))]
    (testing "an attribute of one entity pulls the maps that read it"
      (is (= 1 (pulled [[:db/add 4 :age 30]] :cards)) "Ivan leads nobody")
      (is (= 2 (pulled [[:db/add 1 :age 42]] :cards)) "Maya, and Bob whose map holds hers")
      (is (= 3 (pulled [[:db/add 1 :age 42] [:db/add 3 :name "Norah"]] :cards))))
    (testing "an attribute that no clause and no pattern reads does not wake the view"
      (is (nil? (work [[:db/add 1 :dept :sales]] :cards))))
    (testing "a pattern with a reverse reference wakes and pulls nothing for an unrelated attribute"
      (is (= 0 (pulled [[:db/add 2 :age 30]] :teams)))
      (is (= 0 (pulled [[:db/add 1 :dept :sales] [:db/add 3 :tag "x"] [:db/add 2 :age 30]] :teams)))
      (is (= 0 (pulled [[:db/add 2 :age 30]] :led)))
      (is (not-any? #{:teams :led} (keys (:view-changes (d/with db [[:db/add 2 :age 30]]))))))
    (testing "an entity that gains its first fact, or loses its last, is pulled"
      ;; Entity 9 is Ivan's manager and has no fact of its own.
      (is (= 1 (pulled [[:db/add 9 :age 60]] :led)))
      (is (= 0 (pulled [[:db/add 9 :age 60]] :teams)) "no row of this view shows entity 9")
      (let [born (d/db-with db [[:db/add 9 :age 60]])]
        (is (contains? (d/view born :led) [{:db/id 9 :_manager #{4}}]))
        (is (= 0 (get-in (d/with born [[:db/add 9 :age 61]]) [:work :led :entities-pulled])))
        (is (= 1 (get-in (d/with born [[:db/retract 9 :age 60]]) [:work :led :entities-pulled])))
        (is (contains? (d/view (d/db-with born [[:db/retract 9 :age 60]]) :led) [{:db/id 9}]))))
    (testing "a row that leaves is not pulled again, and one that enters is pulled once"
      (is (= 0 (pulled [[:db/add 4 :name "Igor"]] :ivans)))
      (is (= {[{:db/id 4 :name "Ivan"}] -1} (get-in (d/with db [[:db/add 4 :name "Igor"]]) [:view-changes :ivans])))
      (is (= 1 (pulled [[:db/add 3 :name "Ivan"]] :ivans)))
      (is (= 1 (pulled [[:db/add 4 :name "Igor"] [:db/add 3 :name "Ivan"]] :ivans))))))

(deftest a-reverse-reference-follows-the-existence-of-an-entity
  ;; Only an entity with a fact shows the entities that refer to it. The
  ;; fact may be of an attribute that the pattern does not name.
  (let [reverse-views [[:flat '[:find (pull ?m [:name :_manager]) :where [_ :manager ?m]]]
                       [:nested '[:find (pull ?m [:name {:_manager [:name]}]) :where [_ :manager ?m]]]
                       [:inside '[:find (pull ?e [:name {:manager [:name :_manager]}]) :where [?e :name _]]]
                       [:friends '[:find (pull ?f [{:_friend [:name {:manager [:_manager]}]}]) :where [_ :friend ?f]]]]
        db (maintained/register (db) reverse-views)]
    (is (contains? (d/view db :flat) [{:db/id 9}]))
    (same-state
     (maintained/follow db reverse-views
                        [[[:db/add 9 :age 60]]
                         [[:db/add 9 :dept :sales] [:db/add 2 :age 30]]
                         [[:db/retract 9 :age 60]]
                         [[:db/retract 9 :dept :sales]]
                         [[:db/add 9 :tag "t"] [:db/add 8 :tag "t"]]
                         [[:db/add 3 :manager 8] [:db/add 2 :friend 9]]
                         [[:db/retractEntity 9]]
                         [[:db/add 9 :email "nine@x"]]
                         [[:db/retractEntity 8] [:db/retractEntity 9] [:db/add 7 :age 1]]
                         [[:db/add 4 :manager 7] [:db/add 1 :friend 7]]
                         [[:db/retract 7 :age 1]]
                         [{:db/id 7 :age 2 :manager 9}]
                         [[:db/retractEntity 4]]])
     reverse-views)))

(deftest a-rejected-transaction-and-two-branches
  (testing "a transaction that a pulled view rejects takes no ID"
    (let [aged (d/materialise (db) :aged '[:find (pull ?a [:name]) :where [_ :age ?a]])
          before (d/snapshot aged)
          good [{:db/id -1 :name "New" :age 7} {:db/id -2 :name "Other" :manager -1}]]
      (is (= "Updating view :aged failed. A pulled variable must be bound to entity IDs"
             (message #(d/with aged [{:db/id -1 :name "New" :age 0} {:db/id -2 :name "Other" :manager -1}]))))
      (is (= before (d/snapshot aged)))
      (is (= (:tempids (d/with (db) good)) (:tempids (d/with aged good))))
      (is (= (:max-id (d/snapshot (d/db-with (db) good))) (:max-id (d/snapshot (d/db-with aged good)))))))
  (testing "two databases grown from one parent each keep the view"
    (let [parent (maintained/register (db) views)
          one (maintained/follow parent views (take 8 edits))
          other (maintained/follow parent views (drop 8 edits))]
      (same-state one views)
      (same-state other views)
      (doseq [[k q & inputs] views]
        (is (= (apply d/q q parent inputs) (d/view parent k)) (str k " of the parent"))))))

(deftest pulled-views-beside-other-views
  (testing "a pulled column that the clauses bind to another value rejects the transaction"
    (let [aged (d/materialise (db) :aged '[:find (pull ?a [:name]) :where [_ :age ?a]])]
      (is (= #{[{:db/id 41}] [{:db/id 35}]} (d/view aged :aged)))
      (is (= "Updating view :aged failed. A pulled variable must be bound to entity IDs"
             (message #(d/db-with aged [[:db/add 2 :age 0]]))))
      (is (= #{[{:db/id 41}] [{:db/id 35}]} (d/view aged :aged)))
      (is (= #{[{:db/id 41}] [{:db/id 35}] [{:db/id 7}]}
             (d/view (d/db-with aged [[:db/add 2 :age 7]]) :aged)))))
  (testing "a view with a pulled column reads another view, which then cannot be dropped"
    (let [base (d/materialise (db) :engineers '[:find ?e :where [?e :dept :engineering]])
          cards '[:find (pull ?e [:name {:manager [:name]}]) :where [(:view :engineers) ?e]]
          both (d/materialise base :cards cards)]
      (is (= #{[{:db/id 1 :name "Maya"}] [{:db/id 2 :name "Bob" :manager {:db/id 1 :name "Maya"}}]}
             (d/view both :cards) (d/q cards both)))
      (is (= "View still has dependents" (message #(d/drop-view both :engineers))))
      (maintained/follow both [[:engineers '[:find ?e :where [?e :dept :engineering]]] [:cards cards]] edits)
      (is (= [] (:definitions (d/snapshot (d/drop-view (d/drop-view both :cards) :engineers)))))))
  (testing "explain counts the groups of a counted view beside its pulls"
    (let [counted (d/materialise (db) :per-dept '[:find ?d (count ?e) :where [?e :dept ?d]])
          pulled (d/materialise (db) :per-manager '[:find (pull ?m [:name]) (count ?e) :where [?e :manager ?m]])]
      (is (= 2 (get-in (d/explain counted :per-dept) [:value-counts :groups])))
      (is (= 3 (get-in (d/explain pulled :per-manager) [:value-counts :groups])))
      (is (= [{:variable '?m :pattern [:name] :entities 3 :entities-read 3}]
             (:pulls (d/explain pulled :per-manager)))))))

(deftest snapshots-drops-and-explain
  (let [db (maintained/register (db) views)
        back (d/restore (d/snapshot db))]
    (doseq [[k] views] (is (= (d/view db k) (d/view back k)) (str k)))
    (maintained/follow back views (take 6 edits))
    (testing "a dropped view is gone and the others carry on"
      (let [fewer (d/drop-view db :nested)]
        (is (= "Unknown view" (message #(d/view fewer :nested))))
        (maintained/follow fewer (remove #(= :nested (first %)) views) (take 6 edits))))
    (testing "explain counts the entities pulled and the entities read"
      (is (= [{:variable '?e :pattern '[:name {:manager [:name :age]}] :entities 3 :entities-read 5}]
             (:pulls (d/explain db :nested))))
      (is (= [{:variable '?e :pattern '[:name :age] :entities 4 :entities-read 4}]
             (:pulls (d/explain db :flat))))
      (is (= #{:name :age} (:dependencies (d/explain db :flat))))
      (is (= #{:name :age :manager} (:dependencies (d/explain db :nested))))
      (is (= (set (keys schema)) (:dependencies (d/explain db :all)))))))

(def ^:private random-views
  [[:flat '[:find ?e (pull ?e [:name :age]) :where [?e :name _]]]
   [:loops '[:find (pull ?e [:name {:friend ... :_manager 2}]) :where [?e :age _]]]
   [:back '[:find (pull ?e [{:_friend ...}]) (count ?m) :where [?e :manager ?m]]]
   [:wide '[:find (pull ?e [* {:friend [* {:_manager [*]}]}]) :where [?e :name _] (not [?e :age 1])]]
   [:either '[:find (pull ?e [:name {:manager [:name]}]) (pull ?x [:age :_friend])
              :where (or-join [?e ?x] [?e :friend ?x] (and [?x :manager ?e] [?x :age _]))]]
   [:all '[:find (pull ?e [*]) :where [?e :name _]]]
   [:nested '[:find (pull ?e [:name {:manager [:name {:manager [:age]}]} {:friend [:name]}]) :where [?e :age _]]]
   [:reverse '[:find (pull ?m [:name {:_manager [:name :_friend]}]) :where [_ :manager ?m]]]
   [:chain '[:find (pull ?e [:age {:manager ...}]) :where [?e :name _]]]
   [:limited '[:find (pull ?e [:name {:friend 2 :manager 1}]) :where [?e :name _]]]
   [:star '[:find ?m (pull ?m [* {:friend [*]}]) (count ?e) :where [?e :manager ?m]]]
   [:pair '[:find (pull ?e [:name]) (pull ?f [:age {:manager [:name]}]) :where [?e :friend ?f]]]
   ;; Reverse references of entities that may have no fact of their own.
   [:led '[:find (pull ?m [:name :_manager]) :where [_ :manager ?m]]]
   [:teams '[:find (pull ?f [:name {:_friend [:name]} {:_manager [:age]}]) :where [_ :friend ?f]]]])

(defn- random-edit [rng]
  (let [e #(inc (rng 7))
        roll (rng 12)]
    (cond
      (< roll 2) [[:db/add (e) :age (rng 4)]]
      (< roll 4) [[:db/add (e) :name (str "n" (rng 3))]]
      (< roll 6) [[:db/add (e) :manager (e)]]
      (< roll 7) [[:db/add (e) :friend (e)] [:db/add (e) :friend (e)]]
      (< roll 8) [[:db/retractEntity (e)]]
      (< roll 9) (let [x (e) y (e)] [[:db/add x :friend y] [:db/retract x :friend y] [:db/add y :age (rng 4)]])
      (< roll 10) [{:email (str "m" (rng 3)) :name (str "n" (rng 3)) :manager (e)}]
      (< roll 11) [[:db/retractEntity (e)] [:db/add (e) :manager (e)] [:db/add (e) :name (str "n" (rng 3))]]
      :else [{:db/id -1 :age (rng 4) :friend [(e)]} [:db/add (e) :manager -1]])))

(deftest random-edits-keep-pulled-views-equal-to-fresh-queries
  (doseq [seed (range 40)]
    (let [state (volatile! (+ 99991 (* 7919 seed)))
          rng (fn [n] (mod (quot (vswap! state #(mod (+ (* % 1103515245) 12345) 2147483648)) 65536) n))]
      (same-state (maintained/follow (maintained/register (if (even? seed) (db) (d/empty-db schema)) random-views)
                                     random-views
                                     (repeatedly 30 #(random-edit rng)))
                  random-views))))
