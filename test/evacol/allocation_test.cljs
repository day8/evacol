(ns evacol.allocation-test
  "New entities: a map with no :db/id, a negative temporary ID, and the
   allocation mark that says which ID comes next."
  (:require [cljs.reader :as reader]
            [cljs.test :refer-macros [deftest is]]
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

(defn- saved
  "The snapshot of db with the facts of each attribute as a set. A vector
   has the values of one entity in the order they are stored, which the
   loader and the ordered editor do not share."
  [db]
  (update (d/snapshot db) :facts update-vals set))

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
    (is (= (saved loaded) (saved edited)))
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

(deftest the-mark-covers-the-target-of-a-derived-reference
  ;; The value of a derived reference names an entity too, and that entity
  ;; may have no fact. No new entity is given its ID.
  (let [target '[:find ?e ?n :where [?e :score ?n]]
        scored (d/db-with (d/empty-db schema) [{:db/id 1 :score 2}])
        later (-> (d/empty-db schema) (d/derive :target {:type :ref} target) (d/db-with [{:db/id 1 :score 2}]))
        sooner (d/derive scored :target {:type :ref} target)]
    (doseq [db [later sooner (d/restore (d/snapshot later)) (d/restore (d/snapshot sooner))]]
      (is (= {:db/id 1 :score 2 :target 2} (d/pull db '[*] 1)))
      (is (= 3 (next-id db)))
      (is (nil? (d/pull (d/db-with db [{:name "New"}]) '[:name] 2))))
    ;; A derived value that is no reference names no entity.
    (is (= 2 (next-id (d/derive scored :level {:type :int} target))))))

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

;; == temporary IDs

(deftest a-negative-id-is-a-temporary-id
  (let [db (staff)
        report (d/with db [{:db/id -1 :name "Nora"}
                           [:db/add -2 :name "Omar"]
                           [:db/add -1 :score 7]
                           {:db/id -2 :skill [:sql]}])
        after (:db-after report)]
    (is (= {-1 103 -2 104} (:tempids report)))
    (is (= {:db/id 103 :name "Nora" :score 7} (d/pull after '[*] 103)))
    (is (= {:db/id 104 :name "Omar" :skill #{:sql}} (d/pull after '[*] 104)))
    ;; A temporary ID means something only inside its transaction.
    (is (= {-1 105} (:tempids (d/with after [{:db/id -1 :name "Pia"}]))))
    ;; Any negative integer will do, and the order of first appearance
    ;; decides the IDs.
    (is (= {-900 103 -5 104 -1 105}
           (:tempids (d/with db [{:db/id -900 :name "a"} {:db/id -5 :name "b"}
                                 {:db/id -1 :name "c"} {:db/id -900 :score 1}]))))
    ;; A map with no ID takes its turn among them and is not reported.
    (let [report (d/with db [{:db/id -1 :name "a"} {:name "b"} {:db/id -2 :name "c"}])]
      (is (= {-1 103 -2 105} (:tempids report)))
      (is (= "b" (:name (d/pull (:db-after report) [:name] 104)))))
    ;; A new ID never lands on one that the same transaction names.
    (is (= {-1 106}
           (:tempids (d/with db [{:db/id -1 :name "Nora"} {:db/id 103 :name "Taken"}
                                 [:db/add 102 :manager 104] {:db/id 101 :members [105]}]))))
    (is (= {} (:tempids (d/with db [{:name "Nora"}]))))
    (is (= {} (:tempids (d/with db [{:db/id 500 :name "x"}]))))
    (is (= {} (:tempids (d/with db []))))
    ;; A failed transaction allocates nothing.
    (is (= "Unknown attribute"
           (message #(d/with db [{:db/id -1 :name "Nora"} {:db/id -2 :nickname "x"}]))))
    (is (= {-1 103} (:tempids (d/with db [{:db/id -1 :name "Nora"}]))))))

(deftest a-temporary-id-is-resolved-in-a-reference
  (let [db (staff)
        report (d/with db [{:db/id -1 :name "Nora" :manager -2}
                           {:db/id -2 :name "Omar" :manager 101 :members [-1 102 -3]}
                           [:db/add 102 :manager -1]
                           [:db/add -3 :name "Pia"]
                           [:db/add -3 :members -1]])
        after (:db-after report)]
    (is (= {-1 103 -2 104 -3 105} (:tempids report)))
    (is (= {:db/id 103 :name "Nora" :manager 104} (d/pull after '[*] 103)))
    (is (= {:db/id 104 :name "Omar" :manager 101 :members #{103 102 105}}
           (d/pull after '[*] 104)))
    (is (= 103 (:manager (d/pull after [:manager] 102))))
    (is (= {:db/id 105 :name "Pia" :members #{103}} (d/pull after '[*] 105)))
    (is (= #{[102 103] [103 104] [104 101]} (set (d/datoms after :manager))))
    ;; A reference counts as an appearance, so -3 comes before -2 here.
    (is (= {-1 103 -3 104 -2 105}
           (:tempids (d/with db [{:db/id -1 :name "a" :manager -3}
                                 {:db/id -2 :name "b"}
                                 {:db/id -3 :name "c"}]))))
    ;; An entity can refer to itself.
    (is (= {:db/id 103 :name "Solo" :manager 103}
           (d/pull (d/db-with db [{:db/id -1 :name "Solo" :manager -1}]) '[*] 103)))
    ;; Only a reference holds an ID. Elsewhere a negative number is a number.
    (let [report (d/with db [{:db/id -1 :name "Nora" :score -1}])]
      (is (= {-1 103} (:tempids report)))
      (is (= -1 (:score (d/pull (:db-after report) [:score] 103)))))))

(deftest temporary-ids-load-into-an-empty-database
  (let [tx [{:db/id -1 :name "Nora" :manager -2 :skill [:sql]}
            {:name "Anon" :members [-1 -2]}
            {:db/id -2 :name "Omar" :members [-1]}
            [:db/add -3 :name "Pia"]
            [:db/add -3 :manager -1]
            {:db/id 50 :name "Fifty" :manager -3}]
        empty (d/empty-db schema)
        loaded (d/db-with empty tx)
        report (d/with empty tx)]
    (is (= {-1 51 -2 52 -3 54} (:tempids report)))
    (is (= (facts loaded) (facts (:db-after report))))
    (is (= (saved loaded) (saved (:db-after report))))
    (is (= {:db/id 53 :name "Anon" :members #{51 52}} (d/pull loaded '[*] 53)))
    (is (= {:db/id 50 :name "Fifty" :manager 54} (d/pull loaded '[*] 50)))
    (is (= 55 (next-id loaded)))))

(deftest a-temporary-id-needs-a-fact
  (let [db (staff)
        needs "A new entity needs at least one fact"]
    (doseq [tx [[{:db/id -1}]
                [{:db/id -1 :skill []}]
                ;; Named only by a reference.
                [{:db/id 101 :manager -1}]
                [[:db/add 101 :manager -1]]
                [{:db/id -1 :name "Nora" :members [-2]}]
                ;; The only fact is taken away later in the transaction.
                [{:db/id -1 :manager 101} [:db/retractEntity 101]]]]
      (is (= needs (message #(d/with db tx))) (pr-str tx)))
    (doseq [tx [[{:db/id -1}] [{:name "ok"} {:db/id -1 :skill []}]
                [{:db/id 1 :manager -1}] [[:db/add 1 :members -7]]]]
      (is (= needs (message #(d/db-with (d/empty-db schema) tx))) (pr-str tx)))
    (is (= {:tempid -1} (data #(d/with db [[:db/add 101 :manager -1]]))))
    ;; A map that gets its fact from another operation is complete.
    (is (= {-1 103} (:tempids (d/with db [{:db/id -1} [:db/add -1 :name "Late"]]))))))

(deftest a-temporary-id-cannot-be-retracted
  (let [db (staff)
        no "A temporary ID cannot be retracted"]
    (doseq [tx [[[:db/retract -1 :name "Maya"]]
                [[:db/retract -1 :name]]
                [[:db/retractEntity -1]]
                [[:db/retract 102 :manager -1]]
                [{:db/id -1 :name "Nora"} [:db/retractEntity -1]]]]
      (is (= no (message #(d/with db tx))) (pr-str tx)))))

(deftest other-ids-are-still-rejected
  (let [db (staff)
        bad "Entity IDs must be positive uint32 integers"]
    (doseq [id [0 -0 -1.5 1.5 "tmp" :tmp 4294967296 js/NaN js/Infinity
                (- js/Infinity) -9007199254740993]]
      (is (= bad (message #(d/with db [{:db/id id :name "x"}]))) (pr-str id))
      (is (= bad (message #(d/with db [[:db/add id :name "x"]]))) (pr-str id))
      (is (= bad (message #(d/db-with (d/empty-db schema) [{:db/id id :name "x"}]))) (pr-str id)))
    ;; Only a map may leave the ID out.
    (is (= bad (message #(d/with db [[:db/add nil :name "x"]]))))
    (is (= bad (message #(d/db-with (d/empty-db schema) [[:db/add nil :name "x"]]))))
    ;; Only a negative integer is a temporary ID in a reference.
    (is (= "Value does not match the attribute type"
           (message #(d/with db [[:db/add 101 :manager -1.5]]))))
    (is (= "Value does not match the attribute type"
           (message #(d/with db [[:db/add 101 :manager "tmp"]]))))))

(deftest a-saved-fact-names-real-ids
  ;; A snapshot is read as a transaction of additions. A negative number
  ;; in it is an error, not a new entity.
  (let [checkpoint (d/snapshot (staff))]
    (is (= "Entity IDs must be positive uint32 integers"
           (message #(d/restore (update-in checkpoint [:facts :name] conj [-1 "x"])))))
    (is (= "Value does not match the attribute type"
           (message #(d/restore (update-in checkpoint [:facts :manager] conj [101 -1])))))
    (is (= "Value does not match the attribute type"
           (message #(d/restore (update-in checkpoint [:facts :members] conj [101 -1])))))))

(deftest views-see-new-entities
  (let [db (-> (staff)
               (d/materialise :managed '[:find ?n ?m :where [?e :name ?n] [?e :manager ?b] [?b :name ?m]])
               (d/closure :above :manager))
        report (d/with db [{:db/id -1 :name "Nora" :manager -2}
                           {:db/id -2 :name "Omar" :manager 102}])
        after (:db-after report)]
    (is (= #{["Bob" "Maya"] ["Nora" "Omar"] ["Omar" "Bob"]} (d/view after :managed)))
    (is (= {["Nora" "Omar"] 1 ["Omar" "Bob"] 1} (get-in report [:view-changes :managed])))
    (is (= #{104 102 101} (:above (d/pull after [:above] 103))))
    (is (= (d/view after :managed)
           (d/q '[:find ?n ?m :where [?e :name ?n] [?e :manager ?b] [?b :name ?m]] after)))))

;; == snapshots

(deftest a-snapshot-keeps-the-mark
  (let [db (-> (staff)
               (d/db-with [{:name "Nora"}])
               (d/db-with [[:db/retractEntity 103]]))
        checkpoint (d/snapshot db)
        copy (d/restore (reader/read-string (pr-str checkpoint)))]
    (is (= 103 (:max-id checkpoint)))
    (is (= checkpoint (d/snapshot copy)))
    (is (= 104 (next-id db) (next-id copy)))
    ;; A snapshot without the mark is refused. Under a mark below the
    ;; facts, the highest ID in them, entity or reference, stands in for it.
    (is (= "Invalid snapshot structure or format" (message #(d/restore (dissoc checkpoint :max-id)))))
    (let [low (assoc checkpoint :max-id 0)]
      (is (= 103 (next-id (d/restore low))))
      (is (= 301 (next-id (d/restore (update-in low [:facts :manager] conj [101 300]))))))
    ;; A saved mark below the facts is raised to them.
    (is (= 103 (next-id (d/restore (assoc checkpoint :max-id 5)))))
    (is (= 9001 (next-id (d/restore (assoc checkpoint :max-id 9000)))))
    (doseq [bad [(assoc checkpoint :max-id -1) (assoc checkpoint :max-id 1.5)
                 (assoc checkpoint :max-id "9") (assoc checkpoint :max-id 4294967296)]]
      (is (= "Invalid snapshot structure or format" (message #(d/restore bad))) (pr-str (:max-id bad))))))

(deftest a-new-id-clears-an-id-that-a-retraction-names
  ;; staff holds 101 and 102, so 103 would be next. A retraction of 103
  ;; changes nothing, since no entity has that ID. A new entity of the same
  ;; transaction must not be given it, in either order: the retraction is
  ;; staged under 103 and would otherwise replace the new entity's facts.
  (let [db (staff)]
    (doseq [tx [[{:db/id -1 :name "Nora"} [:db/retract 103 :name "x"]]
                [[:db/retract 103 :name "x"] {:db/id -1 :name "Nora"}]
                [{:db/id -1 :name "Nora"} [:db/retract 103 :name]]
                [{:db/id -1 :name "Nora"} [:db/retractEntity 103]]
                [[:db/retractEntity 103] {:db/id -1 :name "Nora"}]]]
      (let [report (d/with db tx)
            after (:db-after report)]
        (is (= {-1 104} (:tempids report)) (pr-str tx))
        (is (= {[104 "Nora"] 1} (get-in report [:changes :name])) (pr-str tx))
        (is (= {:db/id 104 :name "Nora"} (d/pull after [:name] 104)) (pr-str tx))
        (is (nil? (d/pull after '[*] 103)) (pr-str tx))
        (is (= 105 (next-id after)) (pr-str tx))))
    ;; The same for a map with no ID, and for a retraction far above the mark.
    (is (= {[104 "Nora"] 1}
           (get-in (d/with db [{:name "Nora"} [:db/retractEntity 103]]) [:changes :name])))
    (is (= {-1 951} (:tempids (d/with db [[:db/retract 950 :name "x"] {:db/id -1 :name "Nora"}]))))
    ;; A new entity that refers to another new one keeps the reference.
    (let [report (d/with db [{:db/id -1 :name "Nora" :manager -2} {:db/id -2 :name "Omar"}
                             [:db/retractEntity 103] [:db/retractEntity 104]])]
      (is (= {-1 105 -2 106} (:tempids report)))
      (is (= {:db/id 105 :name "Nora" :manager 106}
             (d/pull (:db-after report) [:name :manager] 105))))
    ;; Without a new entity, a retraction still leaves the mark alone.
    (is (= 103 (next-id (d/db-with db [[:db/retract 950 :name "x"] [:db/add 101 :score 1]]))))))
