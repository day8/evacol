(ns evacol.sorted-map-test
  "A sorted map is refused as a stored value, wherever it stands in the
   value and by whichever route the value arrives, and by name when it is
   the first thing in the value that is refused. ClojureScript's = throws
   when it looks a key of a plain map up in a sorted map of the same size
   that cannot order the key against its own. A database that held a
   sorted map threw that error from later writes of plain maps."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.core :as d]
            [evacol.facts :as facts]))

(def ^:private schema
  {:note {:type :any} :notes {:type :any :many? true}
   :key {:type :any :unique? true}
   :slug {:type :any :unique? true :upsert? true}
   :slugs {:type :any :many? true :unique? true :upsert? true}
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
  [{:db/id 1 :note v :notes [v] :key v :slug v :slugs [v] :name "one"}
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

;; Nine entries, so that one more makes a map of ten.
(def ^:private wide (zipmap (range 9) (range 9)))

(def ^:private places
  "Where a sorted map can stand in a value: a name and the value made
   around a map. The last place is itself a sorted map, so it has a third
   item, which makes the plain value of the same shape."
  [["the value itself" identity]
   ["a value of a map" (fn [m] {:k m})]
   ["a key of a map" (fn [m] {m 1})]
   ["an element of a vector" (fn [m] [:a m])]
   ["an element of a set" (fn [m] #{:a m})]
   ["an element of a list" (fn [m] (list :a m))]
   ["three levels down" (fn [m] {:a [{:b #{m}}]})]
   ["a value of a map of ten entries" (fn [m] (assoc wide :k m))]
   ["a value of a sorted map" (fn [m] (sorted-map :a m)) (fn [m] {:a m})]])

(defn- plainly
  "The value that a place makes around a plain map."
  [[_ wrap plain] m]
  ((or plain wrap) m))

(defn- told
  "The data of the refusal of v under a, where m is the sorted map that v
   was made around. The check stops at the first sorted map on its way
   down, which is v itself when v is one."
  [a v m]
  {:attribute a :type :any :value v :sorted (if (sorted? v) v m)})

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
   ["an upsert value under a temporary ID" :slug (fn [v] [{:db/id -1 :slug v :name "new"}])]
   ["an upsert value after another map" :slug
    (fn [v] [{:name "other"} {:db/id -1 :slug v :name "new"}])]
   ["a collection of upsert values" :slugs (fn [v] [{:slugs [:a v] :name "new"}])]
   ["the last edit of several" :note
    (fn [v] [{:db/id 3 :name "three"} [:db/add 4 :note {:q 9}] [:db/add 5 :note v]])]])

(deftest a-transaction-refuses-a-sorted-map-wherever-it-stands
  (is (thrown-with-msg? js/Error #"Cannot compare :y to 5" (= {:y 1} odd)))
  (is (== (hash {:y 1}) (hash twin)))
  ;; The database with facts holds the plain value of the same shape under
  ;; every attribute, which is the value that a search for the one given
  ;; compares it with. A map of up to eight entries compares its own values
  ;; with the other map's, its own first, and a sorted map there throws
  ;; nothing. A map of more entries and a sorted map compare the other
  ;; map's value first, so in the last two places = of the value given and
  ;; the value held throws. An entity map looks its upsert values up before
  ;; any of its facts is read, to find the entity they belong to.
  (doseq [place (take-last 2 places)
          m [odd twin]]
    (is (thrown-with-msg? js/Error #"Cannot compare :y to"
                          (= ((second place) m) (plainly place {:y 1})))
        (first place)))
  (doseq [[label wrap :as place] places
          [kind db] [["an empty database" (d/empty-db schema)]
                     ["a database that holds the plain value" (held (plainly place {:y 1}))]]
          :let [before (d/snapshot db)]
          m [odd twin]
          :let [v (wrap m)]
          [form a tx] writes
          [by write] appliers]
    (testing (str kind ", " by ", " form ", " label ", " (pr-str m))
      (is (= [refused (told a v m)] (failure #(write db (tx v)))))
      (is (= before (d/snapshot db))))))

(def ^:private unfit "Value does not match the attribute type")

;; A record is refused before anything in it is read.
(defrecord Kept [m])

(deftest a-sorted-map-is-named-when-it-is-the-first-thing-refused
  ;; The check of a value stops at the first thing it refuses, and the
  ;; error names a sorted map when that thing is one. A map is read keys
  ;; first, and a vector and a list in their order. A value that holds
  ;; something else that is refused, before its sorted map, gets the
  ;; message of every other refused value, and no :sorted in the data.
  (let [db (held)
        refusal (fn [v] (failure #(d/db-with db [[:db/add 3 :note v]])))
        named (fn [v m] [refused {:attribute :note :type :any :value v :sorted m}])
        plain (fn [v] [unfit {:attribute :note :type :any :value v}])
        object (js-obj)]
    (doseq [[label v] [["NaN, then the sorted map" [##NaN odd]]
                       ["the same in a list" (list ##NaN odd)]
                       ["NaN in a level above the sorted map" [##NaN [{:k odd}]]]
                       ["NaN under an earlier key of a map" {:a ##NaN :b odd}]
                       ["nil, then the sorted map" [nil odd]]
                       ["a JavaScript object, then the sorted map" [object odd]]
                       ["a lazy sequence that holds the sorted map" (map identity [odd])]
                       ["a record that holds the sorted map" (->Kept odd)]]]
      (is (= (plain v) (refusal v)) label))
    (doseq [[label v m] [["the sorted map, then NaN" [odd ##NaN] odd]
                         ["the same in a list" (list odd ##NaN)  odd]
                         ["the sorted map in a level below, then NaN" [[{:k odd}] ##NaN] odd]
                         ["the sorted map under an earlier key of a map" {:a odd :b ##NaN} odd]
                         ["the sorted map as a key, NaN as a value" {odd ##NaN} odd]
                         ["a sorted map that holds NaN" (sorted-map :a ##NaN) nil]
                         ["a sorted map that holds a JavaScript object" (sorted-map :a object) nil]
                         ["the sorted map in a set" #{odd} odd]]]
      (is (= (named v (or m v)) (refusal v)) label))
    (testing "a refusal for something else, after one that met a sorted map"
      ;; Nothing is kept from one refusal to the next. A transaction, a
      ;; lookup ref, an upsert value and a query each refuse a sorted map,
      ;; and the value refused after each holds none, or holds it later.
      (doseq [[label earlier] [["a transaction" #(d/db-with db [[:db/add 3 :note odd]])]
                               ["a lookup ref" #(d/entid db [:key odd])]
                               ["an upsert value" #(d/with db [{:slug [odd] :name "new"}])]
                               ["a query" #(d/q '[:find ?e :in $ ?v :where [?e :note ?v]] db odd)]]
              v [[##NaN] [##NaN odd] object]]
        (is (some? (failure earlier)) label)
        (is (= (plain v) (refusal v)) label)
        (is (some? (failure earlier)) label)
        (is (= [unfit {:attribute :key :type :any :value v}] (failure #(d/entid db [:key v]))) label))
      (testing "and within one entity map, whose upsert value is checked before its facts are read"
        (let [v [##NaN]]
          (is (= (plain v) (failure #(d/with db [{:note v :slug odd :name "new"}])))))))
    (testing "under a type that is not :any a sorted map is a value of the wrong type"
      (is (= [unfit {:attribute :name :type :string :value odd}]
             (failure #(d/db-with db [[:db/add 3 :name odd]]))))
      (is (= [unfit {:attribute :boss :type :ref :value odd}]
             (failure #(d/db-with db [[:db/add 3 :boss odd]])))))))

(deftest a-deep-or-a-wide-value-keeps-its-refusal
  ;; The name comes from the check itself, asked again once it has refused
  ;; the value, and it stops where it stopped the first time. So a value
  ;; that is refused at its first element keeps that refusal, and takes no
  ;; longer for it, when the element beside it is a chain of 100,000
  ;; levels, a vector of a million numbers, or 24 levels that each hold the
  ;; next one twice, which is 24 vectors at sixteen million places.
  ;; Nothing after the NaN is read, a sorted map at the end included. In
  ;; the other order the sorted map is read first, through a thousand
  ;; levels or past a million numbers, and is named. A level of the chain
  ;; holds the next one before another element. None of these values is
  ;; printed or compared here, which would descend on the call stack.
  (let [db (held)
        chain (fn [n end] (reduce (fn [v i] (if (even? i) [v :z] {:k v :z i})) end (range n)))
        wide (fn [end] (conj (vec (range 1000000)) end))
        shared (fn [end] (reduce (fn [v _] [v v]) [end] (range 24)))
        routes [["[:db/add e a v] by d/with" :note (fn [v] (d/with db [[:db/add 3 :note v]]))]
                ["[:db/add e a v] by d/db-with" :note (fn [v] (d/db-with db [[:db/add 3 :note v]]))]
                ["an upsert value" :slug (fn [v] (d/with db [{:slug v :name "new"}]))]
                ["[:db/retract e a v]" :note (fn [v] (d/with db [[:db/retract 1 :note v]]))]
                ["d/entid" :key (fn [v] (d/entid db [:key v]))]]
        cases (concat
               (for [[shape make] [["a chain of 100,000 levels" #(chain 100000 %)]
                                   ["a vector of a million numbers" wide]
                                   ["a shared vector" shared]]
                     end [:end odd]]
                 [(str "NaN, then " shape " that ends in " (pr-str end)) [##NaN (make end)] unfit nil])
               (for [[shape make] [["a chain of 1,000 levels" #(chain 1000 %)]
                                   ["a vector of a million numbers" wide]
                                   ["a shared vector" shared]]]
                 [(str shape " that ends in a sorted map, then NaN") [(make odd) ##NaN] refused odd]))]
    (doseq [[label v message found] cases
            [route a run] routes]
      (testing (str label ", " route)
        (let [start (js/Date.now)
              [said data] (failure #(run v))
              ms (- (js/Date.now) start)]
          (is (= message said))
          (is (= [a :any] [(:attribute data) (:type data)]))
          ;; true? keeps a failure from printing the value.
          (is (true? (identical? v (:value data))))
          (is (true? (if found (identical? found (:sorted data)) (not (contains? data :sorted)))))
          (is (< ms 1000) "a refusal takes a few milliseconds"))))
    (testing "a thousand levels that hold nothing refused are stored"
      (let [v (chain 1000 {:y 1})]
        (is (nil? (failure #(d/db-with db [[:db/add 3 :note v]]))))))))

(deftest the-error-holds-the-sorted-map-that-the-remedy-is-for
  ;; (into {} m) of a value that only holds a sorted map changes nothing,
  ;; so the data of the error holds the map to change. Where a sorted map
  ;; holds another, the outer one is found, and the inner one after it.
  (let [db (held)
        inner (sorted-map 5 1)
        outer (sorted-map :a inner)
        refusal (fn [v] (failure #(d/db-with db [[:db/add 3 :note v]])))
        stored (fn [v] (set (d/datoms (d/db-with db [[:db/add 3 :note v]]) :note)))]
    (is (= [refused {:attribute :note :type :any :value {:k inner} :sorted inner}] (refusal {:k inner})))
    (is (= [refused {:attribute :note :type :any :value {:k inner} :sorted inner}]
           (refusal (into {} {:k inner})))
        "the remedy on the whole value leaves the sorted map where it was")
    (is (= #{[1 {:y 1}] [3 {:k {5 1}}]} (stored {:k (into {} inner)})))
    (let [[_ data] (refusal [:x {:k outer}])
          once (into {} (:sorted data))
          [_ again] (refusal [:x {:k once}])]
      (is (identical? outer (:sorted data)))
      (is (identical? inner (:sorted again)))
      (is (= #{[1 {:y 1}] [3 [:x {:k {:a {5 1}}}]]}
             (stored [:x {:k (assoc once :a (into {} (:sorted again)))}]))))))

(deftest a-retraction-and-a-lookup-ref-refuse-a-sorted-map
  ;; Both check the value they name as an addition does. No fact can hold
  ;; it, so neither could find one.
  (doseq [[place wrap :as at] places
          :let [db (held (plainly at {:y 1}))
                before (d/snapshot db)]
          m [odd twin]
          :let [v (wrap m)]
          [label a f] [["[:db/retract e a v]" :note #(d/with db [[:db/retract 1 :note v]])]
                       ["[:db/retract e a v], many-valued" :notes #(d/with db [[:db/retract 1 :notes v]])]
                       ["a lookup ref as the entity of an edit" :key #(d/with db [[:db/add [:key v] :name "x"]])]
                       ["a lookup ref as the entity of a retraction" :key #(d/with db [[:db/retract [:key v] :name]])]
                       ["a lookup ref as the entity of a map" :slug #(d/with db [{:db/id [:slug v] :name "x"}])]
                       ["d/entid" :key #(d/entid db [:key v])]
                       ["d/pull" :key #(d/pull db [:name] [:key v])]
                       ["d/pull-many" :key #(d/pull-many db [:name] [1 [:key v]])]]]
    (testing (str label ", " place ", " (pr-str m))
      (is (= [refused (told a v m)] (failure f)))
      (is (= before (d/snapshot db))))))

(deftest a-snapshot-that-holds-a-sorted-map-is-not-restored
  (doseq [[place wrap :as at] places
          :let [saved (d/snapshot (held (plainly at {:y 1})))
                v (wrap odd)]
          a [:note :notes :key :slug :slugs]]
    (testing (str a ", " place)
      (is (= [refused (told a v odd)]
             (failure #(d/restore (update-in saved [:facts a] conj [3 v])))))))
  (let [saved (d/snapshot (held))]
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
        (is (= [refused (told :copy v odd)]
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
          [label :as place] places
          :let [plain (into {} m)
                v (plainly place plain)]
          [kind db] [["an empty database" (d/empty-db schema)] ["a database with facts" (held)]]]
    (testing (str (pr-str m) ", " label ", " kind)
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

(deftest a-pull-takes-no-sorted-map-in-its-pattern
  ;; A query refuses the pattern with the rest of its text. d/pull and
  ;; d/pull-many read a sorted map as they read any element that is no
  ;; attribute and no map, at every depth, also after the plain pattern
  ;; that it equals has been compiled.
  (let [db (held)
        nested (sorted-map :boss [:name])
        plain [:name {:boss [:name]}]
        want {:db/id 2 :name "two" :boss {:db/id 1 :name "one"}}
        unknown ["Unknown attribute" {:attribute nested}]]
    (is (= plain [:name nested]))
    (is (= unknown (failure #(d/pull db [:name nested] 2))))
    (is (= want (d/pull db plain 2)))
    (is (= unknown (failure #(d/pull db [:name nested] 2))))
    (is (= unknown (failure #(d/pull-many db [:name nested] [2 1]))))
    (is (= unknown (failure #(d/pull db [{:boss [:name nested]}] 2))) "one level down")
    (is (= unknown (failure #(d/pull db [{:boss [{:boss [nested]}]}] 2))) "two levels down")
    (is (= ["Unknown attribute" {:attribute odd}] (failure #(d/pull db [:name odd] 2))))
    (is (= want (d/pull db plain 2)))
    (is (= [want] (d/pull-many db [:name (into {} nested)] [2])))))

(deftest nothing-of-a-caller-is-held-after-a-refusal
  ;; The check notes a sorted map only while a refused value is asked again
  ;; for its message, and lets go of it before the error is thrown.
  (let [db (held)
        at-rest? #(false? @#'facts/sorted-met)]
    (is (at-rest?) "before any refusal")
    (doseq [[label f] [["a transaction" #(d/with db [[:db/add 1 :note odd]])]
                       ["a load" #(d/db-with (d/empty-db schema) (held-facts {:in odd}))]
                       ["a value refused for something else" #(d/with db [[:db/add 1 :note [js/NaN odd]]])]
                       ["a lookup ref" #(d/pull db [:name] [:key odd])]
                       ["a query" #(d/q [:find '?e :where ['?e :note odd]] db)]
                       ["an input" #(d/q '[:find ?e :in $ ?v :where [?e :note ?v]] db odd)]
                       ["a collection input" #(d/q '[:find ?e :in $ [?v ...] :where [?e :note ?v]] db [odd])]
                       ["a view" #(d/materialise db :v [:find '?e :where ['?e :note odd]])]]]
      (is (some? (failure f)) label)
      (is (at-rest?) label))
    (is (false? (facts/immutable? {:in [odd]})))
    (is (at-rest?) "the check asked by itself")))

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
              [label :as place] places
              [by write] appliers]
        (testing (str kind ", " by ", " form ", " label)
          (is (= (outcome #(d/snapshot (write db (tx (plainly place plain)))))
                 (outcome #(d/snapshot (write db (tx (plainly place sorted)))))))
          (is (= :ok (first (outcome #(write db (tx (plainly place sorted))))))))))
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
