(ns evacol.sorted-map-test
  "A sorted map is refused as a stored value, by name, wherever it stands
   in the value and by whichever route the value arrives. ClojureScript's
   = throws when it looks a key of a plain map up in a sorted map of the
   same size that cannot order the key against its own. A database that
   held a sorted map threw that error from later writes of plain maps."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.core :as d]
            [evacol.facts :as facts]))

(def ^:private schema
  {:note {:type :any} :notes {:type :any :many? true}
   :key {:type :any :unique? true}
   :slug {:type :any :unique? true :upsert? true}
   :name {:type :string} :boss {:type :ref}})

(def ^:private refused
  "A sorted map cannot be stored, so make it a plain map with (into {} m)")

(def ^:private unusable
  "Queries and inputs must use immutable finite values")

;; It cannot order :y against 5, so (= {:y 1} odd) throws.
(def ^:private odd (sorted-map 5 1))

;; A whole number is its own hash, so this one has the hash of {:y 1}. A
;; search by hash finds the plain map, and comparing the two throws.
(def ^:private twin (sorted-map (hash :y) 1))

(defn- held-facts
  "A transaction that puts one value under every attribute of type :any."
  [v]
  [{:db/id 1 :note v :notes [v] :key v :slug v :name "one"}
   {:db/id 2 :name "two" :boss 1}])

(defn- held
  "A database with one value, the plain map {:y 1} unless another is
   given, under every attribute of type :any."
  ([] (held {:y 1}))
  ([v] (d/db-with (d/empty-db schema) (held-facts v))))

(def ^:private appliers
  "The two ways to apply a transaction. d/db-with loads a first batch
   into an empty database, and d/with takes the editor. A database that
   holds facts takes the editor from both."
  [["d/with" (fn [db tx] (:db-after (d/with db tx)))]
   ["d/db-with" d/db-with]])

(defn- failure
  "The message and the data of what f throws, or nil."
  [f]
  (try (f) nil (catch :default e [(ex-message e) (ex-data e)])))

(defn- outcome
  "The value of f, or the message of what it throws."
  [f]
  (try [:ok (f)] (catch :default e [:threw (ex-message e)])))

