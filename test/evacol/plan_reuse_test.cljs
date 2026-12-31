(ns evacol.plan-reuse-test
  "A fresh query keeps the plan it compiled to and gives it the inputs of
   each call. The plan of a query object is found by the object, and the
   plan of a query that is built anew for each call is found by its
   value. Whichever way a plan is found, the call must give what the same
   call gives when the query is compiled for it: the same result, or the
   same refusal."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.core :as d]
            [evacol.query :as query]))

(def ^:private schema
  {:name {:type :string} :email {:type :string :unique? true} :team {:type :string :index? true}
   :age {:type :int} :score {:type :double} :role {:type :keyword} :active {:type :boolean}
   :boss {:type :ref} :tags {:type :keyword :many? true} :note {:type :any}})

;; The same attributes with other types and other indexes, so that the
;; same query compiles to other access paths.
(def ^:private other-schema
  (assoc schema :name {:type :string :index? true} :team {:type :string}
         :age {:type :long} :role {:type :any}))

(defn- staff [schema n]
  (d/db-with (d/empty-db schema)
             (mapv (fn [i]
                     (cond-> {:db/id i :name (str "N" (mod i 7)) :email (str "p" i "@x.com")
                              :team (str "T" (mod i 4)) :age (+ 20 (mod (* i 7) 30))
                              :role (if (odd? i) :dev :ops) :active (zero? (mod i 3))
                              :tags (filterv some? [(when (even? i) :a) (when (zero? (mod i 5)) :b)])
                              :note (if (zero? (mod i 6)) [:n i] i)}
                       (pos? (mod i 4)) (assoc :score (/ (mod (* i 37) 100) 4))
                       (< 1 i) (assoc :boss (quot i 2))))
                   (range 1 (inc n)))))

;; Three databases used in turn. The second has an equal schema that is
;; another object, and the third another schema.
(def ^:private dbs [(staff schema 30) (staff schema 24) (staff other-schema 30)])

(defn- copied
  "The same form as a new object, all the way down."
  [form]
  (cond (vector? form) (mapv copied form)
        (seq? form) (apply list (map copied form))
        (map? form) (into {} (map (fn [[k v]] [(copied k) (copied v)])) form)
        :else form))

(defn- outcome
  "What a call gives: its result with the type of the result, or its
   refusal with what the refusal holds."
  [f]
  (try (let [r (f)] [:ok r (type r)])
       (catch :default e [:refused (ex-message e) (ex-data e)])))

