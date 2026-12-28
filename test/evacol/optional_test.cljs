(ns evacol.optional-test
  "get-else and missing?: a value that may be absent."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.core :as d]
            [evacol.maintained :as maintained]))

(def ^:private schema
  {:name {:type :string} :age {:type :int} :dept {:type :keyword}
   :manager {:type :ref} :tag {:type :string :many? true} :nick {:type :string}})

(def ^:private people
  [{:db/id 1 :name "Maya" :age 41 :dept :engineering :tag ["a" "b"]}
   {:db/id 2 :name "Bob" :dept :engineering :manager 1 :nick "bobby"}
   {:db/id 3 :name "Nora" :age 35 :manager 2}
   {:db/id 4 :name "Ivan" :manager 9}])

(defn- db [] (d/db-with (d/empty-db schema) people))

(defn- message [f]
  (try (f) :no-error (catch :default e (if (ex-data e) (ex-message e) (str "raw " e)))))

(def ^:private ages '[:find ?n ?a :where [?e :name ?n] [(get-else $ ?e :age 0) ?a]])

(deftest get-else-binds-the-value-or-the-default
  (let [db (db)]
    (is (= #{["Maya" 41] ["Bob" 0] ["Nora" 35] ["Ivan" 0]} (d/q ages db)))
    (testing "a default of another type, and one from an input"
      (is (= #{["Maya" 41] ["Bob" "n/a"] ["Nora" 35] ["Ivan" "n/a"]}
             (d/q '[:find ?n ?a :where [?e :name ?n] [(get-else $ ?e :age "n/a") ?a]] db)))
      (is (= #{["Maya" 41] ["Bob" 7] ["Nora" 35] ["Ivan" 7]}
             (d/q '[:find ?n ?a :in $ ?d :where [?e :name ?n] [(get-else $ ?e :age ?d) ?a]] db 7)))
      (is (= #{["Maya" :engineering] ["Bob" :engineering] ["Nora" :none] ["Ivan" :none]}
             (d/q '[:find ?n ?d :where [?e :name ?n] [(get-else $ ?e :dept :none) ?d]] db))))
    (testing "a default that an earlier clause bound"
      (is (= #{["Maya"] ["bobby"] ["Nora"] ["Ivan"]}
             (d/q '[:find ?shown :where [?e :name ?n] [(get-else $ ?e :nick ?n) ?shown]] db))))
    (testing "a reference, and the entity it may lead to"
      (is (= #{["Maya" 0] ["Bob" 1] ["Nora" 2] ["Ivan" 9]}
             (d/q '[:find ?n ?m :where [?e :name ?n] [(get-else $ ?e :manager 0) ?m]] db)))
      (is (= #{["Bob" "Maya"] ["Nora" "Bob"] ["Ivan" "nobody"]}
             (d/q '[:find ?n ?boss :where [?e :name ?n] [?e :manager ?m]
                    [(get-else $ ?m :name "nobody") ?boss]] db))))
    (testing "a constant entity, and an entity that has no facts"
      (is (= #{[0]} (d/q '[:find ?a :where [_ :name _] [(get-else $ 2 :age 0) ?a]] db)))
      (is (= #{[41]} (d/q '[:find ?a :where [(get-else $ 1 :age 0) ?a]] db)))
      (is (= #{[0]} (d/q '[:find ?a :where [(get-else $ 77 :age 0) ?a]] db))))
    (testing "a value that is no entity ID has no facts"
      (is (= #{["Maya" 0] ["Bob" 0] ["Nora" 0] ["Ivan" 0]}
             (d/q '[:find ?n ?a :where [_ :name ?n] [(get-else $ ?n :age 0) ?a]] db))))
    (testing "an output that is already bound is tested"
      (is (= #{["Maya" "Maya"] ["Nora" "Nora"] ["Bob" "Nora"] ["Ivan" "Nora"]}
             (d/q '[:find ?n ?other :where [?e :name ?n] [?x :age ?a] [?x :name ?other]
                    [(get-else $ ?e :age 35) ?a]] db))))))

(deftest get-else-with-other-clauses
  (let [db (db)]
    (testing "a predicate and arithmetic on the bound value"
      (is (= #{["Bob" 1] ["Ivan" 1] ["Nora" 36]}
             (d/q '[:find ?n ?next :where [?e :name ?n] [(get-else $ ?e :age 0) ?a] [(< ?a 40)]
                    [(+ ?a 1) ?next]] db))))
    (testing "an aggregate counts an entity under its default"
      (is (= #{[0 2] [41 1] [35 1]}
             (d/q '[:find ?a (count ?e) :where [?e :name _] [(get-else $ ?e :age 0) ?a]] db)))
      (is (= #{[76]} (d/q '[:find (sum ?a) :with ?e :where [?e :name _] [(get-else $ ?e :age 0) ?a]] db))))
    (testing "a branch of or, and of or-join"
      (is (= #{["Maya" 41] ["Bob" -1] ["Ivan" -1]}
             (d/q '[:find ?n ?a :where [?e :name ?n]
                    (or (and [?e :dept _] [(get-else $ ?e :age -1) ?a] [(> ?a 40)])
                        (and [(get-else $ ?e :age -1) ?a] [(< ?a 0)]))] db)))
      (is (= #{["Bob" "bobby"] ["Nora" "x"] ["Ivan" "x"] ["Maya" 41] ["Bob" -1]}
             (d/q '[:find ?n ?a :where [?e :name ?n]
                    (or (and [?e :dept _] [(get-else $ ?e :age -1) ?a])
                        (and [?e :manager _] [(get-else $ ?e :nick "x") ?a]))] db)))
      (is (= #{["Bob"] ["Ivan"]}
             (d/q '[:find ?n :where [?e :name ?n]
                    (or-join [?e] (and [(get-else $ ?e :age 0) ?a] [(= ?a 0)]))] db))))
    (testing "a collection input supplies the entities, also ones with no facts"
      (is (= #{[1 41] [2 0] [77 0]}
             (d/q '[:find ?e ?a :in $ [?e ...] :where [(get-else $ ?e :age 0) ?a]] db [1 2 77])))
      (is (= #{[1 41] [2 5] [3 35]}
             (d/q '[:find ?e ?a :in $ [[?e ?d]] :where [(get-else $ ?e :age ?d) ?a]] db [[1 9] [2 5] [3 9]]))))
    (testing "a negation after it"
      (is (= #{["Bob"] ["Ivan"]}
             (d/q '[:find ?n :where [?e :name ?n] [(get-else $ ?e :age 99) ?a] (not [1 :age ?a])
                    (not [?e :age _])] db)))
      (is (= #{} (d/q '[:find ?n :where [?e :name ?n] [(get-else $ ?e :age 41) ?a] (not [1 :age ?a])
                        (not [?e :age _])] db))))))

(deftest missing-is-the-negation-of-a-pattern
  (let [db (db)]
    (is (= #{["Bob"] ["Ivan"]} (d/q '[:find ?n :where [?e :name ?n] [(missing? $ ?e :age)]] db)))
    (is (= (d/q '[:find ?n :where [?e :name ?n] (not [?e :age _])] db)
           (d/q '[:find ?n :where [?e :name ?n] [(missing? $ ?e :age)]] db)))
    (testing "a many-valued attribute"
      (is (= #{["Bob"] ["Nora"] ["Ivan"]} (d/q '[:find ?n :where [?e :name ?n] [(missing? $ ?e :tag)]] db))))
    (testing "a constant entity"
      (is (= #{["Maya"] ["Bob"] ["Nora"] ["Ivan"]} (d/q '[:find ?n :where [_ :name ?n] [(missing? $ 2 :age)]] db)))
      (is (= #{} (d/q '[:find ?n :where [_ :name ?n] [(missing? $ 1 :age)]] db))))))

(deftest forms-that-are-refused
  (let [db (db)
        failing {"get-else needs a single-valued attribute. A pattern binds each value of a many-valued one"
                 '[[?e :name ?n] [(get-else $ ?e :tag "none") ?a]]
                 "Queries and inputs must use immutable finite values"
                 '[[?e :name ?n] [(get-else $ ?e :age nil) ?a]]
                 "get-else needs a known attribute"
                 '[[?e :name ?n] [(get-else $ ?e :zzz 0) ?a]]
                 "get-else needs a bound entity"
                 '[[(get-else $ ?e :age 0) ?a] [?e :name ?n]]
                 "get-else binds a variable"
                 '[[?e :name ?n] [(get-else $ ?e :age 0) _]]
                 "Expected [(get-else $ ?entity :attribute default) ?value]"
                 '[[?e :name ?n] [(get-else ?e :age 0) ?a]]
                 "missing? needs a known attribute"
                 '[[?e :name ?n] [?e :age ?a] [(missing? $ ?e :zzz)]]
                 "missing? needs a bound entity"
                 '[[?z :name ?n] [?z :age ?a] [(missing? $ ?e :age)]]
                 "Expected [(missing? $ ?entity :attribute)]"
                 '[[?e :name ?n] [?e :age ?a] [(missing? ?e :age)]]}]
    (doseq [[expected where] failing]
      (is (= expected (message #(d/q (into '[:find ?n ?a :where] where) db))) (pr-str where)))
    (is (= "The default of get-else is a value or a bound variable"
           (message #(d/q '[:find ?n ?a :where [?e :name ?n] [(get-else $ ?e :age ?later) ?a]] db))))
    (is (= "get-else needs a bound entity"
           (message #(d/q '[:find ?n ?a :where [?e :name ?n] [(get-else $ _ :age 0) ?a]] db))))
    (is (= "Expected [(get-else $ ?entity :attribute default) ?value]"
           (message #(d/q '[:find ?n :where [?e :name ?n] [(get-else $ ?e :age 0)]] db))))
    (is (= "Expected [(get-else $ ?entity :attribute default) ?value]"
           (message #(d/q '[:find ?n ?a :where [?e :name ?n] [(get-else $ ?e :age) ?a]] db))))
    (is (= "Expected [(missing? $ ?entity :attribute)]"
           (message #(d/q '[:find ?n ?a :where [?e :name ?n] [(missing? $ ?e :age) ?a]] db))))
    (testing "a named view is no attribute"
      (let [viewed (d/materialise db :old '[:find ?e ?a :where [?e :age ?a]])]
        (is (= "get-else needs a known attribute"
               (message #(d/q '[:find ?n ?a :where [?e :name ?n] [(get-else $ ?e :old 0) ?a]] viewed))))))
    (testing "get-some is named, with what to use in its place"
      (is (= (str "get-some is not supported. [(get-else $ ?entity :attribute default) ?value] "
                  "binds the value of one attribute, or a default")
             (message #(d/q '[:find ?n ?a :where [?e :name ?n] [(get-some $ ?e :age :nick) ?a]] db)))))
    (testing "not takes a pattern, and says so"
      (let [inside (str "not takes a pattern, such as (not [?entity :attribute ?value]). "
                        "A predicate, an arithmetic expression or get-else cannot stand inside it")]
        (is (= inside
               (message #(d/q '[:find ?n :in $ ?a :where [?e :name ?n] (not [(get-else $ ?e :age 0) ?a])] db 0))
               (message #(d/q '[:find ?n :where [?e :name ?n] [?e :age ?a] (not [(> ?a 40)])] db))
               (message #(d/q '[:find ?n :where [?e :name ?n] [?e :age ?a] (not [(+ ?a 1) ?b])] db))
               (message #(d/materialise db :v '[:find ?n :where [?e :name ?n] [?e :age ?a] (not [(> ?a 40)])]))))
        (is (= (str "not takes a pattern. The negation of [(missing? $ ?entity :attribute)] "
                    "is the pattern [?entity :attribute _]")
               (message #(d/q '[:find ?n :where [?e :name ?n] (not [(missing? $ ?e :age)])] db))))
        ;; What each of them is written as.
        (is (= #{["Maya"] ["Nora"]}
               (d/q '[:find ?n :where [?e :name ?n] [?e :age _]] db)
               (d/q '[:find ?n :in $ ?a :where [?e :name ?n] [(get-else $ ?e :age 0) ?b] [(not= ?b ?a)]] db 0)))
        ;; A view clause inside not is a pattern, and still is one.
        (let [viewed (d/materialise db :old '[:find ?e :where [?e :age _]])]
          (is (= #{["Bob"] ["Ivan"]}
                 (d/q '[:find ?n :where [?e :name ?n] (not [(:view :old) ?e])] viewed))))))))

;; A stored false is a value. get-else gives the default for no value only.
(def ^:private flags
  (d/db-with (d/empty-db {:name {:type :string} :flag {:type :boolean} :loose {:type :any}})
             [{:db/id 1 :name "a" :flag false :loose false}
              {:db/id 2 :name "b" :flag true :loose 0}
              {:db/id 3 :name "c"}]))

(def ^:private flag-cases
  ;; The first three read the value as an output column when fresh. The
  ;; others read it once for each binding.
  [['[:find ?e ?f :where [?e :name _] [(get-else $ ?e :flag true) ?f]] #{[1 false] [2 true] [3 true]}]
   ['[:find ?e ?f :where [?e :name _] [(get-else $ ?e :loose "none") ?f]] #{[1 false] [2 0] [3 "none"]}]
   ['[:find ?e ?f ?g :where [?e :name _] [(get-else $ ?e :flag true) ?f] [(get-else $ ?e :loose 7) ?g]]
    #{[1 false false] [2 true 0] [3 true 7]}]
   ['[:find ?f :where [?e :name _] [(get-else $ ?e :flag true) ?f]] #{[false] [true]}]
   ['[:find ?e :where [?e :name _] [(get-else $ ?e :flag true) ?f] [(= ?f false)]] #{[1]}]
   ['[:find ?e :where [?e :name _] [(get-else $ ?e :loose true) ?f] [(= ?f false)]] #{[1]}]
   ['[:find ?e :in $ ?f :where [?e :name _] [(get-else $ ?e :flag true) ?f]] #{[2] [3]} true]
   ['[:find ?e :in $ ?f :where [?e :name _] [(get-else $ ?e :flag true) ?f]] #{[1]} false]
   ['[:find ?e :in $ ?f :where [?e :name _] [(get-else $ ?e :loose true) ?f]] #{[1]} false]
   ['[:find ?e ?f :in $ [?e ...] :where [(get-else $ ?e :flag true) ?f]] #{[1 false] [2 true] [3 true] [9 true]} [1 2 3 9]]
   ['[:find (count ?e) ?f :where [?e :name _] [(get-else $ ?e :flag true) ?f]] #{[1 false] [2 true]}]
   ['[:find ?e :where [?e :name _] (or-join [?e] (and [(get-else $ ?e :flag true) ?f] [(= ?f false)]))] #{[1]}]])

(deftest a-stored-false-is-a-value-and-not-an-absence
  (doseq [[i [q expected & inputs]] (map-indexed vector flag-cases)]
    (is (= expected (apply d/q q flags inputs)) (str "fresh, case " i))
    (let [v (apply d/materialise flags :v q inputs)
          after (d/db-with v [[:db/add 3 :flag false] [:db/add 3 :loose false]])
          back (d/db-with after [[:db/retract 3 :flag false] [:db/retract 3 :loose false]])]
      (is (= expected (d/view v :v)) (str "view, case " i))
      (is (= (apply d/q q after inputs) (d/view after :v)) (str "view after a false arrives, case " i))
      (is (= expected (d/view back :v)) (str "view after the false leaves, case " i))))
  (testing "missing? does not count a stored false as missing"
    (is (= #{[3]} (d/q '[:find ?e :where [?e :name _] [(missing? $ ?e :flag)]] flags)
           (d/q '[:find ?e :where [?e :name _] [(missing? $ ?e :loose)]] flags)))))

(def ^:private views
  [[:ages ages]
   [:shown '[:find ?e ?shown :where [?e :name ?n] [(get-else $ ?e :nick ?n) ?shown]]]
   [:by-age '[:find ?a (count ?e) :where [?e :name _] [(get-else $ ?e :age 0) ?a]]]
   [:total '[:find (sum ?a) :with ?e :where [?e :name _] [(get-else $ ?e :age 0) ?a]]]
   [:boss '[:find ?n ?boss :where [?e :name ?n] [?e :manager ?m] [(get-else $ ?m :name "nobody") ?boss]]]
   [:young '[:find ?n :where [?e :name ?n] [(get-else $ ?e :age 0) ?a] [(< ?a 40)]]]
   [:tested '[:find ?n ?other :where [?e :name ?n] [?x :age ?a] [?x :name ?other] [(get-else $ ?e :age 35) ?a]]]
   [:no-age '[:find ?n :where [?e :name ?n] [(missing? $ ?e :age)]]]
   [:input '[:find ?e ?a :in $ [?e ...] ?d :where [(get-else $ ?e :age ?d) ?a]] [1 2 3 77] -5]
   [:branch '[:find ?n ?a :where [?e :name ?n]
              (or (and [?e :dept _] [(get-else $ ?e :age -1) ?a]) (and [?e :manager _] [(get-else $ ?e :nick "x") ?a]))]]
   [:local '[:find ?n :where [?e :name ?n] (or-join [?e] (and [(get-else $ ?e :age 0) ?a] [(= ?a 0)]))]]
   [:constant '[:find ?a :where [(get-else $ 2 :age 0) ?a]]]
   ;; Forms that a fresh query reads a column at a time.
   [:two '[:find ?e ?a ?k :where [?e :name _] [(get-else $ ?e :age 0) ?a] [(get-else $ ?e :nick false) ?k]]]
   [:unseen '[:find ?e :where [?e :dept _] [(get-else $ ?e :age 0) ?a]]]
   [:after '[:find ?e ?a ?d :where [?e :name _] [(get-else $ ?e :age 0) ?a] [?e :dept ?d]]]
   [:same '[:find ?e ?a ?b :where [?e :age ?a] [(get-else $ ?e :age 0) ?b]]]
   [:filtered '[:find ?n ?k :where [?e :dept :engineering] [?e :name ?n] [(get-else $ ?e :nick "none") ?k]]]
   [:guarded '[:find ?e ?k :where [?e :age ?a] [(> ?a 36)] [(get-else $ ?e :nick "none") ?k]]]
   [:given '[:find ?e ?a ?d :in $ ?d [?e ...] :where [?e :name _] [(get-else $ ?e :age ?d) ?a]] 7 [1 2 3 9]]
   [:twice '[:find ?e ?a :where [?e :name _] [(get-else $ ?e :age 0) ?a] [(get-else $ ?e :age 35) ?a]]]])

(def ^:private edits
  [[[:db/add 2 :age 50]]
   [[:db/add 2 :age 0]]
   [[:db/retract 2 :age 0]]
   [[:db/retract 1 :age 41] [:db/add 4 :age 41]]
   [[:db/add 4 :nick "van"] [:db/retract 2 :nick "bobby"]]
   [[:db/add 9 :name "Zed"]]
   [[:db/add 9 :age 35]]
   [[:db/retractEntity 9]]
   [[:db/retractEntity 3] [:db/add 77 :age 3]]
   [{:name "Kim" :manager 4}]
   [[:db/add 4 :age 12] [:db/retract 4 :age 12]]
   [[:db/retract 4 :age 41] [:db/add 4 :age 41]]
   [[:db/add 1 :age 1] [:db/add 2 :age 2] [:db/retract 4 :manager 9] [:db/add 4 :manager 1]]])

(deftest a-view-keeps-get-else-current
  (let [db (maintained/register (db) views)]
    (doseq [[k q & inputs] views] (is (= (apply d/q q db inputs) (d/view db k)) (str k)))
    (maintained/follow db views edits)
    (testing "views registered before any fact"
      (maintained/follow (maintained/register (d/empty-db schema) views) views
                         (cons people edits)))))

(deftest the-default-row-leaves-when-the-value-arrives
  (let [db (d/materialise (db) :ages ages)
        gain (d/with db [[:db/add 2 :age 50]])
        lose (d/with (:db-after gain) [[:db/retract 2 :age 50]])
        same (d/with db [[:db/add 2 :age 0]])
        back (d/with (:db-after same) [[:db/retract 2 :age 0]])]
    (is (= {["Bob" 0] -1 ["Bob" 50] 1} (get-in gain [:view-changes :ages])))
    (is (= {["Bob" 50] -1 ["Bob" 0] 1} (get-in lose [:view-changes :ages])))
    (testing "a value equal to the default changes nothing, and the view keeps its identity"
      (is (nil? (get-in same [:view-changes :ages])))
      (is (identical? (d/view db :ages) (d/view (:db-after same) :ages)))
      (is (nil? (get-in back [:view-changes :ages]))))))

(deftest get-else-feeds-a-derived-attribute-and-reads-one
  (let [base (db)
        db (-> base
               (d/derive :shown {:type :string} '[:find ?e ?s :where [?e :name ?n] [(get-else $ ?e :nick ?n) ?s]])
               (d/derive :boss-name {:type :string} '[:find ?e ?b :where [?e :manager ?m] [?m :name ?b]]))
        views [[:labels '[:find ?s ?b :where [?e :shown ?s] [(get-else $ ?e :boss-name "none") ?b]]]
               [:on-view '[:find ?n ?a :where [(:view :named) ?e ?n] [(get-else $ ?e :age 0) ?a]]]]
        db (-> db (d/materialise :named '[:find ?e ?n :where [?e :name ?n]]) (maintained/register views))]
    (is (= #{["Maya" "none"] ["bobby" "Maya"] ["Nora" "Bob"] ["Ivan" "none"]} (d/view db :labels)))
    (is (= {:db/id 2 :shown "bobby"} (d/pull db [:shown] 2)))
    (maintained/follow db views edits)
    (testing "it survives a snapshot"
      (let [back (d/restore (d/snapshot db))]
        (is (= (d/view db :labels) (d/view back :labels)))
        (is (= (d/view (d/db-with db [[:db/add 9 :name "Zed"]]) :labels)
               (d/view (d/db-with back [[:db/add 9 :name "Zed"]]) :labels)))))
    (testing "a many-valued derived attribute is refused as any other"
      (let [many (d/derive base :tags {:type :string :many? true} '[:find ?e ?t :where [?e :tag ?t]])]
        (is (= "get-else needs a single-valued attribute. A pattern binds each value of a many-valued one"
               (message #(d/q '[:find ?e ?t :where [?e :name _] [(get-else $ ?e :tags "none") ?t]] many))))))))

(deftest explain-shows-the-two-branches
  (let [db (d/materialise (db) :ages ages)
        step (second (:steps (d/explain db :ages)))]
    (is (= #{:name :age} (:dependencies (d/explain db :ages))))
    (is (= {:attribute :age :default 0} (:get-else step)))
    (is (= 2 (count (:branches step))))))

(defn- random-edit [rng]
  (let [e (inc (rng 8))
        roll (rng 10)]
    (cond
      (< roll 3) [[:db/add e :age (rng 4)]]
      (< roll 5) [[:db/retractEntity e]]
      (< roll 6) [[:db/add e :name (str "n" (rng 3))]]
      (< roll 7) [[:db/add e :nick (str "k" (rng 3))] [:db/add e :manager (inc (rng 8))]]
      (< roll 8) [[:db/add e :dept ([:engineering :sales] (rng 2))] [:db/add (inc (rng 8)) :age (rng 4)]]
      :else [[:db/add e :name (str "n" (rng 3))] [:db/add e :age (rng 4)] [:db/retractEntity (inc (rng 8))]])))

(deftest random-edits-keep-get-else-views-equal-to-fresh-queries
  (doseq [seed (range 40)]
    (let [state (volatile! (+ 12345 (* 7919 seed)))
          rng (fn [n] (mod (vswap! state #(mod (+ (* % 1103515245) 12345) 2147483648)) n))
          rng (fn [n] (mod (quot (rng 2147483648) 65536) n))]
      (maintained/follow (maintained/register (db) views) views
                         (repeatedly 25 #(random-edit rng))))))