(def ^:private places
  "Where a sorted map can stand in a value."
  [["the value itself" identity]
   ["a value of a map" (fn [m] {:k m})]
   ["a key of a map" (fn [m] {m 1})]
   ["an element of a vector" (fn [m] [:a m])]
   ["an element of a set" (fn [m] #{:a m})]
   ["an element of a list" (fn [m] (list :a m))]
   ["three levels down" (fn [m] {:a [{:b #{m}}]})]])

(def ^:private writes
  "A transaction that would store v, and the attribute it would be stored
   under."
  [["[:db/add e a v]" :note (fn [v] [[:db/add 3 :note v]])]
   ["a map with an ID" :note (fn [v] [{:db/id 3 :note v}])]
   ["a map with a temporary ID" :note (fn [v] [{:db/id -1 :note v}])]
   ["a map with no ID" :note (fn [v] [{:note v :name "new"}])]
   ["one value of a many-valued attribute" :notes (fn [v] [[:db/add 3 :notes v]])]
   ["a collection of values in a map" :notes (fn [v] [{:db/id 3 :notes [:a v]}])]
   ["a unique attribute" :key (fn [v] [{:db/id 3 :key v}])]
   ["an upsert value" :slug (fn [v] [{:slug v :name "new"}])]
   ["the last edit of several" :note
    (fn [v] [{:db/id 3 :name "three"} [:db/add 4 :note {:q 9}] [:db/add 5 :note v]])]])

(deftest a-transaction-refuses-a-sorted-map-wherever-it-stands
  (is (thrown-with-msg? js/Error #"Cannot compare :y to 5" (= {:y 1} odd)))
  (is (== (hash {:y 1}) (hash twin)))
  (doseq [[kind db] [["an empty database" (d/empty-db schema)] ["a database with facts" (held)]]
          :let [before (d/snapshot db)]
          [form a tx] writes
          [place wrap] places
          m [odd twin]
          :let [v (wrap m)]
          [by write] appliers]
    (testing (str kind ", " by ", " form ", " place ", " (pr-str m))
      (is (= [refused {:attribute a :type :any :value v}]
             (failure #(write db (tx v)))))
      (is (= before (d/snapshot db))))))

(deftest a-sorted-map-a-thousand-levels-down-is-named
  ;; The name comes from a walk of the whole refused value. A value nested
  ;; this deep is walked to its end, whether each level holds the next one
  ;; alone or before another element, and a value refused for another
  ;; reason keeps the message it had.
  (let [db (held)
        alone (fn [x] (reduce (fn [v _] [v]) x (range 1000)))
        before (fn [x] (reduce (fn [v i] (if (even? i) [v :z] {:k v :z i})) x (range 1000)))
        said (fn [v] (first (failure #(d/db-with db [[:db/add 3 :note v]]))))]
    (doseq [[shape nest] [["alone" alone] ["before another element" before]]]
      (testing shape
        (is (= refused (said (nest odd))))
        (is (= "Value does not match the attribute type" (said (nest ##NaN))))
        (is (= "Value does not match the attribute type" (said (nest (js-obj)))))
        (is (nil? (said (nest {:y 1}))))))))

(deftest a-retraction-and-a-lookup-ref-refuse-a-sorted-map
  ;; Both check the value they name as an addition does. No fact can hold
  ;; it, so neither could find one.
  (let [db (held)
        before (d/snapshot db)]
    (doseq [[place wrap] places
            m [odd twin]
            :let [v (wrap m)]
            [label a f] [["[:db/retract e a v]" :note #(d/with db [[:db/retract 1 :note v]])]
                         ["[:db/retract e a v], many-valued" :notes #(d/with db [[:db/retract 1 :notes v]])]
                         ["a lookup ref as the entity of an edit" :key #(d/with db [[:db/add [:key v] :name "x"]])]
                         ["a lookup ref as the entity of a retraction" :key #(d/with db [[:db/retract [:key v] :name]])]
                         ["d/entid" :key #(d/entid db [:key v])]
                         ["d/pull" :key #(d/pull db [:name] [:key v])]
                         ["d/pull-many" :key #(d/pull-many db [:name] [1 [:key v]])]]]
      (testing (str label ", " place ", " (pr-str m))
        (is (= [refused {:attribute a :type :any :value v}] (failure f)))
        (is (= before (d/snapshot db)))))))

(deftest a-snapshot-that-holds-a-sorted-map-is-not-restored
  (let [saved (d/snapshot (held))]
    (doseq [[place wrap] places
            :let [v (wrap odd)]
            a [:note :notes :key]]
      (testing (str a ", " place)
        (is (= [refused {:attribute a :type :any :value v}]
               (failure #(d/restore (update-in saved [:facts a] conj [3 v])))))))
    (is (= saved (d/snapshot (d/restore saved))))))

(deftest a-derived-attribute-is-given-no-sorted-map
  ;; A derived fact is checked as a stored one is. With none stored, a
  ;; sorted map could reach a derived attribute only from an input or from
  ;; the text of its query, and the query refuses it there first.
  (let [db (held)
        derived (d/derive db :copy {:type :any :many? true} '[:find ?e ?v :where [?e :note ?v]])]
    (testing "from an input and from the text of the query"
      (is (= unusable
             (first (failure #(d/derive db :made {:type :any}
                                        '[:find ?e ?v :in $ ?v :where [?e :name _]] odd)))))
      (is (= unusable
             (first (failure #(d/derive db :made {:type :any}
                                        [:find '?e '?v :where '[?e :name _]
                                         [(list 'get-else '$ '?e :note odd) '?v]]))))))
    (testing "the check of a derived fact, were one to reach it"
      (doseq [[place wrap] places
              :let [v (wrap odd)]]
        (is (= [refused {:attribute :copy :type :any :value v}]
               (failure #(facts/publish derived :copy {[2 v] 1})))
            place)))
    (is (= #{[1 {:y 1}]} (d/view derived :copy)))))

(deftest a-refused-sorted-map-leaves-later-writes-sound
  ;; One transaction on an empty database that wrote a plain map and a
  ;; sorted map stored both without an error, and from then on a write or
  ;; a retraction of a plain map under that attribute, on any entity, threw
  ;; Cannot compare. So did a query that compared the values. Now that
  ;; transaction is refused, and the database of its other facts takes
  ;; every one.
  (let [start (d/empty-db schema)
        both (conj (held-facts {:y 1}) [:db/add 4 :note odd] {:db/id 2 :notes [odd]})
        db (try (d/db-with start both) (catch :default _ (held)))
        after (fn [later a] (outcome #(set (d/datoms (d/db-with db later) a))))]
    (is (= refused (first (failure #(d/db-with start both)))))
    (is (= (d/snapshot (held)) (d/snapshot db)))
    (is (= [:ok #{[1 {:y 1}] [5 {:z 0}]}] (after [[:db/add 5 :note {:z 0}]] :note))
        "a plain map of one key on another entity")
    (is (= [:ok #{[1 {:z 0}]}] (after [[:db/add 1 :note {:z 0}]] :note))
        "a plain map in place of the one held")
    (is (= [:ok #{}] (after [[:db/retract 1 :note {:y 1}]] :note))
        "the retraction of the one held")
    (is (= [:ok #{[1 {:y 1}]}] (after [[:db/retract 1 :note {:z 0}]] :note))
        "the retraction of one that is not held")
    (is (= [:ok #{[1 {:y 1}] [1 {:z 0}] [2 {:z 0}]}]
           (after [[:db/add 1 :notes {:z 0}] [:db/add 2 :notes {:z 0}]] :notes))
        "a plain map beside the one held, in a many-valued attribute")
    (is (= [:ok #{}] (after [[:db/retract 1 :notes {:y 1}]] :notes)))
    (is (= [:ok #{[1 {:y 1}] [5 {:z 0}]}] (after [{:db/id 5 :key {:z 0}}] :key)))
    (is (= [:ok #{[1 {:k {:y 1}}] [5 {:k {:z 0}}]}]
           (after [[:db/add 1 :note {:k {:y 1}}] [:db/add 5 :note {:k {:z 0}}]] :note))
        "plain maps inside a map")
    (is (= [:ok #{}] (after [[:db/retractEntity 1]] :note)))
    (testing "a query that compares the values with one another"
      (is (= [:ok #{[1 1] [5 5]}]
             (outcome #(d/q '[:find ?a ?b :where [?a :note ?v] [?b :note ?w] [(= ?v ?w)]]
                            (d/db-with db [[:db/add 5 :note {:z 0}]]))))))
    (testing "a view of the values, through a later write"
      (is (= [:ok #{[1 {:y 1}] [5 {:z 0}]}]
             (outcome #(-> (d/materialise db :held '[:find ?e ?v :where [?e :note ?v]])
                           (d/db-with [[:db/add 5 :note {:z 0}]])
                           (d/view :held))))))))

(deftest the-same-entries-in-a-plain-map-are-stored
  (testing "an entity map is an edit and no value, so it may be a sorted map"
    (is (= {:db/id 3 :name "three" :note {:a 1}}
           (d/pull (d/db-with (held) [(sorted-map :db/id 3 :name "three" :note {:a 1})])
                   [:name :note] 3))))
  (doseq [m [odd (sorted-map :b 2 :a 1) (sorted-map-by > 1 :x 2 :y) (sorted-map)]
          [place wrap] places
          :let [plain (into {} m)
                v (wrap plain)]
          [kind db] [["an empty database" (d/empty-db schema)] ["a database with facts" (held)]]]
    (testing (str (pr-str m) ", " place ", " kind)
      (is (not (sorted? plain)))
      ;; A sorted map on the left of = asks the plain map, which never throws.
      (is (= m plain))
      (let [after (d/db-with db [{:db/id 3 :note v :notes [v] :key v}])
            back (d/pull after [:note :notes :key] 3)]
        (is (= {:db/id 3 :note v :notes #{v} :key v} back))
        (is (= #{[3]} (d/q '[:find ?e :in $ ?v :where [?e :note ?v]] after v)))
        (is (= 3 (d/entid after [:key v])))
        (is (= (d/snapshot after) (d/snapshot (d/restore (d/snapshot after)))))
        (is (= (:facts (d/snapshot db))
               (:facts (d/snapshot (d/db-with after [[:db/retract 3 :note v] [:db/retract 3 :notes v]
                                                     [:db/retract 3 :key v]])))))))))

(deftest a-query-and-its-inputs-take-no-sorted-map
  ;; A query and its inputs are checked as a stored value is, so a sorted
  ;; map is refused before it is compared with a value of the database.
  (let [db (held)
        scalar '[:find ?e :in $ ?v :where [?e :note ?v]]
        uses [["a scalar input" (fn [v] (d/q scalar db v))]
              ["an element of a collection input"
               (fn [v] (d/q '[:find ?e :in $ [?v ...] :where [?e :note ?v]] db [v]))]
              ["an item of a tuple input"
               (fn [v] (d/q '[:find ?e :in $ [?e ?v] :where [?e :note ?v]] db [1 v]))]
              ["an item of a relation input"
               (fn [v] (d/q '[:find ?e :in $ [[?e ?v]] :where [?e :note ?v]] db [[1 v]]))]
              ["a constant of a pattern" (fn [v] (d/q [:find '?e :where ['?e :note v]] db))]
              ["a constant of an expression"
               (fn [v] (d/q [:find '?e :where '[?e :note ?x] [(list '= '?x v)]] db))]
              ["a constant in a rule"
               (fn [v] (d/q '[:find ?e :in $ % :where (noted ?e)] db [['(noted ?e) ['?e :note v]]]))]
              ["an input of a view"
               (fn [v] (d/view (d/materialise db :found scalar v) :found))]
              ["a constant of a view"
               (fn [v] (d/view (d/materialise db :found [:find '?e :where ['?e :note v]]) :found))]]]
    (doseq [[label run] uses]
      (testing label
        (doseq [[place wrap] places]
          (is (= unusable (first (failure #(run (wrap odd))))) place))
        (testing "a sorted map that the held map could be compared with"
          (is (= unusable (first (failure #(run (sorted-map :y 1)))))))
        (testing "the same entries in a plain map"
          (is (= [:ok #{[1]}] (outcome #(run (into {} (sorted-map :y 1))))))
          (is (= [:ok #{}] (outcome #(run (into {} odd))))))))
    (testing "the default of get-else"
      (is (= unusable
             (first (failure #(d/q [:find '?e '?v :where '[?e :name _]
                                    [(list 'get-else '$ '?e :note odd) '?v]] db)))))
      (is (= #{[1 {:y 1}] [2 {5 1}]}
             (d/q [:find '?e '?v :where '[?e :name _]
                   [(list 'get-else '$ '?e :note (into {} odd)) '?v]] db))))
    (testing "a query that ran with a plain map is asked again with a sorted one"
      (is (= #{[1]} (d/q scalar db {:y 1})))
      (is (= unusable (first (failure #(d/q scalar db odd)))))
      (is (= #{[1]} (d/q scalar db {:y 1}))))
    (testing "a sorted map as the relation itself is read as its entries and not kept"
      (is (= #{[1 :a] [2 :b]}
             (d/q '[:find ?e ?k :in $ [[?k ?n]] :where [?e :name ?n]] db (sorted-map :a "one" :b "two")))))
    (testing "a pull pattern in the text of a query, and one given as an input"
      (let [sorted [:name (sorted-map :boss [:name])]
            plain [:name {:boss [:name]}]
            want #{[{:db/id 2 :name "two" :boss {:db/id 1 :name "one"}}]}
            in-text (fn [pattern] (d/q [:find (list 'pull '?e pattern) :where '[?e :name "two"]] db))
            as-input (fn [pattern] (d/q '[:find (pull ?e ?p) :in $ ?p :where [?e :name "two"]] db pattern))]
        (is (= unusable (first (failure #(in-text sorted)))))
        (is (= unusable (first (failure #(as-input sorted)))))
        (is (= want (in-text plain) (as-input plain)))))))

(deftest a-sorted-set-is-stored-as-any-other-set
  ;; A set's = catches the error that a sorted set throws for an element it
  ;; cannot order, so a plain set and a sorted set of other elements are
  ;; unequal and nothing is thrown. Whatever is done below with the sorted
  ;; set must give what the same elements in a plain set give.
  (let [sorted (sorted-set 5)
        plain (into #{} sorted)]
    (is (false? (= #{:y} sorted)))
    (is (false? (= sorted #{:y})))
    (is (= plain sorted))
    (is (= sorted plain))
    (testing "in every place and by every write, beside a plain set of another element"
      (doseq [[kind db] [["an empty database" (d/empty-db schema)] ["a database with facts" (held #{:y})]]
              [form _ tx] writes
              [place wrap] places
              [by write] appliers]
        (testing (str kind ", " by ", " form ", " place)
          (is (= (outcome #(d/snapshot (write db (tx (wrap plain)))))
                 (outcome #(d/snapshot (write db (tx (wrap sorted)))))))
          (is (= :ok (first (outcome #(write db (tx (wrap sorted))))))))))
    (testing "a snapshot that holds one is restored"
      (let [saved (update-in (d/snapshot (held #{:y})) [:facts :note] conj [3 sorted])]
        (is (= (:facts saved) (:facts (d/snapshot (d/restore saved)))))))
    (testing "once it is stored beside plain sets, each later step goes as with a plain set"
      (let [build (fn [s] (d/db-with (held #{:y})
                                     [[:db/add 3 :note #{:q}] {:db/id 4 :note s :notes [s #{:y}] :key s}
                                      [:db/add 1 :notes s]]))
            steps [["a plain set on another entity" (fn [_] [[:db/add 5 :note #{:z}]])]
                   ["a sorted set of another element" (fn [_] [[:db/add 5 :note (sorted-set 7)]])]
                   ["a plain set in its place" (fn [_] [[:db/add 4 :note #{:y}]])]
                   ["it in place of a plain set" (fn [s] [[:db/add 1 :note s]])]
                   ["a retraction of a plain set" (fn [_] [[:db/retract 1 :note #{:y}]])]
                   ["a retraction of it" (fn [s] [[:db/retract 4 :note s]])]
                   ["a retraction of it as a plain set" (fn [_] [[:db/retract 4 :note #{5}]])]
                   ["a retraction of a plain set it does not equal" (fn [_] [[:db/retract 4 :note #{:y}]])]
                   ["a plain set beside it" (fn [_] [[:db/add 4 :notes #{:z}]])]
                   ["a retraction beside it" (fn [_] [[:db/retract 4 :notes #{:y}] [:db/retract 1 :notes #{:y}]])]
                   ["a retraction of it among many" (fn [s] [[:db/retract 1 :notes s]])]
                   ["a unique value" (fn [_] [{:db/id 5 :key #{:z}}])]
                   ["a lookup ref that holds it" (fn [s] [[:db/add [:key s] :name "found"]])]
                   ["a lookup ref that holds a plain set" (fn [_] [[:db/add [:key #{:y}] :name "found"]])]
                   ["an upsert value" (fn [s] [{:slug s :name "new"} {:slug #{:y} :name "old"}])]
                   ["a retracted entity" (fn [_] [[:db/retractEntity 4]])]]
            asks [["values compared with one another"
                   (fn [db _] (d/q '[:find ?a ?b :where [?a :note ?v] [?b :note ?w] [(= ?v ?w)]] db))]
                  ["a plain set as an input"
                   (fn [db _] (d/q '[:find ?e :in $ ?v :where [?e :note ?v]] db #{:y}))]
                  ["it as an input"
                   (fn [db s] (d/q '[:find ?e :in $ ?v :where [?e :note ?v]] db s))]
                  ["it as a constant" (fn [db s] (d/q [:find '?e :where ['?e :note s]] db))]
                  ["it in a collection input"
                   (fn [db s] (d/q '[:find ?e :in $ [?v ...] :where [?e :notes ?v]] db [s #{:q}]))]
                  ["the values in order"
                   (fn [db _] (d/q '[:find ?e ?v :where [?e :note ?v] :order-by ?v ?e] db))]
                  ["entities counted by value"
                   (fn [db _] (d/q '[:find ?v (count ?e) :where [?e :note ?v]] db))]
                  ["d/entid" (fn [db s] (d/entid db [:key s]))]
                  ["d/pull" (fn [db _] (d/pull db [:note :notes :key] 4))]
                  ["a view through a later write"
                   (fn [db _] (-> (d/materialise db :held '[:find ?e ?v :where [?e :note ?v]])
                                  (d/db-with [[:db/add 5 :note #{:z}] [:db/retract 1 :note #{:y}]])
                                  (d/view :held)))]]
            with-plain (build plain)
            with-sorted (build sorted)]
        (is (= (d/snapshot with-plain) (d/snapshot with-sorted)))
        (is (sorted? (:note (d/pull with-sorted [:note] 4))) "it is stored as it was given")
        (doseq [[label step] steps
                [by write] appliers]
          (testing (str label ", " by)
            (let [given (outcome #(d/snapshot (write with-sorted (step sorted))))]
              (is (= :ok (first given)))
              (is (= (outcome #(d/snapshot (write with-plain (step plain)))) given)))))
        (doseq [[label ask] asks]
          (testing label
            (let [given (outcome #(ask with-sorted sorted))]
              (is (= :ok (first given)))
              (is (= (outcome #(ask with-plain plain)) given)))))))))
