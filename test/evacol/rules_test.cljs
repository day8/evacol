(ns evacol.rules-test
  "Datalog rules: a query that calls a rule is the query with the clauses
   of the rule written out, fresh and as a view."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [evacol.core :as d]
            [evacol.facts :as facts]
            [evacol.maintained :as m]
            [evacol.query :as query]))

(def ^:private schema
  {:name  {:type :string}
   :dept  {:type :keyword :index? true}
   :city  {:type :string}
   :level {:type :int}
   :boss  {:type :ref}
   :tags  {:type :keyword :many? true}})

(def ^:private people
  [{:db/id 1 :name "Ann" :dept :eng :city "Oslo" :level 3 :tags [:lead :a]}
   {:db/id 2 :name "Bob" :dept :eng :city "Rome" :level 5 :boss 1 :tags [:a]}
   {:db/id 3 :name "Cy" :dept :ops :city "Oslo" :level 5 :boss 1}
   {:db/id 4 :name "Di" :dept :sales :city "Lima" :level 1 :boss 3 :tags [:flag]}
   {:db/id 5 :name "Ed" :dept :sales :city "Rome" :boss 3 :tags [:lead :flag :b]}
   {:db/id 6 :name "Flo" :dept :ops :city "Lima" :level 2 :boss 2}])

(def ^:private db (d/db-with (d/empty-db schema) people))

(def ^:private rules
  '[[(colleague ?a ?b) [?a :dept ?d] [?b :dept ?d] [(not= ?a ?b)]]
    [(senior ?p) [?p :level ?l] [(>= ?l 5)]]
    [(senior ?p) [?p :tags :lead]]
    [(tagged ?p) [?p :tags ?t]]
    [(has ?p ?tag) [?p :tags ?tag]]
    [(reports ?p ?m) [?p :boss ?m]]
    [(senior-boss ?p ?m) (reports ?p ?m) (senior ?m)]
    [(skip ?p ?top) (reports ?p ?m) (reports ?m ?top)]
    [(near ?a ?b) [?a :city ?c] [?b :city ?c] [(not= ?a ?b)]]
    [(near ?a ?b) (colleague ?a ?b)]
    [(local ?p ?city) [?p :city ?city]]
    [(junior ?p) [(get-else $ ?p :level 0) ?l] [(< ?l 3)]]
    [(unranked ?p) [(missing? $ ?p :level)]]
    [(flagged ?p) [?p :tags :flag]]
    [(led-by-flagged ?p) [?p :boss ?m] [?m :tags :flag]]
    [(elder ?p) (senior ?p)]
    ;; ?m inside the or-join is not listed, so it is the branch's own and
    ;; not the ?m of the head.
    [(backed ?p ?m) [?p :boss ?m] (or-join [?p] [?p :tags :b] (and [?m :boss ?p] [?m :tags :flag]))]
    [(marked ?p) (or-join [?p] [?p :tags :flag] (and [?p :tags ?t] [(= ?t :lead)]))]
    [(marked-pair ?p ?q) (or-join [?p ?q] (and [?p :tags :flag] [?q :boss ?p])
                                  (and [?p :tags ?t] [(= ?t :lead)] [?q :boss ?p]))]
    [(both ?e) (or-join [?e] [?e :tags :flag] [?e :tags :lead]) (or-join [?e] [?e :dept :sales] [?e :dept :ops])]
    [(deep ?e) (or-join [?e] (and [?e :dept :eng] (or-join [?e] [?e :tags :a] [?e :level 5])) [?e :tags :flag])]
    [(vip ?p) (or (senior ?p) [?p :dept :sales])]
    [(managed ?p) (reports ?p _)]
    ;; The or-join lists nothing, so its ?p is not the ?p of the head.
    [(bare ?p) [?p :name _] (or-join [] [?p :dept :eng] (and [?p :level ?l] [(> ?l 5)]))]
    [(own-boss ?m) [?m :boss ?m]]
    [(linked ?a ?b) [?a :boss ?b]]
    [(linked ?a ?b) [?b :boss ?a]]
    ;; The head begins with a vector of the variables that arrive bound.
    [(in-dept-at [?d ?least] ?p) [?p :dept ?d] [?p :level ?l] [(>= ?l ?least)]]])

(defn- chain
  "c0 is one pattern, and each cK calls the rule below it."
  [n]
  (into '[[(c0 ?x) [?x :tags :flag]]]
        (map (fn [i] [(list (symbol (str "c" i)) '?x) (list (symbol (str "c" (dec i))) '?x)]))
        (range 1 (inc n))))

