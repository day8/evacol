(ns evacol.allocation-test
  "New entities: a map with no :db/id, a negative temporary ID, and the
   allocation mark that says which ID comes next."
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]))

(def ^:private schema
  {:name {:type :string}
   :email {:type :string :unique? true}
   :score {:type :int}
   :skill {:type :keyword :many? true}
   :manager {:type :ref}
   :members {:type :ref :many? true}})

(defn- staff []
  (d/db-with (d/empty-db schema)
             [{:db/id 101 :name "Maya"}
              {:db/id 102 :name "Bob" :manager 101}]))

(defn- message [f]
  (try (f) nil (catch :default error (ex-message error))))

(defn- data [f]
  (try (f) nil (catch :default error (ex-data error))))

(defn- facts
  "Every stored fact, as a set of [entity attribute value]."
  [db]
  (into #{} (mapcat (fn [a] (map (fn [[e v]] [e a v]) (d/datoms db a)))) (keys schema)))

(defn- next-id
  "The ID that the next new entity of db gets."
  [db]
  (ffirst (keys (get-in (d/with db [{:name "probe"}]) [:changes :name]))))

(deftest a-map-without-an-id-is-a-new-entity
  (let [db (staff)
        report (d/with db [{:name "Nora"} {:name "Omar" :skill [:sql :go] :manager 101}])
        after (:db-after report)]
    (is (= {:db/id 103 :name "Nora"} (d/pull after '[*] 103)))
    (is (= {:db/id 104 :name "Omar" :skill #{:sql :go} :manager 101} (d/pull after '[*] 104)))
    (is (= {:name {[103 "Nora"] 1 [104 "Omar"] 1}
            :skill {[104 :sql] 1 [104 :go] 1}
            :manager {[104 101] 1}}
           (:changes report)))
    ;; The same map twice is two entities.
    (is (= #{[103 :name "Nora"] [104 :name "Nora"]}
           (into #{} (filter #(< 102 (first %)))
                 (facts (d/db-with db [{:name "Nora"} {:name "Nora"}])))))
    ;; A nil ID is a missing one.
    (is (= {:db/id 103 :name "Nora"}
           (d/pull (d/db-with db [{:db/id nil :name "Nora"}]) '[*] 103)))
    ;; The first entity of an empty database is 1.
    (is (= {:db/id 1 :name "Maya"}
           (d/pull (d/db-with (d/empty-db schema) [{:name "Maya"}]) '[*] 1)))
    ;; Two branches of one database allocate independently.
    (is (= 103 (next-id db) (next-id db)))))

(deftest an-empty-database-allocates-the-same-way
  ;; d/db-with on an empty database packs its columns directly. d/with
  ;; goes through the ordered editor. Both must allocate alike.
  (let [tx [{:name "Nora" :skill [:sql]}
            {:db/id 50 :name "Fifty" :manager 60}
            {:name "Omar" :members [50 7]}
            [:db/add 3 :name "Three"]]
        empty (d/empty-db schema)
        loaded (d/db-with empty tx)
        edited (:db-after (d/with empty tx))]
    (is (= #{[61 :name "Nora"] [61 :skill :sql] [50 :name "Fifty"] [50 :manager 60]
             [62 :name "Omar"] [62 :members 50] [62 :members 7] [3 :name "Three"]}
           (facts loaded)))
    (is (= (facts loaded) (facts edited)))
    (is (= (d/snapshot loaded) (d/snapshot edited)))
    (is (= 63 (next-id loaded) (next-id edited)))))

(deftest the-mark-is-the-highest-id-ever-used
  (let [db (staff)]
    (is (= 103 (next-id db)))
    ;; An explicit ID above the mark raises it, as an entity or as a reference.
    (is (= 501 (next-id (d/db-with db [{:db/id 500 :name "High"}]))))
    (is (= 701 (next-id (d/db-with db [[:db/add 101 :manager 700]]))))
    (is (= 801 (next-id (d/db-with db [{:db/id 101 :members [800 3]}]))))
    ;; An ID below the mark does not lower it.
    (is (= 103 (next-id (d/db-with db [{:db/id 7 :name "Low"}]))))
    ;; An ID is not given out again after its entity is retracted.
    (let [grown (d/db-with db [{:name "Nora"}])
          shrunk (d/db-with grown [[:db/retractEntity 103]])]
      (is (nil? (d/pull shrunk '[*] 103)))
      (is (= 104 (next-id shrunk)))
      ;; Nor after the database has been emptied, when d/db-with packs
      ;; the next facts as an initial load.
      (let [emptied (d/db-with shrunk [[:db/retractEntity 101] [:db/retractEntity 102]])]
        (is (= #{} (facts emptied)))
        (is (= 104 (next-id emptied)))
        (is (= #{[104 :name "Pia"]} (facts (d/db-with emptied [{:name "Pia"}]))))))
    ;; A new ID never lands on one that the same transaction names.
    (is (= {[106 "Nora"] 1 [103 "Taken"] 1}
           (get-in (d/with db [{:name "Nora"} {:db/id 103 :name "Taken"}
                               [:db/add 102 :manager 104] {:db/id 101 :members [105]}])
                   [:changes :name])))
    ;; A transaction that changes nothing returns the database it was given.
    (is (identical? db (:db-after (d/with db []))))
    (is (identical? db (:db-after (d/with db [[:db/add 101 :name "Maya"]]))))
    (is (identical? db (:db-after (d/with db [[:db/add 900 :name "x"] [:db/retract 900 :name "x"]]))))
    ;; A retraction names nothing new.
    (is (= 103 (next-id (d/db-with db [[:db/retract 950 :name "x"] [:db/retractEntity 960]]))))))

(deftest the-mark-covers-derived-facts
  ;; A derived fact can name an entity that has no stored fact.
  (let [shadow '[:find ?s ?n :where [?e :score ?n] [(+ ?e 1000) ?s]]
        later (-> (staff)
                  (d/derive :shadow {:type :int} shadow)
                  (d/db-with [[:db/add 102 :score 5]]))
        sooner (-> (staff)
                   (d/db-with [[:db/add 102 :score 5]])
                   (d/derive :shadow {:type :int} shadow))]
    (is (= {:db/id 1102 :shadow 5} (d/pull later '[*] 1102)))
    (is (= 1103 (next-id later)))
    (is (= 1103 (next-id sooner)))))

(deftest a-failed-transaction-allocates-nothing
  (let [db (staff)]
    (is (= "Unknown attribute" (message #(d/with db [{:name "Nora"} {:nickname "x"}]))))
    (is (= 103 (next-id db)))
    (is (= "Unique value already in use"
           (message #(d/with (d/db-with db [{:db/id 101 :email "m@x"}]) [{:email "m@x"}]))))
    (is (= "Unique value already in use"
           (message #(d/db-with (d/empty-db schema) [{:email "a@x"} {:email "a@x"}]))))))

(deftest a-new-entity-needs-a-fact
  (let [db (staff)
        needs "A new entity needs at least one fact"]
    (doseq [tx [[{}]
                [{:db/id nil}]
                [{:skill []}]
                [{:name "ok"} {:skill []}]
                ;; The only fact is taken away later in the transaction.
                [{:manager 101} [:db/retractEntity 101]]]]
      (is (= needs (message #(d/with db tx))) (pr-str tx)))
    (doseq [tx [[{}] [{:skill []}] [{:name "ok"} {:skill []}]]]
      (is (= needs (message #(d/db-with (d/empty-db schema) tx))) (pr-str tx)))
    (is (= {:entity {:skill []}} (data #(d/with db [{:skill []}]))))
    ;; An empty map with a real ID still adds nothing and is no error.
    (is (identical? db (:db-after (d/with db [{:db/id 101}]))))))

(deftest ids-run-out
  (let [db (d/db-with (d/empty-db schema) [{:db/id 4294967294 :name "almost"}])
        full (d/db-with db [{:name "last"}])]
    (is (= {:db/id 4294967295 :name "last"} (d/pull full '[*] 4294967295)))
    (is (= "No entity IDs are left" (message #(d/with full [{:name "none"}]))))
    (is (= "No entity IDs are left" (message #(d/with db [{:name "a"} {:name "b"}]))))
    (is (= "No entity IDs are left"
           (message #(d/db-with (d/empty-db schema)
                                [{:db/id 4294967295 :name "top"} {:name "none"}]))))
    ;; Existing entities can still be edited.
    (is (= "renamed" (:name (d/pull (d/db-with full [[:db/add 4294967295 :name "renamed"]])
                                    [:name] 4294967295))))))
