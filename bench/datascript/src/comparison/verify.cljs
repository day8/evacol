(ns comparison.verify
  "Throw on disagreement in the advanced build too. The browser runner
   propagates these failures to the command line and CI."
  (:require [clojure.set :as set]
            [clojure.walk :as walk]
            [comparison.fixtures :as f]
            [datascript.core :as ds]
            [evacol.core :as d]))

(defn check [label expected actual]
  (when-not (= expected actual)
    (throw (js/Error. (str "Mismatch at " label
                           (cond
                             (and (set? expected) (set? actual))
                             (str " (sample missing " (pr-str (first (remove actual expected)))
                                  ", extra " (pr-str (first (remove expected actual))) ")")
                             (and (coll? expected) (coll? actual))
                             (str " (expected " (count expected) ", got " (count actual) ")")
                             :else
                             (str " (expected " expected ", got " actual ")")))))))

(defn relation [label expected actual]
  ;; Some DataScript aggregates return sequences. Check multiplicity too.
  (check label (count expected) (count actual))
  (check label (set expected) actual))

(defn attach [db [k query & args]]
  (apply d/materialise db k query args))

(defn- delta [before after]
  (merge (zipmap (set/difference before after) (repeat -1))
         (zipmap (set/difference after before) (repeat 1))))