(defn- tower
  "r0 has two definitions, and each rK has two that each call the rule below."
  [k]
  (into '[[(r0 ?x) [?x :tags :flag]] [(r0 ?x) [?x :tags :lead]]]
        (mapcat (fn [i]
                  (let [me (symbol (str "r" i))
                        below (symbol (str "r" (dec i)))]
                    [[(list me '?x) (list below '?x)]
                     [(list me '?x) '[?x :name _] (list below '?x)]])))
        (range 1 (inc k))))

(defn- message [f]
  (try (f) nil (catch :default error (if (instance? ExceptionInfo error) (ex-message error) (str "RAW " error)))))

(deftest a-call-stands-for-the-clauses-of-its-rule
  (testing "one definition"
    (is (= #{[1 2] [2 1] [3 6] [6 3] [4 5] [5 4]}
           (d/q '[:find ?a ?b :in $ % :where (colleague ?a ?b)] db rules))))
  (testing "several definitions: any of them"
    (is (= #{["Ann"] ["Bob"] ["Cy"] ["Ed"]}
           (d/q '[:find ?name :in $ % :where (senior ?p) [?p :name ?name]] db rules)))
    (is (= #{["Ann"] ["Bob"] ["Cy"] ["Ed"]}
           (d/q '[:find ?name :in $ % :where [?p :name ?name] (senior ?p)] db rules))))
  (testing "a rule that calls rules"
    (is (= #{[2 1] [3 1] [4 3] [5 3] [6 2]}
           (d/q '[:find ?p ?m :in $ % :where (senior-boss ?p ?m)] db rules)))
    (is (= #{[4 1] [5 1] [6 1]} (d/q '[:find ?p ?top :in $ % :where (skip ?p ?top)] db rules))))
  (testing "a constant, a blank and one variable twice as arguments"
    (is (= #{[1] [5]} (d/q '[:find ?p :in $ % :where (has ?p :lead)] db rules)))
    (is (= #{[:lead] [:a]} (d/q '[:find ?t :in $ % :where (has 1 ?t)] db rules)))
    (is (= #{["Ann"] ["Bob"] ["Cy"] ["Di"] ["Ed"] ["Flo"]}
           (d/q '[:find ?n :in $ % :where (senior 5) [?e :name ?n]] db rules)))
    (is (= #{} (d/q '[:find ?n :in $ % :where (senior 4) [?e :name ?n]] db rules)))
    (is (= #{[2] [3] [4] [5] [6]} (d/q '[:find ?p :in $ % :where (reports ?p _)] db rules)))
    (is (= #{} (d/q '[:find ?a :in $ % :where (reports ?a ?a)] db rules)))
    (is (= #{[7]} (d/q '[:find ?a :in $ % :where (reports ?a ?a)]
                       (d/db-with db [[:db/add 7 :boss 7]]) rules))))
  (testing "a variable of the rule is its own, whatever the query calls its variables"
    (is (= #{[1] [2] [3] [5]} (d/q '[:find ?l :in $ % :where (senior ?l)] db rules)))
    (is (= #{[1 2] [2 1] [3 6] [6 3] [4 5] [5 4]}
           (d/q '[:find ?d ?b :in $ % :where (colleague ?d ?b)] db rules)))
    ;; ?l of the query is not the ?l of the rule, and nothing binds it.
    (is (= "Expected a binary predicate or an arithmetic expression with a fresh output"
           (message (fn [] (d/q '[:find ?l :in $ % :where (senior ?p) [(> ?l 0)]] db rules)))
           (message (fn [] (d/q '[:find ?m :in $ % :where (skip ?p ?top) [(> ?m 0)]] db rules))))))
  (testing "the same rule called twice keeps its variables apart"
    (is (= #{[2 1] [3 1] [5 3]}
           (d/q '[:find ?a ?b :in $ % :where (senior ?a) (senior ?b) (reports ?a ?b)] db rules)))
    ;; 4 and 5 reach 1 through 3, and 6 through 2. Each call has its own
    ;; variable for the one in between.
    (is (= #{[4 4] [4 5] [4 6] [5 4] [5 5] [5 6] [6 4] [6 5] [6 6]}
           (d/q '[:find ?a ?b :in $ % :where (skip ?a ?t) (skip ?b ?t)] db rules))))
  (testing "a head that begins with a vector of the variables that arrive bound"
    (is (= #{[2]} (d/q '[:find ?p :in $ % :where (in-dept-at :eng 5 ?p)] db rules)))
    (is (= #{[3] [6]} (d/q '[:find ?p :in $ % :where (at :ops ?p)] db '[[(at [?d] ?p) [?p :dept ?d]]]))))
  (testing "$ before the name, and % anywhere after $"
    (is (= #{[4] [5]} (d/q '[:find ?p :in $ % :where ($ flagged ?p)] db rules)))
    (is (= #{[1] [3]} (d/q '[:find ?p :in $ ?city % :where (local ?p ?city)] db "Oslo" rules)))
    (is (= #{[1] [3]} (d/q '[:find ?p :in $ % ?city :where (local ?p ?city)] db rules "Oslo"))))
  (testing "the head form that lists the variables a rule needs bound"
    (is (= #{[1] [3]} (d/q '[:find ?p :in $ % :where (local "Oslo" ?p)] db
                           '[[(local [?city] ?p) [?p :city ?city]]])))
    (is (= #{[1 "Oslo"] [3 "Oslo"]}
           (d/q '[:find ?p ?c :in $ % :where [?p :level _] (local ?c ?d ?p) [(= ?c "Oslo")]] db
                '[[(local [?city ?dept] ?p) [?p :city ?city] [?p :dept ?dept]]]))))
  (testing "rules that no call names, and no rules at all"
    (is (= #{[4] [5]} (d/q '[:find ?p :in $ % :where [?p :tags :flag]] db rules)))
    (is (= #{[4] [5]} (d/q '[:find ?p :in $ % :where [?p :tags :flag]] db [])))
    (is (= #{[4] [5]} (d/q '[:find ?p :in $ % :where (flagged ?p)] db
                           '[[(flagged ?p) [?p :tags :flag]] [(ancestor ?a ?b) [?a :boss ?b]]
                             [(ancestor ?a ?b) [?a :boss ?m] (ancestor ?m ?b)]])))))

;; Each entry is a query with rules, its inputs, the same query with the
;; clauses written out, and its inputs. :rules stands for the rules.
(def ^:private written
  [[:one '[:find ?a ?b :in $ % :where (colleague ?a ?b)] [:rules]
    '[:find ?a ?b :where [?a :dept ?d] [?b :dept ?d] [(not= ?a ?b)]] []]
   [:several '[:find ?n :in $ % :where (senior ?p) [?p :name ?n]] [:rules]
    '[:find ?n :where (or-join [?p] (and [?p :level ?l] [(>= ?l 5)]) [?p :tags :lead]) [?p :name ?n]] []]
   [:several-bound '[:find ?n :in $ % :where [?p :name ?n] (senior ?p)] [:rules]
    '[:find ?n :where [?p :name ?n] (or-join [?p] (and [?p :level ?l] [(>= ?l 5)]) [?p :tags :lead])] []]
   [:calls-rules '[:find ?p ?m :in $ % :where (senior-boss ?p ?m)] [:rules]
    '[:find ?p ?m :where [?p :boss ?m] (or-join [?m] (and [?m :level ?l] [(>= ?l 5)]) [?m :tags :lead])] []]
   [:twice-inside '[:find ?p ?top :in $ % :where (skip ?p ?top)] [:rules]
    '[:find ?p ?top :where [?p :boss ?m] [?m :boss ?top]] []]
   [:a-rule-in-a-definition '[:find ?a ?b :in $ % :where (near ?a ?b)] [:rules]
    '[:find ?a ?b :where (or-join [?a ?b] (and [?a :city ?c] [?b :city ?c] [(not= ?a ?b)])
                                  (and [?a :dept ?d] [?b :dept ?d] [(not= ?a ?b)]))] []]
   [:constant '[:find ?p :in $ % :where (has ?p :lead)] [:rules] '[:find ?p :where [?p :tags :lead]] []]
   [:constant-entity '[:find ?t :in $ % :where (has 1 ?t)] [:rules] '[:find ?t :where [1 :tags ?t]] []]
   [:constants-only '[:find ?n :in $ % :where (senior 5) [?e :name ?n]] [:rules]
    '[:find ?n :where [?e :name ?n] (or-join [?e] (and [5 :level ?l] [(>= ?l 5)] [?e :name _])
                                             (and [5 :tags :lead] [?e :name _]))] []]
   [:blank '[:find ?p :in $ % :where (reports ?p _)] [:rules] '[:find ?p :where [?p :boss _]] []]
   [:blank-kept-one '[:find ?p :in $ % :where [?p :name _] (led ?p _)]
    ['[[(led ?p ?m) [?p :boss ?m] [?m :tags :flag]]]]
    '[:find ?p :where [?p :name _] (or-join [?p] (and [?p :boss ?m] [?m :tags :flag]))] []]
   [:same-twice '[:find ?a :in $ % :where (reports ?a ?a)] [:rules] '[:find ?a :where [?a :boss ?a]] []]
   [:own-names '[:find ?l :in $ % :where (senior ?l)] [:rules]
    '[:find ?l :where (or-join [?l] (and [?l :level ?x] [(>= ?x 5)]) [?l :tags :lead])] []]
   [:two-calls '[:find ?a ?b :in $ % :where (senior ?a) (senior ?b) (reports ?a ?b)] [:rules]
    '[:find ?a ?b :where (or-join [?a] (and [?a :level ?l] [(>= ?l 5)]) [?a :tags :lead])
      (or-join [?b] (and [?b :level ?l] [(>= ?l 5)]) [?b :tags :lead]) [?a :boss ?b]] []]
   [:count '[:find (count ?p) :in $ % :where (tagged ?p)] [:rules]
    '[:find (count ?p) :where [?p :tags ?t]] []]
   [:sum-with '[:find (sum ?l) :with ?p :in $ % :where (tagged ?p) [?p :level ?l]] [:rules]
    '[:find (sum ?l) :with ?p :where [?p :tags ?t] [?p :level ?l]] []]
   [:count-several '[:find (count ?p) :in $ % :where (senior ?p)] [:rules]
    '[:find (count ?p) :where (or-join [?p] (and [?p :level ?l] [(>= ?l 5)]) [?p :tags :lead])] []]
   [:grouped '[:find ?d (count ?p) (sum ?l) :in $ % :where [?p :dept ?d] (tagged ?p) [?p :level ?l]] [:rules]
    '[:find ?d (count ?p) (sum ?l) :where [?p :dept ?d] [?p :tags ?t] [?p :level ?l]] []]
   [:in-or '[:find ?p :in $ % :where [?p :name _] (or (flagged ?p) [?p :dept :ops])] [:rules]
    '[:find ?p :where [?p :name _] (or [?p :tags :flag] [?p :dept :ops])] []]
   [:in-or-several '[:find ?p :in $ % :where [?p :name _] (or (senior ?p) [?p :dept :ops])] [:rules]
    '[:find ?p :where [?p :name _]
      (or (or-join [?p] (and [?p :level ?l] [(>= ?l 5)]) [?p :tags :lead]) [?p :dept :ops])] []]
   [:in-or-own-variable '[:find ?p :in $ % :where [?p :name _] (or (led-by-flagged ?p) [?p :dept :eng])] [:rules]
    '[:find ?p :where [?p :name _] (or (or-join [?p] (and [?p :boss ?m] [?m :tags :flag])) [?p :dept :eng])] []]
   [:in-or-binding '[:find ?p ?x :in $ % :where [?p :name _] (or (has ?p ?x) (local ?p ?x))] [:rules]
    '[:find ?p ?x :where [?p :name _] (or [?p :tags ?x] [?p :city ?x])] []]
   [:in-or-join '[:find ?p :in $ % :where [?p :name _] (or-join [?p] (and (reports ?p ?m) (flagged ?m)) (senior ?p))]
    [:rules]
    '[:find ?p :where [?p :name _]
      (or-join [?p] (and [?p :boss ?m] [?m :tags :flag])
               (or-join [?p] (and [?p :level ?l] [(>= ?l 5)]) [?p :tags :lead]))] []]
   [:in-not '[:find ?p :in $ % :where [?p :name _] (not (flagged ?p))] [:rules]
    '[:find ?p :where [?p :name _] (not [?p :tags :flag])] []]
   [:in-not-constant '[:find ?p :in $ % :where [?p :name _] (not (has ?p :a))] [:rules]
    '[:find ?p :where [?p :name _] (not [?p :tags :a])] []]
   [:get-else '[:find ?p :in $ % :where [?p :name _] (junior ?p)] [:rules]
    '[:find ?p :where [?p :name _] [(get-else $ ?p :level 0) ?l] [(< ?l 3)]] []]
   [:missing '[:find ?p :in $ % :where [?p :name _] (unranked ?p)] [:rules]
    '[:find ?p :where [?p :name _] [(missing? $ ?p :level)]] []]
   [:scalar-input '[:find ?p :in $ % ?city :where (local ?p ?city)] [:rules "Oslo"]
    '[:find ?p :in $ ?city :where [?p :city ?city]] ["Oslo"]]
   [:rules-last '[:find ?p :in $ ?city % :where (local ?p ?city)] ["Rome" :rules]
    '[:find ?p :in $ ?city :where [?p :city ?city]] ["Rome"]]
   [:collection-input '[:find ?p ?t :in $ % [?t ...] :where (has ?p ?t) (senior ?p)] [:rules [:a :lead :b]]
    '[:find ?p ?t :in $ [?t ...] :where [?p :tags ?t]
      (or-join [?p] (and [?p :level ?l] [(>= ?l 5)]) [?p :tags :lead])] [[:a :lead :b]]]
   [:relation-input '[:find ?p ?least :in $ [[?d ?least]] % :where [?p :dept ?d] (ranked ?p ?least)]
    [[[:eng 4] [:ops 1] [:sales 0]] '[[(ranked ?p ?min) [?p :level ?l] [(>= ?l ?min)]]]]
    '[:find ?p ?least :in $ [[?d ?least]] :where [?p :dept ?d] [?p :level ?l] [(>= ?l ?least)]]
    [[[:eng 4] [:ops 1] [:sales 0]]]]
   [:tuple-input '[:find ?p :in $ [?d ?city] % :where [?p :dept ?d] (local ?p ?city)] [[:ops "Lima"] :rules]
    '[:find ?p :in $ [?d ?city] :where [?p :dept ?d] [?p :city ?city]] [[:ops "Lima"]]]
   [:source '[:find ?p :in $ % :where ($ flagged ?p)] [:rules] '[:find ?p :where [?p :tags :flag]] []]
   ;; A constant that reaches an or-join in the body of a rule takes the
   ;; variable out of its vector, and may leave the vector nothing to list.
   [:or-join-in-a-body '[:find ?p :in $ % :where (marked ?p)] [:rules]
    '[:find ?p :where (or-join [?p] [?p :tags :flag] (and [?p :tags ?t] [(= ?t :lead)]))] []]
   [:or-join-keeps-its-own-variable '[:find ?p ?m :in $ % :where (backed ?p ?m)] [:rules]
    '[:find ?p ?m :where [?p :boss ?m] (or-join [?p] [?p :tags :b] (and [?x :boss ?p] [?x :tags :flag]))] []]
   [:constant-into-or-join '[:find ?n :in $ % :where [?p :name ?n] (marked 5)] [:rules]
    '[:find ?n :where [?p :name ?n] (or-join [] [5 :tags :flag] (and [5 :tags ?t] [(= ?t :lead)]))] []]
   [:constant-into-or-join-none '[:find ?n :in $ % :where [?p :name ?n] (marked 2)] [:rules]
    '[:find ?n :where [?p :name ?n] (or-join [] [2 :tags :flag] (and [2 :tags ?t] [(= ?t :lead)]))] []]
   [:one-constant-into-or-join '[:find ?q :in $ % :where (marked-pair 3 ?q)] [:rules]
    '[:find ?q :where (or-join [?q] (and [3 :tags :flag] [?q :boss 3])
                               (and [3 :tags ?t] [(= ?t :lead)] [?q :boss 3]))] []]
   [:constant-through-a-rule '[:find ?n :in $ % :where [?p :name ?n] (elder 2)] [:rules]
    '[:find ?n :where [?p :name ?n]
      (or-join [] (and [2 :level ?l] [(>= ?l 5)]) [2 :tags :lead])] []]
   [:constant-through-a-rule-none '[:find ?n :in $ % :where [?p :name ?n] (elder 4)] [:rules]
    '[:find ?n :where [?p :name ?n]
      (or-join [] (and [4 :level ?l] [(>= ?l 5)]) [4 :tags :lead])] []]
   [:constant-through-a-rule-in-or '[:find ?p :in $ % :where [?p :name _] (or (elder ?p) [?p :dept :sales])] [:rules]
    '[:find ?p :where [?p :name _]
      (or (or-join [?p] (and [?p :level ?l] [(>= ?l 5)]) [?p :tags :lead]) [?p :dept :sales])] []]
   ;; Two or-joins in one body, each left with nothing to list.
   [:two-tests-in-a-body '[:find ?p :in $ % :where [?p :name _] (both 5)] [:rules]
    '[:find ?p :where [?p :name _] (or-join [] [5 :tags :flag] [5 :tags :lead])
      (or-join [] [5 :dept :sales] [5 :dept :ops])] []]
   [:two-tests-twice '[:find ?p :in $ % :where [?p :name _] (both 5) (both 4)] [:rules]
    '[:find ?p :where [?p :name _] (or-join [] [5 :tags :flag] [5 :tags :lead])
      (or-join [] [5 :dept :sales] [5 :dept :ops]) (or-join [] [4 :tags :flag] [4 :tags :lead])
      (or-join [] [4 :dept :sales] [4 :dept :ops])] []]
   [:a-test-inside-a-test '[:find ?p :in $ % :where [?p :name _] (deep 2)] [:rules]
    '[:find ?p :where [?p :name _]
      (or-join [] (and [2 :dept :eng] (or-join [] [2 :tags :a] [2 :level 5])) [2 :tags :flag])] []]
   ;; A call of constants in a branch of or binds nothing, as the other branch does.
   [:constants-in-a-branch-of-or
    '[:find ?p :in $ % :where [?p :name _] (or (and [?p :dept :eng] (senior 3)) [?p :dept :ops])] [:rules]
    '[:find ?p :where [?p :name _]
      (or (and [?p :dept :eng] (or-join [] (and [3 :level ?l] [(>= ?l 5)]) [3 :tags :lead])) [?p :dept :ops])] []]
   [:constants-into-an-or-in-a-body '[:find ?n :in $ % :where [?x :name ?n] (vip 3)] [:rules]
    '[:find ?n :where [?x :name ?n]
      (or (or-join [] (and [3 :level ?l] [(>= ?l 5)]) [3 :tags :lead]) [3 :dept :sales])] []]
   ;; Under not, a blank and a variable of the rule's own are written _.
   [:not-with-a-blank '[:find ?p :in $ % :where [?p :name _] (not (reports ?p _))] [:rules]
    '[:find ?p :where [?p :name _] (not [?p :boss _])] []]
   [:not-with-a-blank-first '[:find ?p :in $ % :where [?p :name _] (not (reports _ ?p))] [:rules]
    '[:find ?p :where [?p :name _] (not [_ :boss ?p])] []]
   [:not-with-a-variable-of-the-rule '[:find ?p :in $ % :where [?p :name _] (not (tagged ?p))] [:rules]
    '[:find ?p :where [?p :name _] (not [?p :tags _])] []]
   [:not-through-two-rules '[:find ?p :in $ % :where [?p :name _] (not (managed ?p))] [:rules]
    '[:find ?p :where [?p :name _] (not [?p :boss _])] []]
   [:not-with-one-variable-twice '[:find ?p :in $ % :where [?p :name _] (not (own-boss ?p))] [:rules]
    '[:find ?p :where [?p :name _] (not [?p :boss ?p])] []]
   [:not-of-constants '[:find ?p :in $ % :where [?p :name _] (not (reports 2 1))] [:rules]
    '[:find ?p :where [?p :name _] (not [2 :boss 1])] []]
   ;; Each use of a rule of one definition has its own copy of the rule's variables.
   [:one-definition-twice '[:find ?a ?b :in $ % :where (skip ?a ?t) (skip ?b ?t)] [:rules]
    '[:find ?a ?b :where [?a :boss ?m] [?m :boss ?t] [?b :boss ?n] [?n :boss ?t]] []]
   ;; One variable given twice is listed once.
   [:one-variable-twice-into-an-or-join '[:find ?x :in $ % :where (marked-pair ?x ?x)] [:rules]
    '[:find ?x :where (or-join [?x] (and [?x :tags :flag] [?x :boss ?x])
                               (and [?x :tags ?t] [(= ?t :lead)] [?x :boss ?x]))] []]
   [:one-variable-twice-to-several-definitions '[:find ?x :in $ % :where (linked ?x ?x)] [:rules]
    '[:find ?x :where (or-join [?x] [?x :boss ?x] [?x :boss ?x])] []]
   ;; A blank leaves the rule a variable of its own, which a branch of or cannot bring.
   [:blank-inside-or '[:find ?p :in $ % :where [?p :name _] (or (reports ?p _) [?p :dept :sales])] [:rules]
    '[:find ?p :where [?p :name _] (or [?p :boss _] [?p :dept :sales])] []]
   [:or-join-that-lists-nothing-in-a-body '[:find ?p :in $ % :where (bare ?p)] [:rules]
    '[:find ?p :where [?p :name _] (or-join [] [?x :dept :eng] (and [?x :level ?l] [(> ?l 5)]))] []]
   [:bracketed-head '[:find ?p :in $ % :where (in-dept-at :eng 5 ?p)] [:rules]
    '[:find ?p :where [?p :dept :eng] [?p :level ?l] [(>= ?l 5)]] []]])

(defn- given [inputs] (mapv #(if (= :rules %) rules %) inputs))

(def ^:private edits
  ;; Deterministic and long enough that every attribute is added, changed
  ;; and retracted, and that entities come and go.
  (vec
   (for [i (range 150)]
     (let [e (inc (mod (* i 7) 8))
           f (inc (mod (* i 5) 8))]
       (case (mod i 11)
         0 [[:db/add e :level (mod (* 3 i) 7)]]
         1 [[:db/add e :tags (nth [:lead :flag :a :b] (mod i 4))]]
         2 [[:db/retract e :tags (nth [:lead :flag :a :b] (mod (inc i) 4))]]
         3 [[:db/add e :boss f]]
         4 [[:db/add e :dept (nth [:eng :ops :sales] (mod i 3))] [:db/add f :city (nth ["Oslo" "Rome" "Lima"] (mod i 3))]]
         5 [[:db/retract e :level] [:db/add f :tags :flag]]
         6 [[:db/retractEntity e]]
         7 [{:db/id e :name (str "N" i) :dept :eng :city "Oslo" :level 5} [:db/add f :boss e]]
         8 [[:db/retract e :boss] [:db/add f :level 6] [:db/retract f :tags :flag]]
         9 [[:db/add e :tags :lead] [:db/add e :tags :flag] [:db/add f :boss f]]
         10 [[:db/retract e :tags :lead] [:db/add e :city "Rome"] [:db/add f :dept :ops]])))))

(deftest a-query-with-rules-is-the-query-written-out
  (doseq [[label rule-query rule-inputs plain-query plain-inputs] written]
    (is (= (apply d/q plain-query db plain-inputs) (apply d/q rule-query db (given rule-inputs))) (str label)))
  (testing "and stays so as a view, through every transaction"
    (let [views (into []
                      (mapcat (fn [[label rule-query rule-inputs plain-query plain-inputs]]
                                [(into [(keyword (str "r-" (name label))) rule-query] (given rule-inputs))
                                 (into [(keyword (str "w-" (name label))) plain-query] plain-inputs)]))
                      written)
          start (m/register db views)
          end (reduce
               (fn [db tx]
                 (let [report (d/with db tx)
                       after (:db-after report)]
                   (doseq [[[rk rule-query & rule-inputs] [wk]] (partition 2 views)]
                     (let [now (d/view after rk)]
                       (is (= (apply d/q rule-query after rule-inputs) now (d/view after wk))
                           (str rk " after " (pr-str tx)))
                       (is (= (m/difference (d/view db rk) now) (get-in report [:view-changes rk] {})
                              (get-in report [:view-changes wk] {}))
                           (str rk " changes after " (pr-str tx)))))
                   after))
               start edits)
          back (d/restore (d/snapshot end))
          next-tx [[:db/add 2 :tags :lead] [:db/add 3 :boss 2] [:db/add 3 :city "Lima"] [:db/add 3 :level 1]]]
      (is (some seq (map #(d/view end (first %)) views)))
      (testing "a snapshot keeps the rules of each view"
        (doseq [[k] views]
          (is (= (d/view end k) (d/view back k)) (str k))
          (is (= (d/view (d/db-with end next-tx) k) (d/view (d/db-with back next-tx) k)) (str k)))))))

(deftest an-or-join-in-a-rule-keeps-its-own-variables
  ;; 3 is backed through 4, who reports to 3 and is flagged. 5 has the tag.
  (is (= #{[3 1] [5 3]} (d/q '[:find ?p ?m :in $ % :where (backed ?p ?m)] db rules)))
  (is (= #{[1]} (d/q '[:find ?m :in $ % :where (backed 3 ?m)] db rules)))
  (is (= #{[3]} (d/q '[:find ?p :in $ % :where (backed ?p 1)] db rules))))

(deftest a-call-of-constants-is-a-test
  ;; It shares no variable with the query, so it lets every row through or
  ;; none. 5 is flagged and a lead, 2 is neither and has level 5, 4 has
  ;; level 1 and a flag.
  (let [everyone (d/q '[:find ?n :where [_ :name ?n]] db)
        ask (fn [db call] (d/q (conj '[:find ?n :in $ % :where [_ :name ?n]] call) db rules))]
    (is (= 6 (count everyone)))
    (doseq [[call expected] [['(marked 5) everyone] ['(marked 2) #{}] ['(elder 2) everyone] ['(elder 4) #{}]
                             ['(senior 3) everyone] ['(senior 6) #{}] ['(flagged 4) everyone]
                             ['(flagged 1) #{}] ['(reports 2 1) everyone] ['(reports 1 2) #{}]
                             ['(senior-boss 6 2) everyone] ['(senior-boss 5 3) everyone]
                             ['(senior-boss 2 6) #{}] ['(both 5) everyone] ['(both 1) #{}]
                             ['(deep 2) everyone] ['(deep 3) #{}] ['(vip 3) everyone] ['(vip 6) #{}]]]
      (is (= expected (ask db call)) (pr-str call)))
    (testing "and a view of one follows the facts it tests"
      (let [view (d/materialise db :v '[:find ?n :in $ % :where [_ :name ?n] (marked 5)] rules)
            unflagged (d/db-with view [[:db/retract 5 :tags :flag]])
            unmarked (d/db-with unflagged [[:db/retract 5 :tags :lead]])]
        (is (= everyone (d/view view :v) (d/view unflagged :v)))
        (is (= #{} (d/view unmarked :v)))
        (is (= everyone (d/view (d/db-with unmarked [[:db/add 5 :tags :flag]]) :v)))))))

(deftest a-rule-of-one-definition-compiles-to-the-steps-of-its-clauses
  (let [;; A variable of the rule shows under its own name, as ?l@r4.
        plain #(if (and (symbol? %) (str/includes? (name %) "@")) (symbol (first (str/split (name %) #"@"))) %)
        shape (fn [db k] (walk/postwalk plain (:steps (d/explain db k))))
        with-views (-> db
                       (d/materialise :called '[:find ?p ?top :in $ % :where [?p :name _] (skip ?p ?top) (junior ?top)] rules)
                       (d/materialise :written '[:find ?p ?top :where [?p :name _] [?p :boss ?m] [?m :boss ?top]
                                                 [(get-else $ ?top :level 0) ?l] [(< ?l 3)]]))]
    (is (= (shape with-views :written) (shape with-views :called)))
    (is (= (:dependencies (d/explain with-views :written)) (:dependencies (d/explain with-views :called))))
    (is (= #{:name :boss :level} (:dependencies (d/explain with-views :called))))))

(deftest a-rule-of-several-definitions-compiles-to-the-steps-of-an-or-join
  (let [plain #(if (and (symbol? %) (str/includes? (name %) "@")) (symbol (first (str/split (name %) #"@"))) %)
        shape (fn [db k] (walk/postwalk plain (:steps (d/explain db k))))
        with-views (-> db
                       (d/materialise :called '[:find ?p :in $ % :where [?p :dept :eng] (senior ?p)] rules)
                       (d/materialise :written '[:find ?p :where [?p :dept :eng]
                                                 (or-join [?p] (and [?p :level ?l] [(>= ?l 5)]) [?p :tags :lead])])
                       ;; A call of constants is the or-join that lists nothing.
                       (d/materialise :test-called '[:find ?p :in $ % :where [?p :dept :eng] (senior 3)] rules)
                       (d/materialise :test-written '[:find ?p :where [?p :dept :eng]
                                                      (or-join [] (and [3 :level ?l] [(>= ?l 5)]) [3 :tags :lead])]))]
    (is (= (shape with-views :written) (shape with-views :called)))
    (is (= (shape with-views :test-written) (shape with-views :test-called)))
    (is (not= (shape with-views :written) (shape with-views :test-written)))))

(deftest a-local-variable-does-not-multiply-an-aggregate
  ;; Ann has two tags and Ed three. Each is one person to count, and their
  ;; level is added once.
  (is (= #{[4]} (d/q '[:find (count ?p) :in $ % :where (tagged ?p)] db rules)))
  (is (= #{[9]} (d/q '[:find (sum ?l) :with ?p :in $ % :where (tagged ?p) [?p :level ?l]] db rules)))
  (is (= #{[14]} (d/q '[:find (sum ?l) :with ?p :in $ % :where (tagged ?p) (senior ?p) [?p :level ?l]]
                     (d/db-with db [[:db/add 5 :level 1] [:db/add 4 :level 5]]) rules)))
  (let [v (d/materialise db :n '[:find (count ?p) . :in $ % :where (tagged ?p)] rules)]
    (is (= 4 (d/view v :n)))
    (is (= 4 (d/view (d/db-with v [[:db/add 1 :tags :z] [:db/retract 5 :tags :b]]) :n)))
    (is (= 3 (d/view (d/db-with v [[:db/retract 2 :tags :a]]) :n)))))

(deftest rules-with-the-other-parts-of-a-query
  (let [queries
        [['[:find [?n ...] :in $ % :where (senior ?p) [?p :name ?n]] set]
         ['[:find (count ?p) . :in $ % :where (senior ?p)] identity]
         ['[:find ?n ?m :keys name boss :in $ % :where (senior-boss ?p ?m) [?p :name ?n]] identity]
         ['[:find (pull ?p [:name {:boss [:name]}]) :in $ % :where (senior ?p)] identity]
         ['[:find [(pull ?p [:name :tags]) ...] :in $ % :where (flagged ?p)] set]
         ['[:find ?p ?l :in $ % :where (senior ?p) [(get-else $ ?p :level -1) ?l]] identity]
         ['[:find ?d (count ?p) :in $ % [?d ...] :where [?p :dept ?d] (senior ?p)] identity [:eng :ops]]]
        named (map-indexed (fn [i [q see & more]] (into [(keyword (str "q" i)) q see] more)) queries)
        start (reduce (fn [db [k q _ & more]] (apply d/materialise db k q rules more)) db named)]
    (is (= #{"Ann" "Bob" "Cy" "Ed"} (set (d/view start :q0))))
    (is (= 4 (d/view start :q1)))
    (is (= #{{:name "Bob" :boss 1} {:name "Cy" :boss 1} {:name "Di" :boss 3} {:name "Ed" :boss 3}
             {:name "Flo" :boss 2}}
           (d/view start :q2)))
    (reduce (fn [db tx]
              (let [after (d/db-with db tx)]
                (doseq [[k q see & more] named]
                  (is (= (see (apply d/q q after rules more)) (see (d/view after k))) (str k " after " (pr-str tx))))
                after))
            start edits)))

(deftest a-derived-attribute-from-a-rule
  (let [with-attribute (d/derive db :senior? {:type :boolean}
                                 '[:find ?p ?yes :in $ % ?yes :where (senior ?p)] rules true)
        q '[:find ?name :where [?p :senior? true] [?p :name ?name]]
        later (d/db-with with-attribute [[:db/add 4 :tags :lead] [:db/add 2 :level 1] [:db/retract 1 :tags :lead]])]
    (is (= #{["Ann"] ["Bob"] ["Cy"] ["Ed"]} (d/q q with-attribute)))
    (is (= #{["Cy"] ["Di"] ["Ed"]} (d/q q later)))
    (is (= #{["Cy"] ["Di"] ["Ed"]} (d/q q (d/restore (d/snapshot later)))))))

(deftest a-plan-is-kept-for-the-rules-it-was-compiled-with
  (let [q '[:find ?p :in $ % :where (chosen ?p)]
        leads '[[(chosen ?p) [?p :tags :lead]]]
        flags '[[(chosen ?p) [?p :tags :flag]]]]
    (is (= #{[1] [5]} (d/q q db leads)))
    (is (= #{[1] [5]} (d/q q db leads)))
    ;; The same query object with other rules is another query.
    (is (= #{[4] [5]} (d/q q db flags)))
    (is (= #{[1] [5]} (d/q q db leads)))
    (is (= #{[1] [5]} (d/q q db '[[(chosen ?p) [?p :tags :lead]]])))
    (testing "with a scalar input beside the rules"
      (let [q '[:find ?p :in $ ?tag % :where (has ?p ?tag)]]
        (is (= #{[1] [2]} (d/q q db :a rules)))
        (is (= #{[4] [5]} (d/q q db :flag rules)))
        (is (= #{[1] [2]} (d/q q db :a rules)))
        (is (= #{[1] [5]} (d/q q db :a '[[(has ?p ?tag) [?p :tags :lead] [(= ?tag ?tag)]]])))))
    (testing "the rules are read once for the same query and the same rules"
      ;; The query is written as no other in this suite, so that no plan
      ;; is found for it by its value.
      (let [compile query/compile-query
            calls (volatile! 0)
            q '[:find ?who :in $ % :where (chosen ?who)]]
        (with-redefs [query/compile-query (fn [& args] (vswap! calls inc) (apply compile args))]
          (dotimes [_ 3] (is (= #{[1] [5]} (d/q q db leads))))
          (is (= 1 @calls))
          (is (= #{[4] [5]} (d/q q db flags)))
          (is (= #{[4] [5]} (d/q q db flags)))
          (is (= 2 @calls))
          ;; Rules that had to be copied are read on each call.
          (let [lazy (map identity leads)]
            (dotimes [_ 2] (is (= #{[1] [5]} (d/q q db lazy))))
            (is (= 4 @calls))))))
    (testing "a query written where it is asked reads its rules twice, and then finds its plan"
      ;; Each call makes another vector, which is found by its value from
      ;; the third call on. The rules are read where a query is compiled.
      (let [compile query/compile-query
            calls (volatile! 0)
            ask (fn [given] (d/q '[:find ?written-in-place :in $ % :where (chosen ?written-in-place)] db given))]
        (with-redefs [query/compile-query (fn [& args] (vswap! calls inc) (apply compile args))]
          (dotimes [_ 5] (is (= #{[1] [5]} (ask leads))))
          (is (= 2 @calls))
          ;; Rules that are another object and equal the rules of the plan.
          (dotimes [_ 3] (is (= #{[1] [5]} (ask '[[(chosen ?p) [?p :tags :lead]]]))))
          (is (= 2 @calls)))))
    (testing "rules that can change under one object are read on each call"
      (let [q '[:find ?p :in $ % :where (chosen ?p)]
            box (to-array leads)
            given (seq box)]
        (is (= #{[1] [5]} (d/q q db given)))
        (aset box 0 (first flags))
        (is (= #{[4] [5]} (d/q q db given)))))
    (testing "a collection beside the rules is read on each call, and the plan is kept"
      (let [compile query/compile-query
            calls (volatile! 0)
            q '[:find ?p :in $ % [?d ...] :where [?p :dept ?d] (senior ?p)]
            box (to-array [:eng])]
        (with-redefs [query/compile-query (fn [& args] (vswap! calls inc) (apply compile args))]
          (dotimes [_ 3] (is (= #{[1] [2]} (d/q q db rules [:eng]))))
          (is (= #{[1] [2]} (d/q q db rules (seq box))))
          (aset box 0 :nowhere)
          (is (= #{} (d/q q db rules (seq box))))
          (is (= 1 @calls)))))
    (testing "a view keeps its own copy of a collection given beside the rules"
      (let [box (to-array [:eng])
            q '[:find ?p :in $ % [?d ...] :where [?p :dept ?d] (senior ?p)]
            view (d/materialise db :v q rules (seq box))]
        (aset box 0 :ops)
        (is (= #{[1] [2]} (d/view view :v)))
        (is (= #{[1] [2]} (d/view (d/restore (d/snapshot view)) :v)))
        (is (= #{[2]} (d/view (d/db-with (d/restore (d/snapshot view)) [[:db/retract 1 :tags :lead]]) :v)))))))

(deftest a-set-of-rules-serves-each-call
  (let [q '[:find ?p :in $ % ?tag :where (has ?p ?tag)]
        mine '[[(has ?p ?tag) [?p :tags ?tag]] [(unused ?p) [?p :nope 1]]]]
    (is (= #{[1] [2]} (d/q q db mine :a)))
    ;; Another value of the scalar, with the same rules.
    (is (= #{[4] [5]} (d/q q db mine :flag)))
    (is (= #{[1] [5]} (d/q q db mine :lead)))
    (testing "a rule that the query does not call has only its head checked"
      (is (= "Expected [entity known-attribute value]. The clause comes from a call to rule unused"
             (message (fn [] (d/q '[:find ?p :in $ % :where (unused ?p)] db mine))))))
    (testing "rules that had to be copied are read on each call"
      (let [box (to-array mine)
            given (seq box)]
        (is (= #{[1] [2]} (d/q q db given :a)))
        (aset box 0 '[(has ?p ?tag) [?p :tags ?tag] [?p :dept :eng]])
        (is (= #{[1] [2]} (d/q q db given :a)))
        (is (= #{} (d/q q db given :flag)))))
    (testing "rules that are refused are refused at each call"
      (let [bad '[[(has ?p ?tag) [?p :tags ?tag]] [(lost ?p ?q) [?p :name _]]]]
        (dotimes [_ 2]
          (is (str/starts-with? (message (fn [] (d/q q db bad :a))) "Rule lost lists ?q in its head")))))))

(deftest a-cons-is-immutable-only-over-a-list
  (is (facts/immutable? (cons 1 '(2 3))))
  (is (facts/immutable? (cons 1 nil)))
  (is (facts/immutable? (list* 1 2 '(3))))
  (is (facts/immutable? (conj (cons 1 '(2)) 0)))
  (is (not (facts/immutable? (cons 1 (seq (to-array [2]))))))
  (is (not (facts/immutable? (cons 1 (cons 2 (map identity [3]))))))
  (is (not (facts/immutable? (cons 1 (list (js-obj))))))
  ;; The walk ends at the first tail that is not a cons, so a sequence
  ;; without an end is answered at once.
  (is (not (facts/immutable? (cons 1 (repeat 2)))))
  (is (not (facts/immutable? (cons 1 (iterate inc 2)))))
  (let [q '[:find ?p :in $ % :where (chosen ?p)]
        lead '[(chosen ?p) [?p :tags :lead]]
        flag '[(chosen ?p) [?p :tags :flag]]
        other '[(other ?p) [?p :name _]]]
    (testing "rules built with cons over an array are copied, and read on each call"
      (let [box (to-array [lead])
            given (cons other (seq box))]
        (is (= #{[1] [5]} (d/q q db given)))
        (aset box 0 flag)
        (is (= #{[4] [5]} (d/q q db given)))))
    (testing "rules and a query built with cons or list* over lists are kept"
      (let [compile query/compile-query
            calls (volatile! 0)
            consed (cons lead (list other))
            starred (list* flag other '())
            built [:find '?p :where (cons 'or '([?p :tags :flag] [?p :tags :lead]))]
            starred-query [:find '?p :where (list* 'or '[?p :tags :flag] '([?p :tags :a]))]]
        (with-redefs [query/compile-query (fn [& args] (vswap! calls inc) (apply compile args))]
          (dotimes [_ 3] (is (= #{[1] [5]} (d/q q db consed))))
          (is (= 1 @calls))
          (dotimes [_ 3] (is (= #{[4] [5]} (d/q q db starred))))
          (is (= 2 @calls))
          (dotimes [_ 3] (is (= #{[1] [4] [5]} (d/q built db))))
          (is (= 3 @calls))
          (dotimes [_ 3] (is (= #{[1] [2] [4] [5]} (d/q starred-query db))))
          (is (= 4 @calls)))))
    (testing "rules or a clause without an end are refused, and at once"
      (is (= "Invalid computed query form" (message (fn [] (d/q q db (cons lead (repeat other)))))))
      (is (= "Invalid computed query form"
             (message (fn [] (d/q [:find '?p :where (cons 'or (repeat '[?p :name _]))] db))))))))

(deftest rules-are-bounded-in-depth-and-in-number-of-calls
  (testing "a call can stand 100 rules deep"
    (is (= #{[4] [5]} (d/q '[:find ?x :in $ % :where (c99 ?x)] db (chain 99))))
    (is (= (str "The call to rule c0 is more than 100 rules deep, under c100 → c99 → c98 → c97 → …. "
                "A chain of rules that long is not supported")
           (message (fn [] (d/q '[:find ?x :in $ % :where (c100 ?x)] db (chain 100))))
           (message (fn [] (d/materialise db :v '[:find ?x :in $ % :where (c100 ?x)] (chain 100))))))
    (is (str/starts-with? (message (fn [] (d/q '[:find ?x :in $ % :where (c700 ?x)] db (chain 700))))
                          "The call to rule c600 is more than 100 rules deep, under c700 → c699 → c698 → c697 → …")))
  (testing "a query can come to 1,000 calls"
    ;; rK expands twice the calls of the rule below it and one more: 511 for r8.
    (is (= #{[1] [4] [5]} (d/q '[:find ?x :in $ % :where (r8 ?x)] db (tower 8))))
    (let [said (message (fn [] (d/q '[:find ?x :in $ % :where (r9 ?x)] db (tower 9))))]
      (is (str/starts-with? said "The rules of this query come to more than 1,000 calls"))
      (is (str/includes? said "A rule of several definitions that calls another multiplies the clauses"))
      (is (re-find #"The count ran out in rule r\d$" said))
      (is (= said (message (fn [] (d/materialise db :v '[:find ?x :in $ % :where (r9 ?x)] (tower 9)))))))
    ;; Written out, r40 would be some million million clauses.
    (is (str/starts-with? (message (fn [] (d/q '[:find ?x :in $ % :where (r40 ?x)] db (tower 40))))
                          "The rules of this query come to more than 1,000 calls"))))

(deftest an-error-names-the-rule-whose-body-holds-the-clause
  (let [said (fn [query given] (message (fn [] (d/q query db given))))
        unknown "Expected [entity known-attribute value]"]
    (is (= (str unknown ". The clause comes from a call to rule inner")
           (said '[:find ?p :in $ % :where (outer ?p)] '[[(outer ?p) (inner ?p)] [(inner ?p) [?p :nope 1]]])
           ;; outer is an or-join here, and inner's clause stands in a branch of it.
           (said '[:find ?p :in $ % :where (outer ?p)]
                 '[[(outer ?p) (inner ?p)] [(outer ?p) [?p :level 9]] [(inner ?p) [?p :nope 1]]])
           (said '[:find ?p :in $ % :where (outer ?p)]
                 '[[(outer ?p) [?p :level ?l] (inner ?p ?l)] [(outer ?p) [?p :level 9]]
                   [(inner ?p ?l) [?p :name ?n] [?p :nope ?l]] [(inner ?p ?l) [?p :city ?l]]])))
    ;; The not is a list in a branch of outer's or-join, and keeps the mark of inner.
    (is (= "Negation requires bound variables or wildcards. Nil is not a fact. The clause comes from a call to rule inner"
           (said '[:find ?p :in $ % :where (outer ?p)]
                 '[[(outer ?p) [?p :name _] (inner ?p)] [(outer ?p) [?p :level 9]]
                   [(inner ?p) [?p :name _] (not [?q :boss ?p])]])))
    (testing "under not, where the pattern comes from a rule that the called rule calls"
      (is (= (str unknown ". The clause comes from a call to rule inner")
             (said '[:find ?p :in $ % :where [?p :name _] (not (outer ?p))]
                   '[[(outer ?p) (inner ?p)] [(inner ?p) [?p :nope 1]]])))
      (is (= (str unknown ". The clause comes from a call to rule odd")
             (said '[:find ?p :in $ % :where [?p :name _] (not (odd ?p))] '[[(odd ?p) [?p :nope 1]]]))))
    (testing "in a branch of the query's own or and or-join"
      (is (= (str unknown ". The clause comes from a call to rule odd")
             (said '[:find ?p :in $ % :where (or (odd ?p) [?p :dept :ops])] '[[(odd ?p) [?p :nope 1]]])
             (said '[:find ?p :in $ % :where (or-join [?p] (and [?p :name ?n] (odd ?p)) [?p :dept :ops])]
                   '[[(odd ?p) [?p :nope 1]]]))))
    (testing "a clause that the query wrote names no rule"
      (is (= unknown (said '[:find ?p :in $ % :where (or (flagged ?p) [?p :nope 1])] rules)))
      (is (= unknown (said '[:find ?p :in $ % :where (flagged ?p) [?p :nope 1]] rules)))
      (is (= "Every branch of or must bind the same variables"
             (said '[:find ?p :in $ % :where [?p :name _] (or (tagged ?q) [?p :dept :ops])] rules))))
    (testing "a message that ends in a period keeps one"
      (is (= (str "Negation requires bound variables or wildcards. Nil is not a fact. "
                  "The clause comes from a call to rule lone")
             (said '[:find ?p :in $ % :where [?p :name _] (lone ?p)]
                   '[[(lone ?p) [?p :name _] (not [?q :boss ?p])]]))))))

(deftest rules-are-any-finite-immutable-collection
  (let [q '[:find ?p :in $ % :where (flagged ?p)]
        one '[(flagged ?p) [?p :tags :flag]]]
    (is (= #{[4] [5]} (d/q q db (list one))))
    (is (= #{[4] [5]} (d/q q db (map identity [one]))))
    (is (= #{[4] [5]} (d/q q db [(list '(flagged ?p) '[?p :tags :flag])])))
    (let [v (d/materialise db :f q (map identity [one]))]
      (is (= #{[4] [5]} (d/view v :f)))
      (is (= #{[5]} (d/view (d/restore (d/snapshot (d/db-with v [[:db/retract 4 :tags :flag]]))) :f))))
    (is (= "Queries and inputs must use immutable finite values"
           (message #(d/q q db [['(flagged ?p) ['?p :tags (js-obj)]]]))))))

(deftest what-is-refused
  (doseq [[expected query & inputs]
          [["given no rules" '[:find ?p :where (senior ?p)]]
           ["given no rules" '[:find ?p :where [?p :name _] (or (senior ?p) [?p :dept :ops])]]
           ["% is given twice" '[:find ?p :in $ % % :where (senior ?p)] rules rules]
           ["Rules are a vector of definitions" '[:find ?p :in $ % :where (senior ?p)] "[[(senior ?p) [?p :level 5]]]"]
           ["Rules are a vector of definitions" '[:find ?p :in $ % :where (senior ?p)] {:senior 1}]
           ["Rules are a vector of definitions" '[:find ?p :in $ % :where (senior ?p)] nil]
           ["Rules are a vector of definitions" '[:find ?p :in $ % :where [?p :name _]] nil]
           ["A rule is [(name ?variable …) clause …]" '[:find ?p :in $ % :where (senior ?p)] '[(senior ?p) [?p :level 5]]]
           ["Expected :find, :where and one argument" '[:find ?p :in $ % :where (senior ?p)]]
           ["No rule is named seniors. The rules given are: " '[:find ?p :in $ % :where (seniors ?p)] rules]
           ["No rule is named senior. The rules given are: " '[:find ?p :in $ % :where (senior ?p)] []]
           ["Rule senior takes 1 argument, and this call gives 2" '[:find ?p :in $ % :where (senior ?p ?q)] rules]
           ["Rule has takes 2 arguments, and this call gives 1" '[:find ?p :in $ % :where (has ?p)] rules]
           ["Rule has takes 2 arguments, and this call gives 0" '[:find ?p :in $ % :where [?p :name _] (has)] rules]
           ["A rule is [(name ?variable …) clause …]" '[:find ?p :in $ % :where [?p :name _]] '[[(empty ?p)]]]
           ["A rule is [(name ?variable …) clause …]" '[:find ?p :in $ % :where [?p :name _]] '[[(none) [?p :name _]]]]
           ["A rule is [(name ?variable …) clause …]" '[:find ?p :in $ % :where [?p :name _]] '[[[named ?p] [?p :name _]]]]
           ["A rule is [(name ?variable …) clause …]" '[:find ?p :in $ % :where [?p :name _]] '[[(?p ?q) [?p :boss ?q]]]]
           ["A rule cannot be named or" '[:find ?p :in $ % :where [?p :name _]] '[[(or ?p) [?p :name _]]]]
           ["A rule cannot be named not" '[:find ?p :in $ % :where [?p :name _]] '[[(not ?p) [?p :name _]]]]
           ["The head of rule eq lists each of its variables once" '[:find ?p :in $ % :where [?p :name _]]
            '[[(eq ?p ?p) [?p :name _]]]]
           ["The head of rule five lists each of its variables once" '[:find ?p :in $ % :where [?p :name _]]
            '[[(five ?p 5) [?p :level 5]]]]
           ["Rule lost lists ?q in its head, and no clause of its body uses it" '[:find ?p :in $ % :where [?p :name _]]
            '[[(lost ?p ?q) [?p :name _]]]]
           ["Rule mixed is defined with 1 and with 2 arguments" '[:find ?p :in $ % :where [?p :name _]]
            '[[(mixed ?p) [?p :name _]] [(mixed ?p ?q) [?p :boss ?q]]]]
           ["Rule up calls itself, through up → up." '[:find ?a ?b :in $ % :where (up ?a ?b)]
            '[[(up ?a ?b) [?a :boss ?b]] [(up ?a ?b) [?a :boss ?m] (up ?m ?b)]]]
           ["Rule a calls itself, through a → b → c → a." '[:find ?x :in $ % :where (a ?x)]
            '[[(a ?x) (b ?x)] [(b ?x) [?x :name _] (c ?x)] [(c ?x) (or (a ?x) [?x :level 1])]]]
           ["d/closure" '[:find ?a ?b :in $ % :where (up ?a ?b)] '[[(up ?a ?b) [?a :boss ?m] (up ?m ?b)]]]
           ["not takes one pattern" '[:find ?p :in $ % :where [?p :name _] (not (senior ?p))] rules]
           ["not takes one pattern" '[:find ?p :in $ % :where [?p :name _] (not (colleague ?p 1))] rules]
           ["not takes one pattern" '[:find ?p :in $ % :where [?p :name _] (not (unranked ?p))] rules]
           ;; _ cannot say that two places hold the same value.
           ["A rule called inside not gives one pattern, in which a variable of its own or one that the call leaves blank is written _. ?m stands twice in [?m :boss ?m]"
            '[:find ?p :in $ % :where [?p :name _] (not (own-boss _))] rules]
           ["?x stands twice in [?x :boss ?x]" '[:find ?p :in $ % :where [?p :name _] (not (lonely _))]
            '[[(lonely ?x) (self ?x)] [(self ?m) [?m :boss ?m]]]]
           ["given no rules" '[:find ?p :where [?p :name _] (not (flagged ?p))]]
           ["given no rules" '[:find ?p :where [?p :name _] (or [?p :dept :ops] (not ($ flagged ?p)))]]
           ["After $ a call names its rule, as in ($ rule ?x)" '[:find ?p :in $ % :where [?p :name _] ($)] rules]
           ["After $ a call names its rule, as in ($ rule ?x)" '[:find ?p :in $ % :where [?p :name _] ($ 5 ?p)] rules]
           ["An argument of a call is a variable, a constant or _. (foo) is a list, and a call does not evaluate one"
            '[:find ?p :in $ % :where (has ?p (foo))] rules]
           ["An argument of a call is a variable, a constant or _. (inc 1) is a list"
            '[:find ?p :in $ % :where [?p :name _] (not (has ?p (inc 1)))] rules]
           ["A clause of a rule is a vector or a list. Rule r holds :oops" '[:find ?p :in $ % :where [?p :name _]]
            '[[(r ?p) :oops [?p :name _]]]]
           ["A clause of a rule is a vector or a list. Rule r holds 7" '[:find ?p :in $ % :where [?p :name _]]
            '[[(r ?p) [?p :name _] 7]]]
           ["A clause of a rule is a vector or a list. Rule r holds \"text\"" '[:find ?p :in $ % :where [?p :name _]]
            '[[(r ?p) "text" [?p :name _]]]]
           ["A clause of a rule is a vector or a list. Rule r holds true" '[:find ?p :in $ % :where [?p :name _]]
            '[[(r ?p) [?p :name _] true]]]

           ["A clause of a rule is a vector or a list. Rule r holds ?q" '[:find ?p :in $ % :where [?p :name _]]
            '[[(r ?p) [?p :name _] ?q]]]
           ;; The vector of variables that arrive bound comes first, and holds one or more.
           ["The head of rule r can begin with a vector of the variables that arrive bound, as in [(r [?a ?b] ?c) …]. The vector comes first and holds at least one variable"
            '[:find ?p :in $ % :where [?p :name _]] '[[(r ?p [?q]) [?p :boss ?q]]]]
           ["The head of rule r can begin with a vector" '[:find ?p :in $ % :where [?p :name _]]
            '[[(r [?q] [?p]) [?p :boss ?q]]]]
           ["The head of rule r can begin with a vector" '[:find ?p :in $ % :where [?p :name _]]
            '[[(r [] ?p) [?p :name _]]]]
           ["The head of rule r can begin with a vector" '[:find ?p :in $ % :where [?p :name _]]
            '[[(r [[?p]]) [?p :name _]]]]
           ["A rule is [(name ?variable …) clause …]" '[:find ?p :in $ % :where [?p :name _]] '[[(r) [?p :name _]]]]
           ["The head of rule r can begin with a vector" '[:find ?p :in $ % :where [?p :name _]] '[[(r []) [?p :name _]]]]
           ["The head of rule r lists each of its variables once" '[:find ?p :in $ % :where [?p :name _]]
            '[[(r [?p ?p]) [?p :name _]]]]
           ;; The cycle is named from where it begins, wherever it was entered.
           ["Rule a calls itself, through a → b → a. A call" '[:find ?x :in $ % :where (start ?x)]
            '[[(start ?x) [?x :name _] (a ?x)] [(a ?x) (b ?x)] [(b ?x) [?x :name _] (a ?x)]]]
           ["Expected [entity known-attribute value]. The clause comes from a call to rule odd"
            '[:find ?p :in $ % :where (odd ?p)] '[[(odd ?p) [?p :nope 1]]]]

           ["Expected a binary predicate or an arithmetic expression with a fresh output. The clause comes from a call to rule big"
            '[:find ?p :in $ % :where (big ?p)] '[[(big ?p) [?p :level 9]] [(big ?p) [(> ?p 5)]]]]
           ["Expected a binary predicate or an arithmetic expression with a fresh output. The clause comes from a call to rule big"
            '[:find ?p :in $ % :where (big ?p)] '[[(big ?p) [(> ?p 5)]]]]

           ["Invalid :find term or unbound variable" '[:find ?l :in $ % :where (senior ?p)] rules]
           ;; What an or-join cannot list is refused in a rule as it is in a query.
           ["Expected (or-join [?variable …] branch …). The clause comes from a call to rule needs"
            '[:find ?p ?l :in $ % :where [?p :level ?l] (needs ?p ?l)]
            '[[(needs ?p ?l) (or-join [[?l] ?p] [?p :dept :eng] (and [?p :city "Oslo"] [(> ?l 2)]))]]]
           ["Expected (or-join [?variable …] branch …). The clause comes from a call to rule needs"
            '[:find ?p :in $ % :where (needs ?p 3)]
            '[[(needs ?p ?l) (or-join [[?l] ?p] [?p :dept :eng] (and [?p :city "Oslo"] [(> ?l 2)]))]]]]]
    (let [said (message #(apply d/q query db inputs))]
      (is (and (some? said) (str/includes? said expected) (not (str/starts-with? said "RAW")))
          (str (pr-str query) " said " (pr-str said)))
      (testing "and a view of it is refused in the same words"
        (is (= said (message #(apply d/materialise db :v query inputs))) (pr-str query))))))
