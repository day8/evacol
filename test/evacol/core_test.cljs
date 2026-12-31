(ns evacol.core-test
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]
            [evacol.simd :as simd]))

(defn fails? [f]
  (try (f) false (catch cljs.core/ExceptionInfo _ true)))

(def schema
  {:salary {:type :int :block-size 2}
   :name {:type :string :unique? true}
   :tags {:type :keyword :many? true}
   :boss {:type :ref}
   :active {:type :boolean}
   :follows {:type :ref :many? true}})

(def staff
  [{:db/id 1 :name "Ada" :salary 95 :active false :tags [:east :design]}
   {:db/id 2 :name "Grace" :salary 100 :boss 1 :tags [:east :engineering]}
   {:db/id 3 :name "Mary" :salary 120 :boss 2 :tags [:west :engineering]}])

(defn db [] (d/db-with (d/empty-db schema) staff))

(deftest pull-validates-explicit-attributes-even-for-missing-entities
  (let [a (db)]
    (is (= {:db/id 1 :active false :tags #{:east :design}}
           (d/pull a [:tags :boss :active :db/id] 1)))
    (is (= {:db/id 1} (d/pull a [] 1)))
    (is (nil? (d/pull a [:name :db/id] 99)))
    (doseq [id [1 99]]
      (is (fails? #(d/pull a [:name :unknown] id))))))

(deftest transaction-order-and-atomicity
  (let [a (db)
        b (d/db-with a [[:db/add 1 :name "Grace"] [:db/add 2 :name "Ada"]])
        c (d/db-with a [[:db/add 1 :boss 2] [:db/add 2 :follows 2]
                        [:db/retractEntity 2] [:db/add 2 :name "Bob"]])]
    (is (= {:db/id 1 :active false} (d/pull a [:active] 1)))
    (is (= "Grace" (:name (d/pull b '[*] 1))))
    (is (= "Ada" (:name (d/pull a '[*] 1))))
    (is (= {:db/id 2 :name "Bob"} (d/pull c '[*] 2)))
    (is (empty? (seq (d/datoms c :boss))))
    (is (= a (d/db-with a [[:db/add 1 :salary 999] [:db/add 1 :salary 95]])))
    (is (identical? a (d/db-with a [[:db/retract 1 :salary 0]])))
    (is (nil? (d/pull (d/db-with a [[:db/retractEntity 1]]) '[*] 1)))
    (doseq [tx [[{:db/id 2 :salary 5 :name "Ada"}]
                [[:db/add 1 :salary 2147483648]]
                [[:db/add 0 :salary 1]] [[:db/add 4294967296 :salary 1]]
                [[:db/add 1 :active nil]] [[:db/add 1 :follows -1]]
                [[:db/add 1 :unknown 42]] [[:db/put 1 :salary 0]]
                [{:db/id 1 :tags :single}]]]
      (is (fails? #(d/with a tx)))
      (is (= 100 (:salary (d/pull a '[*] 2)))))
    ;; A vector that is no operation says so, by its keyword and by its length.
    (doseq [op [[:db/put 1 :salary 0] [:db/add 1 :salary] [:db/retract 1] [:db/retractEntity 1 2]]]
      (is (= ["Invalid transaction operation" {:op op}]
             (try (d/with a [op]) (catch :default e [(ex-message e) (ex-data e)])))))))

(deftest negative-clauses-follow-crossings
  (let [query '[:find ?e :where [?e :name _] (not [?e :tags _])]
        a (d/materialise (db) :none query)
        b (d/db-with a [[:db/retract 1 :tags :east]])
        c (d/db-with b [[:db/retract 1 :tags]])
        d (d/db-with c [{:db/id 1 :tags [:north]} {:db/id 4 :name "Bob"}])
        e (d/db-with d [[:db/retractEntity 4] [:db/retract 2 :tags]
                        [:db/add 2 :tags :south]])]
    (is (identical? (d/view a :none) (d/view b :none)))
    (is (= #{[1]} (d/view c :none)))
    (is (= #{[4]} (d/view d :none)))
    (is (empty? (d/view e :none)))
    (doseq [x [a b c d e]] (is (= (d/q query x) (d/view x :none))))))

(deftest query-safety
  (let [a (db)]
    (doseq [q ['[:find ?e :where [?e :missing ?v]]
               '[:find ?z :where [?e :name ?n]]
               '[:find ?e :where [?e :name ?name] (not [?e :tags ?free])]
               '[:find ?e :where [?e :name ?n] [(> ?n 4)]]
               '[:find ?e :where [?e :name ?n] [(js/eval ?n)]]
               '[:find ?e :where [?e :name ?n] [(/ 1 0) ?bad]]
               '[:find ?v :where [(:view :absent) ?v]]
               '[:find ?v :where [?e :salary ?v] :find ?e]]]
      (is (fails? #(d/q q a)) (str q)))
    (is (fails? #(d/materialise a :name '[:find ?e :where [?e :salary _]])))
    (is (fails? #(d/closure a :transitive :salary)))
    (doseq [value [js/NaN js/Infinity (array 1) {:a (array 2)}]]
      (is (fails? #(d/materialise a :leak '[:find ?x :in $ ?x :where [?e :name _]] value)))
      (is (fails? #(d/q [:find '?e :where ['?e :name value]] a))))
    (is (fails? #(d/derive a :bad {:type :keyword} '[:find ?e ?v :where [?e :tags ?v]])))))

(deftest a-derived-attribute-given-two-values-names-the-lowest-entity
  ;; One transaction gives eleven entities a second value of an attribute
  ;; that may have one. The error names the lowest of them, in whatever
  ;; order the transaction lists them. 64 is the first of these IDs in a
  ;; hash map, so an order taken from a map would name it.
  (let [ids (conj (vec (range 40 50)) 64)
        a (-> (d/empty-db {:tags {:type :keyword :many? true}})
              (d/db-with (for [id ids] [:db/add id :tags :east]))
              (d/derive :only {:type :keyword} '[:find ?e ?v :where [?e :tags ?v]]))
        refused (fn [tx]
                  (try (d/db-with a tx) nil
                       (catch cljs.core/ExceptionInfo e
                         [(ex-message e) (select-keys (ex-data e) [:attribute :id :view])])))
        lowest ["Updating view :only failed. Derived attribute produced multiple values"
                {:attribute :only :id 40 :view :only}]]
    (is (= 11 (count (d/q '[:find ?e ?v :where [?e :only ?v]] a))))
    (is (= lowest (refused (for [id ids] [:db/add id :tags :west]))))
    (is (= lowest (refused (for [id (reverse ids)] [:db/add id :tags :west]))))
    (is (= lowest (refused (for [id [45 64 40 48]] [:db/add id :tags :west]))))
    (is (= 64 (get-in (refused [[:db/add 64 :tags :west]]) [1 :id])))
    ;; Registering the attribute over facts that break the rule names the lowest too.
    (let [b (d/db-with (d/empty-db {:tags {:type :keyword :many? true}})
                       (for [id ids t [:east :west]] [:db/add id :tags t]))]
      (is (= 40 (try (d/derive b :only {:type :keyword} '[:find ?e ?v :where [?e :tags ?v]]) nil
                     (catch cljs.core/ExceptionInfo e (:id (ex-data e)))))))))

(deftest replacing-a-value-on-many-entities-keeps-the-attribute-of-each
  ;; One transaction replaces the age of twenty people. Each replacement is
  ;; a fact removed and a fact added, and with more than eight pairs the
  ;; changes of the column are met in the order of a hash map, so for some
  ;; people the removed fact comes after the added one. Every one of them
  ;; still has :age among its attributes, which a pull of everything and the
  ;; retraction of the entity both read.
  (let [ids (range 1 21)
        a (d/db-with (d/empty-db {:name {:type :string} :age {:type :int}})
                     (for [i ids] {:db/id i :name (str "P" i) :age (+ 20 i)}))
        b (d/db-with a (mapv (fn [i] [:db/add i :age (+ 1000 i)]) ids))
        pulled (map first (d/q '[:find (pull ?e [*]) :where [?e :name _]] b))
        gone (d/db-with b (mapv (fn [i] [:db/retractEntity i]) ids))]
    (is (= 20 (count (filter :age pulled))))
    (is (= (set (for [i ids] {:db/id i :name (str "P" i) :age (+ 1000 i)})) (set pulled)))
    (is (= #{} (d/q '[:find ?e ?a :where [?e :age ?a]] gone)))
    (is (= #{} (d/q '[:find ?e ?n :where [?e :name ?n]] gone)))))

(deftest scalar-inputs-and-dictionary-codes
  (let [query '[:find ?n :in $ ?floor :where
                [?e :salary ?v] [(>= ?v ?floor)] [?e :name ?n]]
        a (d/materialise (db) :qualified query 100)
        b (d/db-with a [{:db/id 1 :salary 101}])]
    (is (= #{["Grace"] ["Mary"]} (d/view a :qualified)))
    (is (= #{["Grace"] ["Mary"] ["Ada"]} (d/view b :qualified)))
    (is (= (d/q query a 100) (d/view a :qualified)))
    (is (= #{[1]} (d/q '[:find ?e :where [?e :active false]] a)))
    (is (fails? #(d/q query a)))
    (is (= #{[1]} (d/q '[:find ?e :where [?e :name "Ada"]] a)))
    (is (= #{[1]} (d/q '[:find ?e :where [?e :tags :design]] a)))))

;; d/q may keep the plan of a query object. Each test below runs one object
;; where a plan kept from the previous call would answer wrongly or not fail.

(deftest a-reused-query-follows-the-schema
  (let [a (db)
        build #(d/db-with (d/empty-db %1) %2)
        indexed (build (assoc-in schema [:tags :index?] true) staff)
        text (build (assoc schema :salary {:type :string}) (map #(update % :salary str) staff))
        without (build (dissoc schema :salary) (map #(dissoc % :salary) staff))
        east '[:find ?e :where [?b :name "Ada"] [?e :tags :east]]
        paid '[:find ?e :where [?e :salary ?s] [(>= ?s 100)]]]
    ;; A reverse lookup in one database is a scan in the other.
    (doseq [x [indexed a indexed (d/db-with a [[:db/add 3 :tags :east]])]]
      (is (= (d/q (vec (seq east)) x) (d/q east x))))
    (is (= #{[1] [2]} (d/q east a)))
    (doseq [x [a text a without a]]
      (if (identical? x a)
        (is (= #{[2] [3]} (d/q paid x)))
        (is (fails? #(d/q paid x)))))))

(deftest a-reused-query-follows-derived-attributes-and-views
  (let [a (db)
        named '[:find ?e :where [?e :boss-name "Ada"]]
        pairs '[:find ?e ?n :where [(:view :boss-name) ?e ?n]]
        boss-name '[:find ?e ?n :where [?e :boss ?b] [?b :name ?n]]
        b (d/derive a :boss-name {:type :string} boss-name)
        c (d/db-with b [{:db/id 3 :boss 1}])
        dropped (d/drop-view c :boss-name)
        again (d/derive dropped :boss-name {:type :string :index? true} boss-name)
        reads '[:find ?x :where [(:view :v) ?x]]
        one (d/materialise a :v '[:find ?e :where [?e :boss _]])
        two (d/materialise a :v '[:find ?e ?b :where [?e :boss ?b]])]
    ;; Thrown at the first compile, then answered, then thrown again.
    (is (fails? #(d/q named a)))
    (is (= #{[2]} (d/q named b)))
    (is (= #{[2] [3]} (d/q named c) (d/q named again)))
    (is (fails? #(d/q named dropped)))
    (is (= #{[2]} (d/q named b)))
    (is (= #{[2 "Ada"] [3 "Grace"]} (d/q pairs b)))
    (is (fails? #(d/q pairs dropped)))
    (is (= #{[2 "Ada"] [3 "Ada"]} (d/q pairs c) (d/q pairs again)))
    ;; Registering or replacing a plain view leaves the schema untouched.
    (is (identical? (:schema one) (:schema two)))
    (is (= #{[2] [3]} (d/q reads one)))
    (is (fails? #(d/q reads two)))
    (is (fails? #(d/q reads a)))
    (is (= #{[2] [3]} (d/q reads one)))))

(deftest a-reused-query-follows-its-inputs
  (let [a (db)
        floor '[:find ?e :in $ ?floor :where [?e :salary ?s] [(>= ?s ?floor)]]
        prefix '[:find ?e :in $ ?part :where [?e :name ?n] [(starts-with? ?n ?part)]]
        notes (d/db-with (d/empty-db {:note {:type :any}}) [{:db/id 1 :note [1 2]}])
        noted '[:find ?e :in $ ?v :where [?e :note ?v]]
        computed [:find '?e :where ['?e :salary '?s] [(cons '>= '(?s 100))]]]
    (is (fails? #(d/q floor a)))
    (is (= #{[2] [3]} (d/q floor a 100)))
    (is (= #{[3]} (d/q floor a 120)))
    (is (= #{[2] [3]} (d/q floor a 100) (d/q floor a 100)))
    (is (fails? #(d/q floor a 100 100)))
    (is (fails? #(d/q floor a)))
    (is (fails? #(d/q floor a "100")))
    (is (= #{[1]} (d/q prefix a "A") (d/q prefix a "A")))
    (is (fails? #(d/q prefix a 65)))
    (is (= #{[2]} (d/q prefix a "G")))
    ;; Equal collections are not interchangeable inputs.
    (is (= #{[1]} (d/q noted notes [1 2]) (d/q noted notes '(1 2))))
    (is (fails? #(d/q noted notes (map inc [0 1]))))
    (is (fails? #(d/q noted notes (array 1 2))))
    (is (= #{[2] [3]} (d/q computed a) (d/q computed a)))))

(deftest tuples-are-ordinary-vectors
  ;; Scan, join, value-count and grouped results, fresh and maintained.
  (let [a (db)]
    (doseq [query '[[:find ?e ?n :where [?e :salary ?v] [(>= ?v 100)] [?e :name ?n]]
                    [:find ?n ?v :where [?e :name ?n] [?e :boss ?b] [?b :salary ?v]]
                    [:find ?tag (count ?e) :where [?e :tags ?tag]]
                    [:find ?b (count ?e) (sum ?v) :where [?e :boss ?b] [?e :salary ?v]]]
            rows [(d/q query a) (d/view (d/materialise a :rows query) :rows)]]
      (is (seq rows))
      (doseq [tuple rows
              :let [copy (into [] tuple)]]
        (is (vector? tuple))
        (is (= copy tuple))
        (is (= (hash copy) (hash tuple)))
        (is (= (conj copy :x) (conj tuple :x)))
        (is (= (assoc copy 0 :x) (assoc tuple 0 :x)))))))

(deftest derived-recursion-and-dependents
  (let [a (-> (db)
              (d/closure :above :boss)
              (d/materialise :names
                '[:find ?e ?name :where [?e :above ?a] [?a :name ?name]]))
        report (d/with a [[:db/retract 2 :boss] [:db/add 3 :boss 1]])
        b (:db-after report)]
    (is (= #{1 2} (:above (d/pull a '[*] 3))))
    (is (= #{[3 "Ada"]} (d/view b :names)))
    (is (= {[2 1] -1 [3 2] -1} (get-in report [:changes :above])))
    (is (= 2 (get-in report [:work :above :roots-recomputed])))
    (is (fails? #(d/db-with a [[:db/add 3 :above 2]])))
    (is (fails? #(d/db-with a [[:db/retract 3 :above]])))
    (is (= #{[1] [2] [3]}
           (d/q '[:find ?x :where [?x :above ?x]] (d/db-with a [[:db/add 1 :boss 3]]))))))

(deftest shared-arrangements-and-net-zero
  (let [a (-> (db)
              (d/materialise :neighbours
                '[:find ?e ?f :where [?e :tags ?tag] [?f :tags ?tag] [(not= ?e ?f)]])
              (d/materialise :edges
                '[:find ?e ?f :where [?e :tags ?tag] [?f :tags ?tag]])
              (d/materialise :followers
                '[:find ?e ?f :where [?e :boss ?f] [(:view :neighbours) ?f ?e]]))
        report (d/with a [[:db/retract 1 :tags :east] [:db/add 1 :tags :engineering]])
        b (:db-after report)]
    (is (= #{[2 1] [3 2]} (d/view a :followers)))
    (is (identical? (d/view a :followers) (d/view b :followers)))
    (is (= #{[1 3] [3 1]} (set (keys (get-in report [:view-changes :neighbours])))))
    (is (= :arranged (get-in (d/explain b :edges) [:steps 1 :access])))
    (is (= 1 (count (get-in b [:arrangements :tags]))))
    (is (= {} (:work (d/with a [[:db/add 1 :active true]]))))))

(deftest arrangements-group-rows-by-key
  (let [edges '[:find ?e ?f :where [?e :tags ?tag] [?f :tags ?tag]]
        index #(get-in % [:arrangements :tags [1]])
        grouped #(reduce (fn [m [_ v :as row]] (update m [v] (fnil conj #{}) row))
                         {} (d/datoms % :tags))
        a (d/materialise (db) :edges edges)
        b (d/db-with a [[:db/retract 1 :tags :east] [:db/add 1 :tags :north]
                        [:db/retract 3 :tags]])
        rebuilt (d/materialise (d/drop-view b :edges) :edges edges)
        bare (d/db-with b [[:db/retract 1 :tags] [:db/retract 2 :tags]])]
    (is (= (grouped a) (index a)))
    (is (= (grouped b) (index b) (index rebuilt)))
    (is (= (hash (index b)) (hash (index rebuilt))))
    (is (nil? (index (d/drop-view b :edges))))
    (is (= {} (index bare) (index (d/materialise (d/drop-view bare :edges) :edges edges))))))

(deftest constant-before-any-binding-scans-once
  (let [paths (fn [query & inputs]
                (let [probe (apply d/materialise (db) :probe query inputs)]
                  (is (= (apply d/q query probe inputs) (d/view probe :probe)))
                  (mapv :access (:steps (d/explain probe :probe)))))
        query '[:find ?e :in $ ?who :where [?who :active true] [?e :tags :east]]
        a (d/materialise (db) :east query 1)
        b (d/db-with a [{:db/id 1 :active true}])
        c (d/db-with b [[:db/retract 2 :tags :east] [:db/add 3 :tags :east]])
        e (d/db-with c [{:db/id 1 :active false}])]
    ;; Inputs are bound from the start, yet only the seed reaches these steps.
    (is (= [:literal :entity nil]
           (paths '[:find ?e :in $ ?floor
                    :where [?e :tags :engineering] [?e :salary ?v] [(>= ?v ?floor)]] 110)))
    (is (= [:exact :literal] (paths query 1)))
    (is (empty? (:arrangements a)))
    (is (= [#{} #{[1] [2]} #{[1] [3]} #{}] (mapv #(d/view % :east) [a b c e])))
    (doseq [x [a b c e]] (is (= (d/q query x 1) (d/view x :east))))
    ;; An input value, or a constant that many bindings reach, keeps an index.
    (is (= [:arranged] (paths '[:find ?e :in $ ?tag :where [?e :tags ?tag]] :east)))
    (is (= [:scan :arranged] (paths '[:find ?e ?f :where [?e :salary _] [?f :tags :east]])))))

(deftest cancel-before-the-next-join
  (let [a (-> (db)
              (d/materialise :staff '[:find ?e ?n
                                      :where [?e :tags :engineering] [?e :salary ?v]
                                      [(>= ?v 100)] [?e :name ?n]])
              (d/materialise :total '[:find (count ?e) :where [(:view :staff) ?e _]]))
        report (d/with a [[:db/add 2 :salary 101]])]
    (is (= [0 2 0 0] (get-in report [:work :staff :stage-deltas])))
    (is (not (contains? (:work report) :total)))
    (is (identical? (d/view a :staff) (d/view (:db-after report) :staff)))
    (is (= #{[1]} (d/view (d/db-with (:db-after report) [[:db/add 2 :salary 99]]) :total)))))

(deftest opt-in-scan-is-equivalent
  (let [query '[:find ?e :where [?e :salary ?s] [(> ?s 99)]]
        a (db)]
    (try
      (doseq [backend [simd/disable! simd/enable!]]
        (backend)
        (let [b (d/materialise a :large query)]
          (is (= ['> 99] (get-in (d/explain b :large) [:steps 0 :scan-filter])))
          (is (= #{[2] [3]} (d/q query a) (d/view b :large)))
          (is (= #{[3]} (d/view (d/db-with b [{:db/id 2 :salary 0}]) :large)))))
      (finally (simd/disable!)))))
