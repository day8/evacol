(ns evacol.or-test
  "Disjunction with or and or-join, in a fresh query and in a view."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.set :as set]
            [evacol.core :as d]
            [evacol.maintained :as m]))

(def ^:private schema
  {:name  {:type :string}
   :dept  {:type :keyword :index? true}
   :city  {:type :string}
   :level {:type :int}
   :boss  {:type :ref}
   :tags  {:type :keyword :many? true}})

(def ^:private people
  [{:db/id 1 :name "Ann" :dept :eng :city "Oslo" :level 3}
   {:db/id 2 :name "Bob" :dept :eng :city "Rome" :level 5 :boss 1}
   {:db/id 3 :name "Cy" :dept :ops :city "Oslo" :level 5 :boss 1}
   {:db/id 4 :name "Di" :dept :sales :city "Lima" :level 1 :boss 3}
   {:db/id 5 :name "Ed" :dept :sales :city "Rome" :level 3 :boss 3}
   [:db/add 1 :tags :a] [:db/add 1 :tags :b] [:db/add 2 :tags :b] [:db/add 4 :tags :c]])

(def ^:private db (d/db-with (d/empty-db schema) people))

(defn- message [f]
  (try (f) nil (catch :default error (ex-message error))))

(def ^:private eng-or-top
  '[:find ?e :where (or [?e :dept :eng] [?e :level 5])])

(deftest a-match-needs-one-branch
  (is (= #{[1] [2] [3]} (d/q eng-or-top db)))
  (is (= #{["Ann"] ["Bob"] ["Cy"]}
         (d/q '[:find ?name :where (or [?e :dept :eng] [?e :level 5]) [?e :name ?name]] db)))
  (is (= #{["Ann"] ["Bob"] ["Cy"]}
         (d/q '[:find ?name :where [?e :name ?name] (or [?e :dept :eng] [?e :level 5])] db)))
  (testing "one branch, and three"
    (is (= #{[1] [2]} (d/q '[:find ?e :where (or [?e :dept :eng])] db)))
    (is (= #{[1] [2] [3] [4]}
           (d/q '[:find ?e :where (or [?e :dept :eng] [?e :level 5] [?e :city "Lima"])] db))))
  (testing "a branch of several clauses"
    (is (= #{[2] [3]}
           (d/q '[:find ?e :where (or [?e :dept :ops] (and [?e :dept :eng] [?e :level 5]))] db)))
    (is (= #{[2]} (d/q '[:find ?e :where (or (and [?e :dept :eng] [?e :level 5]))] db))))
  (testing "branches that bind a new variable"
    (is (= #{[1 2] [1 3] [3 4] [3 5] [2 1] [3 1] [4 3] [5 3]}
           (d/q '[:find ?a ?b :where (or [?a :boss ?b] [?b :boss ?a])] db)))
    (is (= #{["Ann" :eng] ["Ann" :a] ["Ann" :b]}
           (d/q '[:find ?name ?x :where [?e :name ?name] [?e :level 3] [?e :city "Oslo"]
                  (or [?e :dept ?x] [?e :tags ?x])]
                db))))
  (testing "a branch may leave out a variable that is already bound"
    (is (= #{[2 5] [3 5] [4 1]}
           (d/q '[:find ?e ?l :where [?e :level ?l] (or [(> ?l 4)] [?e :city "Lima"])] db))))
  (testing "two ors"
    (is (= #{[2] [3]}
           (d/q '[:find ?e :where (or [?e :dept :eng] [?e :dept :ops])
                  (or [?e :level 5] [?e :city "Lima"])]
                db)))))

(deftest every-kind-of-clause-can-be-a-branch
  (testing "a predicate and a text predicate"
    (is (= #{["Bob"] ["Cy"] ["Di"]}
           (d/q '[:find ?name :where [?e :level ?l] [?e :name ?name]
                  (or [(> ?l 4)] [(starts-with? ?name "D")])]
                db))))
  (testing "an arithmetic expression"
    (is (= #{[1 4] [1 6]}
           (d/q '[:find ?e ?x :where [?e :dept :eng] [?e :level 3] [?e :level ?l]
                  (or [(+ ?l 1) ?x] [(* ?l 2) ?x])]
                db))))
  (testing "a negated pattern"
    (is (= #{[1] [4]}
           (d/q '[:find ?e :where [?e :name _] (or (not [?e :boss _]) [?e :level 1])] db))))
  (testing "a view clause"
    (let [db (d/materialise db :top '[:find ?e :where [?e :level 5]])]
      (is (= #{[1] [2] [3]}
             (d/q '[:find ?e :where [?e :name _] (or [(:view :top) ?e] [?e :city "Oslo"])] db)))))
  (testing "an or inside a branch"
    (is (= #{[1] [3] [4]}
           (d/q '[:find ?e :where [?e :level ?l]
                  (or [?e :dept :ops]
                      (and [(< ?l 4)] (or [(< ?l 2)] (and [(= ?l 3)] [?e :city "Oslo"]))))]
                db))))
  (testing "an input in a branch"
    (is (= #{[1] [2] [4]}
           (d/q '[:find ?e :in $ ?dept [?city ...] :where (or [?e :dept ?dept] [?e :city ?city])]
                db :eng ["Lima" "Bergen"])))))

(deftest a-binding-that-two-branches-accept-passes-once
  ;; Bob is in engineering and at level 5.
  (is (= #{[3]} (d/q '[:find (count ?e) :where (or [?e :dept :eng] [?e :level 5])] db)))
  (is (= #{[13]} (d/q '[:find (sum ?l) :with ?e
                        :where [?e :level ?l] (or [?e :dept :eng] [?e :level 5])]
                      db)))
  (is (= #{[:eng 2] [:ops 1]}
         (d/q '[:find ?d (count ?e) :where [?e :dept ?d] (or [?e :dept :eng] [?e :level 5])] db)))
  (is (= #{[1]} (d/q '[:find (count ?e) :where (or [?e :dept :ops] [?e :dept :ops] [?e :level 9])]
                     db)))
  (let [q '[:find (count ?e) (sum ?l) (avg ?l) (min ?l) (max ?l)
            :where [?e :level ?l] (or [?e :dept :eng] [?e :level 5] [?e :city "Rome"])]
        with-view (d/materialise db :v q)]
    ;; Ann 3, Bob 5, Cy 5 and Ed 3.
    (is (= #{[4 16 4 3 5]} (d/q q db) (d/view with-view :v)))))

(deftest or-join-shares-only-the-listed-variables
  (let [q '[:find ?name
            :where [?e :name ?name]
            (or-join [?e] [?e :tags :c] (and [?e :boss ?b] [?b :dept :eng]))]]
    (is (= #{["Bob"] ["Cy"] ["Di"]} (d/q q db))))
  (testing "a branch variable is not the variable of that name outside"
    ;; Outside, ?x is a level. Inside, it is a boss, and all four have one in Oslo.
    (is (= #{[2 5] [3 5] [4 1] [5 3]}
           (d/q '[:find ?e ?x :where [?e :level ?x]
                  (or-join [?e] (and [?e :boss ?x] [?x :city "Oslo"]))]
                db)))
    ;; In a plain or it is the same variable: only Ed's level is also his boss.
    (is (= #{[5 3]}
           (d/q '[:find ?e ?x :where [?e :level ?x]
                  (or [?e :dept :legal] (and [?e :boss ?x] [?x :city "Oslo"]))]
                db))))
  (testing "a listed variable can be new"
    (is (= #{[1 :eng] [2 :eng] [3 :ops] [3 "Oslo"] [1 "Oslo"]}
           (d/q '[:find ?e ?x :where
                  (or-join [?e ?x]
                           [?e :dept ?x]
                           (and [?e :tags ?x] [?e :level ?l] [(< ?l 2)])
                           (and [?e :city ?x] [(= ?x "Oslo")]))
                  (not [?e :dept :sales])]
                db)))
    (is (= #{[1 :eng] [2 :eng] [3 "Oslo"] [1 "Oslo"] [4 :c]}
           (d/q '[:find ?e ?x :where
                  (or-join [?e ?x]
                           (and [?e :dept ?x] [(= ?x :eng)])
                           (and [?e :tags ?x] [?e :level ?l] [(< ?l 2)])
                           (and [?e :city ?x] [(= ?x "Oslo")]))]
                db))))
  (testing "a listed variable that is bound need not be in every branch"
    (is (= #{[2 5] [3 5] [4 1]}
           (d/q '[:find ?e ?l :where [?e :level ?l]
                  (or-join [?e ?l] [(> ?l 4)] [?e :city "Lima"])]
                db))))
  (testing "several witnesses count once"
    ;; Ann has two reports and Cy has two.
    (is (= #{[2]} (d/q '[:find (count ?e) :where [?e :name _] (or-join [?e] [?r :boss ?e])] db)))
    (is (= #{[8]} (d/q '[:find (sum ?l) :with ?e
                         :where [?e :level ?l] (or-join [?e] [?r :boss ?e])]
                       db))))
  (testing "nested, with the same local name at both depths"
    (is (= #{[4] [5]}
           (d/q '[:find ?e :where [?e :name _]
                  (or-join [?e] (and [?e :boss ?b] (or-join [?b] (and [?b :boss ?b2] [?b2 :level 3]))))]
                db)))
    (is (= #{[4] [5]}
           (d/q '[:find ?e :where [?e :name _]
                  (or-join [?e] (and [?e :boss ?b] (or-join [?b] (and [?b :boss ?e] [?e :level 3]))))]
                db)))))

(deftest clauses-that-are-refused
  (doseq [[expected q]
          [["Every branch of or must bind the same variables"
            '[:find ?e :where (or [?e :dept :eng] [?e :boss ?b])]]
           ["Every branch of or must bind the same variables"
            '[:find ?e :where [?e :name _] (or [?e :dept :eng] [?e :boss ?b])]]
           ["Every branch of or must bind the same variables"
            '[:find ?e :where (or [?e :dept :eng] [?x :level 5])]]
           ["Every branch of or must bind the same variables"
            '[:find ?e :where (or [?e :dept :eng] (and [?e :boss ?b] [?b :level 5]))]]
           ["Expected at least one branch" '[:find ?e :where [?e :name _] (or)]]
           ["Expected at least one branch" '[:find ?e :where [?e :name _] (or-join [?e])]]
           ["Expected (and clause …)" '[:find ?e :where (or [?e :dept :eng] (and))]]
           ["An (and …) group is only a branch of or"
            '[:find ?e :where (and [?e :dept :eng] [?e :level 5])]]
           ["An (and …) group is only a branch of or"
            '[:find ?e :where (or [?e :dept :eng] (and [?e :level 5] (and [?e :city "Oslo"])))]]
           ;; A vector that lists nothing shares nothing, so ?e is the branch's own.
           ["Invalid :find term or unbound variable"
            '[:find ?e :where (or-join [] [?e :dept :eng])]]
           ["Expected (or-join [?variable …] branch …)"
            '[:find ?e :where [?e :name _] (or-join () [?e :dept :eng])]]
           ["Expected at least one branch" '[:find ?e :where [?e :name _] (or-join [])]]
           ["Expected (or-join [?variable …] branch …)"
            '[:find ?e :where (or-join ?e [?e :dept :eng])]]
           ["Expected (or-join [?variable …] branch …)"
            '[:find ?e :where (or-join [?e ?e] [?e :dept :eng])]]
           ["Expected (or-join [?variable …] branch …)"
            '[:find ?e :where [?e :level ?l] (or-join [[?l] ?e] [?e :dept :eng])]]
           ["Expected (or-join [?variable …] branch …)"
            '[:find ?e :where (or-join [?e _] [?e :dept :eng])]]
           ["Every branch of or-join must bind each listed variable that is not yet bound"
            '[:find ?e ?b :where (or-join [?e ?b] [?e :dept :eng] [?e :boss ?b])]]
           ["Every branch of or-join must bind each listed variable that is not yet bound"
            '[:find ?e :where (or-join [?e] [?x :dept :eng])]]
           ["Invalid :find term or unbound variable"
            '[:find ?e ?b :where (or-join [?e] [?e :boss ?b])]]
           ["Expected a binary predicate or an arithmetic expression with a fresh output"
            '[:find ?e :where (or [?e :dept :eng] [(> ?l 3)])]]
           ["A branch of or-join uses ?l from outside it. List a variable in the vector of the or-join to use its value in a branch"
            '[:find ?e :where [?e :level ?l] (or-join [?e] [(> ?l 3)])]]
           ["A branch of or-join uses ?l from outside it. List a variable in the vector of the or-join to use its value in a branch"
            '[:find ?e :where [?e :level ?l] (or-join [?e] [?e :dept :eng] (and [?e :name _] (not [?e :level ?l])))]]
           ;; A name from outside that the branch binds for itself is a new variable.
           [nil '[:find ?e :where [?e :level ?l] (or-join [?e] [?e :boss ?l])]]
           ;; The hint is only for a branch that the listing would repair.
           ["Expected [entity known-attribute value]"
            '[:find ?e :where [?e :level ?l] (or-join [?e] (and [?e :absent ?l] [(> ?l 3)]))]]
           ["Negation requires bound variables or wildcards. Nil is not a fact."
            '[:find ?e :where (or [?e :dept :eng] (not [?e :level 5]))]]
           ["Expected [entity known-attribute value]"
            '[:find ?e :where (or [?e :dept :eng] [?e :absent 5])]]
           ["Expected a fact pattern"
            '[:find ?e :where (or [?e :dept :eng] (not-join [?e] [?e :level 5]))]]
           ["Expected a fact pattern"
            '[:find ?e :where [?e :name _] (or [?e :dept :eng] (not [?e :level 5] [?e :city "x"]))]]
           ["Unknown view or invalid tuple width"
            '[:find ?e :where (or [?e :dept :eng] [(:view :nowhere) ?e])]]]]
    (is (= expected (message #(d/q q db))) (pr-str q))
    (is (= expected (message #(d/materialise db :v q))) (pr-str q))))

(deftest an-input-inside-or-join-must-be-listed
  (let [hidden '[:find ?e :in $ ?least :where (or-join [?e] (and [?e :level ?l] [(> ?l ?least)]))]
        listed '[:find ?e :in $ ?least :where (or-join [?e ?least] (and [?e :level ?l] [(> ?l ?least)]))]
        expected "A branch of or-join uses ?least from outside it. List a variable in the vector of the or-join to use its value in a branch"]
    (is (= expected (message #(d/q hidden db 3))))
    (is (= expected (message #(d/materialise db :v hidden 3))))
    (is (= #{[2] [3]} (d/q listed db 3) (d/view (d/materialise db :v listed 3) :v)))))

(deftest or-join-leaves-a-symbol-inside-a-constant-alone
  ;; The vector [?x 1] and the list (?y 2) are stored values. Only a variable
  ;; in a position of a pattern or of an expression is renamed for its branch.
  (let [db (d/db-with (d/empty-db {:name {:type :string} :data {:type :any}})
                      [{:db/id 1 :name "a" :data ['?x 1]} {:db/id 2 :name "b" :data (list '?y 2)}
                       {:db/id 3 :name "c" :data [1 2]}])
        views [[:bare '[:find ?e :where [?e :data [?x 1]]]]
               [:plain '[:find ?e :where (or [?e :data [?x 1]])]]
               [:joined '[:find ?e :where (or-join [?e] [?e :data [?x 1]])]]
               [:listed '[:find ?e :where (or-join [?e] [?e :data (?y 2)])]]
               [:negated '[:find ?e :where [?e :name _]
                           (or-join [?e] (and [?e :name _] (not [?e :data [?x 1]])))]]
               [:compared '[:find ?e :where (or-join [?e] (and [?e :data ?x] [(= ?x [?x 1])]))]]
               [:nested '[:find ?e :where (or-join [?e] (or-join [?e] [?e :data [?x 1]]) [?e :data (?y 2)])]]]
        start (m/register db views)]
    (doseq [k [:bare :plain :joined :compared]]
      (is (= #{[1]} (d/view start k)) (str k)))
    (is (= #{[2]} (d/view start :listed)))
    (is (= #{[2] [3]} (d/view start :negated)))
    (is (= #{[1] [2]} (d/view start :nested)))
    (doseq [[k q] views]
      (is (= (d/q q db) (d/view start k)) (str k)))
    (m/follow start views [[[:db/add 3 :data ['?x 1]]]
                           [[:db/retract 1 :data ['?x 1]]]
                           [[:db/add 1 :data (list '?y 2)]]
                           [{:db/id 4 :name "d" :data ['?x 2]}]
                           [[:db/add 2 :data ['?x 1]]]])))

(deftest or-join-keeps-one-binding-for-each-outer-binding
  ;; Everyone who qualifies has many witnesses for each or-join: 12 reports
  ;; or 40 admirers. A fresh query sends one binding on from each step, as
  ;; a view's weights do. Six such steps in a row would otherwise carry the
  ;; product of the witnesses, more than a hundred million for each person.
  (let [n 60
        db (d/db-with (d/empty-db {:name {:type :string} :level {:type :int} :boss {:type :ref}
                                   :friend {:type :ref :many? true}})
                      (vec (for [e (range 1 (inc n))]
                             {:db/id e :name (str "n" e) :level (mod e 4) :boss (inc (mod e 5))
                              :friend (mapv #(inc (mod (+ e %) 6)) (range 4))})))
        witnessed '[(or-join [?e] [?r :boss ?e]) (or-join [?e] [?f :friend ?e])
                    (or-join [?e] [?g :boss ?e]) (or-join [?e] [?h :friend ?e])
                    (or-join [?e] [?i :boss ?e]) (or-join [?e] [?j :friend ?e])]
        views [[:count (into '[:find (count ?e) :where [?e :name _]] witnessed)]
               [:sum (into '[:find (sum ?l) (count ?e) :where [?e :level ?l]] witnessed)]
               [:rows (-> '[:find ?e ?l :where [?e :level ?l]] (into witnessed) (conj '(not [?e :level 2])))]
               [:shared '[:find ?e ?b :where [?e :level 1]
                          (or-join [?e ?b] (and [?e :boss ?b] [?x :boss ?b]) (and [?e :friend ?b] [?y :friend ?b]))
                          (or-join [?b] [?z :friend ?b])]]]
        start (m/register db views)]
    (is (= #{[5]} (d/q (second (views 0)) db) (d/view start :count)))
    (is (= #{[7 5]} (d/q (second (views 1)) db) (d/view start :sum)))
    (is (= #{[1 1] [3 3] [4 0] [5 1]} (d/q (second (views 2)) db) (d/view start :rows)))
    (is (= (d/q (second (views 3)) db) (d/view start :shared)))
    (is (seq (d/view start :shared)))
    (m/follow start views [[[:db/add 7 :boss 9]] [[:db/add 8 :friend 9]] [[:db/add 2 :level 3]]
                           [[:db/retract 8 :friend 9]] [{:db/id 61 :name "new" :level 1 :boss 9 :friend [9 1]}]
                           [[:db/add 9 :level 2]] [[:db/add 7 :boss 3]]])))

(deftest variables-of-one-name-in-two-namespaces-are-two-variables
  ;; As in a plain query, so among the variables that an or-join or a rule
  ;; keeps to itself.
  (let [db (d/db-with (d/empty-db {:a {:type :int} :b {:type :int}}) [{:db/id 1 :a 10 :b 20}])
        joined '[:find ?e :where (or-join [?e] (and [?e :a ns1/?x] [?e :b ns2/?x]))]
        ruled '[:find ?e :in $ % :where (r ?e)]
        rules '[[(r ?e) [?e :a ns1/?x] [?e :b ns2/?x]]]]
    (is (= #{[1]} (d/q '[:find ?e :where [?e :a ns1/?x] [?e :b ns2/?x]] db)))
    (is (= #{[1]} (d/q joined db) (d/view (d/materialise db :v joined) :v)))
    (is (= #{[1]} (d/q ruled db rules) (d/view (d/materialise db :v ruled rules) :v)))
    (is (= #{} (d/q '[:find ?e :where (or-join [?e] (and [?e :a ns1/?x] [?e :b ns1/?x]))] db)))))

(deftest a-variable-with-an-at-sign-in-its-name-is-refused
  ;; No reader produces such a name. An or-join and a rule give one to each
  ;; variable that they keep to themselves, and a variable that a program
  ;; named the same would meet it.
  (let [refused #(str "A variable cannot be named " % ", since @ marks the names that a rule and an"
                      " or-join give the variables they keep to themselves")
        local (symbol "?x@1")
        of-rule (symbol "ns" "?x@r1")
        ruled '[:find ?e :in $ % :where (r ?e)]
        beside [:find '?e :where ['?e :level local] '(or-join [?e] (and [?e :boss ?b] [?b :level ?x]))]]
    (is (= (refused local) (message #(d/q beside db)) (message #(d/materialise db :v beside))))
    (is (= (refused local) (message #(d/q [:find '?e :in '$ local :where ['?e :level local]] db 5))))
    (is (= (refused of-rule) (message #(d/q [:find of-rule :where ['?e :level of-rule]] db))))
    (is (= (refused of-rule)
           (message (fn [] (d/q ruled db [['(r ?e) ['?e :level of-rule]]])))))))

(deftest a-branch-checks-its-operands-when-a-match-reaches-it
  (is (= "Expected numeric operands"
         (message #(d/q '[:find ?e :where [?e :name ?n] (or [?e :dept :legal] [(> ?n 3)])] db))))
  ;; No match reaches the second branch's test here, so nothing is thrown.
  (is (= #{} (d/q '[:find ?e :where [?e :city "Pisa"] [?e :name ?n]
                    (or [?e :dept :legal] [(> ?n 3)])]
                  db))))

(deftest a-computed-or-of-many-branches
  ;; A lazy sequence is copied before it is kept, and the copy is bounded.
  (let [levels (fn [xs] (map (fn [level] ['?e :level level]) xs))
        query (fn [branches] (vec (concat '[:find ?e :where] [(concat ['or] branches)])))
        q (query (levels [1 3 5 7 9 11]))]
    (is (= #{[1] [2] [3] [4] [5]} (d/q q db)))
    (is (= #{[1] [2] [3] [4] [5]} (d/view (d/materialise db :v q) :v)))
    (is (= #{[1] [2] [3] [4] [5]} (d/q (query (levels (range 1000))) db)))
    (is (= "Invalid computed query form" (message #(d/q (query (levels (range 2000))) db))))
    (is (= "Invalid computed query form" (message #(d/q (query (levels (range))) db))))))

(deftest a-row-stays-until-its-last-branch-lets-go
  (let [start (d/materialise db :v eng-or-top)
        step (fn [db tx] (let [report (d/with db tx)]
                           [(:db-after report) (get-in report [:view-changes :v] {})]))
        ;; Bob holds through both branches.
        [db1 c1] (step start [[:db/add 2 :dept :ops]])
        [db2 c2] (step db1 [[:db/add 2 :level 4]])
        [db3 c3] (step db2 [[:db/add 2 :level 5] [:db/add 2 :dept :eng]])
        [db4 c4] (step db3 [[:db/add 2 :level 1] [:db/add 2 :dept :sales]])
        [db5 c5] (step db4 [[:db/add 4 :dept :eng] [:db/add 4 :level 5]])
        [db6 c6] (step db5 [[:db/retractEntity 4]])]
    (is (= #{[1] [2] [3]} (d/view start :v)))
    (is (= {} c1) "one branch still holds")
    (is (= #{[1] [2] [3]} (d/view db1 :v)))
    (is (= {[2] -1} c2) "the last branch went")
    (is (= {[2] 1} c3) "two branches arrive in one transaction, and the row enters once")
    (is (= {[2] -1} c4) "two branches leave in one transaction, and the row leaves once")
    (is (= {[4] 1} c5))
    (is (= {[4] -1} c6))
    (is (= #{[1] [3]} (d/view db6 :v) (d/q eng-or-top db6)))
    (is (identical? (d/view start :v) (d/view db1 :v)) "an unchanged result keeps its identity")))

(deftest a-count-over-an-or-is-maintained
  (let [q '[:find (count ?e) (sum ?l) :where [?e :level ?l] (or [?e :dept :eng] [?e :level 5])]
        start (d/materialise db :v q)
        views [[:v q]]]
    (is (= #{[3 13]} (d/view start :v)))
    (let [end (m/follow start views
                        [[[:db/add 2 :dept :ops]]
                         [[:db/add 2 :level 4]]
                         [[:db/add 4 :dept :eng] [:db/add 4 :level 5]]
                         [[:db/add 1 :level 5]]
                         [[:db/retractEntity 3] [:db/retractEntity 1]]
                         [[:db/retractEntity 4]]])]
      (is (= #{} (d/view end :v))))))

(def ^:private views
  [[:top '[:find ?e :where [?e :level 5]]]
   [:either eng-or-top]
   [:named '[:find ?name :where (or [?e :dept :eng] [?e :level 5]) [?e :name ?name]]]
   [:after '[:find ?name :where [?e :name ?name] (or [?e :dept :eng] [?e :level 5])]]
   [:groups '[:find ?e :where (or [?e :dept :ops] (and [?e :dept :eng] [?e :level 5]))]]
   [:linked '[:find ?a ?b :where (or [?a :boss ?b] [?b :boss ?a])]]
   [:values '[:find ?e ?x :where [?e :level 3] (or [?e :dept ?x] [?e :tags ?x])]]
   [:tests '[:find ?name :where [?e :level ?l] [?e :name ?name]
             (or [(> ?l 4)] [(starts-with? ?name "D")])]]
   [:sums '[:find ?e ?x :where [?e :dept :eng] [?e :level ?l] (or [(+ ?l 1) ?x] [(* ?l 2) ?x])]]
   [:lone '[:find ?e :where [?e :name _] (or (not [?e :boss _]) [?e :level 1])]]
   [:via-view '[:find ?e :where [?e :name _] (or [(:view :top) ?e] [?e :city "Oslo"])]]
   [:nested '[:find ?e :where [?e :level ?l]
              (or [?e :dept :ops]
                  (and [(< ?l 4)] (or [(< ?l 2)] (and [(= ?l 3)] [?e :city "Oslo"]))))]]
   [:given '[:find ?e :in $ ?dept [?city ...] :where (or [?e :dept ?dept] [?e :city ?city])]
    :eng ["Lima" "Bergen"]]
   [:twice '[:find ?e :where (or [?e :dept :eng] [?e :dept :ops])
             (or [?e :level 5] [?e :city "Lima"])]]
   [:tally '[:find ?d (count ?e) (sum ?l) (max ?l)
             :where [?e :dept ?d] [?e :level ?l] (or [?e :dept :eng] [?e :level 5] [?e :tags :c])]]
   [:managed '[:find ?name :where [?e :name ?name]
               (or-join [?e] [?e :tags :c] (and [?e :boss ?b] [?b :dept :eng]))]]
   [:bosses '[:find (count ?e) :where [?e :name _] (or-join [?e] [?r :boss ?e])]]
   [:skip '[:find ?e :where [?e :name _]
            (or-join [?e] (and [?e :boss ?b] (or-join [?b] (and [?b :boss ?b2] [?b2 :level 3]))))]]
   [:new '[:find ?e ?x :where
           (or-join [?e ?x] [?e :dept ?x] (and [?e :tags ?x] [?e :level ?l] [(< ?l 2)]))
           (not [?e :dept :sales])]]
   [:seed-only '[:find ?x :in $ ?x :where (or [(> ?x 1)] [(< ?x 0)])] 5]
   [:dept-or-boss '[:find ?e ?d :in $ [?d ...]
                    :where (or-join [?e ?d] [?e :dept ?d] (and [?e :boss ?b] [?b :dept ?d]))]
    [:eng :ops]]
   [:empty-depts '[:find ?d :in $ [?d ...] :where (or [1 :name _] [2 :name _]) (not [_ :dept ?d])]
    [:eng :ops :hr]]
   [:same-place '[:find ?e ?f :where [?e :city ?c] (or [?f :city ?c] [?f :name ?c])]]
   [:any-tag '[:find ?d :where [?e :dept ?d] (or [?e :level 5] [?e :tags _])]]
   [:scanned '[:find ?e :where [?e :level ?l] [(> ?l 2)] (or [?e :dept :eng] [?e :city "Rome"])]]
   [:pair '[:find ?e :in $ [?dept ?level] :where (or [?e :dept ?dept] [?e :level ?level])] [:ops 1]]
   ;; Views that read views that hold an or.
   [:either-names '[:find ?name :where [(:view :either) ?e] [?e :name ?name]]]
   [:either-or-lone '[:find ?e :where (or [(:view :lone) ?e] [(:view :twice) ?e])]]
   [:tally-total '[:find (sum ?n) :where [(:view :tally) ?d ?n _ _]]]])

(def ^:private edits
  [[[:db/add 2 :dept :ops]]
   [[:db/add 2 :level 4]]
   [[:db/add 2 :level 5] [:db/add 2 :dept :eng]]
   [[:db/add 4 :dept :eng] [:db/add 1 :city "Lima"]]
   [[:db/add 4 :tags :a] [:db/retract 4 :tags :c] [:db/add 5 :tags :c]]
   [[:db/add 4 :boss 2] [:db/retract 2 :boss 1]]
   [{:db/id 6 :name "Dov" :dept :ops :city "Oslo" :level 3 :boss 5}]
   [[:db/add 5 :boss 6]]
   [[:db/retractEntity 3]]
   [[:db/add 1 :level 5] [:db/add 1 :dept :sales] [:db/add 6 :level 1]]
   [[:db/retract 1 :tags :a] [:db/retract 1 :tags :b] [:db/add 6 :tags :c]]
   [[:db/retractEntity 1] [:db/retractEntity 2]]
   [[:db/retractEntity 4] [:db/retractEntity 5] [:db/retractEntity 6]]
   [{:db/id 2 :name "Bob" :dept :eng :city "Rome" :level 5}]])

(deftest views-with-or-follow-every-transaction
  (let [start (m/register db views)]
    (doseq [[k query & inputs] views]
      (is (= (apply d/q query start inputs) (d/view start k)) (str k)))
    (let [end (m/follow start views edits)]
      (is (= #{[2]} (d/view end :either)))
      (testing "a snapshot rebuilds each view"
        (let [back (d/restore (d/snapshot end))]
          (doseq [[k] views]
            (is (= (d/view end k) (d/view back k)) (str k)))
          (is (= (d/view (d/db-with end [[:db/add 9 :level 5] [:db/add 9 :name "Io"]]) :either-names)
                 (d/view (d/db-with back [[:db/add 9 :level 5] [:db/add 9 :name "Io"]]) :either-names)
                 #{["Bob"] ["Io"]}))))
      (testing "a view that another reads cannot be dropped first"
        (is (some? (message #(d/drop-view end :either))))
        (is (= #{[2]} (d/view (d/drop-view end :either-names) :either)))))))

(deftest dropping-a-view-with-an-or-releases-its-arrangements
  ;; Each branch looks a value up in an attribute that has no reverse index.
  (let [q '[:find ?e ?f :where [?e :city ?c] (or [?f :city ?c] [?f :name ?c])]
        with-view (d/materialise db :v q)
        other (d/materialise with-view :w '[:find ?e :in $ ?c :where [?e :city ?c]] "Oslo")]
    (is (= #{:city :name} (set (keys (:arrangements with-view)))))
    (is (= [:arranged :arranged]
           (mapv #(:access (first %)) (:branches (second (:steps (d/explain with-view :v)))))))
    (is (= {} (:arrangements (d/drop-view with-view :v))))
    (is (= #{:city} (set (keys (:arrangements (d/drop-view other :v))))))
    (is (= #{[1] [3]} (d/view (d/db-with (d/drop-view other :v) [[:db/add 2 :city "Oslo"]
                                                                [:db/add 2 :city "Rome"]])
                              :w)))))

(deftest a-derived-attribute-from-an-or
  (let [db (d/derive db :flagged {:type :boolean}
                     '[:find ?e ?yes :in $ ?yes :where (or [?e :dept :eng] [?e :level 5])] true)
        q '[:find ?name :where [?e :flagged true] [?e :name ?name]]
        later (d/db-with db [[:db/add 2 :dept :ops] [:db/add 3 :level 4] [:db/add 5 :level 5]])]
    (is (= #{["Ann"] ["Bob"] ["Cy"]} (d/q q db)))
    (is (= #{["Ann"] ["Bob"] ["Ed"]} (d/q q later)))
    (is (= {:flagged {[3 true] -1 [5 true] 1}}
           (select-keys (:changes (d/with db [[:db/add 2 :dept :ops] [:db/add 3 :level 4]
                                              [:db/add 5 :level 5]]))
                        [:flagged])))))

(deftest explain-describes-each-branch
  (let [db (d/materialise db :v '[:find ?e :where [?e :level ?l]
                                  (or [?e :dept :eng] (and [?e :city "Oslo"] [(> ?l 4)]))])
        {:keys [dependencies steps]} (d/explain db :v)]
    (is (= #{:level :dept :city} dependencies))
    (is (= [:pattern :or] (mapv :kind steps)))
    (is (= {:kind :or :retain '[?e]
            :branches
            [[{:kind :pattern :source :dept :cols [0 1] :negative? false :access :exact :left-keys 5}]
             [{:kind :pattern :source :city :cols [0 1] :negative? false :access :exact :left-keys 5}
              {:kind :expression :expr '(> ?l 4) :left-keys 0}]]}
           (steps 1)))
    (is (= #{[1] [2] [3]} (d/view db :v)))))

(defn- expand
  "Every way of choosing one branch from each or, as a list of clause lists."
  [clauses]
  (reduce (fn [paths clause]
            (if (and (seq? clause) (#{'or 'or-join} (first clause)))
              (for [path paths
                    ;; The variables of each or-join here have names of their own.
                    branch (if (= 'or (first clause)) (rest clause) (drop 2 clause))
                    tail (expand (if (and (seq? branch) (= 'and (first branch))) (rest branch) [branch]))]
                (into path tail))
              (map #(conj % clause) paths)))
          [[]] clauses))

(deftest an-or-is-the-union-of-its-branches
  ;; A query with no aggregate equals the union of the queries that take
  ;; one branch from each or. Those have no or, so they are an independent answer.
  (let [queries
        ['[:find ?e :where (or [?e :dept :eng] [?e :level 5])]
         '[:find ?e ?name :where [?e :name ?name] (or [?e :dept :eng] [?e :level 5] [?e :tags :a])]
         '[:find ?a ?b :where (or [?a :boss ?b] (and [?b :boss ?a] [?a :level 5]))]
         '[:find ?e ?x :where [?e :level ?l] (or [?e :dept ?x] [?e :tags ?x]) (or [(> ?l 2)] [?e :dept :ops])]
         '[:find ?e :where [?e :name _]
           (or-join [?e] (not [?e :boss _]) (and [?e :boss ?b] [?b :dept :eng]) [?e :level 0])]
         '[:find ?e ?n :where [?e :level ?n]
           (or-join [?e ?n] (and [?r :boss ?e] [?r :level ?n]) (and [?e :boss ?up] [?up :level ?m] [(< ?m ?n)]))]
         '[:find ?e ?b :where [?e :boss ?b] (or [?b :level 5] (and [?b :dept :eng] (or [?e :tags :a] [?e :level 3])))]
         '[:find ?d ?t :where [?e :dept ?d] [?f :dept ?d] (or [?e :boss ?f] [?f :boss ?e]) [?f :tags ?t]]]
        depts [:eng :ops :sales]
        state (volatile! 11)
        roll (fn [n] (mod (vswap! state #(mod (+ (* % 1103515245) 12345) 2147483648)) n))
        pick (fn [xs] (nth xs (roll (count xs))))
        named (map-indexed (fn [i q] [(keyword (str "q" i)) q]) queries)
        flat (fn [q] (let [[head where] (split-with #(not= :where %) q)]
                       (map #(vec (concat head [:where] %)) (expand (rest where)))))
        start (m/register (d/empty-db schema) named)]
    (reduce
     (fn [db i]
       (let [e (inc (roll 10))
             tx (case (roll 7)
                  0 [[:db/retractEntity e]]
                  1 [[:db/add e :dept (pick depts)]]
                  2 [[:db/add e :level (roll 6)]]
                  3 [[:db/add e :boss (inc (roll 10))]]
                  4 [[(pick [:db/add :db/retract]) e :tags (pick [:a :b :c])]]
                  5 [[:db/retract e :boss (inc (roll 10))] [:db/add (inc (roll 10)) :level 5]]
                  [{:db/id e :name (str "p" e) :dept (pick depts) :level (roll 6)}])
             after (m/follow db named [tx])]
         (doseq [[k q] named]
           (is (= (apply set/union #{} (map #(d/q % after) (flat q))) (d/view after k))
               (str i " " k)))
         after))
     start (range 400))))

;; An or-join whose vector lists nothing shares no variable with the rest
;; of the query. It is a test that some branch matches: every binding that
;; reaches it passes once, or none does.

(defn- holds? [db query]
  (boolean (seq (d/q query db))))

(defn- fact? [db e a v]
  (boolean (seq (d/q [:find '?x :in '$ '?e '?v :where ['?e a '?x] '[(= ?x ?v)]] db e v))))

(def ^:private names '[:find ?n :where [?p :name ?n]])
(def ^:private in-dept '[:find ?p :in $ ?d :where [?p :name _] [?p :dept ?d]])

(def ^:private tests-of-a-fact
  ;; A name, a query, and what the query gives, worked out from queries
  ;; that hold no or-join.
  [[:after '[:find ?n :where [?p :name ?n] (or-join [] [5 :tags :c] (and [5 :level ?l] [(> ?l 4)]))]
    (fn [db] (if (or (fact? db 5 :tags :c) (holds? db '[:find ?l :where [5 :level ?l] [(> ?l 4)]]))
               (d/q names db)
               #{}))]
   [:before '[:find ?n :where (or-join [] [2 :tags :c] (and [2 :level ?l] [(>= ?l 5)])) [?p :name ?n]]
    (fn [db] (if (or (fact? db 2 :tags :c) (holds? db '[:find ?l :where [2 :level ?l] [(>= ?l 5)]]))
               (d/q names db)
               #{}))]
   ;; A branch whose own variables many facts match lets each row through once.
   [:once '[:find (count ?p) (sum ?l) :where [?p :level ?l] (or-join [] [?x :tags :c] [?x :boss 3])]
    (fn [db] (if (or (holds? db '[:find ?x :where [?x :tags :c]]) (holds? db '[:find ?x :where [?x :boss 3]]))
               (d/q '[:find (count ?p) (sum ?l) :where [?p :level ?l]] db)
               #{}))]
   [:two '[:find ?p :where [?p :name _] (or-join [] [4 :tags :c] [4 :tags :a])
           (or-join [] [3 :dept :ops] [3 :dept :eng])]
    (fn [db] (if (and (or (fact? db 4 :tags :c) (fact? db 4 :tags :a))
                      (or (fact? db 3 :dept :ops) (fact? db 3 :dept :eng)))
               (d/q '[:find ?p :where [?p :name _]] db)
               #{}))]
   [:one-branch '[:find ?n :where [?p :name ?n] (or-join [] (and [?x :level ?l] [(> ?l 5)]))]
    (fn [db] (if (holds? db '[:find ?x :where [?x :level ?l] [(> ?l 5)]]) (d/q names db) #{}))]
   [:nested '[:find ?n :where [?p :name ?n]
              (or-join [] (and [1 :tags :a] (or-join [] [2 :level 5] [2 :tags :c])) [4 :dept :ops])]
    (fn [db] (if (or (and (fact? db 1 :tags :a) (or (fact? db 2 :level 5) (fact? db 2 :tags :c)))
                     (fact? db 4 :dept :ops))
               (d/q names db)
               #{}))]
   ;; In a branch it decides for that branch alone.
   [:in-or '[:find ?p :where [?p :name _]
             (or (and [?p :dept :eng] (or-join [] [3 :level 5] [3 :tags :a])) [?p :dept :ops])]
    (fn [db] (set/union (d/q in-dept db :ops)
                        (if (or (fact? db 3 :level 5) (fact? db 3 :tags :a)) (d/q in-dept db :eng) #{})))]
   [:in-or-join '[:find ?p :where [?p :name _]
                  (or-join [?p] (and [?p :dept :eng] (or-join [] [?x :boss 1] [?x :tags :b])) [?p :dept :ops])]
    (fn [db] (set/union (d/q in-dept db :ops)
                        (if (or (holds? db '[:find ?x :where [?x :boss 1]])
                                (holds? db '[:find ?x :where [?x :tags :b]]))
                          (d/q in-dept db :eng)
                          #{})))]])

(def ^:private test-edits
  ;; The same 150 transactions on every run, from a small generator.
  (let [state (volatile! 7)
        roll (fn [n] (vswap! state #(mod (* % 48271) 2147483647)) (mod (quot @state 7) n))]
    (vec (for [i (range 150)]
           (let [e (inc (roll 6))
                 f (inc (roll 6))]
             (case (roll 9)
               0 [[:db/add e :level (roll 7)]]
               1 [[:db/add e :tags (nth [:a :b :c] (roll 3))]]
               2 [[:db/retract e :tags (nth [:a :b :c] (roll 3))]]
               3 [[:db/add e :boss f]]
               4 [[:db/add e :dept (nth [:eng :ops :sales] (roll 3))]]
               5 [[:db/retract e :level] [:db/add f :tags :c]]
               6 [[:db/retractEntity e]]
               7 [{:db/id e :name (str "N" i) :dept :eng :level 5} [:db/add f :boss e]]
               8 [[:db/retract e :boss] [:db/retract f :tags :c] [:db/retract f :tags :a]]))))))

(deftest an-or-join-that-lists-nothing-tests-for-a-match
  (testing "every branch fails, or one matches"
    (is (= #{} (d/q '[:find ?n :where [?p :name ?n] (or-join [] [1 :tags :c] [1 :level 9])] db)))
    (is (= (d/q names db) (d/q '[:find ?n :where [?p :name ?n] (or-join [] [1 :tags :c] [1 :level 3])] db)))
    (is (= (d/q names db) (d/q '[:find ?n :where (or-join [] [1 :tags :c] [1 :level 3]) [?p :name ?n]] db))))
  (testing "a binding passes once, however many branches and facts match"
    (is (= #{[5]} (d/q '[:find (count ?p) :where [?p :name _]
                         (or-join [] [1 :tags :a] [1 :tags :b] [?x :level ?l])]
                       db))))
  (testing "a variable in a branch is the branch's own, whatever the query calls its variables"
    ;; ?p outside is each person. ?p inside is anyone in sales.
    (is (= #{[1] [2] [3] [4] [5]} (d/q '[:find ?p :where [?p :name _] (or-join [] [?p :dept :sales])] db)))
    (is (= #{} (d/q '[:find ?p :where [?p :name _] (or-join [] [?p :dept :legal])] db))))
  (testing "fresh and as a view, through every transaction"
    (let [start (m/register db (mapv (fn [[k query]] [k query]) tests-of-a-fact))
          seen (volatile! {})
          end (reduce
               (fn [db tx]
                 (let [report (d/with db tx)
                       after (:db-after report)]
                   (doseq [[k query expected] tests-of-a-fact]
                     (let [now (d/view after k)]
                       (vswap! seen update k (fnil conj #{}) (boolean (seq now)))
                       (is (= (expected after) (d/q query after) now) (str k " after " (pr-str tx)))
                       (is (= (m/difference (d/view db k) now) (get-in report [:view-changes k] {}))
                           (str k " changes after " (pr-str tx)))))
                   after))
               start test-edits)
          back (d/restore (d/snapshot end))]
      ;; Each test passed in some state and failed in another.
      (doseq [k [:after :before :once :two :one-branch :nested]]
        (is (= #{true false} (get @seen k)) (str k)))
      (doseq [[k] tests-of-a-fact]
        (is (= (d/view end k) (d/view back k)) (str k))))))