(defn- compiled-for
  "The call with the query compiled for it, as d/q runs a query that it
   has no plan for."
  [query db args]
  (outcome #(query/batch db (query/compile-query db (copied query) (seq args)))))

(def ^:private rules
  '[[(named ?e ?n) [?e :name ?n]]
    [(lead ?e) [?e :tags :b]]
    [(lead ?e) [?e :role :ops] [?e :active true]]])

(def ^:private pools
  "Arguments by the kind of :in binding they are given to. Each pool
   holds values that the binding takes, values of other kinds, values
   that are absent from the data and values that are refused."
  {:scalar [1 2 7 12 24 30 31 0 -1 1.5 25 40 4294967296 "N1" "N3" "T1" "T2" "p4@x.com" "" "zz" "N"
            :dev :ops :a :b :nope true false nil [:email "p4@x.com"] [:n 6] [] #{1} {:a 1} 'sym
            (uuid "0e3a4f5c-0000-4000-8000-000000000001") ##NaN ##Inf (js-obj) (to-array [1]) (map inc [0 1])]
   :amount [0 1 2 3 5 100 -1 1.5 nil "2" :k [1] ##Inf]
   :collection [[1 2 3] #{4 5} '(6 7) [] ["N1" "N2"] [:dev] ["T1" "T3"] [25 40] (map inc [0 1]) nil 5 "str"
                [[1 2]] [1 nil] (to-array [1 2]) [1 (js-obj)] (range 1 20)]
   :relation [[["T1" :dev]] [["T2" :ops] ["T0" :dev]] [] [[1]] [[1 2 3]] #{["T3" :dev]} nil 3 [5]
              [["T1" nil]] (list ["T1" :ops] '("T2" :dev))]
   :tuple [["T1" :dev] ["T2" :ops] [1 2] [1] nil '("T3" :ops) 5 [1 2 3] ["T1" (js-obj)]]
   :pattern [[:name] [:name :age] [:db/id {:boss [:name]}] '[*] :name nil [:nope] "name"]
   :rules [rules (copied rules) rules
           '[[(named ?e ?n) [?e :email ?n]] [(lead ?e) [?e :tags :a]]]
           nil 5 (map identity rules) '[[(named ?e) [?e :name _]]]]})

(def ^:private cases
  "A query, the kind of each of its inputs, and arguments that it takes."
  [['[:find ?n ?a :in $ ?e :where [?e :name ?n] [?e :age ?a]] [:scalar] [7]]
   ['[:find ?e :in $ ?n :where [?e :name ?n]] [:scalar] ["N1"]]
   ['[:find ?e ?a :in $ ?t :where [?e :team ?t] [?e :age ?a]] [:scalar] ["T1"]]
   ['[:find ?e :in $ ?m :where [?e :email ?m]] [:scalar] ["p4@x.com"]]
   ['[:find ?e ?a :in $ ?min :where [?e :age ?a] [(> ?a ?min)]] [:scalar] [40]]
   ['[:find ?e :in $ ?v :where [?e :age ?a] [(= ?a ?v)]] [:scalar] [27]]
   ['[:find ?e :in $ ?v :where [?e :note ?x] [(not= ?x ?v)]] [:scalar] [[:n 6]]]
   ['[:find ?e ?n :in $ ?p :where [?e :name ?n] [(starts-with? ?n ?p)]] [:scalar] ["N"]]
   ['[:find ?e :in $ ?v :where [?e :role ?v] [?e :active true]] [:scalar] [:dev]]
   ['[:find [?e ...] :in $ ?r :where [?e :role ?r]] [:scalar] [:ops]]
   ['[:find [?n ?a] :in $ ?e :where [?e :name ?n] [?e :age ?a]] [:scalar] [2]]
   ['[:find ?n . :in $ ?e :where [?e :name ?n]] [:scalar] [2]]
   ['[:find ?e ?a :keys id age :in $ ?t :where [?e :team ?t] [?e :age ?a]] [:scalar] ["T2"]]
   ['[:find (count ?e) :in $ ?t :where [?e :team ?t]] [:scalar] ["T2"]]
   ['[:find ?t (count ?e) (sum ?a) :in $ ?r :where [?e :role ?r] [?e :team ?t] [?e :age ?a]] [:scalar] [:dev]]
   ['[:find ?r (count ?e) :in $ ?r :where [?e :role ?r]] [:scalar] [:dev]]
   ['[:find (sum ?a) :with ?e :in $ ?t :where [?e :team ?t] [?e :age ?a]] [:scalar] ["T1"]]
   ['[:find ?e ?v :in $ ?v :where [?e :role :dev]] [:scalar] ["shown"]]
   ['[:find ?e :in $ ?t ?r :where [?e :team ?t] (not [?e :role ?r])] [:scalar :scalar] ["T1" :ops]]
   ['[:find ?e :in $ ?g :where [?e :role :dev] (not [?e :tags ?g])] [:scalar] [:b]]
   ['[:find ?e :in $ ?t ?n :where (or [?e :team ?t] [?e :name ?n])] [:scalar :scalar] ["T1" "N3"]]
   ['[:find ?e :in $ ?t :where [?e :team ?t] (or-join [?e] [?e :tags :a] (and [?e :boss ?b] [?b :role :ops]))]
    [:scalar] ["T1"]]
   ['[:find ?e ?s :in $ ?t ?d :where [?e :team ?t] [(get-else $ ?e :score ?d) ?s]] [:scalar :scalar] ["T0" -1]]
   ['[:find ?e :in $ ?e :where [?e :name _] [(missing? $ ?e :score)]] [:scalar] [4]]
   ['[:find ?e ?x :in $ ?k :where [?e :age ?a] [(+ ?a ?k) ?x]] [:scalar] [2]]
   ['[:find ?e ?n :in $ % ?t :where [?e :team ?t] (named ?e ?n)] [:rules :scalar] [rules "T1"]]
   ['[:find ?e :in $ ?t % :where [?e :team ?t] (lead ?e)] [:scalar :rules] ["T2" rules]]
   ['[:find ?e :in $ % [?t ...] :where [?e :team ?t] (lead ?e)] [:rules :collection] [rules ["T1" "T2"]]]
   ['[:find (pull ?e [:name :age {:boss [:name]}]) :in $ ?e :where [?e :name _]] [:scalar] [7]]
   ['[:find (pull ?b [:name]) ?e :in $ ?t :where [?e :team ?t] [?e :boss ?b]] [:scalar] ["T1"]]
   ['[:find (pull ?v [:name]) :in $ ?v :where [_ :role :dev]] [:scalar] [3]]
   ['[:find (pull ?e ?p) :in $ ?e ?p :where [?e :name _]] [:scalar :pattern] [7 [:name]]]
   ['[:find ?e ?a :in $ ?t :where [?e :team ?t] [?e :age ?a] :order-by [?a :desc] ?e :limit 3] [:scalar] ["T1"]]
   ['[:find ?e ?a :in $ ?t ?k ?o :where [?e :team ?t] [?e :age ?a] :order-by ?a ?e :limit ?k :offset ?o]
    [:scalar :amount :amount] ["T1" 3 1]]
   ['[:find ?e . :in $ ?k :where [?e :age _] :order-by ?e :limit ?k] [:amount] [3]]
   ['[:find [?e ...] :in $ ?o :where [?e :role :dev] :order-by [?e :desc] :offset ?o] [:amount] [2]]
   ['[:find ?n ?a :in $ [?e ...] :where [?e :name ?n] [?e :age ?a]] [:collection] [[1 2 3]]]
   ['[:find ?e :in $ [?t ...] ?r :where [?e :team ?t] [?e :role ?r]] [:collection :scalar] [["T1" "T3"] :dev]]
   ['[:find ?t (count ?e) :in $ [?t ...] :where [?e :team ?t]] [:collection] [["T1" "T3"]]]
   ['[:find ?e ?n :in $ [?n ...] :where [?e :boss ?b] [?b :name ?n]] [:collection] [["N1" "N2"]]]
   ['[:find ?e ?x :in $ [?x ...] :where [?e :age ?a] [(< ?a ?x)]] [:collection] [[25 40]]]
   ['[:find ?e :in $ [?x ...] :where [?e :role :ops] [?e :active true]] [:collection] [[1 2]]]
   ['[:find ?e ?a :in $ [[?t ?r]] :where [?e :team ?t] [?e :role ?r] [?e :age ?a]] [:relation] [[["T1" :dev]]]]
   ['[:find ?e :in $ [?t ?r] :where [?e :team ?t] [?e :role ?r]] [:tuple] [["T1" :dev]]]
   ['[:find ?e ?a :in $ [?t ?k] :where [?e :team ?t] [?e :age ?a] :order-by ?e :limit ?k] [:tuple] [["T1" 2]]]
   ['[:find ?e :where [?e :role :dev] [?e :active true]] [] []]
   ;; Refused whatever it is given.
   ['[:find ?e :in $ ?x :where [?e :nope ?x]] [:scalar] nil]])

(defn- stream
  "A function that gives the next number of a seeded sequence."
  [seed]
  (let [state (volatile! seed)]
    (fn [n] (mod (vswap! state #(mod (* 16807 %) 2147483647)) n))))

(deftest a-plan-that-is-used-again-gives-what-compiling-gives
  (let [draw (stream 20261230)
        found (volatile! 0)
        refused (volatile! 0)]
    (doseq [[query kinds good] cases]
      (when good
        (is (= :ok (first (compiled-for query (first dbs) good))) (str "The case runs: " (pr-str query))))
      (let [inline (copied query)]
        (dotimes [call 24]
          (let [which (if (< call 6) 0 (draw 3))
                db (nth dbs which)
                args (cond
                       (and good (zero? (mod call 5))) good
                       ;; One argument too many, or one too few.
                       (= call 13) (conj (mapv #(first (pools %)) kinds) 1)
                       (= call 17) (vec (rest (mapv #(first (pools %)) kinds)))
                       :else (mapv #(let [pool (pools %)] (nth pool (draw (count pool)))) kinds))
                expected (compiled-for query db args)
                held (outcome #(apply d/q inline db args))
                anew (outcome #(apply d/q (copied query) db args))
                label (str (pr-str query) " given " (pr-str args) " at call " call
                           " on database " which " of " (count dbs))]
            (if (= :ok (first expected))
              (let [result (second expected)]
                (when (if (coll? result) (seq result) (some? result)) (vswap! found inc)))
              (vswap! refused inc))
            (is (= expected held) (str "One query object: " label))
            (is (= expected anew) (str "A new equal vector: " label))))))
    ;; The calls are not all empty or all refused.
    (is (< 200 @found))
    (is (< 150 @refused))))

(defn- compiles
  "How many times the query compiler runs while f does."
  [f]
  (let [compile query/compile-query
        calls (volatile! 0)]
    (with-redefs [query/compile-query (fn [& args] (vswap! calls inc) (apply compile args))]
      (f))
    @calls))

(deftest a-query-is-compiled-once-for-inputs-of-every-kind
  (let [db (first dbs)]
    (testing "a scalar input that changes its value and its kind"
      (let [q '[:find ?e ?unique-1 :in $ ?unique-1 :where [?e :age ?a] [(= ?a ?unique-1)]]]
        (is (= 1 (compiles #(doseq [x [27 "N1" :dev 27 [:n 6] 1.5 true]] (d/q q db x)))))))
    (testing "a query vector that is built anew for each call is kept when it is compiled a second time"
      (is (= 2 (compiles #(dotimes [i 6]
                            (d/q [:find '?e '?unique-2 :in '$ '?unique-2 :where ['?e :age '?unique-2]] db (+ 20 i))))))
      (is (= 2 (compiles #(doseq [xs [[1 2] #{3} '(4 5) (map inc [0 1])]]
                            (d/q '[:find ?n ?unique-3 :in $ [?unique-3 ...] :where [?unique-3 :name ?n]] db xs))))))
    (testing "a collection, a relation and a tuple"
      (let [q '[:find ?n ?unique-3 :in $ [?unique-3 ...] :where [?unique-3 :name ?n] [?unique-3 :role :dev]]]
        (is (= 1 (compiles #(doseq [xs [[1 2] #{3} '(4 5) (map inc [0 1])]] (d/q q db xs))))))
      (let [q '[:find ?unique-4 :in $ [[?t ?r]] :where [?unique-4 :team ?t] [?unique-4 :role ?r]]]
        (is (= 1 (compiles #(doseq [xs [[["T1" :dev]] [["T2" :ops] ["T3" :dev]]]] (d/q q db xs))))))
      (let [q '[:find ?unique-5 :in $ [?t ?r] :where [?unique-5 :team ?t] [?unique-5 :role ?r]]]
        (is (= 1 (compiles #(doseq [xs [["T1" :dev] ["T2" :ops]]] (d/q q db xs)))))))
    (testing "rules that are equal and another object, beside a scalar that changes"
      (let [q '[:find ?unique-6 :in $ % ?t :where [?unique-6 :team ?t] (lead ?unique-6)]]
        (is (= 1 (compiles #(doseq [t ["T1" "T2" "T3"]] (d/q q db (copied rules) t)))))))
    (testing "a limit and an offset that are inputs"
      (let [q '[:find ?unique-7 :in $ ?k ?o :where [?unique-7 :role :dev] :order-by ?unique-7 :limit ?k :offset ?o]]
        (is (= 1 (compiles #(doseq [[k o] [[1 0] [3 2] [0 0] [100 1]]] (d/q q db k o)))))))
    (testing "what is compiled for each call, as it was"
      ;; A pull pattern that is an input is read into the plan.
      (is (= 3 (compiles #(dotimes [_ 3]
                            (d/q '[:find (pull ?unique-8 ?p) :in $ ?unique-8 ?p :where [?unique-8 :name _]] db 7 [:name])))))
      ;; A collection with no element makes a plan with nothing to run.
      (is (= 3 (compiles #(dotimes [_ 3]
                            (d/q '[:find ?unique-9 :in $ [?unique-9 ...] :where [?unique-9 :name _]] db [])))))
      (let [q '[:find ?unique-11 :in $ [?unique-11 ...] :where [?unique-11 :name _]]]
        (is (= 3 (compiles #(doseq [xs [[1] [] []]]
                              (is (= (if (seq xs) #{[1]} #{}) (d/q q db xs))))))))
      ;; Another schema is another plan.
      (is (= 3 (compiles #(doseq [db dbs] (d/q '[:find ?unique-10 :where [?unique-10 :role :dev]] db))))))))

(def ^:private twins
  "A query, and the same query with a vector where a list belongs or a
   list where a vector belongs. In ClojureScript the two are equal and
   hash alike. The second of each pair is refused."
  [['[:find ?e :where [?e :age ?a] [(> ?a 25)]] '[:find ?e :where [?e :age ?a] [[> ?a 25]]]]
   ['[:find ?e :where [?e :role :dev] (not [?e :tags :a])] '[:find ?e :where [?e :role :dev] [not [?e :tags :a]]]]
   ['[:find ?e :where (or [?e :role :dev] [?e :tags :a])] '[:find ?e :where [or [?e :role :dev] [?e :tags :a]]]]
   ['[:find (count ?e) :where [?e :role :dev]] '[:find [count ?e] :where [?e :role :dev]]]
   ['[:find [?e ...] :where [?e :role :dev]] '[:find (?e ...) :where [?e :role :dev]]]
   ['[:find ?e :where [?e :role :dev] [?e :active true]] '[:find ?e :where (?e :role :dev) [?e :active true]]]])

(deftest a-list-does-not-find-the-plan-of-a-vector
  (let [db (first dbs)]
    (is (= '(1 2) [1 2]))
    (is (= (hash '(1 2)) (hash [1 2])))
    (doseq [[good bad] twins]
      (let [expected (compiled-for bad db nil)]
        (is (= good bad))
        (is (= :refused (first expected)) (pr-str bad))
        ;; The plan of the twin is kept once the twin has been compiled twice.
        (testing "after its twin"
          (dotimes [_ 3] (is (= :ok (first (outcome #(d/q (copied good) db))))))
          (is (= 0 (compiles #(d/q (copied good) db))))
          (dotimes [_ 2]
            (is (= expected (outcome #(d/q (copied bad) db))) (pr-str bad)))
          (is (= 0 (compiles #(d/q (copied good) db)))))
        (testing "before its twin"
          (let [good (conj good '[?e :name _])
                bad (conj bad '[?e :name _])
                expected (compiled-for bad db nil)]
            (is (= :refused (first expected)))
            (dotimes [_ 2]
              (is (= expected (outcome #(d/q (copied bad) db)))))
            (dotimes [_ 3]
              (is (= (compiled-for good db nil) (outcome #(d/q (copied good) db)))))
            (is (= expected (outcome #(d/q (copied bad) db))))))))
    (is (= "Expected [entity known-attribute value]"
           (second (outcome #(d/q '[:find ?e :where [?e :age ?a] [[> ?a 25]]] db)))))
    (testing "rules find the plan that was compiled with them in the same way"
      (let [q '[:find ?e ?n :in $ % :where (twin-named ?e ?n) [?e :role :ops]]
            good '[[(twin-named ?e ?n) [?e :name ?n]]]
            others ['[[[twin-named ?e ?n] [?e :name ?n]]]
                    '[[(twin-named ?e ?n) (?e :name ?n)]]
                    '[((twin-named ?e ?n) [?e :name ?n])]]]
        (doseq [rules others]
          (is (= good rules))
          (dotimes [_ 2] (is (= :ok (first (outcome #(d/q q db (copied good)))))))
          (is (= (compiled-for q db [rules]) (outcome #(d/q q db rules))) (pr-str rules))
          (is (= (compiled-for q db [good]) (outcome #(d/q q db (copied good))))))
        (is (= :refused (first (compiled-for q db [(first others)]))))
        (is (= :refused (first (compiled-for q db [(second others)]))))))
    (testing "every type counts, all the way down"
      (let [base '[:find ?e :in $ ?x :where [?e :note [:n 6]] [?e :role :dev] [?e :name "N1"]]
            others ['[:find ?e :in $ ?x :where [?e :note (:n 6)] [?e :role :dev] [?e :name "N1"]]
                    '[:find ?e :in $ ?x :where [?e :note [:n 6]] [?e :role "dev"] [?e :name "N1"]]
                    '[:find ?e :in $ ?x :where [?e :note [:n 6]] [?e :role dev] [?e :name "N1"]]
                    '[:find ?e :in $ ?x :where [?e :note [:n 6]] [?e :role :dev] [?e :name N1]]
                    '[:find ?e :in $ ?x :where [?e :note [:n "6"]] [?e :role :dev] [?e :name "N1"]]
                    '[:find ?e :in $ ?x :where [?e :note #{:n 6}] [?e :role :dev] [?e :name "N1"]]
                    '[:find ?e :in $ ?x :where [?e :note {:n 6}] [?e :role :dev] [?e :name "N1"]]
                    '[:find (pull ?e [{:boss [:name]}]) :in $ ?x :where [?e :role :dev]]
                    '[:find (pull ?e [{:boss (:name)}]) :in $ ?x :where [?e :role :dev]]
                    '[:find (pull ?e [{(:boss) [:name]}]) :in $ ?x :where [?e :role :dev]]
                    '[:find ?e :in $ ?x :where [?e :note #{[:n 6]}] [?e :role :dev]]
                    '[:find ?e :in $ ?x :where [?e :note #{(:n 6)}] [?e :role :dev]]
                    '[:find ?e :in $ ?x :where [?e :note {[:n 6] [1]}] [?e :role :dev]]
                    '[:find ?e :in $ ?x :where [?e :note {(:n 6) [1]}] [?e :role :dev]]
                    '[:find ?e :in $ ?x :where [?e :note {[:n 6] (1)}] [?e :role :dev]]]]
        (dotimes [_ 3] (d/q (copied base) db 1))
        (dotimes [_ 3]
          (doseq [q others]
            (is (= (compiled-for q db [1]) (outcome #(d/q (copied q) db 1))) (pr-str q))))))))

(deftest the-plans-found-by-value-have-a-bound
  (let [db (first dbs)
        recent @#'d/recent
        most @#'d/most
        ;; A constant in the text of the query, another for each call.
        make (fn [i] [:find '?e :where ['?e :age (+ 1000 i)]])
        beyond 40]
    ;; A query takes its place when it is compiled, and its plan is kept
    ;; there when it is compiled again.
    (is (= (* 2 (+ most beyond))
           (compiles #(dotimes [i (+ most beyond)] (dotimes [_ 3] (d/q (make i) db))))))
    (is (= most (.-size recent)))
    (testing "a plan that was added lately is still found"
      (is (= 0 (compiles #(d/q (make (+ most beyond -1)) db))))
      (is (= 0 (compiles #(d/q (make beyond) db)))))
    (testing "the plans that were added first are gone, and a query that is compiled again is kept again"
      (is (= 2 (compiles #(dotimes [_ 4] (d/q (make 0) db)))))
      (is (= 2 (compiles #(dotimes [_ 4] (d/q (make (dec beyond)) db)))))
      (is (= 0 (compiles #(d/q (make 0) db))))
      (is (= most (.-size recent))))
    (testing "a query that is built once takes a place and leaves no plan"
      (dotimes [i 8] (d/q (make (+ 9000 i)) db))
      (is (= most (.-size recent)))
      (is (= 8 (count (filter true? (es6-iterator-seq (.values recent)))))))
    (testing "a query that is refused takes the place of no plan"
      (let [lately (fn [] (compiles #(dotimes [i 8] (d/q (make (+ most beyond -1 (- i))) db))))]
        (is (= 0 (lately)))
        (dotimes [i (* 2 most)]
          (is (= :refused (first (outcome #(d/q [:find '?e :where ['?e :no-such-attribute i]] db))))))
        (is (= most (.-size recent)))
        (is (= 0 (lately)))))
    (testing "a query object keeps its plan when the bound has pushed it out"
      (let [q (make -1)]
        (d/q q db)
        (dotimes [i (+ most 1)] (d/q (make (+ 5000 i)) db))
        (is (= 0 (compiles #(d/q q db))))
        (is (= 1 (compiles #(d/q (make -1) db))))))
    (testing "a plan that is found moves to the newest place, so the plan that goes is the one found longest ago"
      (let [kept (fn [i] [:find '?e :where ['?e :age (+ 20000 i)]])]
        (dotimes [i most] (dotimes [_ 2] (d/q (kept i) db)))
        ;; The first of them is found, and is then the newest.
        (is (= 0 (compiles #(d/q (kept 0) db))))
        (dotimes [_ 2] (d/q (kept most) db))
        (is (= 0 (compiles #(d/q (kept 0) db))))
        (is (= 1 (compiles #(d/q (kept 1) db))))))))

(deftest a-set-a-map-and-a-uuid-in-the-text-of-a-query-are-compared-as-what-they-are
  ;; A column of type :any holds a set, a map or a UUID, so a query can
  ;; name one in a pattern or in an expression, and a pull pattern holds
  ;; a map. Each query below is built anew for each call, value and all.
  (let [db (d/db-with (d/empty-db {:held {:type :any} :name {:type :string} :boss {:type :ref}})
                      [{:db/id 1 :held #{:a :b} :name "one"}
                       {:db/id 2 :held #{:a :c} :name "two" :boss 1}
                       {:db/id 3 :held (uuid "0e3a4f5c-0000-4000-8000-000000000001") :name "three" :boss 1}
                       {:db/id 4 :held (uuid "0e3a4f5c-0000-4000-8000-000000000002") :name "four" :boss 2}
                       {:db/id 5 :held {:k 1} :name "five" :boss 2}
                       {:db/id 6 :held {:k 2} :name "six" :boss 3}])
        a-set (fn [k] (if (zero? k) #{:a :b} #{:a :c}))
        a-uuid (fn [k] (uuid (str "0e3a4f5c-0000-4000-8000-00000000000" (inc k))))
        kinds [["a set in a pattern" (fn [k] [:find '?e :where ['?e :held (a-set k)]])]
               ["a set in an expression" (fn [k] [:find '?e :where ['?e :held '?x] [(list '= '?x (a-set k))]])]
               ["a UUID in a pattern" (fn [k] [:find '?e :where ['?e :held (a-uuid k)]])]
               ["a UUID in an expression" (fn [k] [:find '?e :where ['?e :held '?x] [(list '= '?x (a-uuid k))]])]
               ["a map in a pattern" (fn [k] [:find '?e :where ['?e :held {:k (inc k)}]])]
               ["a map in a pull pattern"
                (fn [k] [:find (list 'pull '?e [:name {:boss (if (zero? k) [:name] [:db/id])}]) :where ['?e :name "six"]])]]]
    (doseq [[label make] kinds]
      (testing label
        (let [one (compiled-for (make 0) db nil)
              other (compiled-for (make 1) db nil)]
          (is (= :ok (first one) (first other)))
          (is (seq (second one)))
          (is (not= (second one) (second other)))
          ;; Compiled twice, as any inline query is, and found from then on.
          (is (= 2 (compiles #(dotimes [_ 5] (is (= one (outcome (fn [] (d/q (make 0) db)))))))))
          ;; The query that differs only in that value has a plan of its own.
          (is (= 2 (compiles #(dotimes [_ 5] (is (= other (outcome (fn [] (d/q (make 1) db)))))))))
          (is (= 0 (compiles #(dotimes [_ 2]
                                (is (= one (outcome (fn [] (d/q (make 0) db)))))
                                (is (= other (outcome (fn [] (d/q (make 1) db))))))))))))
    (testing "a sorted map is not looked into, and its query gets the compiler's answer"
      ;; A number that hashes as the keyword does gives the two queries one
      ;; place, and a sorted map cannot compare a keyword with its number.
      ;; The compiler refuses a sorted map, and the comparison of the two
      ;; queries comes before the compiler, so it must not throw.
      (let [good (fn [] [:find '?e :where ['?e :held {:y 1 :z 2}]])
            bad (fn [] [:find '?e :where ['?e :held (sorted-map (hash :y) 1 (hash :z) 2)]])
            expected (outcome #(query/batch db (query/compile-query db (bad) nil)))]
        (is (= (@#'d/form-hash (good)) (@#'d/form-hash (bad))))
        (is (= [:refused "Queries and inputs must use immutable finite values"] (pop expected)))
        (dotimes [_ 3] (d/q (good) db))
        (is (= 0 (compiles #(d/q (good) db))))
        (dotimes [_ 2] (is (= expected (outcome #(d/q (bad) db)))))))
    (testing "a sorted set is not looked into either"
      (let [good (fn [] [:find '?e :where ['?e :held #{:x :y :z}]])
            bad (fn [] [:find '?e :where ['?e :held (sorted-set (hash :x) (hash :y) (hash :z))]])
            expected (outcome #(query/batch db (query/compile-query db (bad) nil)))]
        (is (= (@#'d/form-hash (good)) (@#'d/form-hash (bad))))
        (is (= :ok (first expected)))
        (dotimes [_ 3] (d/q (good) db))
        (is (= 0 (compiles #(d/q (good) db))))
        (dotimes [_ 2] (is (= expected (outcome #(d/q (bad) db)))))))
    (testing "a sorted map in a pull pattern gets what the compiler says of it"
      (let [good (fn [] [:find (list 'pull '?e [:name {:boss [:name]}]) :where ['?e :name "six"]])
            bad (fn [] [:find (list 'pull '?e [:name (sorted-map (hash :boss) [:name])]) :where ['?e :name "six"]])
            expected (outcome #(query/batch db (query/compile-query db (bad) nil)))]
        (is (= (@#'d/form-hash (good)) (@#'d/form-hash (bad))))
        (is (= [:refused "Queries and inputs must use immutable finite values"] (pop expected)))
        (dotimes [_ 3] (d/q (good) db))
        (dotimes [_ 2] (is (= expected (outcome #(d/q (bad) db)))))))
    (testing "a date is no immutable value, so a query that holds one is refused each time"
      (let [q (fn [] [:find '?e :where ['?e :held (js/Date. 0)]])]
        (dotimes [_ 3]
          (is (= [:refused "Queries and inputs must use immutable finite values"]
                 (pop (outcome #(d/q (q) db))))))))))

(deftest rules-that-differ-in-a-number-or-a-string-are-other-rules
  ;; No hash stands between two sets of rules, so the comparison alone
  ;; tells them apart.
  (let [db (first dbs)
        q '[:find ?e :in $ % :where (old ?e)]]
    (doseq [[one found other found-other]
            [['[[(old ?e) [?e :age 30]]] #{[10]} '[[(old ?e) [?e :age 40]]] #{[20]}]
             ['[[(old ?e) [?e :email "p3@x.com"]]] #{[3]} '[[(old ?e) [?e :email "p4@x.com"]]] #{[4]}]]]
      (is (= 4 (compiles #(dotimes [_ 2]
                            (is (= found (d/q q db (copied one))))
                            (is (= found-other (d/q q db (copied other)))))))))))

(deftest a-query-that-had-to-be-copied-is-compiled-on-each-call
  ;; A query that holds a lazy sequence is not immutable as it is given.
  ;; The compiler reads a copy, and nothing is kept for the object, which
  ;; could be read differently the next time.
  (let [db (first dbs)
        q [:find '?e :in '$ '?min :where ['?e :age '?a] [(map identity '(> ?a ?min))]]
        mins [40 45 48]
        expected (mapv #(compiled-for q db [%]) mins)]
    (is (every? #(= :ok (first %)) expected))
    (is (seq (second (expected 2))))
    (is (not= (second (expected 0)) (second (expected 2))))
    (is (= 3 (compiles #(dotimes [i 3]
                          (is (= (expected i) (outcome (fn [] (d/q q db (mins i))))))))))))

(deftest queries-that-are-seen-once-do-not-push-out-the-queries-in-use
  ;; Thirty queries are written inline and used in turn, and each call is
  ;; followed by a query that no other call makes. Each of the thirty is
  ;; compiled twice, as any inline query is, and never again.
  (let [db (first dbs)
        hot (fn [k] [:find '?e :where ['?e :age (+ 30000 k)] ['?e :role :dev]])
        once (fn [i] [:find '?e :where ['?e :age (+ 40000 i)]])
        calls 12000]
    (is (= (+ calls 60)
           (compiles #(dotimes [i calls]
                        (d/q (hot (mod i 30)) db)
                        (d/q (once i) db)))))))

(deftest a-refused-query-is-refused-again-in-the-same-words
  (let [db (first dbs)
        recent @#'d/recent
        bad (fn [] [:find '?e :where ['?e :no-such-attribute 1]])
        windowed (fn [] [:find '?e :in '$ '?refused-k :where ['?e :role :dev] :order-by '?e :limit '?refused-k])]
    (testing "a query that no input can save"
      (let [size (.-size recent)]
        (dotimes [_ 3]
          (is (= [:refused "Expected [entity known-attribute value]"]
                 (pop (outcome #(d/q (bad) db))))))
        (is (= size (.-size recent)))))
    (testing "a query that is refused for its input, and runs with another"
      (let [size (.-size recent)]
        (dotimes [_ 2]
          (is (= (compiled-for (windowed) db [-1]) (outcome #(d/q (windowed) db -1))))
          (is (= ":limit takes a whole number, zero or more, or an :in variable that is given one"
                 (second (outcome #(d/q (windowed) db -1))))))
        (is (= size (.-size recent))))
      (is (= 2 (compiles #(dotimes [_ 3] (is (= [[1] [3]] (d/q (windowed) db 2)))))))
      ;; Refused again with the plan kept, and the plan is still good.
      (dotimes [_ 2]
        (is (= (compiled-for (windowed) db [1.5]) (outcome #(d/q (windowed) db 1.5))))
        (is (= (compiled-for (windowed) db [nil]) (outcome #(d/q (windowed) db nil)))))
      (is (= 0 (compiles #(is (= [[1] [3] [5]] (d/q (windowed) db 3)))))))))

(deftest a-kept-plan-refuses-an-input-without-compiling
  ;; A kept plan reads and checks the inputs of a call itself. What it
  ;; refuses is refused as a first call refuses it, in the same words and
  ;; with the same data, and the compiler is not entered.
  (let [db (first dbs)
        q '[:find ?e :in $ ?kept-r ?k ?o :where [?e :role ?kept-r] :order-by ?e :limit ?k :offset ?o]]
    (is (= 1 (compiles #(is (= [[1] [3]] (d/q q db :dev 2 0))))))
    (doseq [[what args] [["a scalar that is not immutable" [(js-obj) 2 0]]
                         ["a limit that is no whole number" [:dev 1.5 0]]
                         ["an offset that is no whole number" [:dev 2 0.5]]]]
      (testing what
        (let [first-call (compiled-for q db args)]
          (is (= :refused (first first-call)))
          (is (= 0 (compiles #(is (= first-call (outcome (fn [] (apply d/q q db args)))))))))))
    (is (= 0 (compiles #(is (= [[3] [5]] (d/q q db :dev 2 1))))))))

(deftest queries-that-differ-in-a-number-have-plans-of-their-own
  (let [db (first dbs)]
    (testing "two numbers in each, where 31 times the first and the second give one sum"
      ;; A hash that added its items up would give these two one place,
      ;; and each would push the other out on every call.
      (let [one (fn [] [:find '?e :where ['?e :age 34] ['?e :boss 1]])
            other (fn [] [:find '?e :where ['?e :age 33] ['?e :boss 32]])]
        (is (= (+ (* 31 34) 1) (+ (* 31 33) 32)))
        (is (= 4 (compiles #(dotimes [_ 6]
                              (is (= #{[2]} (d/q (one) db)))
                              (is (= #{} (d/q (other) db)))))))))
    (testing "two numbers that hash alike are told apart by the comparison"
      ;; A whole number is its own hash, so the hash of 18.5 is a number
      ;; that hashes as 18.5 does.
      (let [alike (hash 18.5)
            one (fn [] [:find '?e :where ['?e :score 18.5]])
            other (fn [] [:find '?e :where ['?e :score alike]])]
        (is (= (@#'d/form-hash (one)) (@#'d/form-hash (other))))
        (dotimes [_ 4]
          (is (= #{[2]} (d/q (one) db)))
          (is (= #{} (d/q (other) db))))))))