;; Small cases adapted from DataScript's query, query_not, query_aggregates
;; and transact tests. Explicit expected values catch a miswired fixture.
(defn- compatibility []
  (let [rows [{:db/id 1 :name "Ivan" :age 15 :alias ["one" "both"]}
              {:db/id 2 :name "Petr" :age 37 :alias ["two" "both"]}
              {:db/id 3 :name "Ivan" :age 37}
              {:db/id 4 :age 15}]
        changes [[:db/add 1 :name "Ada"] [:db/add 1 :alias "new"]]
        removals [[:db/retract 1 :name "Ada"] [:db/retract 1 :alias "one"]]
        run (fn [txs cases]
              (let [db (reduce d/db-with (d/empty-db f/schema) txs)
                    ref (reduce ds/db-with (ds/empty-db f/reference) txs)]
                (doseq [[k query expected] cases]
                  (relation [k :reference] (ds/q query ref) expected)
                  (check [k :fresh] expected (d/q query db))
                  (check [k :initial] expected (d/view (d/materialise db k query) k)))))
        name-q '[:find ?n :where [1 :name ?n]]
        alias-q '[:find ?v :where [1 :alias ?v]]]
    (run [rows]
         [[:presence '[:find ?e :where [?e :name _]] #{[1] [2] [3]}]
          [:join '[:find ?e ?a :where [?e :name "Ivan"] [?e :age ?a]] #{[1 15] [3 37]}]
          [:self '[:find ?x ?y :where [?x :name ?n] [?y :name ?n]]
           #{[1 1] [1 3] [3 1] [3 3] [2 2]}]
          [:four '[:find ?x ?y ?n :where [?x :name "Ivan"] [?x :age ?a]
                   [?y :age ?a] [?y :name ?n]]
           #{[1 1 "Ivan"] [3 2 "Petr"] [3 3 "Ivan"]}]
          [:shared '[:find ?x ?y :where [?x :alias ?a] [?y :alias ?a]]
           #{[1 1] [1 2] [2 1] [2 2]}]
          [:negative '[:find ?x :where [?x :name _] (not [?x :name "Ivan"])] #{[2]}]
          [:distinct-sum '[:find (sum ?a) :where [?e :age ?a]] #{[52]}]
          [:with-entity '[:find (sum ?a) (min ?a) (max ?a) (count ?a) (count-distinct ?a)
                          :with ?e :where [?e :age ?a]] #{[104 15 37 4 2]}]])
    (run [rows changes]
         [[:replace name-q #{["Ada"]}]
          [:add-many alias-q #{["one"] ["both"] ["new"]}]])
    (run [rows changes removals]
         [[:retract-one name-q #{}]
          [:retract-many alias-q #{["both"] ["new"]}]])))

;; DataScript issues.cljc, issue-373. Modify a dense indexed field through
;; one branch, fork from the original, then reread every old index entry.
(defn- snapshots []
  (let [ops (fn [op xs] (mapv #(vector op 1 :v %) xs))
        evens (set (range 0 8192 2))
        q '[:find ?e ?v :where [?e :v ?v]]
        root (-> (d/empty-db {:v {:type :int :many? true :index? true}})
                 (d/db-with (ops :db/add (range 0 8192 2)))
                 (d/materialise :all q))
        child (d/db-with root (concat (ops :db/add (range 1 2048 2))
                                      (ops :db/retract (range 0 2048 2))
                                      (ops :db/add (range 4096 6144))))
        sibling (d/db-with root [[:db/retract 1 :v 44]])
        want (into (set (range 1 2048 2)) (concat (range 2048 8192 2) (range 4096 6144)))]
    (doseq [[k db values] [[:child child want] [:sibling sibling (disj evens 44)] [:root root evens]]]
      (let [rows (into #{} (map #(vector 1 %)) values)]
        (check [k :pull] values (:v (d/pull db [:v] 1)))
        (check [k :datoms] rows (set (d/datoms db :v)))
        (check [k :query] rows (d/q q db))
        (check [k :view] rows (d/view db :all))))
    (doseq [v evens]
      (check [:root :lookup v] #{[1]} (d/q '[:find ?e :in $ ?v :where [?e :v ?v]] root v)))))

;; DataScript returns :db/id only where a pattern asks for it, and a vector
;; where EvaCol returns a set. Its pattern therefore names :db/id at every
;; depth, and its vectors are compared as sets.
(defn with-ids [pattern]
  (into [:db/id]
        (map (fn [x] (if (map? x) (update-vals x #(if (vector? %) (with-ids %) %)) x)))
        pattern))

(defn as-sets [x]
  (walk/postwalk #(if (and (vector? %) (not (map-entry? %))) (set %) %) x))

(defn pulled [label pattern db ref ids]
  (check label (mapv as-sets (ds/pull-many ref (with-ids pattern) ids))
         (d/pull-many db pattern ids)))

;; Forty people in the tree of follows. Everyone but the first also has a
;; leader with a lower ID, and the last person follows an ID with no facts.
(defn- nested-pulls []
  (let [n 40
        rows (conj (mapv #(cond-> (f/follower n %) (< 1 %) (assoc :leader (inc (quot % 5))))
                         (range 1 (inc n)))
                   [:db/add n :follows 4000])
        db (d/db-with (d/empty-db (assoc f/follow-schema :leader {:type :ref})) rows)
        ref (ds/db-with (ds/empty-db (assoc f/follow-reference :leader {:db/valueType :db.type/ref}))
                        rows)]
    (doseq [pattern [[:name {:leader [:name :age]}]
                     [:name :alias {:follows [:name :alias]}]
                     [{:leader [:name {:leader [:last-name {:leader [:age]}]}]}]
                     [:sex {:follows [:age {:follows [:name {:leader [:salary]}]}]
                            :leader [{:follows [:name]}]}]
                     [{:follows []}]
                     [:name {:_follows [:name :age]}]
                     [{:_leader [:name {:_leader [:age] :follows [:name]}]}]
                     [{:leader [:name {:_leader [:name] :_follows [:sex]}]}]
                     ;; Neither reference has a cycle here, so recursion
                     ;; ends where the references do.
                     '[:name {:leader ...}]
                     '[:name {:follows ...}]
                     '[{:_leader ...}]
                     '[:age {:_follows ... :leader [:name {:leader ...}]}]]
            ids [(range 1 (inc n)) [n 13 1 13 2] [7]]]
      (pulled [:pull pattern] pattern db ref ids))
    ;; Without :db/id in its pattern DataScript drops the target that has
    ;; no facts, and then drops the person whose map is left empty.
    (check :no-facts #{{:db/id 4000}} (:follows (d/pull db [{:follows [:name]}] n)))
    (check :dropped nil (ds/pull ref [{:follows [:name]}] n))
    ;; DataScript reads a reference backwards from an ID with no facts.
    (check :not-an-entity #{{:db/id 4000}} (:follows (d/pull db [{:follows [:_follows]}] n)))
    (check :referred-to [{:db/id 4000 :_follows [{:db/id n}]}]
           (:follows (ds/pull ref [{:follows [:db/id :_follows]}] n)))
    ;; Person 30 has leader 7, whose leader is 2. Past the depth, EvaCol
    ;; keeps the reference as an ID and DataScript leaves it out.
    (check :depth {:db/id 30 :leader {:db/id 7 :leader {:db/id 2}}} (d/pull db [{:leader 1}] 30))
    (check :depth-omitted {:db/id 30 :leader {:db/id 7}} (ds/pull ref [:db/id {:leader 1}] 30))))

;; get-else, missing? and pull in :find, as a fresh query and as a view,
;; against DataScript after each of a run of edits. DataScript's pattern
;; names :db/id at every depth. Each entry is a key, a query and its inputs,
;; and an input that is a pull pattern is marked with :pattern.
(def ^:private optional-queries
  [[:else '[:find ?e ?s :where [?e :name _] [(get-else $ ?e :salary 0) ?s]]]
   [:else-count '[:find ?s (count ?e) :where [?e :name _] [(get-else $ ?e :salary -1) ?s] [(< ?s 50000)]]]
   [:else-text '[:find ?e ?l :where [?e :age _] [(get-else $ ?e :last-name "none") ?l]]]
   [:else-input '[:find ?e ?s :in $ ?d :where [?e :name _] [(get-else $ ?e :salary ?d) ?s]] 7]
   [:else-leader '[:find ?e ?l ?s :where [?e :leader ?l] [(get-else $ ?l :salary 0) ?s]]]
   [:else-test '[:find ?e ?x :where [?e :name "Ivan"] [?x :salary ?s] [(get-else $ ?e :salary 5) ?s]]]
   [:else-or '[:find ?e ?s :where [?e :name _]
               (or (and [?e :sex :male] [(get-else $ ?e :salary 0) ?s])
                   (and [?e :age 35] [(get-else $ ?e :salary 1) ?s]))]]
   [:else-ids '[:find ?e ?s :in $ [?e ...] :where [(get-else $ ?e :salary 0) ?s]] [1 2 3 4 4000]]
   [:missing '[:find ?e :where [?e :name _] [(missing? $ ?e :salary)]]]
   [:missing-many '[:find ?e :where [?e :name _] [(missing? $ ?e :alias)]]]
   [:missing-leader '[:find ?e ?l :where [?e :leader ?l] [(missing? $ ?l :name)]]]
   [:pull '[:find ?e (pull ?e [:name :age :salary]) :where [?e :name _]]]
   [:pull-many '[:find (pull ?e [:name :alias :sex]) :where [?e :sex :male]]]
   [:pull-nested '[:find (pull ?e [:name {:leader [:name {:leader [:age]}]}]) :where [?e :leader _]]]
   [:pull-reverse '[:find (pull ?l [:name {:_leader [:name :age]}]) :where [_ :leader ?l] [?l :name _]]]
   [:pull-chain '[:find (pull ?e [:name {:leader ...}]) :where [?e :name "Ivan"]]]
   [:pull-count '[:find (pull ?l [:name :salary]) (count ?e) :where [?e :leader ?l]]]
   [:pull-with '[:find (pull ?l [:name]) :with ?e :where [?e :leader ?l]]]
   [:pull-two '[:find (pull ?e [:name]) (pull ?l [:name :age]) (pull ?e [:salary]) :where [?e :leader ?l]]]
   [:pull-input '[:find (pull ?e ?p) :in $ ?p [?e ...] :where [(get-else $ ?e :salary 0) ?s] [(< ?s 90000)]]
    :pattern [:name :salary {:follows [:name]}] [1 2 3 4 5 6 7 8 4000]]
   [:pull-or '[:find ?n (pull ?e [:age {:leader [:name]}]) :in $ [?n ...]
               :where [?e :name ?n] (or [?e :sex :male] [?e :age 35])]
    ["Ivan" "N3" "nobody"]]])

(defn- reference-query
  "A query and its inputs as DataScript takes them."
  [[_ query & args]]
  (let [form (walk/postwalk #(if (and (seq? %) (= 'pull (first %)) (vector? (last %)))
                               (concat (butlast %) [(with-ids (last %))])
                               %)
                            query)]
    (loop [args args out [form]]
      (cond
        (empty? args) out
        (= :pattern (first args)) (recur (drop 2 args) (conj out (with-ids (second args))))
        :else (recur (rest args) (conj out (first args)))))))

(defn- optional-values []
  (let [n 40
        rows (conj (mapv #(cond-> (f/follower n %)
                            (< 1 %) (assoc :leader (inc (quot % 5)))
                            (zero? (mod % 4)) (dissoc :salary))
                         (range 1 (inc n)))
                   [:db/add n :follows 4000] [:db/add 3 :leader 5000])
        queries (mapv (fn [spec] (into (subvec spec 0 2) (remove #{:pattern}) (subvec spec 2)))
                      optional-queries)
        compare (fn [label db ref]
                  (doseq [[spec [k q & args]] (map vector optional-queries queries)]
                    (let [[form & inputs] (reference-query spec)
                          expected (into #{} (map #(mapv as-sets %)) (apply ds/q form ref inputs))]
                      (check [label k :fresh] expected (apply d/q q db args))
                      (check [label k :view] expected (d/view db k)))))
        start (reduce attach (d/empty-db (assoc f/follow-schema :leader {:type :ref})) queries)
        db (d/db-with start rows)
        ref (ds/db-with (ds/empty-db (assoc f/follow-reference :leader {:db/valueType :db.type/ref}))
                        rows)]
    (compare :loaded db ref)
    (reduce (fn [[db ref] i]
              (let [e (inc (mod (* i 7) n))
                    other (inc (mod (* i 11) n))
                    tx (case (mod i 6)
                         ;; A leader has the lower ID, so that no chain of leaders
                         ;; comes back to where it began. The libraries end a
                         ;; recursive pull differently there.
                         0 (cond-> [[:db/add e :salary (* 1000 i)]]
                             (not= e other) (conj [:db/add (max e other) :leader (min e other)]))
                         1 [[:db/retractEntity e] [:db/add e :name "Ivan"]]
                         2 [[:db/add e :name (str "N" (mod i 3))] [:db/add e :age 35] [:db/add other :follows e]]
                         3 [[:db/retract e :sex :male] [:db/add e :sex :male] [:db/add 4000 :name "Far"]]
                         4 [[:db/retractEntity other] [:db/add e :alias (str "A" i)] [:db/add e :last-name "L1"]]
                         [[:db/add e :leader 5000] [:db/add 5000 :age i] [:db/retractEntity 4000]])
                    db (d/db-with db tx)
                    ref (ds/db-with ref tx)]
                (compare [:edit i] db ref)
                [db ref]))
            [db ref] (range 60))
    ;; A view registered on the loaded database starts where the others are.
    (compare :late (reduce attach (d/db-with (d/empty-db (assoc f/follow-schema :leader {:type :ref})) rows)
                           queries)
             ref)
    ;; DataScript binds the first value of a many-valued attribute, gives
    ;; the default for an attribute that nothing declares, and returns nil
    ;; for a pulled entity where the pattern finds nothing.
    (check :many #{[1 "A14"]} (ds/q '[:find ?e ?a :where [?e :name "Ivan"] [(get-else $ ?e :alias "none") ?a]]
                                    (ds/db-with (ds/empty-db f/reference)
                                                [{:db/id 1 :name "Ivan" :alias ["A15" "A14"]}])))
    (check :undeclared #{[1 0]} (ds/q '[:find ?e ?x :where [?e :name "Ivan"] [(get-else $ ?e :zzz 0) ?x]]
                                      (ds/db-with (ds/empty-db f/reference) [{:db/id 1 :name "Ivan"}])))
    (check :nothing-found #{[nil]} (set (ds/q '[:find (pull ?l [:name]) :where [3 :leader ?l]] ref)))
    (check :id-alone #{[{:db/id 5000}]} (d/q '[:find (pull ?l [:name]) :where [3 :leader ?l]] db))
    ;; DataScript reads a reference backwards from an ID with no facts.
    (check :referred-to #{[{:db/id 5000 :_leader [{:db/id 3}]}]}
           (set (ds/q '[:find (pull ?l [:db/id {:_leader [:db/id]}]) :where [3 :leader ?l]] ref)))
    (check :not-an-entity #{[{:db/id 5000}]}
           (d/q '[:find (pull ?l [{:_leader []}]) :where [3 :leader ?l]] db))))

;; A new entity gets the next ID above the highest entity ID used, in
;; order of first mention, in both libraries. Each step compares the IDs
;; reported for temporary IDs and every stored fact.
(defn- new-entities []
  (let [n 40
        attrs (keys f/org-schema)
        ours #(set (for [a attrs [e v] (d/datoms % a)] [e a v]))
        theirs #(into #{} (map (juxt :e :a :v)) (ds/datoms % :eavt))
        member (fn [id i]
                 (cond-> (-> (f/member n i) (assoc :db/id (id i)) (update :follows #(mapv id %)))
                   (< 1 i) (update :leader id)))
        people (range 1 (inc n))
        temporary (mapv #(member - %) people)
        empty-d (d/empty-db f/org-schema)
        step (fn [[db ref] [label tx]]
               (let [report (d/with db tx)
                     other (ds/with ref tx)]
                 (check [label :tempids] (dissoc (:tempids other) :db/current-tx) (:tempids report))
                 (check [label :facts] (theirs (:db-after other)) (ours (:db-after report)))
                 [(:db-after report) (:db-after other)]))
        start (step [empty-d (ds/empty-db f/org-reference)] [:temporary temporary])
        loaded (first start)]
    ;; A temporary ID -i is first mentioned in position i and so becomes i.
    (check :reported (zipmap (map - people) people) (:tempids (d/with empty-d temporary)))
    (check :explicit (ours (d/db-with empty-d (mapv #(member identity %) people))) (ours loaded))
    ;; The loader of an empty database allocates as the ordered editor does.
    (check :loader (ours loaded) (ours (d/db-with empty-d temporary)))
    (reduce step start
            [;; Maps with no ID among temporary IDs, two of which are
             ;; referred to before their entities appear.
             [:mixed [{:name "A" :leader -2} {:db/id -2 :name "B" :follows [-3 1]}
                      {:name "C"} [:db/add -3 :name "D"] [:db/add 2 :leader -3]
                      [:db/add -2 :age -7]]]
             ;; The highest ID is retracted and is not given out again.
             [:retract [[:db/retractEntity 44]]]
             [:after-retract [{:db/id -1 :name "E"} {:name "F" :leader -1}]]
             ;; An explicit entity ID above the rest moves the next one.
             [:explicit [{:db/id 900 :name "G"}]]
             [:above [{:name "H"} {:db/id -5 :name "I" :follows [900 -5]}]]])
    ;; A second branch from the same start allocates on its own, and a
    ;; snapshot carries the highest ID it reached.
    (check :branch 902
           (:max-id (d/snapshot (first (reduce step start
                                               [[:explicit [{:db/id 900 :name "G"}]]
                                                [:above [{:name "H"} {:db/id -5 :name "I"}]]])))))))

(defn- named-entities []
  ;; Lookup refs and upserts. The native API takes the same transaction
  ;; data as EvaCol, with the email as a :db.unique/identity attribute.
  (let [n 40
        attrs (keys f/keyed-schema)
        ours #(set (for [a attrs [e v] (d/datoms % a)] [e a v]))
        theirs #(into #{} (map (juxt :e :a :v)) (ds/datoms % :eavt))
        email #(str "p" % "@example.com")
        people (range 1 (inc n))
        known (mapv #(assoc (f/follower n %) :db/id (- %) :email (email %)) people)
        known (mapv (fn [row] (update row :follows #(mapv - %))) known)
        empty-d (d/empty-db f/keyed-schema)
        step (fn [[db ref] [label tx]]
               (let [report (d/with db tx)
                     other (ds/with ref tx)]
                 (check [label :tempids] (dissoc (:tempids other) :db/current-tx) (:tempids report))
                 (check [label :facts] (theirs (:db-after other)) (ours (:db-after report)))
                 [(:db-after report) (:db-after other)]))
        start (step [empty-d (ds/empty-db f/keyed-reference)] [:load known])
        [db ref]
        (reduce step start
                [;; Maps keyed by email, with and without a temporary ID. One
                 ;; is referred to before the map that shows who it is.
                 [:upsert [{:email (email 1) :age 31}
                           {:db/id -1 :email (email 2) :follows [-2]}
                           {:db/id -2 :email (email 3) :name "Known"}
                           {:db/id -3 :email "new@example.com" :name "New" :follows [-1]}
                           [:db/add -4 :email (email 4)]
                           [:db/add -4 :salary 4]]]
                 ;; Lookup refs as the entity and as the value of a reference,
                 ;; in additions and in retractions. The last two name nobody.
                 [:lookup [[:db/add [:email (email 1)] :age 40]
                           {:db/id [:email (email 2)] :salary 5}
                           [:db/add [:email (email 3)] :follows [:email (email 1)]]
                           {:db/id 5 :follows [[:email (email 6)] 7 [:email "new@example.com"]]}
                           [:db/retract [:email (email 2)] :follows [:email (email 3)]]
                           [:db/retract [:email (email 8)] :alias]
                           [:db/retractEntity [:email (email 9)]]
                           [:db/retract [:email "nobody@example.com"] :age]
                           [:db/retractEntity [:email "nobody@example.com"]]]]
                 ;; An entity is found by a value that the same transaction gave it.
                 [:same-transaction [{:db/id -1 :email "fresh@example.com" :name "Fresh"}
                                     [:db/add [:email "fresh@example.com"] :age 9]
                                     {:email "fresh@example.com" :salary 1}
                                     {:db/id -2 :email "fresh@example.com" :follows [[:email (email 1)]]}]]
                 ;; Two new maps with one new address are one entity.
                 [:twice [{:email "twin@example.com" :name "Twin"}
                          {:email "twin@example.com" :age 2}]]])
        pattern [:db/id :name :age :salary]]
    ;; The loader of an empty database stores what the ordered editor does.
    (check :loader (ours (first start)) (ours (d/db-with empty-d known)))
    (doseq [id [[:email (email 1)] [:email "new@example.com"] [:email "nobody@example.com"]]]
      (check [:pull id] (ds/pull ref pattern id) (d/pull db pattern id))
      (check [:entid id] (ds/entid ref id) (d/entid db id)))
    (let [ids [[:email (email 3)] 4 [:email "twin@example.com"] [:email (email 3)]]]
      (check :pull-many (ds/pull-many ref pattern ids) (d/pull-many db pattern ids)))
    ;; Both refuse an addition to an entity that a lookup ref does not find.
    (doseq [tx [[[:db/add [:email "nobody@example.com"] :age 1]]
                [[:db/add 1 :follows [:email "nobody@example.com"]]]
                [{:db/id -1 :email (email 1)} {:db/id -1 :email (email 2)}]]]
      (check [:refused tx] [true true]
             [(try (d/with db tx) false (catch :default _ true))
              (try (ds/with ref tx) false (catch :default _ true))]))))

(def history-queries
  (into f/queries
        [[:pairs '[:find ?x ?y :where [?x :alias ?a] [?y :alias ?a]]]
         [:missing '[:find ?e :where [?e :name _] (not [?e :alias "A1"])]]
         [:totals '[:find ?n (sum ?s) (count ?s) :with ?e
                    :where [?e :name ?n] [?e :salary ?s] [?e :alias _]]]
         ;; Inputs that bind many values, and clauses joined by or.
         [:any-name '[:find ?e ?n :in $ [?n ...] :where [?e :name ?n]]
          ["Ivan" "Anastasia" "Nobody"]]
         [:paired '[:find ?e :in $ [[?n ?a]] :where [?e :name ?n] [?e :age ?a]]
          [["Ivan" 35] ["Anastasia" 35] ["N3" 1]]]
         [:either '[:find ?e :where (or [?e :name "Ivan"] [?e :age 35])]]
         [:either-sum '[:find (count ?e) (sum ?s)
                        :where [?e :salary ?s]
                        (or [?e :name "Ivan"] [?e :alias "A1"]
                            (and [?e :sex :male] [(> ?s 50000)]))]]
         [:aliased '[:find ?e ?n
                     :where [?e :name ?n]
                     (or-join [?e] [?e :alias "shared"]
                              (and [?e :alias ?a] [(= ?a "A1")]))]]
         ;; Rules: one definition, a rule that calls two, and two definitions
         ;; of which one has a variable of its own.
         [:ruled f/ruled-q4 f/rules]
         [:ruled-nested f/ruled-q4-early f/rules]
         [:ruled-either '[:find ?e ?n :in $ % :where [?e :name ?n] (aged-35-or-a3 ?e)]
          f/rules]]))

(defn- answers [ref]
  (into {} (for [[k q & args] history-queries
                 :let [rows (apply ds/q q ref args)]]
             (do (check [k :unique] (count rows) (count (set rows)))
                 [k (set rows)]))))

(defn- verify-version [i {:keys [fresh live expected]}]
  (doseq [[k q & args] history-queries]
    (check [i k :fresh] (expected k) (apply d/q q fresh args))
    (check [i k :maintained] (expected k) (d/view live k))))

(defn- advance [i {:keys [fresh live ref expected] :as parent} tx]
  ;; Keep the fresh database free of plans and any indexes installed by a view.
  (let [report (d/with live tx)
        new-ref (ds/db-with ref tx)
        want (answers new-ref)
        child {:fresh (d/db-with fresh tx) :live (:db-after report)
               :ref new-ref :expected want}]
    (verify-version i child)
    (check [i :clause-order] (:q4 want) (:q4-early want))
    (check [i :rules] [(:q4 want) (:q4 want)] [(:ruled want) (:ruled-nested want)])
    (doseq [[k rows] want]
      (check [i k :signed-change] (delta (expected k) rows)
             (get-in report [:view-changes k] {})))
    (verify-version [i :parent] parent)
    child))

(defn- history []
  (let [rows (mapv f/person (range 1 25))
        db (d/db-with (d/empty-db f/schema) rows)
        ref (ds/db-with (ds/empty-db f/reference) rows)
        root {:fresh db :live (reduce attach db history-queries)
              :ref ref :expected (answers ref)}
        versions
        (reduce
         (fn [states i]
           (let [e (inc (mod (* 7 i) 24))
                 parent (if (zero? (mod i 5)) (nth states (quot i 2)) (peek states))
                 ;; On the second visit, reverse the name and tag edits.
                 turn (+ i (quot i 24))
                 tx [[:db/add e :salary (nth [50000 50001 49999] (mod turn 3))]
                     [:db/add e :name (if (even? turn) "Anastasia" "Ivan")]
                     [:db/add e :age 35]
                     [:db/add e :alias "shared"]
                     [(if (odd? turn) :db/add :db/retract) e :alias "A1"]
                     [:db/add e :alias "temporary"] [:db/retract e :alias "temporary"]]]
             (conj states (advance (inc i) parent tx))))
         [root] (range 48))]
    (doseq [[i version] (map-indexed vector versions)] (verify-version i version))
    (count versions)))

(defn run []
  (compatibility)
  (snapshots)
  (nested-pulls)
  (optional-values)
  (new-entities)
  (named-entities)
  {:versions (history) :queries (count history-queries)})
